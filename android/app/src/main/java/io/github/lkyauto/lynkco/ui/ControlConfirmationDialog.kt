package io.github.lkyauto.lynkco.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.fragment.app.FragmentActivity

/** Keep the actions visible when the keyboard or a larger font reduces the dialog height. */
@Composable
internal fun ControlConfirmationDialog(
    title: String,
    warning: String,
    details: String = "",
    biometricEnabled: Boolean,
    safetyAcknowledgement: String? = null,
    canSend: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val colors = MistTheme.colors
    val activity = LocalContext.current as? FragmentActivity
    val useBiometric = remember(activity, biometricEnabled) {
        biometricEnabled && activity != null && BiometricGateHelper.canAuthenticate(activity)
    }
    val requireAcknowledgement = !useBiometric || safetyAcknowledgement != null
    // No rememberSaveable for PIN, acknowledgements or authentication state.
    var pin by remember { mutableStateOf("") }
    var acknowledged by remember { mutableStateOf(false) }
    var authenticating by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    val currentCanSend by rememberUpdatedState(canSend)
    val currentConfirm by rememberUpdatedState(onConfirm)
    DisposableEffect(Unit) {
        onDispose {
            active = false
            pin = ""
        }
    }
    fun dismiss() {
        active = false
        pin = ""
        onDismiss()
    }
    fun submit() {
        if (!active || !currentCanSend || (requireAcknowledgement && !acknowledged)) return
        val once = pin
        active = false
        pin = ""
        currentConfirm(once)
    }

    VehicleDialog(onDismiss = ::dismiss) {
        val focus = LocalFocusManager.current
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (useBiometric) {
                        BiometricRingVectorIcon(color = colors.accent, modifier = Modifier.size(32.dp))
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
                Text(warning, color = colors.muted, fontSize = 14.sp, lineHeight = 21.sp)
                if (details.isNotBlank()) Text(details, fontSize = 14.sp)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(12) },
                    label = { Text("车控 PIN（选填，仅限本次）", fontSize = 13.sp) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    singleLine = true,
                    enabled = !authenticating,
                    modifier = Modifier.fillMaxWidth()
                )
                if (requireAcknowledgement) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(acknowledged, role = Role.Checkbox) { acknowledged = it },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = acknowledged, onCheckedChange = null)
                        Spacer(Modifier.width(10.dp))
                        Text(safetyAcknowledgement ?: "我已核实车辆和周边环境安全", fontSize = 14.sp)
                    }
                }
                if (!canSend || error.isNotBlank()) {
                    Text(
                        if (!canSend) "当前车况或权限不允许执行，请取消后刷新。" else error,
                        color = colors.alertText, fontSize = 13.sp
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = ::dismiss, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("取消", color = colors.ink) }
                Button(
                    modifier = Modifier.weight(1.6f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    enabled = active && canSend && !authenticating && (!requireAcknowledgement || acknowledged),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        if (!active || authenticating) return@Button
                        focus.clearFocus()
                        if (useBiometric && activity != null) {
                            authenticating = true
                            error = ""
                            BiometricGateHelper.authenticate(
                                activity = activity, title = title,
                                subtitle = "验证指纹、面容或锁屏凭据以发送车控指令",
                                onSuccess = {
                                    authenticating = false
                                    submit()
                                },
                                onFailure = {
                                    authenticating = false
                                    error = it
                                }
                            )
                        } else {
                            submit()
                        }
                    }
                ) {
                    Text(if (useBiometric) "验证并执行" else "确认执行")
                }
            }
        }
    }
}

@Composable
internal fun VehicleNameDialog(
    initialName: String,
    defaultName: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    val colors = MistTheme.colors
    var draft by rememberSaveable(initialName) { mutableStateOf(initialName) }
    VehicleDialog(onDismiss = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text("爱车名称", color = colors.ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = draft, onValueChange = { draft = limitCarName(it) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(defaultName) },
                    supportingText = { Text("仅在此设备显示，最多 20 个字。留空恢复默认名称。") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("取消", color = colors.muted) }
                TextButton(onClick = { onSave(draft) }) {
                    Text(if (draft.isBlank()) "恢复默认" else "保存", color = colors.activeInk)
                }
            }
        }
    }
}

@Composable
private fun VehicleDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val colors = MistTheme.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Box(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 416.dp).fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = colors.sheetBg,
                contentColor = colors.ink,
                tonalElevation = 4.dp
            ) {
                content()
            }
        }
    }
}
