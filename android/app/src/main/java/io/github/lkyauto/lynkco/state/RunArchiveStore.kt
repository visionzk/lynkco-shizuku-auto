package io.github.lkyauto.lynkco.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
data class RunRecord(
    val runId: String,
    val startedAtIso: String,
    val status: String,
    val engineMode: String = ExecutionMode.SHIZUKU_UI.name,
    val stateHistory: List<String> = emptyList(),
    val signStatus: String = "",
    val signDetail: String = "",
    val shareStatus: String = "",
    val shareDetail: String = "",
    val popupsDismissed: Int = 0,
    val coPoints: String = "",
    val energy: String = "",
    val error: String = "",
    val logLines: List<String> = emptyList(),
    val screenshotFiles: List<String> = emptyList(),
    val xmlFiles: List<String> = emptyList(),
    val signReadback: Int? = null,
    val pointReview: String = "",
    val rewardSummary: String = "",
    val pointsPending: Boolean = false,
    val triggerSource: String = ""
) {
    val isShareOnly: Boolean get() = triggerSource == "share_only"
    val sourceLabel: String get() = when (triggerSource) {
        "alarm" -> "定时触发"
        "retry" -> "定时重试"
        "share_only" -> "仅测试分享"
        "sign_only" -> "仅签到"
        "manual" -> "手动执行"
        else -> ""
    }
    private val direct: Boolean get() = engineMode == ExecutionMode.PROTOCOL_API.name
    val signCompleted: Boolean get() = signStatus == "already_signed" ||
        (signStatus == "signed" && (!direct || signReadback == 1))
    val signNeedsCheck: Boolean get() = direct && (signStatus == "unconfirmed" ||
        signStatus == "not_signed" || (signStatus == "signed" && !signCompleted))

    // Read old 2.0.3 archives without rewriting the evidence or changing other engines' records.
    val shareVerificationRequired: Boolean get() = engineMode == ExecutionMode.PROTOCOL_API.name &&
        (shareStatus == "verification_required" || (shareStatus == "failed" &&
            (shareDetail.contains("share.need.validate.check", true) || error.contains("share.need.validate.check", true))))

    val partialDaily: Boolean get() = direct && signCompleted &&
        (status == "partial" || (status == "failed" && shareStatus == "failed"))

    val displayStatus: String get() = when {
        isShareOnly && shareStatus.isNotBlank() -> when (shareStatus) {
            "reported" -> "上报待核对"
            "unconfirmed" -> "分享待核对"
            else -> shareLabel
        }
        signStatus == "not_signed" -> "未签到"
        signNeedsCheck -> "签到待核对"
        partialDaily && shareVerificationRequired -> "分享待验证"
        partialDaily -> "部分完成"
        pointsPending -> "积分待核对"
        else -> status.uppercase()
    }

    val signLabel: String get() = when {
        signStatus == "not_attempted" -> "未执行签到"
        signStatus == "not_signed" -> "今日未签到"
        signNeedsCheck -> "签到待核对"
        signStatus == "signed" -> "签到已确认"
        signStatus == "already_signed" -> "今日已签到"
        signStatus == "failed" -> "签到失败"
        else -> signStatus.ifBlank { "未执行签到" }
    }

    val shareLabel: String get() = when {
        shareVerificationRequired -> "分享待验证"
        shareStatus == "shared" -> "分享完成"
        shareStatus == "reported" -> "分享已上报，进度待核对"
        shareStatus == "unconfirmed" -> "分享待核对"
        shareStatus == "response_invalid" -> "未能获取分享码，未上报"
        shareStatus == "not_shared" -> "今日分享未完成"
        shareStatus == "skipped" -> "分享已跳过"
        shareStatus == "failed" -> "分享未完成"
        else -> shareStatus.ifBlank { "未执行分享" }
    }

    val stepSummary: String get() = if (engineMode == ExecutionMode.PROTOCOL_API.name) {
        if (isShareOnly) "$shareLabel · 未提交签到" else "$signLabel · $shareLabel"
    } else "签到：${signStatus.ifBlank { "-" }} · 分享：${shareStatus.ifBlank { "-" }}"

    val displayReason: String get() = when {
        isShareOnly -> error.ifBlank { shareDetail }
        signNeedsCheck || shareVerificationRequired -> buildList {
            if (signNeedsCheck) add(if (signStatus == "signed") "旧版仅记录了提交结果，未核对当天签到状态。" else signDetail)
            if (shareVerificationRequired) add("请在领克 App 按提示验证并完成分享，再回到“服务”核对。")
            else if (shareStatus !in setOf("shared", "skipped")) add(shareDetail)
            if (signStatus == "failed") add(signDetail)
            if (signNeedsCheck && signDetail.isBlank()) add(error)
        }.filter { it.isNotBlank() }.joinToString(" ")
        else -> error
    }
}

class RunArchiveStore(
    private val rootDir: File,
    private val maxRuns: Int = 20,
    private val maxDays: Int = 14
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun createRunDir(runId: String): File {
        val dir = getRunDir(runId)
        dir.mkdirs()
        return dir
    }

    fun getRunDir(runId: String): File = File(rootDir, runId)

    @Synchronized
    fun saveRecord(record: RunRecord) {
        val dir = createRunDir(record.runId)
        val safeRecord = record.copy(
            signDetail = SecretMasker.redact(record.signDetail),
            shareDetail = SecretMasker.redact(record.shareDetail),
            pointReview = SecretMasker.redact(record.pointReview),
            rewardSummary = SecretMasker.redact(record.rewardSummary),
            error = SecretMasker.redact(record.error),
            logLines = record.logLines.map { SecretMasker.redact(it) }
        )
        EncryptedConfigStore.atomicWriteText(
            File(dir, RECORD_FILE),
            json.encodeToString(safeRecord)
        )
    }

    @Synchronized
    fun listRecent(): List<RunRecord> {
        if (!rootDir.exists()) return emptyList()
        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs
            .mapNotNull { dir ->
                val recordFile = File(dir, RECORD_FILE)
                if (!recordFile.exists()) return@mapNotNull null
                val record = runCatching {
                    json.decodeFromString<RunRecord>(recordFile.readText(Charsets.UTF_8))
                }.getOrNull() ?: return@mapNotNull null
                dir to record
            }
            .sortedWith(
                compareByDescending<Pair<File, RunRecord>> { it.second.startedAtIso }
                    .thenByDescending { it.first.lastModified() }
                    .thenByDescending { it.second.runId }
            )
            .map { it.second }
    }

    @Synchronized
    fun pruneOldRuns(nowMillis: Long = System.currentTimeMillis()) {
        if (!rootDir.exists()) return
        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return
        val cutoffMillis = nowMillis - maxDays.toLong() * MILLIS_PER_DAY

        val sorted = dirs.sortedWith(
            compareByDescending<File> { it.lastModified() }
                .thenByDescending { it.name }
        )
        sorted.forEachIndexed { idx, dir ->
            val expired = maxDays > 0 && dir.lastModified() > 0L && dir.lastModified() < cutoffMillis
            val exceedsCount = idx >= maxRuns
            if (expired || exceedsCount) {
                dir.deleteRecursively()
            }
        }
    }

    @Synchronized
    fun clearAll() {
        if (rootDir.exists()) {
            rootDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    @Synchronized
    fun exportDiagnosticZip(runId: String, outZip: File): File {
        val dir = getRunDir(runId)
        require(dir.exists() && dir.isDirectory) { "未找到运行归档目录: $runId" }
        outZip.parentFile?.mkdirs()

        ZipOutputStream(FileOutputStream(outZip)).use { zos ->
            dir.walkTopDown()
                .filter { it.isFile }
                .forEach { file ->
                    val entryName = file.relativeTo(dir).path.replace('\\', '/')
                    zos.putNextEntry(ZipEntry(entryName))
                    if (isTextFile(file.name)) {
                        val redacted = SecretMasker.redact(file.readText(Charsets.UTF_8))
                        zos.write(redacted.toByteArray(Charsets.UTF_8))
                    } else {
                        zos.write(file.readBytes())
                    }
                    zos.closeEntry()
                }
        }
        return outZip
    }

    private fun isTextFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".json") ||
            lower.endsWith(".xml") ||
            lower.endsWith(".txt") ||
            lower.endsWith(".log")
    }

    companion object {
        private const val RECORD_FILE = "record.json"
        private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
    }
}
