package io.github.lkyauto.lynkco.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

@Serializable
private data class DailyDonePayload(
    val date: String = "",
    val runId: String = "",
    val signStatus: String = "",
    val shareStatus: String = "",
    val signChecked: Boolean = false
)

data class DailyDoneCheck(
    val done: Boolean,
    val date: String,
    val runId: String = "",
    val signStatus: String = "",
    val shareStatus: String = "",
    val clockRolledBack: Boolean = false
) {
    val signCompleted: Boolean get() = signStatus == "signed" || signStatus == "already_signed"
    val shareVerificationPending: Boolean get() = shareStatus == "verification_required"
    val signNeedsCheck: Boolean get() = signStatus == "unconfirmed" || signStatus == "not_signed"
    val shareReportPending: Boolean get() = shareStatus in setOf("reported", "unconfirmed", "not_shared")
    val shareNeedsCheck: Boolean get() = shareVerificationPending || shareReportPending
    val needsReview: Boolean get() = signNeedsCheck || shareNeedsCheck

    /** Old builds archived an unverified sign with a rejected share without saving a daily lock.
     * A hint offers readback only. Never turn an old POST response into a confirmed day. */
    fun withLegacyShareHint(records: List<RunRecord>): DailyDoneCheck {
        if (runId.isNotBlank() || done || clockRolledBack) return this
        val last = records.firstOrNull {
            it.engineMode == ExecutionMode.PROTOCOL_API.name && it.runId.startsWith("proto_${date}_") &&
                it.status != "skipped" && it.signStatus.isNotBlank()
        } ?: return this
        if (!last.shareVerificationRequired && !last.signNeedsCheck) return this
        return copy(
            runId = last.runId,
            signStatus = if (last.signStatus == "signed" && !last.signCompleted) "unconfirmed" else last.signStatus,
            shareStatus = if (last.shareVerificationRequired) "verification_required" else last.shareStatus
        )
    }
}

class DailyDoneStore(
    private val file: File
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Synchronized
    fun isDoneToday(today: LocalDate, requireShare: Boolean): DailyDoneCheck {
        val todayStr = today.toString()
        if (!file.exists() || file.length() == 0L) {
            return DailyDoneCheck(done = false, date = todayStr)
        }
        val payload = runCatching {
            json.decodeFromString<DailyDonePayload>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return DailyDoneCheck(done = false, date = todayStr)

        if (payload.date != todayStr) {
            val savedDay = runCatching { LocalDate.parse(payload.date) }.getOrNull()
            return DailyDoneCheck(done = false, date = todayStr, clockRolledBack = savedDay?.isAfter(today) == true)
        }
        val sign = if (!payload.signChecked && payload.signStatus == "signed" &&
            payload.runId.startsWith("proto_${todayStr}_")
        ) "unconfirmed" else payload.signStatus
        val signOk = sign == "signed" || sign == "already_signed"
        val shareOk = !requireShare || payload.shareStatus == "shared"
        return DailyDoneCheck(
            done = signOk && shareOk,
            date = todayStr,
            runId = payload.runId,
            signStatus = sign,
            shareStatus = payload.shareStatus
        )
    }

    @Synchronized
    fun recordSuccess(
        today: LocalDate,
        runId: String,
        signStatus: String,
        shareStatus: String
    ) {
        val payload = DailyDonePayload(
            date = today.toString(),
            runId = runId,
            signStatus = signStatus,
            shareStatus = shareStatus,
            signChecked = true
        )
        // Keep the previous lock intact until its replacement is ready, including
        // during the transition from a pending report to its final readback.
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.encodeToString(payload), Charsets.UTF_8)
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    @Synchronized
    fun recordProtocolProgress(today: LocalDate, runId: String, signStatus: String, shareStatus: String) {
        val previous = isDoneToday(today, requireShare = true)
        check(!previous.clockRolledBack) { "设备日期早于已有任务记录，请校准系统时间" }
        // Pending metadata prevents blind retries, but is never a successful daily lock.
        if (signStatus.isBlank()) return
        if (previous.done && signStatus != "not_signed" && shareStatus != "not_shared") return
        val share = when {
            shareStatus == "skipped" && (previous.shareNeedsCheck || previous.shareStatus == "shared") ->
                previous.shareStatus
            else -> shareStatus
        }
        recordSuccess(today, runId, signStatus, share)
    }

    @Synchronized
    fun clearToday() {
        if (file.exists()) {
            file.delete()
        }
    }
}
