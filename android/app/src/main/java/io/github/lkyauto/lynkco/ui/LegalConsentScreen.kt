package io.github.lkyauto.lynkco.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import kotlinx.coroutines.delay

@Composable
fun LegalConsentScreen(
    isUpgradeGate: Boolean = false,
    readOnly: Boolean = false,
    acceptedAtIso: String = "",
    onAccept: () -> Unit = {},
    onDeclineExit: () -> Unit = {},
    onCloseReadOnly: () -> Unit = {}
) {
    val colors = MistTheme.colors
    val context = LocalContext.current
    var checked by remember { mutableStateOf(false) }
    var remainingSeconds by rememberSaveable(readOnly) {
        mutableIntStateOf(if (readOnly) 0 else LegalConsentContent.MANDATORY_READ_SECONDS)
    }

    // Prevent hardware/gesture back from bypassing mandatory legal consent
    BackHandler(enabled = !readOnly) { /* intentionally blocked */ }

    LaunchedEffect(readOnly) {
        if (!readOnly) {
            while (remainingSeconds > 0) {
                delay(1_000L)
                remainingSeconds = (remainingSeconds - 1).coerceAtLeast(0)
            }
        }
    }

    val readFraction = if (readOnly || LegalConsentContent.MANDATORY_READ_SECONDS <= 0) {
        1f
    } else {
        ((LegalConsentContent.MANDATORY_READ_SECONDS - remainingSeconds).toFloat() /
            LegalConsentContent.MANDATORY_READ_SECONDS.toFloat()).coerceIn(0f, 1f)
    }
    val canProceed = LegalConsentContent.canProceedLegalConsent(checked, remainingSeconds)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = when {
                    readOnly -> "风险提示、免责声明与开源声明"
                    isUpgradeGate -> "版本升级合规确认"
                    else -> "使用前必读 · 风险说明与免责条款"
                },
                color = colors.ink,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.3).sp
            )
            Text(
                text = when {
                    readOnly -> if (acceptedAtIso.isNotBlank()) {
                        "已同意时间：${acceptedAtIso.take(19).replace('T', ' ')}"
                    } else {
                        "请随时查阅以下使用条款、风险说明与开源声明"
                    }
                    isUpgradeGate -> "您原有的 Shizuku 配置、定时与 4 点标定均已完整保留。请阅读满 30 秒并确认条款后进入主页；若拒绝将暂停后台定时并退出应用。"
                    else -> "首次打开需强制阅读以下风险提示与免责条款满 30 秒，勾选同意后方可进入功能选择引导。"
                },
                color = colors.muted,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
        }

        // 30-second mandatory reading countdown bar (hidden in readOnly viewer)
        if (!readOnly) {
            val warningBg = colors.amber.copy(alpha = if (colors.isDark) 0.16f else 0.11f)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (remainingSeconds > 0) warningBg else colors.glassSolid)
                    .border(
                        width = 1.dp,
                        color = if (remainingSeconds > 0) colors.amber.copy(alpha = 0.45f) else colors.line,
                        shape = RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (remainingSeconds > 0) {
                            "强制阅读风险说明 · 还需 $remainingSeconds 秒"
                        } else {
                            "✓ 已满 30 秒，勾选确认后即可继续"
                        },
                        color = if (remainingSeconds > 0) colors.alertText else colors.charge,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "${LegalConsentContent.MANDATORY_READ_SECONDS - remainingSeconds}/${LegalConsentContent.MANDATORY_READ_SECONDS}s",
                        color = if (remainingSeconds > 0) colors.alertText else colors.charge,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                LinearProgressIndicator(
                    progress = { readFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(CircleShape),
                    color = if (remainingSeconds > 0) colors.alertText else colors.charge,
                    trackColor = colors.barTrack
                )
            }
        }

        // Scrollable 4 compliance sections
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            LegalConsentContent.sections.forEach { section ->
                val cardBg = if (section.highlightWarning) {
                    colors.amber.copy(alpha = if (colors.isDark) 0.15f else 0.10f)
                } else {
                    colors.glassSolid
                }
                val cardBorder = if (section.highlightWarning) {
                    colors.amber.copy(alpha = 0.45f)
                } else {
                    colors.line
                }
                val titleColor = if (section.highlightWarning) colors.alertText else colors.ink
                val badgeBg = if (section.highlightWarning) colors.alertText else colors.activePill
                val badgeFg = if (section.highlightWarning) colors.bgHi else colors.activeInk

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(cardBg)
                        .border(1.dp, cardBorder, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = section.title,
                            color = titleColor,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(badgeBg)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = section.badge,
                                color = badgeFg,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    section.bullets.forEach { bullet ->
                        Text(
                            text = "• $bullet",
                            color = colors.text,
                            fontSize = 12.sp,
                            lineHeight = 18.sp
                        )
                    }

                    if (section.id == "open_source") {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.bgLo)
                                .border(1.dp, colors.line, CircleShape)
                                .clickable(role = Role.Button) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(LegalConsentContent.REPO_URL))
                                        )
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "在浏览器打开 GitHub 开源仓库 ›",
                                color = colors.activeInk,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }

        HorizontalDivider(thickness = 1.dp, color = colors.line)

        if (readOnly) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(CircleShape)
                    .background(colors.ink)
                    .clickable(role = Role.Button, onClick = onCloseReadOnly),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "关闭并返回",
                    color = colors.bgHi,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.glassSolid)
                    .border(
                        width = 1.dp,
                        color = if (checked) colors.ink else colors.line,
                        shape = RoundedCornerShape(16.dp)
                    )
                    .clickable { checked = !checked }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { checked = it }
                )
                Text(
                    text = LegalConsentContent.CONSENT_CHECKBOX_LABEL,
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 17.sp
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(0.85f)
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(colors.bgLo)
                        .border(1.dp, colors.lineStrong, CircleShape)
                        .clickable(role = Role.Button, onClick = onDeclineExit),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "不同意并退出",
                        color = colors.ink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                val primaryLabel = when {
                    remainingSeconds > 0 -> "请阅读 (${remainingSeconds}s)"
                    !checked -> "请勾选同意条款"
                    isUpgradeGate -> "同意并进入主页"
                    else -> "同意并继续"
                }
                Box(
                    modifier = Modifier
                        .weight(1.25f)
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(if (canProceed) colors.ink else colors.line)
                        .clickable(enabled = canProceed, role = Role.Button, onClick = onAccept),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = primaryLabel,
                        color = if (canProceed) colors.bgHi else colors.subtle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
