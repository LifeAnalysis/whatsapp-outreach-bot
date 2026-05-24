package com.whatsapp.sender.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.whatsapp.sender.WhatsAppSenderForegroundService
import com.whatsapp.sender.automation.WaAccount
import com.whatsapp.sender.data.SupabaseRepository
import com.whatsapp.sender.ui.components.LiveLog
import com.whatsapp.sender.ui.components.StatCard
import com.whatsapp.sender.ui.components.StatusPill
import com.whatsapp.sender.ui.viewmodels.DashboardViewModel
import com.whatsapp.sender.utils.TimeUtils

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    isAccessibilityEnabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onForceStart: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    viewModel: DashboardViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val serviceStatus by viewModel.serviceStatus.collectAsStateWithLifecycle()
    val isRunning = serviceStatus.state != WhatsAppSenderForegroundService.State.IDLE

    DisposableEffect(Unit) {
        viewModel.start()
        onDispose { viewModel.stop() }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Dashboard") })
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (state.dryRunMode) {
                DryRunBanner()
            }

            if (!isAccessibilityEnabled) {
                PermissionBanner(
                    text = "Accessibility service is off — tap to enable",
                    onClick = onOpenAccessibilitySettings,
                )
            }

            StatusBlock(serviceStatus)

            AccountQuotaPanel(state.stats, serviceStatus)

            TotalsRow(state.stats)

            Button(
                onClick = if (isRunning) onStop else onStart,
                enabled = isAccessibilityEnabled || isRunning,
                colors = if (isRunning) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    text = if (isRunning) "Stop" else "Start Automation",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }

            // Force Start (testing aid): bypasses the Sun-Thu / 10:00 gate for exactly one tick.
            OutlinedButton(
                onClick = onForceStart,
                enabled = isAccessibilityEnabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Force Start Now (testing)")
            }

            LiveLog(
                logs = state.recentLogs,
                title = "Recent events",
            )

            state.error?.let {
                Text(
                    text = "Error: $it",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun StatusBlock(status: WhatsAppSenderForegroundService.UiStatus) {
    val label = when (status.state) {
        WhatsAppSenderForegroundService.State.IDLE -> "Idle"
        WhatsAppSenderForegroundService.State.WEEKEND_PAUSE -> "Weekend pause"
        WhatsAppSenderForegroundService.State.WAITING_WORKDAY -> "Waiting for 10:00"
        WhatsAppSenderForegroundService.State.IN_ROUND -> "Running"
        WhatsAppSenderForegroundService.State.ROUND_PAUSE -> "Round pause"
        WhatsAppSenderForegroundService.State.DAY_DONE -> "Daily quota reached"
        WhatsAppSenderForegroundService.State.PAUSED_BY_WARNING -> "Paused (warning detected)"
        WhatsAppSenderForegroundService.State.ERROR -> "Error"
    }
    val remaining = status.nextActionAtEpochMs?.let {
        TimeUtils.formatDuration(it - System.currentTimeMillis())
    }
    val details = buildString {
        append(label)
        status.activeAccount?.let {
            append(" • ")
            append(if (it == WaAccount.REGULAR) "regular" else "business")
        }
        if (!remaining.isNullOrBlank() && status.state != WhatsAppSenderForegroundService.State.IDLE) {
            append(" • next in $remaining")
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusPill(text = label)
        Text(
            text = details,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (status.message.isNotBlank()) {
            Text(
                text = status.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun AccountQuotaPanel(
    stats: SupabaseRepository.DashboardStats?,
    status: WhatsAppSenderForegroundService.UiStatus,
) {
    val cap = stats?.dailyLimitPerAccount ?: 40
    // Prefer the fresh Supabase stats when available; only fall back to the service's
    // in-memory cache while the dashboard hasn't fetched yet.
    val sentRegular = stats?.sentTodayRegular ?: status.sentRegular
    val sentBusiness = stats?.sentTodayBusiness ?: status.sentBusiness
    val nearCap = sentRegular >= cap - 2 || sentBusiness >= cap - 2

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (nearCap)
                MaterialTheme.colorScheme.errorContainer
            else
                MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Per-account quotas", style = MaterialTheme.typography.titleMedium)

            QuotaRow(
                title = "WhatsApp (regular)",
                sent = sentRegular,
                cap = cap,
                enabled = stats?.accountRegularEnabled != false,
            )
            QuotaRow(
                title = "WhatsApp Business",
                sent = sentBusiness,
                cap = cap,
                enabled = stats?.accountBusinessEnabled != false,
            )

            if (nearCap) {
                Text(
                    "\u26A0 Approaching 40/40 \u2014 will stop that account automatically",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Sun–Thu only • starts at 10:00 • 60–90s between messages • 40/account cap",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuotaRow(title: String, sent: Int, cap: Int, enabled: Boolean) {
    val progress = if (cap <= 0) 0f else (sent.toFloat() / cap.toFloat()).coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (enabled) "$sent / $cap" else "disabled",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (enabled) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun TotalsRow(stats: SupabaseRepository.DashboardStats?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatCard(
            label = "Pending",
            value = stats?.pending?.toString() ?: "-",
            modifier = Modifier.weight(1f),
        )
        StatCard(
            label = "Total sent",
            value = stats?.sentTotal?.toString() ?: "-",
            modifier = Modifier.weight(1f),
        )
        StatCard(
            label = "Failed",
            value = stats?.failedTotal?.toString() ?: "-",
            accent = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 09.05.26: prominent banner shown across the top of the Dashboard whenever the
 * dry-run flag is on. Uses the error palette so it's impossible to miss — we never
 * want the user to think they're sending real messages when they're not, or vice
 * versa.
 */
@Composable
private fun DryRunBanner() {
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
                text = "No real messages will be sent. Pulling from dry_run_recipients, logging to dry_run_logs.",
                color = MaterialTheme.colorScheme.onError,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun PermissionBanner(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(16.dp),
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
