package com.mowazze3.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mowazze3.MowazzeApp
import com.mowazze3.R
import com.mowazze3.data.root.RootNetworkManager
import com.mowazze3.domain.AppSettings
import com.mowazze3.ui.components.ButtonKind
import com.mowazze3.ui.components.MowazzeButton
import com.mowazze3.ui.components.MowazzeSheet
import com.mowazze3.ui.components.MowazzeSnackbarHost
import com.mowazze3.ui.components.SnackbarController
import com.mowazze3.ui.components.SwitchRow
import com.mowazze3.ui.theme.MowazzeTheme
import com.mowazze3.ui.theme.Sizes
import com.mowazze3.ui.theme.Space
import kotlinx.coroutines.launch

@Composable
fun RootToolsSheet(
    settings: AppSettings,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as MowazzeApp
    // Sheet sits in a modal window over the main app, so messages stay inside the sheet.
    val snackbar = remember { SnackbarController() }
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    var isRooted by remember { mutableStateOf<Boolean?>(null) }
    var wifiInterface by remember { mutableStateOf("wlan0") }
    var currentMacAddress by remember { mutableStateOf<String?>(null) }
    var inputMac by rememberSaveable { mutableStateOf("") }
    var customTtlInput by rememberSaveable(settings.ttlValue) {
        val v = settings.ttlValue
        mutableStateOf(if (v != null && v !in listOf(64, 65, 128)) v.toString() else "")
    }
    var isCheckingRoot by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val rootOk = RootNetworkManager.isRootAvailable()
        isRooted = rootOk
        val iface = if (rootOk) RootNetworkManager.detectWifiInterface() else "wlan0"
        wifiInterface = iface
        val mac = if (rootOk) RootNetworkManager.getMac(iface) else null
        currentMacAddress = mac
        if (inputMac.isEmpty()) {
            inputMac = mac.orEmpty()
        }
        isCheckingRoot = false
    }

    MowazzeSheet(
        title = stringResource(R.string.root_tools_title),
        onDismiss = onDismiss,
    ) {
        if (isCheckingRoot) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = Space.l),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(28.dp), color = cs.primary, strokeWidth = 3.dp)
            }
        } else if (isRooted == false) {
            Surface(
                color = MowazzeTheme.extra.disabledContainer,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(Sizes.border, cs.outline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(
                        stringResource(R.string.root_not_detected_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.error,
                    )
                    Text(
                        stringResource(R.string.root_not_detected_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }

        // Section 1: TTL Bypass
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(
                stringResource(R.string.ttl_bypass_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(R.string.ttl_bypass_desc),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )

            val ttlOptions = listOf(
                null to stringResource(R.string.ttl_default),
                64 to stringResource(R.string.ttl_64),
                65 to stringResource(R.string.ttl_65),
                128 to stringResource(R.string.ttl_128),
            )

            ttlOptions.forEach { (ttl, label) ->
                val isSelected = settings.ttlValue == ttl
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable {
                            scope.launch {
                                val applied = RootNetworkManager.applyTtl(ttl)
                                if (applied) {
                                    app.settingsStore.setTtlValue(ttl)
                                    snackbar.show(context.getString(R.string.toast_ttl_applied))
                                } else {
                                    snackbar.show(context.getString(R.string.toast_root_required))
                                }
                            }
                        }
                        .padding(horizontal = Space.s, vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    Icon(
                        painter = painterResource(if (isSelected) R.drawable.ic_check else R.drawable.ic_speed),
                        contentDescription = null,
                        tint = if (isSelected) cs.primary else cs.onSurfaceVariant,
                        modifier = Modifier.size(Sizes.icon),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isSelected) cs.primary else cs.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = Space.xs),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = customTtlInput,
                    onValueChange = { text ->
                        customTtlInput = text.filter { it.isDigit() }.take(3)
                    },
                    label = { Text(stringResource(R.string.ttl_custom)) },
                    placeholder = { Text(stringResource(R.string.ttl_custom_hint)) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                MowazzeButton(
                    text = stringResource(R.string.ttl_apply_custom),
                    onClick = {
                        val parsed = customTtlInput.toIntOrNull()
                        if (parsed == null || parsed !in 1..255) {
                            snackbar.show(context.getString(R.string.toast_ttl_invalid))
                        } else {
                            scope.launch {
                                val applied = RootNetworkManager.applyTtl(parsed)
                                if (applied) {
                                    app.settingsStore.setTtlValue(parsed)
                                    snackbar.show(context.getString(R.string.toast_ttl_applied))
                                } else {
                                    snackbar.show(context.getString(R.string.toast_root_required))
                                }
                            }
                        }
                    },
                    kind = ButtonKind.Secondary,
                )
            }
        }

        HorizontalDivider(Modifier.padding(vertical = Space.s), color = cs.outline.copy(alpha = 0.5f))

        // Section 2: VPN Tethering
        SwitchRow(
            title = stringResource(R.string.vpn_tethering_title),
            subtitle = stringResource(R.string.vpn_tethering_desc),
            checked = settings.vpnTethering,
            onChange = { enabled ->
                scope.launch {
                    val ok = RootNetworkManager.applyVpnTethering(enabled)
                    if (ok) {
                        app.settingsStore.setVpnTethering(enabled)
                        snackbar.show(
                            context.getString(
                                if (enabled) R.string.toast_vpn_tethering_enabled else R.string.toast_vpn_tethering_disabled,
                            ),
                        )
                    } else {
                        snackbar.show(context.getString(R.string.toast_root_required))
                    }
                }
            },
        )

        HorizontalDivider(Modifier.padding(vertical = Space.s), color = cs.outline.copy(alpha = 0.5f))

        // Section 3: AdBlock DNS
        SwitchRow(
            title = stringResource(R.string.adblock_title),
            subtitle = stringResource(R.string.adblock_desc),
            checked = settings.adBlockDns,
            onChange = { enabled ->
                scope.launch {
                    val ok = RootNetworkManager.applyAdBlock(enabled)
                    if (ok) {
                        app.settingsStore.setAdBlockDns(enabled)
                        snackbar.show(
                            context.getString(
                                if (enabled) R.string.toast_adblock_enabled else R.string.toast_adblock_disabled,
                            ),
                        )
                    } else {
                        snackbar.show(context.getString(R.string.toast_root_required))
                    }
                }
            },
        )

        HorizontalDivider(Modifier.padding(vertical = Space.s), color = cs.outline.copy(alpha = 0.5f))

        // Section 4: MAC Address Changer
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(
                stringResource(R.string.mac_changer_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(R.string.mac_changer_desc),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )

            currentMacAddress?.let { mac ->
                Text(
                    stringResource(R.string.current_mac, mac),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = cs.primary,
                )
            }

            OutlinedTextField(
                value = inputMac,
                onValueChange = { inputMac = it.trim() },
                label = { Text(stringResource(R.string.new_mac_label)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                MowazzeButton(
                    text = stringResource(R.string.generate_random_mac),
                    onClick = {
                        inputMac = RootNetworkManager.generateRandomMac()
                    },
                    modifier = Modifier.weight(1f),
                    kind = ButtonKind.Secondary,
                )
                MowazzeButton(
                    text = stringResource(R.string.apply_mac),
                    onClick = {
                        if (!RootNetworkManager.isValidMac(inputMac)) {
                            snackbar.show(context.getString(R.string.toast_mac_invalid))
                        } else {
                            scope.launch {
                                val success = RootNetworkManager.changeMac(wifiInterface, inputMac)
                                if (success) {
                                    app.settingsStore.setCustomMac(inputMac)
                                    currentMacAddress = RootNetworkManager.getMac(wifiInterface) ?: inputMac
                                    snackbar.show(context.getString(R.string.toast_mac_changed))
                                } else {
                                    snackbar.show(context.getString(R.string.toast_root_required))
                                }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            if (settings.customMac != null) {
                MowazzeButton(
                    text = stringResource(R.string.restore_original_mac),
                    onClick = {
                        scope.launch {
                            val success = RootNetworkManager.restoreOriginalMac(wifiInterface)
                            if (success) {
                                app.settingsStore.setCustomMac(null)
                                currentMacAddress = RootNetworkManager.getMac(wifiInterface)
                                inputMac = currentMacAddress.orEmpty()
                                snackbar.show(context.getString(R.string.toast_mac_restored))
                            } else {
                                snackbar.show(context.getString(R.string.toast_root_required))
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = ButtonKind.Text,
                )
            }
        }

        MowazzeButton(
            text = stringResource(R.string.done),
            onClick = onDismiss,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.m),
            kind = ButtonKind.Secondary,
        )

        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
            MowazzeSnackbarHost(snackbar)
        }
    }
}
