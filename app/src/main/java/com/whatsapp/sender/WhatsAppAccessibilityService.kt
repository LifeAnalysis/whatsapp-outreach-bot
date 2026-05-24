package com.whatsapp.sender

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.whatsapp.sender.automation.PasteSender
import com.whatsapp.sender.automation.RecoveryActions
import com.whatsapp.sender.automation.ScreenState
import com.whatsapp.sender.automation.WaNodeFinder
import com.whatsapp.sender.data.models.DeviceSettings
import com.whatsapp.sender.data.models.ErrorCode
import com.whatsapp.sender.utils.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicReference

/**
 * Accessibility-driven WhatsApp automator.
 *
 * 08.05.26 redesign — screen-state aware:
 *  - Every poll runs through [WaNodeFinder.classifyScreen] which returns a typed
 *    [ScreenState]. The orchestrator (this class) decides which states are recoverable,
 *    which are terminal, and which require an immediate hard-pause.
 *  - Recoverable states (Loading / Unknown / WrongPackage / NoNetwork) get exactly one
 *    pass through [RecoveryActions]. If recovery succeeds the send proceeds and we log
 *    a [com.whatsapp.sender.data.models.LogAction.RECOVERED] breadcrumb. If it fails we
 *    return a typed [SendResult.ScreenFailure] carrying the snapshot.
 *  - Hard-pause states (BanWarning / LoginRequired / Captcha / UpdateRequired) return
 *    [SendResult.HardPause] which the foreground service maps to an immediate
 *    account-for-the-day pause.
 *
 * The timeout for "wait for input" is **adaptive**: we keep a rolling history of how
 * long the last 5 successful opens took and use p95 * 1.5 (clamped between the baseline
 * 20 s and the 30 s ceiling) so a slow phone naturally gets more headroom without
 * harming a fast phone's throughput.
 */
class WhatsAppAccessibilityService : AccessibilityService() {

    sealed class SendResult {
        object Success : SendResult()
        object RecoveredAndSent : SendResult()
        data class Failure(val reason: String) : SendResult()
        data class BanWarning(val keyword: String) : SendResult()
        /**
         * One of [ErrorCode.SCREEN_LOGIN_REQUIRED], [ErrorCode.SCREEN_CAPTCHA],
         * [ErrorCode.SCREEN_UPDATE_REQUIRED], etc. Carries a snapshot for forensics.
         */
        data class HardPause(val errorCode: String, val snapshot: String) : SendResult()
        /**
         * A recoverable state that even recovery couldn't fix. Carries the matching
         * SCREEN_* ErrorCode so the foreground service can decide between soft-pause
         * and breaker-only handling.
         */
        data class ScreenFailure(val errorCode: String, val snapshot: String) : SendResult()
        /**
         * 09.05.26: dry-run only. The pipeline reached the post-paste, pre-send moment
         * and would have tapped the send button in production. We deliberately did not.
         * Indicates a successful dry-run pass.
         */
        object DryRunWouldHaveSent : SendResult()
    }

    data class Job(
        val phone: String,
        val message: String,
        val packageName: String,
        val settings: DeviceSettings,
        /**
         * 09.05.26: when true, the pipeline runs through claim → open → paste → locate
         * send button, but DOES NOT tap it. Returns [SendResult.DryRunWouldHaveSent]
         * if everything up to the send moment succeeded.
         */
        val dryRun: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val currentJob = AtomicReference<PendingJob?>(null)

    /**
     * Rolling window of how long the last 5 successful chat opens took (ms). Used to
     * compute the adaptive timeout for the next open. Synchronized externally — only
     * the loop coroutine reads/writes this so a plain `synchronized` block is fine.
     */
    private val recentOpenTimesMs = ArrayDeque<Long>()
    private val openTimesLock = Any()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SenderNotifications.ensureChannels(this)
        try {
            startForeground(
                Constants.NOTIF_ID_A11Y,
                SenderNotifications.accessibilityKeepAliveNotification(this),
            )
        } catch (_: Throwable) { /* some OEMs disallow fg on a11y services */ }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != Constants.PKG_WHATSAPP && pkg != Constants.PKG_WHATSAPP_BUSINESS) return
        currentJob.get()?.onEvent(event)
    }

    override fun onInterrupt() { /* no-op */ }

    override fun onDestroy() {
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------
    // Commander API
    // ---------------------------------------------------------------------------------------

    /**
     * Runs a single send end-to-end with a hard ceiling of [Constants.OVERALL_SEND_TIMEOUT_MS].
     * Always returns a final [SendResult] — never throws.
     */
    suspend fun runJob(job: Job): SendResult {
        val pending = PendingJob(job)
        currentJob.set(pending)
        try {
            return withTimeoutOrNull(Constants.OVERALL_SEND_TIMEOUT_MS) {
                runJobInner(job)
            } ?: SendResult.Failure(ErrorCode.SEND_VERIFY_TIMEOUT)
        } catch (_: Throwable) {
            return SendResult.Failure(ErrorCode.UNEXPECTED_EXCEPTION)
        } finally {
            currentJob.set(null)
        }
    }

    private suspend fun runJobInner(job: Job): SendResult {
        // 1. Wait for the chat to open. Returns whatever ScreenState we observed last.
        val openStart = System.currentTimeMillis()
        val firstWait = waitForChatOrSignal(job.packageName, computeAdaptiveOpenTimeoutMs())
        val openElapsed = System.currentTimeMillis() - openStart

        var inputNode = when (firstWait) {
            is ScreenState.InputReady -> {
                recordOpenTime(openElapsed)
                firstWait.node
            }
            // Hard-pause states: return immediately, the account is the problem.
            is ScreenState.BanWarning -> return SendResult.BanWarning(firstWait.keyword)
            is ScreenState.LoginRequired ->
                return SendResult.HardPause(ErrorCode.SCREEN_LOGIN_REQUIRED, firstWait.snapshot)
            is ScreenState.Captcha ->
                return SendResult.HardPause(ErrorCode.SCREEN_CAPTCHA, firstWait.snapshot)
            is ScreenState.UpdateRequired ->
                return SendResult.HardPause(ErrorCode.SCREEN_UPDATE_REQUIRED, firstWait.snapshot)

            // Recipient-level terminal: number isn't on WhatsApp. Nothing to recover.
            is ScreenState.NotOnWhatsApp ->
                return SendResult.Failure(ErrorCode.NOT_ON_WHATSAPP)

            // Recoverable states: try the recovery pass once.
            is ScreenState.Loading,
            is ScreenState.Unknown,
            is ScreenState.WrongPackage,
            is ScreenState.NoNetwork -> {
                val recoveryCtx = RecoveryActions.Context(
                    service = this,
                    androidContext = this,
                    packageName = job.packageName,
                    phone = job.phone,
                    triggeringState = firstWait,
                )
                val recovered = RecoveryActions.recoverAndRetry(recoveryCtx)
                if (recovered != null) {
                    recovered
                } else {
                    return SendResult.ScreenFailure(
                        errorCode = errorCodeFor(firstWait),
                        snapshot = snapshotFor(firstWait),
                    )
                }
            }
        }

        // 2. Final pre-paste safety check — re-classify the live screen since UI can
        //    morph between waitForChat returning and our paste call.
        val rootBeforePaste = rootInActiveWindow
        val finalState = WaNodeFinder.classifyScreen(rootBeforePaste, job.packageName)
        when (finalState) {
            is ScreenState.BanWarning -> return SendResult.BanWarning(finalState.keyword)
            is ScreenState.LoginRequired ->
                return SendResult.HardPause(ErrorCode.SCREEN_LOGIN_REQUIRED, finalState.snapshot)
            is ScreenState.Captcha ->
                return SendResult.HardPause(ErrorCode.SCREEN_CAPTCHA, finalState.snapshot)
            is ScreenState.UpdateRequired ->
                return SendResult.HardPause(ErrorCode.SCREEN_UPDATE_REQUIRED, finalState.snapshot)
            is ScreenState.NotOnWhatsApp ->
                return SendResult.Failure(ErrorCode.NOT_ON_WHATSAPP)
            is ScreenState.InputReady -> inputNode = finalState.node
            else -> { /* keep the (recovered or first-pass) inputNode we already have */ }
        }

        // 3. Paste.
        val pasted = withTimeoutOrNull(Constants.PASTE_TIMEOUT_MS) {
            PasteSender.pasteAndSettle(this@WhatsAppAccessibilityService, rootBeforePaste, job.message)
        } ?: false
        if (!pasted) return SendResult.Failure(ErrorCode.PASTE_FAILED)

        // 4. Locate the send button. In production we tap it; in dry-run we ONLY confirm
        //    it's there and bail out cleanly without ever performing the click.
        if (job.dryRun) {
            val send = waitForSendButton()
            return if (send != null) {
                // Clear the input field so we don't leave the typed-but-unsent message
                // sitting in the chat draft. Otherwise the next dry-run cycle will see a
                // pre-populated input and the test won't be representative.
                runCatching { clearInputField() }
                SendResult.DryRunWouldHaveSent
            } else {
                SendResult.Failure(ErrorCode.SEND_BUTTON_NOT_FOUND)
            }
        }

        val sendOk = clickSendWithRetries(retries = 3)
        if (!sendOk) return SendResult.Failure(ErrorCode.SEND_BUTTON_NOT_FOUND)

        // 5. Verify the send happened via any of three signals.
        val verified = verifySent(job.message)
        if (!verified) return SendResult.Failure(ErrorCode.SEND_VERIFY_TIMEOUT)

        // 6. Distinguish first-try success from "had to recover and retry" so the
        //    foreground service can log a RECOVERED breadcrumb separately.
        return if (firstWait is ScreenState.InputReady) SendResult.Success
               else SendResult.RecoveredAndSent
    }

    /**
     * Polls for the send button without ever clicking it. Used by dry-run mode so we
     * can verify the entire pipeline without performing the send.
     */
    private suspend fun waitForSendButton(): AccessibilityNodeInfo? {
        val pollMs = 500L
        val totalAttempts = 12
        repeat(totalAttempts) {
            val send = WaNodeFinder.findSendButton(rootInActiveWindow)
            if (send != null) return send
            delay(pollMs)
        }
        return null
    }

    /**
     * Best-effort clear of the WhatsApp input field after a dry-run pass so we don't
     * leave the message sitting as an unsent draft in the chat. Failures are silent —
     * worst case the user sees a draft they can clear manually.
     */
    private fun clearInputField() {
        val input = WaNodeFinder.findInputField(rootInActiveWindow) ?: return
        val args = android.os.Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                "",
            )
        }
        input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // ---------------------------------------------------------------------------------------
    // Wait for input field — now classifier-driven
    // ---------------------------------------------------------------------------------------

    /**
     * Polls the screen classifier until either:
     *  - it returns a non-Loading state (which we hand back to the caller), or
     *  - the timeout fires (we return whatever the last observed state was, or a synthetic
     *    Loading state with the most recent snapshot if we never saw anything).
     *
     * The caller decides what to do with each state.
     */
    private suspend fun waitForChatOrSignal(
        expectedPackage: String,
        timeoutMs: Long,
    ): ScreenState {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastState: ScreenState = ScreenState.Loading("(no_observation)")
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            val state = WaNodeFinder.classifyScreen(root, expectedPackage)
            lastState = state
            // Anything that isn't "still loading inside WhatsApp" is a final signal.
            if (state !is ScreenState.Loading) return state
            delay(300L)
        }
        return lastState
    }

    // ---------------------------------------------------------------------------------------
    // Adaptive timeout
    // ---------------------------------------------------------------------------------------

    private fun recordOpenTime(elapsedMs: Long) {
        synchronized(openTimesLock) {
            recentOpenTimesMs.addLast(elapsedMs)
            while (recentOpenTimesMs.size > 5) recentOpenTimesMs.removeFirst()
        }
    }

    /**
     * The longer of:
     *  - the baseline [Constants.WHATSAPP_OPEN_TIMEOUT_MS] (20 s), and
     *  - the maximum recent open time times 1.5 (so a phone that needs 18 s gets 27 s).
     *
     * Clamped at [Constants.WHATSAPP_OPEN_TIMEOUT_MAX_MS] (30 s) so the loop stays
     * responsive and we never wait long enough to exceed [Constants.OVERALL_SEND_TIMEOUT_MS].
     */
    private fun computeAdaptiveOpenTimeoutMs(): Long {
        val base = Constants.WHATSAPP_OPEN_TIMEOUT_MS
        val ceiling = Constants.WHATSAPP_OPEN_TIMEOUT_MAX_MS
        val recentMax = synchronized(openTimesLock) {
            if (recentOpenTimesMs.isEmpty()) 0L else recentOpenTimesMs.max()
        }
        return ((recentMax * 3L / 2L).coerceAtLeast(base)).coerceAtMost(ceiling)
    }

    /**
     * Used by [com.whatsapp.sender.WhatsAppSenderForegroundService] to surface the
     * current adaptive timeout in the UI / logs.
     */
    fun snapshotAdaptiveOpenTimeoutMs(): Long = computeAdaptiveOpenTimeoutMs()

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun errorCodeFor(state: ScreenState): String = when (state) {
        is ScreenState.Loading -> ErrorCode.SCREEN_LOADING_STUCK
        is ScreenState.WrongPackage -> ErrorCode.SCREEN_WRONG_PACKAGE
        is ScreenState.NoNetwork -> ErrorCode.SCREEN_NO_NETWORK
        is ScreenState.Unknown -> ErrorCode.SCREEN_UNKNOWN
        else -> ErrorCode.SCREEN_UNKNOWN
    }

    private fun snapshotFor(state: ScreenState): String = when (state) {
        is ScreenState.Loading -> state.snapshot
        is ScreenState.WrongPackage -> "[${state.pkg}] ${state.snapshot}"
        is ScreenState.NoNetwork -> state.snapshot
        is ScreenState.Unknown -> state.snapshot
        else -> ""
    }

    /**
     * Polls for the send button for up to ~6 seconds total. After pasting,
     * WhatsApp needs time for the keyboard to finish animating before the send
     * arrow becomes visible in the accessibility tree — on a slow Samsung A-series
     * this can take 1.5–2 s. We poll every 500 ms and click as soon as we see it.
     */
    private suspend fun clickSendWithRetries(@Suppress("UNUSED_PARAMETER") retries: Int): Boolean {
        val pollMs = 500L
        val totalAttempts = 12 // 12 × 500ms = 6 seconds max
        repeat(totalAttempts) {
            val root = rootInActiveWindow
            val send = WaNodeFinder.findSendButton(root)
            if (send != null) {
                val ok = send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return true
                // Click returned false — node detached; wait and retry.
            }
            delay(pollMs)
        }
        return false
    }

    /**
     * Multi-strategy send verification:
     *
     * Strategy 1: The input field text became blank (WhatsApp clears it on send).
     * Strategy 2: The send button morphed back into the voice/record glyph.
     * Strategy 3: The chat now contains a bubble whose text matches our message
     *             prefix AND that prefix is NOT in the input field anymore.
     *
     * Any positive signal returns success.
     */
    private suspend fun verifySent(messageText: String): Boolean {
        val deadline = System.currentTimeMillis() + Constants.SEND_VERIFY_TIMEOUT_MS
        val bubbleNeedle = messageText.trim().take(12).ifBlank { null }

        var iter = 0
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null) {
                val input = WaNodeFinder.findInputField(root)
                val text = input?.text?.toString().orEmpty()
                if (text.isBlank()) return true
                if (WaNodeFinder.findSendButton(root) == null) return true

                if (bubbleNeedle != null && input != null) {
                    val inputText = input.text?.toString().orEmpty()
                    if (!inputText.contains(bubbleNeedle, ignoreCase = true)
                        && WaNodeFinder.containsText(root, bubbleNeedle)) {
                        return true
                    }
                }
            }
            iter++
            delay(if (iter < 15) 200 else 500)
        }
        return false
    }

    companion object {
        @Volatile
        var instance: WhatsAppAccessibilityService? = null
            private set
    }

    private class PendingJob(val job: Job) {
        fun onEvent(@Suppress("UNUSED_PARAMETER") event: AccessibilityEvent) { /* no-op */ }
    }
}
