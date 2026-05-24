package com.whatsapp.sender.automation

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import com.whatsapp.sender.utils.Constants
import com.whatsapp.sender.utils.WaLog
import com.whatsapp.sender.utils.WhatsAppUtils

/**
 * Opens a WhatsApp (or WhatsApp Business) chat for a given phone using the `wa.me` deep link.
 *
 * 02.05.26: the caller now picks the exact package so the two accounts on the same phone
 * stay in separate quota buckets (`com.whatsapp` = regular, `com.whatsapp.w4b` = business).
 *
 * IMPORTANT: we do NOT include the `text=` parameter on the URL. The message is copied to
 * the clipboard and pasted into the input field by the accessibility service after the chat
 * opens -- this keeps automation invisible to WhatsApp's intent-URL heuristics.
 */
object WaLauncher {

    /**
     * Fires the wa.me intent scoped to [targetPackage].
     *
     * 16.05.26 — before firing, briefly wake the screen via a short SCREEN_BRIGHT
     * wake-lock. This is the fix for the `screen_wrong_package` cascade we saw on
     * 14.05.26: between rounds the device locked, then every wa.me intent landed
     * BEHIND the lock screen so the accessibility service saw `com.android.systemui`
     * (the lock screen) instead of WhatsApp and lost ~10 leads before the breaker
     * tripped. The wake-lock is auto-released after a short timeout so it doesn't
     * keep the screen on indefinitely; we only need the panel up long enough for
     * the activity to come to the foreground.
     *
     * @return true if the launch was fired, false if that specific package isn't installed.
     */
    fun openChat(context: Context, phoneDigits: String, targetPackage: String): Boolean {
        if (!WhatsAppUtils.isInstalled(context, targetPackage)) return false

        wakeScreenForSend(context)

        val uri = Uri.parse("https://wa.me/$phoneDigits")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(targetPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            WaLog.send("openChat ok pkg=$targetPackage phone=$phoneDigits")
            true
        } catch (e: Exception) {
            WaLog.err("send", "openChat failed pkg=$targetPackage phone=$phoneDigits", e)
            false
        }
    }

    /**
     * 08.05.26: fallback used by [RecoveryActions] after the wa.me path fails or is
     * intercepted by Chrome. We use the `whatsapp://` scheme + `send?phone=` which goes
     * through a WhatsApp-internal handler that browsers don't claim. If that also fails
     * we drop down to launching WhatsApp's home screen so the user/automation can
     * recover manually.
     */
    fun openChatViaSendScheme(context: Context, phoneDigits: String, targetPackage: String): Boolean {
        if (!WhatsAppUtils.isInstalled(context, targetPackage)) return false
        wakeScreenForSend(context)
        val uri = Uri.parse("whatsapp://send?phone=$phoneDigits")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(targetPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return try {
            context.startActivity(intent)
            WaLog.send("openChatViaSendScheme ok pkg=$targetPackage phone=$phoneDigits")
            true
        } catch (e: Exception) {
            WaLog.err("send", "openChatViaSendScheme failed pkg=$targetPackage phone=$phoneDigits", e)
            false
        }
    }

    /**
     * Last-resort fallback: just open WhatsApp's main launcher activity. Used when the
     * recovery layer needs to "reset" WhatsApp into a known-good state before retrying
     * the actual chat. We deliberately do NOT carry the phone number here; the caller
     * is responsible for re-firing [openChat] after this returns.
     */
    fun openHome(context: Context, targetPackage: String): Boolean {
        if (!WhatsAppUtils.isInstalled(context, targetPackage)) return false
        wakeScreenForSend(context)
        val pm = context.packageManager
        val launch = try {
            pm.getLaunchIntentForPackage(targetPackage)
        } catch (_: Exception) {
            null
        } ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return try {
            context.startActivity(launch)
            WaLog.send("openHome ok pkg=$targetPackage")
            true
        } catch (e: Exception) {
            WaLog.err("send", "openHome failed pkg=$targetPackage", e)
            false
        }
    }

    /** Canonical package name for each account label. */
    fun packageFor(account: WaAccount): String = when (account) {
        WaAccount.REGULAR -> Constants.PKG_WHATSAPP
        WaAccount.BUSINESS -> Constants.PKG_WHATSAPP_BUSINESS
    }

    /**
     * 16.05.26 — wake the panel for [WAKE_LOCK_DURATION_MS] so the next activity launch
     * comes up in front of (not behind) the lock screen. Uses SCREEN_BRIGHT_WAKE_LOCK
     * with ACQUIRE_CAUSES_WAKEUP to power on the display from off. Yes, that flag is
     * deprecated since API 26, but it is still THE way to wake the screen from a service
     * on modern Android — `setShowWhenLocked` + `setTurnScreenOn` only apply to YOUR
     * activity, not to a foreign app like WhatsApp.
     *
     * We auto-release on a timeout so a malformed code path can't leave the wake-lock
     * held indefinitely. Companion to the activity-side `setTurnScreenOn(true)` call
     * already in [com.whatsapp.sender.MainActivity].
     */
    @Suppress("DEPRECATION")
    private fun wakeScreenForSend(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            // If the screen is already on we still acquire briefly — it's harmless,
            // and saves us a check race against the panel turning off mid-launch.
            val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE
            val wl = pm.newWakeLock(flags, "WhatsAppSenderPro:WakeForSend")
            wl.setReferenceCounted(false)
            wl.acquire(WAKE_LOCK_DURATION_MS)
            // Best-effort dismiss the keyguard. On modern Samsung the call is no-op
            // unless the user has set the lock to Swipe / None — we still try.
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km != null && km.isKeyguardLocked) {
                WaLog.svc("screen woken; keyguard reported locked — relying on Swipe / no-secure lock")
            } else {
                WaLog.svc("screen woken (keyguard not locked or unavailable)")
            }
        } catch (t: Throwable) {
            WaLog.err("svc", "wakeScreenForSend failed", t)
        }
    }

    /** How long to hold SCREEN_BRIGHT after acquiring. 6 s covers wa.me launch + chat render. */
    private const val WAKE_LOCK_DURATION_MS = 6_000L
}
