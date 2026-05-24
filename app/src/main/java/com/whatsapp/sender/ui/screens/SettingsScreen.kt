package com.whatsapp.sender.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.whatsapp.sender.data.models.DeviceSettings
import com.whatsapp.sender.ui.viewmodels.SettingsViewModel
import com.whatsapp.sender.utils.Constants
import com.whatsapp.sender.utils.WhatsAppUtils

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onEnableAccessibility: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onReRunSetup: () -> Unit,
    onTestConnection: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    viewModel: SettingsViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current

    LaunchedEffect(Unit) { viewModel.load() }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Settings") }) },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            DeviceIdCard(deviceId = viewModel.deviceId, onCopy = {
                clipboard.setText(AnnotatedString(viewModel.deviceId))
            })

            if (state.loading) {
                CircularProgressIndicator()
                return@Column
            }
            val settings = state.settings ?: run {
                Text(state.message ?: "No settings row yet")
                return@Column
            }

            DryRunCard(
                enabled = state.dryRunMode,
                activeRecipients = state.dryRunActiveRecipients,
                onToggle = viewModel::setDryRunMode,
            )

            SettingsBody(
                settings = settings,
                onSave = viewModel::save,
                onResume = viewModel::resumeFromPause,
                saving = state.saving,
            )

            SystemActions(
                onEnableAccessibility = onEnableAccessibility,
                onRequestNotificationPermission = onRequestNotificationPermission,
                onRequestIgnoreBattery = onRequestIgnoreBattery,
                onTestConnection = onTestConnection,
                onReRunSetup = onReRunSetup,
            )

            LegalBlock()

            state.message?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun DeviceIdCard(deviceId: String, onCopy: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "DEVICE ID",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = deviceId.ifBlank { "(not yet generated)" },
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(vertical = 6.dp),
            )
            OutlinedButton(onClick = onCopy) { Text("Copy") }
        }
    }
}

@Composable
private fun SettingsBody(
    settings: DeviceSettings,
    onSave: (Boolean, Boolean, Int, Int, Int, Int) -> Unit,
    onResume: () -> Unit,
    saving: Boolean,
) {
    val ctx = LocalContext.current
    val regularInstalled = remember { WhatsAppUtils.isInstalled(ctx, Constants.PKG_WHATSAPP) }
    val businessInstalled = remember { WhatsAppUtils.isInstalled(ctx, Constants.PKG_WHATSAPP_BUSINESS) }

    var regularEnabled by remember(settings) {
        mutableStateOf(settings.accountRegularEnabled && regularInstalled)
    }
    var businessEnabled by remember(settings) {
        mutableStateOf(settings.accountBusinessEnabled && businessInstalled)
    }
    var msgRange by remember(settings) {
        mutableStateOf(settings.minMsgDelaySec.toFloat()..settings.maxMsgDelaySec.toFloat())
    }
    var roundRange by remember(settings) {
        mutableStateOf(settings.minRoundPauseMin.toFloat()..settings.maxRoundPauseMin.toFloat())
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Schedule caps (hard-enforced)", style = MaterialTheme.typography.titleMedium)
            HardCapsList()

            AccountSwitchRow(
                label = "Enable regular WhatsApp",
                installed = regularInstalled,
                checked = regularEnabled,
                onChange = { regularEnabled = it },
            )
            AccountSwitchRow(
                label = "Enable WhatsApp Business",
                installed = businessInstalled,
                checked = businessEnabled,
                onChange = { businessEnabled = it },
            )

            SliderRow(
                label = "Delay between messages",
                range = msgRange,
                valueRange = DeviceSettings.MIN_MSG_DELAY_FLOOR_SEC.toFloat()..DeviceSettings.MAX_MSG_DELAY_CEIL_SEC.toFloat(),
                suffix = "sec",
                onChange = { msgRange = it },
            )
            SliderRow(
                label = "Pause between rounds",
                range = roundRange,
                valueRange = DeviceSettings.MIN_ROUND_PAUSE_FLOOR_MIN.toFloat()..DeviceSettings.MAX_ROUND_PAUSE_CEIL_MIN.toFloat(),
                suffix = "min",
                onChange = { roundRange = it },
            )

            Button(
                onClick = {
                    onSave(
                        regularEnabled && regularInstalled,
                        businessEnabled && businessInstalled,
                        msgRange.start.toInt(),
                        msgRange.endInclusive.toInt(),
                        roundRange.start.toInt(),
                        roundRange.endInclusive.toInt(),
                    )
                },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (saving) "Saving..." else "Save") }

            if (settings.isPaused) {
                OutlinedButton(onClick = onResume, modifier = Modifier.fillMaxWidth()) {
                    Text("Resume (clear warning pause)")
                }
            }
        }
    }
}

@Composable
private fun AccountSwitchRow(
    label: String,
    installed: Boolean,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (!installed) {
                Text(
                    text = "Not installed on this device",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        Switch(
            checked = checked && installed,
            enabled = installed,
            onCheckedChange = onChange,
        )
    }
}

@Composable
private fun SliderRow(
    label: String,
    range: ClosedFloatingPointRange<Float>,
    valueRange: ClosedFloatingPointRange<Float>,
    suffix: String,
    onChange: (ClosedFloatingPointRange<Float>) -> Unit,
) {
    Column {
        Text("$label (${range.start.toInt()}–${range.endInclusive.toInt()} $suffix)", style = MaterialTheme.typography.bodyMedium)
        RangeSlider(
            value = range,
            onValueChange = onChange,
            valueRange = valueRange,
        )
    }
}

@Composable
private fun HardCapsList() {
    val items = listOf(
        "Active days: Sunday–Thursday only",
        "Starts every active day at 10:00 local time",
        "40 messages per account per day (regular + business = up to 80)",
        "4 rounds × 10 messages per account",
        "60–90 seconds between messages (paste-based)",
        "80–90 minutes between rounds",
        "Quota cross-checked against send_logs before every send",
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach {
            Text(
                text = "• $it",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SystemActions(
    onEnableAccessibility: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    onTestConnection: () -> Unit,
    onReRunSetup: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("System", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = onEnableAccessibility, modifier = Modifier.fillMaxWidth()) {
                Text("Enable accessibility service")
            }
            OutlinedButton(onClick = onRequestNotificationPermission, modifier = Modifier.fillMaxWidth()) {
                Text("Grant notifications permission")
            }
            OutlinedButton(onClick = onRequestIgnoreBattery, modifier = Modifier.fillMaxWidth()) {
                Text("Disable battery optimization")
            }
            OutlinedButton(onClick = onTestConnection, modifier = Modifier.fillMaxWidth()) {
                Text("Test Supabase connection")
            }
            OutlinedButton(onClick = onReRunSetup, modifier = Modifier.fillMaxWidth()) {
                Text("Re-run setup")
            }
        }
    }
}

/**
 * 09.05.26: Dry-run toggle and status. When dry mode is on the foreground service runs
 * against `dry_run_recipients` and the accessibility service stops short of tapping
 * Send. Toggle takes effect on next service Stop+Start so behavior is deterministic.
 */
@Composable
private fun DryRunCard(
    enabled: Boolean,
    activeRecipients: Int,
    onToggle: (Boolean) -> Unit,
) {
    val container = if (enabled) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.surfaceVariant
    Card(colors = CardDefaults.cardColors(containerColor = container)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (enabled) "DRY RUN MODE — ACTIVE" else "Dry-run mode",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (enabled) MaterialTheme.colorScheme.onErrorContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (enabled) "Send button will NOT be tapped. Reads from dry_run_recipients."
                        else "Production mode. Real messages will be sent.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Switch(checked = enabled, onCheckedChange = onToggle)
            }

            if (enabled) {
                Text(
                    "Active test recipients in Supabase: $activeRecipients",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (activeRecipients == 0) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onErrorContainer,
                )
                if (activeRecipients == 0) {
                    Text(
                        "Add at least one phone in dry_run_recipients before starting the service.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    "Apply: Stop the service, then Start again from the Dashboard.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun LegalBlock() {
    Spacer(Modifier.height(4.dp))
    Text(
        text = "For authorized private/business use only. The automation is hard-capped at 40 messages per WhatsApp account per day on Sun–Thu; it never runs on Fri/Sat. You are solely responsible for complying with WhatsApp's Terms of Service and for obtaining the recipient's consent before sending messages.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
