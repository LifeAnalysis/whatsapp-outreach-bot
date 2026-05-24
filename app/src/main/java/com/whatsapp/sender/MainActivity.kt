package com.whatsapp.sender

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import com.whatsapp.sender.ui.navigation.MainNav
import com.whatsapp.sender.ui.screens.SetupWizardScreen
import com.whatsapp.sender.ui.theme.WhatsAppSenderTheme
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.whatsapp.sender.utils.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val requestNotifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Notifications are required for the foreground service",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SenderNotifications.ensureChannels(this)

        // Keep the screen on as long as this activity is foregrounded. Plugging the phone
        // into the wall is the expected operating mode, and this lets the a11y service
        // wake + foreground WhatsApp without the lock screen getting in the way.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }

        // Proactively ask for notifications on first run — it's harmless to ask here.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            WhatsAppSenderTheme {
                AppRoot(
                    onStartSender = ::startSender,
                    onStopSender = ::stopSender,
                    onForceStartSender = ::forceStartSender,
                    onOpenAccessibilitySettings = ::openAccessibilitySettings,
                    onRequestNotificationPermission = ::requestNotificationPermission,
                    onRequestIgnoreBattery = ::requestIgnoreBatteryOptimization,
                    onTestConnection = ::testConnectionToast,
                )
            }
        }
    }

    // --- Service control -------------------------------------------------------------------

    private fun startSender() = sendServiceCommand(Constants.ACTION_START)

    private fun stopSender() = sendServiceCommand(Constants.ACTION_STOP)

    /** Bypasses the Sun-Thu + 10:00 schedule gate for exactly one loop tick. */
    private fun forceStartSender() = sendServiceCommand(Constants.ACTION_FORCE_START)

    private fun sendServiceCommand(actionName: String) {
        val intent = Intent(this, WhatsAppSenderForegroundService::class.java).apply {
            action = actionName
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    // --- Permission / system actions -------------------------------------------------------

    private fun openAccessibilitySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
            Toast.makeText(this, "Couldn't open accessibility settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            Toast.makeText(
                this,
                "Notification permission is auto-granted on this Android version",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Battery optimization already disabled", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Battery optimization screen unavailable on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun testConnectionToast() {
        val app = application as SenderApp
        val repo = app.repository()
        if (repo == null) {
            Toast.makeText(this, "Run Setup first", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val result = repo.testConnection()
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (result.isSuccess) "Connection OK" else "Failed: ${result.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Root Compose tree (outside the Activity so it stays testable/preview-able).
// ---------------------------------------------------------------------------------------------

@Composable
fun AppRoot(
    onStartSender: () -> Unit,
    onStopSender: () -> Unit,
    onForceStartSender: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    onTestConnection: () -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as SenderApp
    val setupComplete by app.settings.setupComplete.collectAsStateWithLifecycle(initialValue = false)
    var showSetup by remember { mutableStateOf(!app.secureConfig.isConfigured) }

    if (showSetup || !setupComplete) {
        SetupWizardScreen(onComplete = { showSetup = false })
        return
    }

    val isA11yEnabled by accessibilityEnabledState()
    MainNav(
        isAccessibilityEnabled = isA11yEnabled,
        onStart = onStartSender,
        onStop = onStopSender,
        onForceStart = onForceStartSender,
        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
        onRequestNotificationPermission = onRequestNotificationPermission,
        onRequestIgnoreBattery = onRequestIgnoreBattery,
        onReRunSetup = { showSetup = true },
        onTestConnection = onTestConnection,
    )
}

/** Polls whether our accessibility service is currently enabled (every 2 seconds). */
@Composable
private fun accessibilityEnabledState(): State<Boolean> {
    val ctx = LocalContext.current
    val state = remember { mutableStateOf(isAccessibilityServiceEnabled(ctx)) }
    LaunchedEffect(Unit) {
        while (true) {
            state.value = isAccessibilityServiceEnabled(ctx)
            delay(2_000)
        }
    }
    return state
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val expected = "${context.packageName}/${WhatsAppAccessibilityService::class.java.canonicalName}"
    val enabled = try {
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
        )
    } catch (_: Settings.SettingNotFoundException) { 0 }
    if (enabled == 0) return false
    val services = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ).orEmpty()
    val splitter = TextUtils.SimpleStringSplitter(':').apply { setString(services) }
    while (splitter.hasNext()) {
        if (splitter.next().equals(expected, ignoreCase = true)) return true
    }
    return false
}
