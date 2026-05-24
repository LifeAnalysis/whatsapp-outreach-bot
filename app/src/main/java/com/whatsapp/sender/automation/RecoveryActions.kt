package com.whatsapp.sender.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.whatsapp.sender.utils.Constants
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * Recovery actions used after the screen classifier returns a recoverable state
 * ([ScreenState.Loading], [ScreenState.Unknown], [ScreenState.WrongPackage] or
 * [ScreenState.NoNetwork]).
 *
 * The strategy is intentionally simple — anything more aggressive than this would risk
 * looking automated to WhatsApp's anti-spam:
 *
 *   1. Press the system BACK button to dismiss whatever wrong screen we're on.
 *   2. Wait a short jittered pause so the UI settles (and so two parallel phones don't
 *      hit WhatsApp at the exact same millisecond).
 *   3. If we were on the wrong package, also bounce through WhatsApp's home screen so
 *      Chrome/launcher's wa.me handler doesn't catch us a second time.
 *   4. Re-fire the chat-open via the `whatsapp://send?phone=` scheme (browser-proof),
 *      falling back to `wa.me` if that fails.
 *   5. Poll the screen classifier for up to one full open-timeout window. Return the
 *      input node if we got there, or null if we didn't.
 *
 * **One retry only.** If recovery's second attempt also fails, the caller marks the
 * recipient with the matching screen ErrorCode and the soft-pause breaker handles the
 * rest. We never recurse.
 */
object RecoveryActions {

    /**
     * The job context [recoverAndRetry] needs to retry a chat open. Built by
     * [com.whatsapp.sender.WhatsAppAccessibilityService] from the live job + the
     * triggering [ScreenState] so this module stays free of Android service plumbing.
     */
    data class Context(
        val service: AccessibilityService,
        val androidContext: android.content.Context,
        val packageName: String,
        val phone: String,
        val triggeringState: ScreenState,
    )

    /**
     * Returns an input field node if recovery succeeded, null if both the recovery
     * and the second open attempt failed.
     */
    suspend fun recoverAndRetry(ctx: Context): AccessibilityNodeInfo? {
        // 1. BACK to dismiss whatever screen we're on (could be Chrome, a WhatsApp
        //    spinner, an unrelated dialog, etc.). On WhatsApp itself this returns to
        //    the chat list; on Chrome it usually returns to the launcher.
        runCatching {
            ctx.service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }

        // 2. Brief settle pause with jitter so two devices don't ping WhatsApp on the
        //    same wall-clock millisecond — that pattern is one of the things Meta's
        //    anti-spam picks up on.
        delay(Constants.RECOVERY_BACKOFF_MS + Random.nextLong(0L, 800L))

        // 3. If a browser intercepted us, force WhatsApp into the foreground first so
        //    the second send-scheme call has the right activity stack to land on.
        if (ctx.triggeringState is ScreenState.WrongPackage) {
            WaLauncher.openHome(ctx.androidContext, ctx.packageName)
            delay(800L + Random.nextLong(0L, 400L))
        }

        // 4. Re-open the chat. Prefer the `whatsapp://` scheme (browsers can't claim
        //    that URI); fall back to `wa.me` if the scheme version is rejected on this
        //    install (older WhatsApp builds occasionally are).
        val opened =
            WaLauncher.openChatViaSendScheme(ctx.androidContext, ctx.phone, ctx.packageName) ||
            WaLauncher.openChat(ctx.androidContext, ctx.phone, ctx.packageName)
        if (!opened) return null

        // 5. Poll for up to one full adaptive timeout window. The accessibility service
        //    owns the live timeout value; we approximate with the baseline here because
        //    keeping a separate adaptive number per recovery would just add complexity
        //    for an already-recovered code path that should be rare.
        val deadline = System.currentTimeMillis() + Constants.WHATSAPP_OPEN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val root = ctx.service.rootInActiveWindow
            val state = WaNodeFinder.classifyScreen(root, ctx.packageName)
            if (state is ScreenState.InputReady) return state.node
            // If we're STILL on a hard-pause screen (ban / login / captcha / update),
            // bail immediately so the caller can mark the right error code instead of
            // wasting the rest of the timeout.
            if (state is ScreenState.BanWarning ||
                state is ScreenState.LoginRequired ||
                state is ScreenState.Captcha ||
                state is ScreenState.UpdateRequired) {
                return null
            }
            delay(400L)
        }
        return null
    }
}
