package io.github.lkyauto.lynkco.engine

import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.RunRecord

class ExecutionDispatcher(
    private val configStore: EncryptedConfigStore,
    private val runShizuku: suspend (WorkflowRunOptions, (String) -> Unit) -> RunRecord,
    private val runProtocol: suspend (WorkflowRunOptions, (String) -> Unit) -> RunRecord
) {
    suspend fun run(
        options: WorkflowRunOptions = WorkflowRunOptions(),
        onStageProgress: (String) -> Unit = {}
    ): RunRecord {
        val cfg = configStore.load()
        if (cfg.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val nowIso = java.time.OffsetDateTime.now().toString()
            return RunRecord(
                runId = "cloud_blocked_${System.currentTimeMillis()}",
                startedAtIso = nowIso,
                status = "skipped",
                engineMode = cfg.executionMode.name,
                error = "当前处于云端联动模式，已禁止本机直连执行防顶号"
            )
        }
        return when (cfg.executionMode) {
            ExecutionMode.SHIZUKU_UI -> runShizuku(options, onStageProgress)
            ExecutionMode.PROTOCOL_API -> runProtocol(options, onStageProgress)
        }
    }
}
