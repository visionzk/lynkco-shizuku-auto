package io.github.lkyauto.lynkco.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lkyauto.lynkco.shizuku.ShizukuBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

data class ShizukuWirelessBrandGuide(
    val brandKey: String,
    val chipLabel: String,
    val brandTitle: String,
    val steps: List<String>,
    val securityNote: String
)

object ShizukuBrandGuides {
    const val OFFICIAL_DOWNLOAD_URL: String = "https://shizuku.rikka.app/zh-hans/download/"
    const val GITHUB_RELEASES_HINT: String = "github.com/RikkaApps/Shizuku/releases"
    const val POLL_INTERVAL_MS: Long = 2_000L

    val allGuides: List<ShizukuWirelessBrandGuide> = listOf(
        ShizukuWirelessBrandGuide(
            brandKey = "xiaomi",
            chipLabel = "小米 / Redmi",
            brandTitle = "小米 / Redmi / POCO（HyperOS / MIUI）",
            steps = listOf(
                "设置 → 我的设备 → 全部参数与信息 → 连点 7 次「OS 版本 / MIUI 版本」开启开发者选项",
                "设置 → 更多设置 → 开发者选项 → 连接 Wi-Fi 后开启「无线调试」",
                "在无线调试内点击「使用配对码配对设备」，下拉通知栏在 Shizuku 填入 6 位配对码并点击「启动」"
            ),
            securityNote = "关键必开项：开发者选项内必须同时打开「USB 调试」与「USB 调试（安全设置）」，否则模拟点击注入会被 HyperOS/MIUI 拦截。"
        ),
        ShizukuWirelessBrandGuide(
            brandKey = "pixel",
            chipLabel = "Pixel / 原生",
            brandTitle = "Google Pixel / 原生 Android（AOSP）",
            steps = listOf(
                "设置 → 关于手机 → 划到底部连点 7 次「版本号」解锁开发者选项",
                "设置 → 系统 → 开发者选项 → 开启「无线调试」（需已连接任意 Wi-Fi）",
                "打开 Shizuku 点击「配对」→ 返回无线调试点「使用配对码配对设备」→ 下拉通知栏输入 6 位码后回 Shizuku 点「启动」"
            ),
            securityNote = "Pixel 提示：Android 14–16 原生系统零额外点击拦截；配对成功后只要不取消配对，后续直接点「启动」即可。"
        ),
        ShizukuWirelessBrandGuide(
            brandKey = "oppo",
            chipLabel = "OPPO / 一加",
            brandTitle = "OPPO / 一加 / 真我（ColorOS / Realme UI）",
            steps = listOf(
                "设置 → 关于本机 → 版本信息 → 连点 7 次「版本号」开启开发者选项",
                "设置 → 系统与更新（或其他设置）→ 开发者选项 → 开启「无线调试」",
                "点进「无线调试 → 使用配对码配对设备」，在 Shizuku 通知栏填入 6 位配对码并点「启动」"
            ),
            securityNote = "关键必开项：划到开发者选项最底部，务必开启「禁止权限监控」（或「停用权限监控」），否则 ColorOS 会阻断 Shell 点击与临时无障碍。"
        ),
        ShizukuWirelessBrandGuide(
            brandKey = "vivo",
            chipLabel = "vivo / iQOO",
            brandTitle = "vivo / iQOO（OriginOS / FuntouchOS）",
            steps = listOf(
                "设置 → 系统管理 → 关于手机 → 版本信息 → 连点 7 次「软件版本号」",
                "设置 → 系统管理 → 开发者选项 → 开启「USB 调试」与「无线调试」",
                "点进「无线调试 → 使用配对码配对设备」，在 Shizuku 通知栏填入 6 位配对码后启动服务"
            ),
            securityNote = "OriginOS 提示：同时开启开发者选项内的「USB 调试（安全设置）/ 模拟点击」；若个别机型仍受限，可在系统无障碍中开启轻云签作为兜底。"
        ),
        ShizukuWirelessBrandGuide(
            brandKey = "huawei",
            chipLabel = "华为 / 荣耀",
            brandTitle = "华为 / 荣耀（HarmonyOS / MagicOS）",
            steps = listOf(
                "设置 → 关于手机 → 连点 7 次「版本号 / 软件版本」开启开发人员选项",
                "设置 → 系统和更新 → 开发人员选项 → 开启「仅充电模式下允许 ADB 调试」与「无线调试」",
                "进入「无线调试 → 使用配对码配对设备」，在 Shizuku 通知栏输入 6 位配对码并启动"
            ),
            securityNote = "兼容说明：轻云签内置离线中文 OCR 与本地相机扫码，不依赖 Google Play 服务（GMS）。"
        ),
        ShizukuWirelessBrandGuide(
            brandKey = "samsung",
            chipLabel = "三星 One UI",
            brandTitle = "三星（One UI）",
            steps = listOf(
                "设置 → 关于手机 → 软件信息 → 连点 7 次「编译编号」开启开发者选项",
                "返回设置最底部 → 开发者选项 → 连接 Wi-Fi 后开启「无线调试」",
                "点进「无线调试 → 使用配对码配对设备」，在 Shizuku 通知栏输入 6 位码并点击「启动」"
            ),
            securityNote = "One UI 提示：若锁屏设置了 6 位 PIN 输满即自动解锁，请在解锁设置中关闭「输完 PIN 后按回车确认」。"
        ),
        ShizukuWirelessBrandGuide(
            brandKey = "generic",
            chipLabel = "通用 Android",
            brandTitle = "通用 Android 设备",
            steps = listOf(
                "设置 → 关于手机 → 连点 7 次「版本号」开启开发者选项",
                "进入系统「开发者选项」→ 连接 Wi-Fi 后开启「无线调试」",
                "使用「配对码配对设备」与 Shizuku 完成首次配对，并在 Shizuku 首页点击「启动」"
            ),
            securityNote = "若 ROM 拦截 Shell 注入点击，检查开发者选项底部是否有「安全设置 / 停用权限监控」开关，或开启系统无障碍兜底。"
        )
    )

    fun forManufacturer(manufacturer: String?): ShizukuWirelessBrandGuide {
        val m = manufacturer?.trim()?.lowercase().orEmpty()
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ->
                allGuides.first { it.brandKey == "xiaomi" }
            m.contains("google") || m.contains("aosp") ->
                allGuides.first { it.brandKey == "pixel" }
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") || m.contains("oplus") ->
                allGuides.first { it.brandKey == "oppo" }
            m.contains("vivo") || m.contains("iqoo") ->
                allGuides.first { it.brandKey == "vivo" }
            m.contains("huawei") || m.contains("honor") ->
                allGuides.first { it.brandKey == "huawei" }
            m.contains("samsung") ->
                allGuides.first { it.brandKey == "samsung" }
            else -> allGuides.first { it.brandKey == "generic" }
        }
    }
}

fun shizukuWirelessBrandGuide(manufacturer: String?): ShizukuWirelessBrandGuide =
    ShizukuBrandGuides.forManufacturer(manufacturer)

fun shizukuWirelessDebugGuideForManufacturer(manufacturer: String?): ShizukuWirelessBrandGuide =
    ShizukuBrandGuides.forManufacturer(manufacturer)

private fun isShizukuPackageInstalled(context: Context): Boolean {
    return runCatching {
        context.packageManager.getPackageInfo(ShizukuBridge.SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)
}

private fun openDeveloperOptionsSafely(context: Context, onError: (String) -> Unit) {
    val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(devIntent)
        return
    } catch (_: Throwable) {
        // Fallback to top-level Android Settings if OEM ROM hides or restricts Developer Options intent
    }
    try {
        val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(settingsIntent)
    } catch (e: Throwable) {
        onError("无法跳转系统设置，请手动打开系统「设置 → 开发者选项」")
    }
}

/**
 * Modal sheet / dialog wrapper presenting the 5-step real-time Shizuku probe checklist.
 * Polling (`2000ms`) and permission listeners are strictly scoped to sheet visibility and
 * automatically cancelled on dismiss/dispose.
 */
@Composable
fun ShizukuGuideSheet(
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val colors = MistTheme.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .padding(horizontal = 12.dp)
                .border(1.dp, colors.glassEdge, RoundedCornerShape(26.dp)),
            shape = RoundedCornerShape(26.dp),
            color = colors.bgHi
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Shizuku 5 步实时探测向导",
                            color = colors.ink,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "免电脑 · 复用本机官方领克 App 不顶号 · 每 2 秒自动探测状态",
                            color = colors.muted,
                            fontSize = 11.sp
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onDismiss)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(text = "完成", color = colors.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = colors.line)

                ShizukuGuideChecklistContent(viewModel = viewModel)
            }
        }
    }
}

/**
 * Reusable 5-step real-time Shizuku probe body used in both [ShizukuGuideSheet]
 * and [OnboardingFlow] Path B (when the user checks Shizuku mode).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShizukuGuideChecklistContent(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var installed by remember { mutableStateOf(isShizukuPackageInstalled(context)) }
    var binderAlive by remember { mutableStateOf(runCatching { Shizuku.pingBinder() }.getOrDefault(false)) }
    var permissionGranted by remember {
        mutableStateOf(
            binderAlive && runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        )
    }

    val detectedBrand = remember { ShizukuBrandGuides.forManufacturer(Build.MANUFACTURER) }
    var selectedBrandKey by remember { mutableStateOf(detectedBrand.brandKey) }
    val activeBrandGuide = remember(selectedBrandKey) {
        ShizukuBrandGuides.allGuides.firstOrNull { it.brandKey == selectedBrandKey } ?: detectedBrand
    }

    var echoProbing by remember { mutableStateOf(false) }
    var echoOk by remember { mutableStateOf<Boolean?>(null) }
    var echoDetail by remember { mutableStateOf("等待前 4 步就绪后自动执行 echo ok 探活") }
    var autoEchoTriggeredForGrant by remember { mutableStateOf(false) }
    var showReboot10sGuide by remember { mutableStateOf(false) }
    var pollTickCount by remember { mutableStateOf(0) }

    fun triggerEchoProbe() {
        if (echoProbing) return
        echoProbing = true
        echoDetail = "正在执行 Shell 探针：echo ok …"
        scope.launch {
            val (ok, msg) = viewModel.runShizukuEchoProbe()
            echoOk = ok
            echoDetail = msg
            echoProbing = false
            if (ok) {
                viewModel.refreshAll()
            }
        }
    }

    // Step 4 live permission grant listener — cleanly removed on dispose!
    DisposableEffect(Unit) {
        val listener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuBridge.SHIZUKU_PERMISSION_REQUEST_CODE ||
                requestCode == SHIZUKU_SHEET_REQUEST_CODE
            ) {
                val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                val granted = grantResult == PackageManager.PERMISSION_GRANTED ||
                    (alive && runCatching {
                        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                    }.getOrDefault(false))
                binderAlive = alive
                permissionGranted = granted
                viewModel.refreshAll()
                if (alive && granted) {
                    triggerEchoProbe()
                }
            }
        }
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
        onDispose {
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
        }
    }

    // Step 3 live 2000ms poll loop — strictly cancelled when Composable leaves composition!
    LaunchedEffect(Unit) {
        while (isActive) {
            val nowInstalled = isShizukuPackageInstalled(context)
            val nowAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val nowGranted = nowAlive && runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)

            val changed = (nowInstalled != installed) ||
                (nowAlive != binderAlive) ||
                (nowGranted != permissionGranted)

            installed = nowInstalled
            binderAlive = nowAlive
            permissionGranted = nowGranted
            pollTickCount++

            if (changed) {
                viewModel.refreshAll()
            }
            if (nowAlive && nowGranted && !autoEchoTriggeredForGrant) {
                autoEchoTriggeredForGrant = true
                triggerEchoProbe()
            } else if (!nowAlive || !nowGranted) {
                autoEchoTriggeredForGrant = false
                if (echoOk == true) {
                    echoOk = null
                    echoDetail = "Shizuku 服务或授权状态已变化，请重新探活"
                }
            }
            delay(ShizukuBrandGuides.POLL_INTERVAL_MS)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Step 1: Shizuku Installation Probe
        ProbeStepRow(
            stepNumber = 1,
            title = "检测 Shizuku 安装状态",
            passed = installed,
            statusBadge = if (installed) "已安装" else "待安装"
        ) {
            Text(
                text = if (installed) {
                    "已检测到本机包名 ${ShizukuBridge.SHIZUKU_PACKAGE}"
                } else {
                    "未检测到 Shizuku（${ShizukuBridge.SHIZUKU_PACKAGE}）。请从官方站点或 GitHub Releases（${ShizukuBrandGuides.GITHUB_RELEASES_HINT}）下载安装。"
                },
                color = colors.muted,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GuidePillButton(
                    text = if (installed) "打开 Shizuku" else "前往官方下载页",
                    primary = !installed,
                    onClick = {
                        val launch = runCatching {
                            context.packageManager.getLaunchIntentForPackage(ShizukuBridge.SHIZUKU_PACKAGE)
                        }.getOrNull()
                        if (launch != null) {
                            runCatching { context.startActivity(launch) }
                                .onFailure { viewModel.setBanner("无法启动 Shizuku：${it.message}") }
                        } else {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(ShizukuBrandGuides.OFFICIAL_DOWNLOAD_URL))
                                )
                            }.onFailure {
                                viewModel.setBanner("无法打开浏览器，请访问 ${ShizukuBrandGuides.OFFICIAL_DOWNLOAD_URL}")
                            }
                        }
                    }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        // Step 2: Brand-specific Wireless Debugging Steps + Safe Developer Options Intent
        ProbeStepRow(
            stepNumber = 2,
            title = "按机型开启「开发者选项 → 无线调试」",
            passed = binderAlive,
            statusBadge = if (binderAlive) "无线调试已激活" else detectedBrand.chipLabel
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ShizukuBrandGuides.allGuides.forEach { guide ->
                    val active = guide.brandKey == activeBrandGuide.brandKey
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (active) colors.activePill else colors.glassSolid)
                            .border(1.dp, colors.line, CircleShape)
                            .clickable(role = Role.Tab) { selectedBrandKey = guide.brandKey }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = guide.chipLabel,
                            color = if (active) colors.activeInk else colors.muted,
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }

            Text(
                text = activeBrandGuide.brandTitle,
                color = colors.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            activeBrandGuide.steps.forEachIndexed { idx, line ->
                Text(
                    text = "${idx + 1}. $line",
                    color = colors.text,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }
            Text(
                text = activeBrandGuide.securityNote,
                color = colors.muted,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GuidePillButton(
                    text = "直达系统开发者选项",
                    primary = !binderAlive,
                    onClick = {
                        openDeveloperOptionsSafely(context) { errMsg ->
                            viewModel.setBanner(errMsg)
                        }
                    }
                )
                if (installed) {
                    GuidePillButton(
                        text = "切到 Shizuku 配对/启动",
                        primary = false,
                        onClick = {
                            val launch = runCatching {
                                context.packageManager.getLaunchIntentForPackage(ShizukuBridge.SHIZUKU_PACKAGE)
                            }.getOrNull()
                            if (launch != null) {
                                runCatching { context.startActivity(launch) }
                            }
                        }
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        // Step 3: Live 2000ms Shizuku.pingBinder() Probe
        ProbeStepRow(
            stepNumber = 3,
            title = "实时探测 Shizuku 服务上线",
            passed = binderAlive,
            statusBadge = if (binderAlive) "pingBinder 在线" else "每 2s 轮询中"
        ) {
            Text(
                text = if (binderAlive) {
                    "Shizuku Binder 服务已在线（UID 2000 通道已连通）。"
                } else {
                    "正在每 2 秒自动执行 Shizuku.pingBinder()（已探测 $pollTickCount 次）——在 Shizuku 内点「启动」后本项将自动变绿，无需手动刷新。"
                },
                color = if (binderAlive) colors.charge else colors.muted,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        // Step 4: 1-Tap Shizuku.requestPermission(...)
        ProbeStepRow(
            stepNumber = 4,
            title = "一键授予轻云签 Shizuku 权限",
            passed = binderAlive && permissionGranted,
            statusBadge = when {
                binderAlive && permissionGranted -> "已授权"
                binderAlive -> "可一键授权"
                else -> "等待第 3 步"
            }
        ) {
            if (binderAlive && permissionGranted) {
                Text(
                    text = "轻云签已获得 Shizuku 特权授权。",
                    color = colors.charge,
                    fontSize = 12.sp
                )
            } else {
                Text(
                    text = "点击下方按钮唤起系统级 Shizuku 授权弹窗并选择「始终允许」。",
                    color = colors.muted,
                    fontSize = 12.sp
                )
                GuidePillButton(
                    text = "一键请求 Shizuku 授权",
                    primary = binderAlive,
                    enabled = binderAlive,
                    onClick = {
                        runCatching {
                            if (Shizuku.pingBinder()) {
                                Shizuku.requestPermission(SHIZUKU_SHEET_REQUEST_CODE)
                            } else {
                                viewModel.setBanner("Shizuku 服务尚未运行，请先完成第 2–3 步")
                            }
                        }.onFailure { err ->
                            viewModel.setBanner("发起授权失败：${err.message}")
                        }
                    }
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        // Step 5: Live `echo ok` Shell Probe + Collapsible "重启手机后 10 秒恢复" Guide
        ProbeStepRow(
            stepNumber = 5,
            title = "Shell 通道探活（echo ok）与重启恢复指南",
            passed = echoOk == true,
            statusBadge = when {
                echoProbing -> "探活中…"
                echoOk == true -> "echo ok 通过"
                echoOk == false -> "需排查"
                else -> "待探活"
            }
        ) {
            Text(
                text = echoDetail,
                color = when (echoOk) {
                    true -> colors.charge
                    false -> colors.tail
                    null -> colors.muted
                },
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 17.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GuidePillButton(
                    text = if (echoProbing) "探活中…" else "执行 echo ok 探活",
                    primary = binderAlive && permissionGranted && echoOk != true,
                    enabled = binderAlive && permissionGranted && !echoProbing,
                    onClick = { triggerEchoProbe() }
                )
                if (binderAlive && permissionGranted) {
                    GuidePillButton(
                        text = "深度检测点击注入能力",
                        primary = false,
                        onClick = { viewModel.probeShizukuCapabilities() }
                    )
                }
            }

            // Collapsible "重启手机后 10 秒恢复" guide
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.glassSolid)
                    .border(1.dp, colors.line, RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button) { showReboot10sGuide = !showReboot10sGuide }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "重启手机后 10 秒恢复指南",
                            color = colors.ink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (showReboot10sGuide) "收起 ▴" else "展开 ▾",
                            color = colors.muted,
                            fontSize = 11.sp
                        )
                    }
                    AnimatedVisibility(visible = showReboot10sGuide) {
                        Column(
                            modifier = Modifier.padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "非 Root 手机每次关机重启后 Android 会自动复位无线调试服务，无需重新输配对码，仅需 10 秒恢复：",
                                color = colors.muted,
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                            Text(
                                text = "① 连上任意 Wi-Fi（或打开手机热点），点上方「直达系统开发者选项」重新打开「无线调试」开关；",
                                color = colors.text,
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                            Text(
                                text = "② 打开 Shizuku 直接点击「启动」（已配对设备免输 6 位码），3 秒内即可自动恢复。",
                                color = colors.text,
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                            Text(
                                text = "③ 若某天重启后忘记启动，轻云签定时响铃时会立即推送温和提醒，绝不误触屏幕。",
                                color = colors.muted,
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProbeStepRow(
    stepNumber: Int,
    title: String,
    passed: Boolean,
    statusBadge: String,
    content: @Composable () -> Unit
) {
    val colors = MistTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(if (passed) colors.charge else colors.ink),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (passed) "✓" else stepNumber.toString(),
                        color = colors.bgHi,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Text(
                    text = title,
                    color = colors.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (passed) colors.charge.copy(alpha = 0.14f) else colors.glassSolid)
                    .border(
                        width = 1.dp,
                        color = if (passed) colors.charge.copy(alpha = 0.38f) else colors.line,
                        shape = CircleShape
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = statusBadge,
                    color = if (passed) colors.charge else colors.muted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Column(
            modifier = Modifier.padding(start = 30.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun GuidePillButton(
    text: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = MistTheme.colors
    val bg = when {
        !enabled -> colors.line
        primary -> colors.ink
        else -> colors.glassSolid
    }
    val fg = when {
        !enabled -> colors.subtle
        primary -> colors.bgHi
        else -> colors.ink
    }
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(bg)
            .then(
                if (!primary && enabled) {
                    Modifier.border(1.dp, colors.line, CircleShape)
                } else {
                    Modifier
                }
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

private const val SHIZUKU_SHEET_REQUEST_CODE: Int = ShizukuBridge.SHIZUKU_PERMISSION_REQUEST_CODE
