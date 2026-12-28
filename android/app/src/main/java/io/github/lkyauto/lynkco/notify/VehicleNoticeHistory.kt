package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.protocol.ProtocolCrypto
import io.github.lkyauto.lynkco.protocol.VehicleNotice
import io.github.lkyauto.lynkco.protocol.VehicleNotices
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.SecretCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.BadPaddingException
import javax.crypto.IllegalBlockSizeException

internal const val MAX_HISTORY = 1000

@Serializable
internal data class NoticeHistory(
    val vehicle: String = "",
    val items: List<VehicleNotice> = emptyList()
) {
    val unread: Int get() = items.count { it.read != true }

    fun merge(feed: VehicleNotices, now: Long = System.currentTimeMillis()): NoticeHistory {
        val target = feed.vehicle.ifBlank { vehicle }
        val previous = if (target == vehicle) items else emptyList()
        // The two upstream sources can issue identical IDs. Local reads are sticky
        // even when the next upstream response still labels an item as unread.
        val byKey = previous.associateByTo(linkedMapOf()) { it.sentinel to it.key }
        feed.items.forEach {
            val prior = byKey[it.sentinel to it.key]
            byKey[it.sentinel to it.key] = it.copy(
                read = it.read == true || prior?.read == true,
                timeMillis = it.timeMillis ?: prior?.timeMillis,
                body = it.body.ifBlank { prior?.body.orEmpty() },
                title = it.title.ifBlank { prior?.title.orEmpty() },
                receivedAt = prior?.receivedAt?.takeIf { stamp -> stamp > 0 } ?: now
            )
        }
        val merged = byKey.values.sortedByDescending { it.timeMillis ?: it.receivedAt }.take(MAX_HISTORY)
        return NoticeHistory(target, merged)
    }

    fun markRead(displayed: NoticeHistory): NoticeHistory {
        if (vehicle != displayed.vehicle) return this
        val seen = displayed.items.mapTo(hashSetOf()) { it.sentinel to it.key }
        return copy(items = items.map {
            if (it.read != true && (it.sentinel to it.key) in seen) it.copy(read = true) else it
        })
    }
}

// Keep local and cloud bindings separate. A changed login must never inherit the
// previous account's inbox, even on the same phone or with the same VIN.
private fun AppConfig.historyOwner(): String = ProtocolCrypto.sha256Hex(
    if (connectionMode == ConnectionMode.CLOUD_LINKED) {
        "cloud\u0000${cloudServerBaseUrl.trimEnd('/')}\u0000${cloudNoticeProfile.ifBlank { cloudDeviceToken }}"
    } else {
        "local\u0000$localNoticeProfile\u0000$protocolManualDeviceId"
    }
)

@Serializable
private data class Archive(
    val owner: String,
    val current: String = "",
    val cars: Map<String, NoticeHistory> = emptyMap()
)

internal class VehicleNoticeHistoryStore(private val dir: File, private val cipher: SecretCipher) {
    private val json = Json { ignoreUnknownKeys = true }
    private var cached: Archive? = null

    private fun file(mode: ConnectionMode) = File(dir, "notices-${mode.name}.enc")

    private fun archive(cfg: AppConfig): Archive {
        val owner = cfg.historyOwner()
        cached?.takeIf { it.owner == owner }?.let { return it }
        val file = file(cfg.connectionMode)
        val saved = if (!file.isFile) null else try {
            json.decodeFromString<Archive>(cipher.decrypt(file.readText()))
        } catch (_: BadPaddingException) {
            null // Cannot authenticate old ciphertext after key replacement.
        } catch (_: IllegalBlockSizeException) {
            null // Truncated ciphertext.
        } catch (_: IllegalArgumentException) {
            null // Corrupt Base64 or JSON. Transient I/O and key access errors still propagate.
        }
        return (saved?.takeIf { it.owner == owner } ?: Archive(owner)).also { cached = it }
    }

    @Synchronized
    fun load(cfg: AppConfig, vehicle: String = ""): NoticeHistory {
        val archive = archive(cfg)
        val vin = vehicle.ifBlank { archive.current }
        return archive.cars[vin] ?: NoticeHistory(vin)
    }

    @Synchronized
    fun merge(cfg: AppConfig, feed: VehicleNotices): NoticeHistory {
        if (feed.vehicle.isBlank()) return NoticeHistory().merge(feed)
        val next = load(cfg, feed.vehicle).merge(feed)
        save(cfg, next, current = feed.vehicle)
        return next
    }

    @Synchronized
    fun markRead(cfg: AppConfig, displayed: NoticeHistory): NoticeHistory {
        if (displayed.vehicle.isBlank()) return displayed.markRead(displayed)
        val old = archive(cfg)
        val car = old.cars[displayed.vehicle] ?: return NoticeHistory(displayed.vehicle)
        val next = car.markRead(displayed)
        // An older screen can finish reading after a different vehicle synced.
        // Only a successful sync selects the default vehicle for the next launch.
        save(cfg, next, current = old.current)
        return next
    }

    private fun save(cfg: AppConfig, history: NoticeHistory, current: String) {
        val car = history.vehicle
        if (car.isBlank()) return
        val old = archive(cfg)
        if (old.current == current && old.cars[car] == history) return
        val next = old.copy(current = current, cars = old.cars + (car to history))
        Files.createDirectories(dir.toPath())
        val target = file(cfg.connectionMode)
        val temp = File(dir, "${target.name}.tmp")
        try {
            temp.writeText(cipher.encrypt(json.encodeToString(next)))
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
        cached = next
    }

    @Synchronized
    fun clear(mode: ConnectionMode) {
        cached = null
        file(mode).delete()
        File(dir, "${file(mode).name}.tmp").delete()
    }
}
