package com.whatsapp.sender.ui.screens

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.background
import androidx.lifecycle.viewmodel.compose.viewModel
import com.whatsapp.sender.data.models.DryRunLog
import com.whatsapp.sender.data.models.SendLog
import com.whatsapp.sender.ui.viewmodels.DiagnosticsViewModel
import com.whatsapp.sender.ui.viewmodels.accountLabel
import kotlinx.coroutines.launch

/**
 * Diagnostics screen — 03.05.26.
 *
 * Shows the TRUE state of today's run, always sourced from Supabase `send_logs` so the user
 * can never be misled by stale local counters. Designed for the user to watch in real time
 * during a production run.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(viewModel: DiagnosticsViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        viewModel.start()
        onDispose { viewModel.stop() }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Diagnostics") }) },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (state.loading) {
                CircularProgressIndicator()
            }

            if (state.dryRunMode) {
                DryRunBannerDiag(activeRecipients = state.dryRunActiveRecipients)
            }

            DeviceCard(deviceId = state.deviceId)

            QuotaCard(
                sentRegular = state.sentRegular,
                sentBusiness = state.sentBusiness,
                dailyLimit = state.dailyLimit,
            )

            RecipientCountsCard(
                pending = state.pendingCount,
                failed = state.failedCount,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { scope.launch { viewModel.refresh() } },
                    modifier = Modifier.weight(1f),
                ) { Text("Refresh") }
                Button(
                    onClick = viewModel::resetFailedToPending,
                    modifier = Modifier.weight(1f),
                ) { Text("Reset failed → pending") }
            }

            state.busyMessage?.let {
                Text(it, color = MaterialTheme.colorScheme.primary)
            }
            state.lastError?.let {
                Text("Error: $it", color = MaterialTheme.colorScheme.error)
            }

            LogsSection("Sent today (${state.sentToday.size})", state.sentToday, success = true)
            LogsSection("Failed today (${state.failedToday.size})", state.failedToday, success = false)

            if (state.pauseEvents.isNotEmpty()) {
                PauseEventsCard(state.pauseEvents)
            }

            if (state.screenCaptures.isNotEmpty()) {
                ScreenCapturesCard(state.screenCaptures)
            }

            if (state.dryRunMode) {
                DryRunLogsCard(state.dryRunLogs)
            }
        }
    }
}

/**
 * 09.05.26: red banner across the top of the Diagnostics screen during dry-run mode.
 * Same intent as the Dashboard banner — it must be impossible to miss.
 */
@Composable
private fun DryRunBannerDiag(activeRecipients: Int) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.error, RoundedCornerShape(12.dp))
            .padding(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "DRY RUN MODE",
                color = MaterialTheme.colorScheme.onError,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Reading from dry_run_recipients ($activeRecipients active). " +
                       "Logs below come from dry_run_logs only — no production data is touched.",
                color = MaterialTheme.colorScheme.onError,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/**
 * 09.05.26: dedicated section showing the most recent dry_run_logs rows. Mirrors the
 * SCREEN_STATE / pause-events cards but pulls from the dry-run table instead so we can
 * eyeball each test cycle in real time.
 */
@Composable
private fun DryRunLogsCard(logs: List<DryRunLog>) {
    if (logs.isEmpty()) {
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    "Dry-run logs (0)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "No dry-run cycles yet. Start the service to see entries appear here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    val wouldHaveSent = logs.count { it.wouldHaveSent }
    val failedCount = logs.count { it.action == "failed" }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "Dry-run logs (${logs.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "Would-have-sent: $wouldHaveSent  •  Failed: $failedCount",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            logs.take(50).forEach { log ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = log.action,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = log.phone.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = log.accountType.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(0.6f),
                    )
                    Text(
                        text = if (log.wouldHaveSent) "OK"
                               else (log.errorCode ?: log.errorMessage.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (log.wouldHaveSent) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1.2f),
                    )
                }
            }
        }
    }
}

/**
 * Recent PAUSED / ACCOUNT_RESUMED / BANNED_WARNING entries. Shows the user at a glance
 * which accounts have been benched today and why.
 */
@Composable
private fun PauseEventsCard(events: List<SendLog>) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "Pause / resume events today (${events.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            events.take(15).forEach { log ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = log.action,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(0.9f),
                    )
                    Text(
                        text = log.accountLabel(),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(0.6f),
                    )
                    Text(
                        text = log.errorMessage ?: log.errorCode.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(2f),
                    )
                }
            }
        }
    }
}

/**
 * Recent SCREEN_STATE captures. Each row shows the matched ErrorCode and the truncated
 * snapshot of visible text from the WhatsApp window at the time of failure.
 */
@Composable
private fun ScreenCapturesCard(captures: List<SendLog>) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Recent screen captures (${captures.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "Each row is what WhatsApp showed when a non-input screen tripped the classifier.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            captures.take(20).forEach { log ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = log.errorCode ?: "(no code)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1.2f),
                        )
                        Text(
                            text = log.phone.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = log.accountLabel(),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(0.7f),
                        )
                    }
                    log.errorMessage?.takeIf { it.isNotBlank() }?.let { snapshot ->
                        Text(
                            text = snapshot,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(deviceId: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("DEVICE ID", style = MaterialTheme.typography.labelMedium)
            Text(
                text = deviceId.ifBlank { "(not yet generated)" },
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun QuotaCard(sentRegular: Int, sentBusiness: Int, dailyLimit: Int) {
    val nearCap = sentRegular >= dailyLimit - 2 || sentBusiness >= dailyLimit - 2
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (nearCap)
                MaterialTheme.colorScheme.errorContainer
            else
                MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Today's quota (from send_logs)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            QuotaBar("Regular", sentRegular, dailyLimit)
            QuotaBar("Business", sentBusiness, dailyLimit)
            if (nearCap) {
                Text(
                    "⚠ Approaching daily cap",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun QuotaBar(title: String, sent: Int, cap: Int) {
    val pct = if (cap <= 0) 0f else (sent.toFloat() / cap.toFloat()).coerceIn(0f, 1f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Text("$sent / $cap", fontWeight = FontWeight.SemiBold)
    }
    LinearProgressIndicator(
        progress = { pct },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RecipientCountsCard(pending: Long, failed: Long) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Recipients queue", style = MaterialTheme.typography.titleMedium)
            Text("Pending: $pending", style = MaterialTheme.typography.bodyLarge)
            Text("Failed: $failed", style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun LogsSection(title: String, logs: List<SendLog>, success: Boolean) {
    Spacer(Modifier.height(2.dp))
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    if (logs.isEmpty()) {
        Text(
            if (success) "No successful sends yet." else "No failures yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            logs.take(50).forEach { log -> LogRow(log, success) }
        }
    }
}

@Composable
private fun LogRow(log: SendLog, success: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = log.phone.orEmpty(),
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1.2f),
        )
        Text(
            text = log.accountLabel(),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(0.7f),
        )
        Text(
            text = if (success) "OK" else (log.errorCode ?: log.errorMessage.orEmpty()),
            style = MaterialTheme.typography.bodySmall,
            color = if (success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1.1f),
        )
    }
}
