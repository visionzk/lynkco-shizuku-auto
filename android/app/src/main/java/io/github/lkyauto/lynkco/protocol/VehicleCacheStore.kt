package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretCipher
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
internal data class VehicleCacheEnvelope(
    val wrappedDek: String = "",
    val iv: String = "",
    val ct: String = ""
)

class VehicleCacheStore(
    private val file: File,
    private val cipher: SecretCipher
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
        coerceInputValues = true
    }
    private val secureRandom = SecureRandom()

    @Volatile
    private var cachedDek: ByteArray? = null

    @Volatile
    private var cachedWrappedDek: String = ""

    @Volatile
    private var cachedData: VehicleCacheData? = null

    @Volatile
    private var cachedExists: Boolean = false

    @Volatile
    private var cachedLastMod: Long = 0L

    @Volatile
    private var cachedLength: Long = 0L

    @Synchronized
    fun load(): VehicleCacheData {
        val exists = file.exists()
        val lastMod = if (exists) file.lastModified() else 0L
        val length = if (exists) file.length() else 0L
        val hit = cachedData
        if (hit != null && exists == cachedExists && lastMod == cachedLastMod && length == cachedLength) {
            return hit
        }
        if (!exists || length == 0L) {
            val empty = VehicleCacheData()
            cachedData = empty
            cachedExists = exists
            cachedLastMod = lastMod
            cachedLength = length
            return empty
        }
        return runCatching {
            val envelope = json.decodeFromString<VehicleCacheEnvelope>(file.readText(Charsets.UTF_8))
            if (envelope.wrappedDek.isBlank() || envelope.iv.isBlank() || envelope.ct.isBlank()) {
                return VehicleCacheData()
            }
            val dek = unwrapDek(envelope.wrappedDek) ?: return VehicleCacheData()
            val iv = Base64.getDecoder().decode(envelope.iv)
            val ct = Base64.getDecoder().decode(envelope.ct)
            if (iv.size != GCM_IV_LENGTH || ct.size <= 16) {
                return VehicleCacheData()
            }
            val jcaCipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            jcaCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(dek, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            jcaCipher.updateAAD(CACHE_AAD)
            val plainBytes = jcaCipher.doFinal(ct)
            cachedDek = dek.copyOf()
            cachedWrappedDek = envelope.wrappedDek
            val decoded = json.decodeFromString<VehicleCacheData>(String(plainBytes, Charsets.UTF_8))
            cachedData = decoded
            cachedExists = true
            cachedLastMod = lastMod
            cachedLength = length
            decoded
        }.getOrElse {
            VehicleCacheData()
        }
    }

    @Synchronized
    fun saveSnapshot(snapshot: VehicleSnapshot) {
        val current = load()
        val sanitized = sanitizeSnapshot(snapshot)
        saveData(current.copy(lastVehicleSnapshot = sanitized))
    }

    @Synchronized
    fun saveTrips(trips: List<DrivingTripItem>) {
        val current = load()
        val sanitized = trips.map { trip ->
            trip.copy(
                startAddress = SecretMasker.redact(trip.startAddress),
                endAddress = SecretMasker.redact(trip.endAddress),
                rawExtra = scrubJsonMap(trip.rawExtra)
            )
        }
        saveData(current.copy(cachedTrips = sanitized))
    }

    @Synchronized
    internal fun advanceNotices(
        subscription: Long,
        feed: VehicleNotices,
        deliver: (VehicleNotice) -> Unit
    ) {
        val current = load()
        val (next, fresh) = current.noticeCursor.advance(subscription, feed)
        fresh.forEach(deliver)
        if (next != current.noticeCursor) saveData(current.copy(noticeCursor = next))
    }

    @Synchronized
    fun appendRemoteControlLog(entry: RemoteControlAuditEntry) {
        val current = load()
        val safeEntry = entry.copy(
            action = SecretMasker.redact(entry.action),
            actionLabel = SecretMasker.redact(entry.actionLabel),
            serviceId = SecretMasker.redact(entry.serviceId),
            sessionId = SecretMasker.redact(entry.sessionId),
            commandStatus = SecretMasker.redact(entry.commandStatus),
            message = SecretMasker.redact(entry.message),
            vinMasked = SecretMasker.redact(entry.vinMasked)
        )
        val updatedLogs = (listOf(safeEntry) + current.remoteControlLogs).take(MAX_REMOTE_CONTROL_LOGS)
        saveData(current.copy(remoteControlLogs = updatedLogs))
    }

    @Synchronized
    fun clearAll() {
        cachedDek?.fill(0)
        cachedDek = null
        cachedWrappedDek = ""
        cachedData = null
        cachedExists = false
        cachedLastMod = 0L
        cachedLength = 0L
        if (file.exists()) {
            file.delete()
        }
    }

    private fun saveData(data: VehicleCacheData) {
        val (dek, wrappedDek) = ensureDek()
        val plainBytes = json.encodeToString(data).toByteArray(Charsets.UTF_8)
        val iv = ByteArray(GCM_IV_LENGTH).also { secureRandom.nextBytes(it) }
        val jcaCipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        jcaCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dek, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        jcaCipher.updateAAD(CACHE_AAD)
        val ct = jcaCipher.doFinal(plainBytes)

        val envelope = VehicleCacheEnvelope(
            wrappedDek = wrappedDek,
            iv = Base64.getEncoder().encodeToString(iv),
            ct = Base64.getEncoder().encodeToString(ct)
        )
        EncryptedConfigStore.atomicWriteText(file, json.encodeToString(envelope))
        cachedData = data
        cachedExists = true
        cachedLastMod = file.lastModified()
        cachedLength = file.length()
    }

    private fun ensureDek(): Pair<ByteArray, String> {
        val memDek = cachedDek
        val memWrapped = cachedWrappedDek
        if (memDek != null && memDek.size == DEK_BYTES && memWrapped.isNotBlank()) {
            return memDek to memWrapped
        }
        if (file.exists() && file.length() > 0L) {
            val existing = runCatching {
                json.decodeFromString<VehicleCacheEnvelope>(file.readText(Charsets.UTF_8))
            }.getOrNull()
            if (existing != null && existing.wrappedDek.isNotBlank()) {
                val unwrapped = unwrapDek(existing.wrappedDek)
                if (unwrapped != null && unwrapped.size == DEK_BYTES) {
                    cachedDek = unwrapped.copyOf()
                    cachedWrappedDek = existing.wrappedDek
                    return unwrapped to existing.wrappedDek
                }
            }
        }
        val freshDek = ByteArray(DEK_BYTES).also { secureRandom.nextBytes(it) }
        val wrapped = ENC_PREFIX + cipher.encrypt(Base64.getEncoder().encodeToString(freshDek))
        cachedDek = freshDek.copyOf()
        cachedWrappedDek = wrapped
        return freshDek to wrapped
    }

    private fun unwrapDek(wrappedDek: String): ByteArray? {
        if (wrappedDek.isBlank()) return null
        val payload = wrappedDek.removePrefix(ENC_PREFIX)
        return runCatching {
            val dekB64 = cipher.decrypt(payload)
            val bytes = Base64.getDecoder().decode(dekB64)
            if (bytes.size == DEK_BYTES) bytes else null
        }.getOrNull()
    }

    private fun sanitizeSnapshot(snapshot: VehicleSnapshot): VehicleSnapshot {
        return snapshot.copy(
            errorMessage = SecretMasker.redact(snapshot.errorMessage),
            gricMessage = SecretMasker.redact(snapshot.gricMessage),
            extendedDirect = scrubJsonMap(snapshot.extendedDirect),
            extendedGric = scrubJsonMap(snapshot.extendedGric),
            endpointStatuses = snapshot.endpointStatuses.mapValues { (_, st) ->
                st.copy(error = SecretMasker.redact(st.error))
            }
        )
    }

    private fun scrubJsonMap(input: Map<String, JsonElement>): Map<String, JsonElement> {
        if (input.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, JsonElement>()
        for ((k, v) in input) {
            if (isForbiddenCredentialKey(k)) continue
            out[k] = scrubJsonElement(v)
        }
        return out
    }

    private fun scrubJsonElement(el: JsonElement): JsonElement {
        return when (el) {
            is JsonObject -> JsonObject(scrubJsonMap(el))
            is JsonArray -> JsonArray(el.map { scrubJsonElement(it) })
            else -> el
        }
    }

    private fun isForbiddenCredentialKey(key: String): Boolean {
        val normalized = key.trim().lowercase().replace("-", "").replace("_", "")
        return normalized in FORBIDDEN_NORMALIZED_KEYS
    }

    companion object {
        private const val ENC_PREFIX = "enc:v1:"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val DEK_BYTES = 32
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
        private const val MAX_REMOTE_CONTROL_LOGS = 30
        private val CACHE_AAD = "vehicle_cache_v1".toByteArray(Charsets.UTF_8)

        private val FORBIDDEN_NORMALIZED_KEYS = setOf(
            "token",
            "accesstoken",
            "refreshtoken",
            "gricsecret",
            "gricjwt",
            "accesscode",
            "lynkcoappsecret",
            "nativeappsecret",
            "nativeappcode",
            "loginappcode",
            "pincode",
            "password",
            "authorization",
            "xsignature",
            "xcasignature"
        )
    }
}
