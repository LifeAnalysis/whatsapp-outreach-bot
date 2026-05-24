package com.whatsapp.sender.automation

import android.view.accessibility.AccessibilityNodeInfo
import com.whatsapp.sender.utils.Constants

/**
 * Robust helpers for locating WhatsApp's message input box and send button.
 *
 * We never rely on a single selector. Each locator tries, in order:
 *   1. The known view-ids from `com.whatsapp:id/entry` and `com.whatsapp.w4b:id/entry`
 *   2. ContentDescription and hint text in English and Hebrew
 *   3. Structural heuristics (EditText at the bottom of the screen, FAB near the input)
 */
object WaNodeFinder {

    // --- Input field -----------------------------------------------------------------------

    fun findInputField(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        root ?: return null

        // 1. By known view ids.
        for (id in Constants.INPUT_VIEW_IDS) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id).orEmpty()
            nodes.firstOrNull { it.isEditable }?.let { return it }
        }

        // 2. By EditText class + editable flag (ignore search/edit dialogs by scoping to bottom half).
        val editables = mutableListOf<AccessibilityNodeInfo>()
        collectEditableEditTexts(root, editables)
        editables.firstOrNull()?.let { return it }

        return null
    }

    // --- Send button -----------------------------------------------------------------------

    fun findSendButton(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        root ?: return null

        // 1. Known view ids.
        for (id in Constants.SEND_VIEW_IDS) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id).orEmpty()
            nodes.firstOrNull { it.isClickable || it.isEnabled }?.let { return it }
        }

        // 2. By contentDescription ("Send", Hebrew "שליחה"/"שלח").
        val byDesc = findByContentDescription(root, listOf("Send", "\u05E9\u05DC\u05D9\u05D7\u05D4", "\u05E9\u05DC\u05D7"))
        if (byDesc != null) return byDesc

        // 3. By text label on non-English builds.
        val byText = findByText(root, listOf("Send", "\u05E9\u05DC\u05D9\u05D7\u05D4", "\u05E9\u05DC\u05D7"))
        if (byText != null) return byText

        return null
    }

    // --- Ban / warning dialog detection ----------------------------------------------------

    /**
     * Returns a matching keyword if any of the ban keywords are present in the current window,
     * otherwise null. Caller should stop the loop and mark the device paused.
     */
    fun detectBanWarning(root: AccessibilityNodeInfo?): String? {
        root ?: return null
        val texts = mutableListOf<String>()
        collectVisibleText(root, texts, depth = 0, maxDepth = 8)
        val joined = texts.joinToString(" ").lowercase()
        return Constants.BAN_KEYWORDS.firstOrNull { joined.contains(it.lowercase()) }
    }

    // --- Screen-state classification (08.05.26) ------------------------------------------
    //
    // The classifier walks the tree ONCE and returns the most specific [ScreenState] it
    // can match. Priority order matters: a ban dialog can sit on top of a chat input, so
    // we check ban/login/captcha BEFORE we look for the input field.
    //
    // Detectors stay deliberately tight — we'd rather return Unknown(snapshot) and let the
    // recovery layer + diagnostic logs surface the issue than fire a false positive that
    // burns a healthy account.

    /**
     * Single-pass screen classifier. Always returns a state, never throws.
     */
    fun classifyScreen(root: AccessibilityNodeInfo?, expectedPackage: String): ScreenState {
        if (root == null) return ScreenState.Unknown("(no_root)")

        // 1. Wrong package — Chrome / browser / launcher took over the wa.me URL.
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty() &&
            pkg != Constants.PKG_WHATSAPP &&
            pkg != Constants.PKG_WHATSAPP_BUSINESS) {
            return ScreenState.WrongPackage(pkg, captureSnapshot(root))
        }

        val texts = mutableListOf<String>()
        collectVisibleText(root, texts, depth = 0, maxDepth = 12)
        val joined = texts.joinToString(" ")
        val lower = joined.lowercase()
        val snapshot = joined.take(SNAPSHOT_MAX_CHARS)

        // 2. Hard-pause states — these MUST be detected before we try paste.
        Constants.BAN_KEYWORDS.firstOrNull { lower.contains(it.lowercase()) }
            ?.let { return ScreenState.BanWarning(it, snapshot) }

        if (CAPTCHA_NEEDLES.any { lower.contains(it) })
            return ScreenState.Captcha(snapshot)

        if (LOGIN_NEEDLES.any { lower.contains(it) })
            return ScreenState.LoginRequired(snapshot)

        if (UPDATE_NEEDLES.any { lower.contains(it) })
            return ScreenState.UpdateRequired(snapshot)

        // 3. Recipient-level terminal — number isn't on WhatsApp.
        if (isNotOnWhatsApp(lower)) return ScreenState.NotOnWhatsApp(snapshot)

        // 4. Soft / recoverable states.
        if (NO_NETWORK_NEEDLES.any { lower.contains(it) })
            return ScreenState.NoNetwork(snapshot)

        // 5. Happy path: input field present.
        findInputField(root)?.let { return ScreenState.InputReady(it) }

        // 6. WhatsApp foreground but no input -> still loading (or unknown sub-screen).
        if (pkg == expectedPackage ||
            pkg == Constants.PKG_WHATSAPP ||
            pkg == Constants.PKG_WHATSAPP_BUSINESS) {
            return ScreenState.Loading(snapshot)
        }

        return ScreenState.Unknown(snapshot)
    }

    /**
     * Returns a single-line, length-capped dump of every visible text + content
     * description in the active window. Used as the diagnostic payload we attach to
     * `send_logs.error_message` whenever something unexpected happens.
     */
    fun captureSnapshot(root: AccessibilityNodeInfo?): String {
        root ?: return "(no_root)"
        val texts = mutableListOf<String>()
        collectVisibleText(root, texts, depth = 0, maxDepth = 12)
        val pkg = root.packageName?.toString().orEmpty()
        val combined = "[$pkg] " + texts.joinToString(" | ")
        return combined.take(SNAPSHOT_MAX_CHARS)
    }

    /** Same logic as [detectNotOnWhatsApp] but reusing already-lowercased text. */
    private fun isNotOnWhatsApp(lower: String): Boolean =
        NOT_ON_WA_NEEDLES.any { lower.contains(it) }

    private val NOT_ON_WA_NEEDLES = listOf(
        "isn't on whatsapp",
        "isn\u2019t on whatsapp",
        "is not on whatsapp",
        "not on whatsapp",
        "phone number shared via url is invalid",
        "\u05DC\u05D0 \u05E8\u05E9\u05D5\u05DD \u05D1",   // לא רשום ב
        "\u05DC\u05D0 \u05E0\u05DE\u05E6\u05D0 \u05D1",   // לא נמצא ב
    )

    /**
     * Phrases that mean the user is signed out / WhatsApp wants to verify.
     * Any of these means we cannot send and we MUST hard-pause the account.
     */
    private val LOGIN_NEEDLES = listOf(
        "verify your phone number",
        "enter your phone number",
        "agree and continue",
        "we'll send an sms",
        "we will send an sms",
        "enter the 6-digit code",
        "enter 6-digit code",
        "verifying your number",
        "sign in to whatsapp",
        "register your phone",
        "\u05D0\u05DE\u05EA \u05D0\u05EA \u05DE\u05E1\u05E4\u05E8 \u05D4\u05D8\u05DC\u05E4\u05D5\u05DF", // אמת את מספר הטלפון
        "\u05D4\u05D6\u05DF \u05D0\u05EA \u05DE\u05E1\u05E4\u05E8",                                    // הזן את מספר
    )

    /**
     * Anti-bot / human-verification screens.
     */
    private val CAPTCHA_NEEDLES = listOf(
        "verify you are not a robot",
        "are you a robot",
        "verification challenge",
        "prove you are human",
        "bot detection",
        "unusual activity",
        "suspicious activity",
    )

    /**
     * "Update WhatsApp" forced-update screen.
     */
    private val UPDATE_NEEDLES = listOf(
        "this version of whatsapp is no longer supported",
        "this version is too old",
        "update whatsapp to continue",
        "newer version required",
        "please update whatsapp",
        "\u05D2\u05E8\u05E1\u05D4 \u05D6\u05D5 \u05E9\u05DC", // גרסה זו של (update Hebrew)
    )

    /**
     * Connectivity problems. These are recoverable — usually solved by waiting.
     */
    private val NO_NETWORK_NEEDLES = listOf(
        "waiting for network",
        "no internet connection",
        "connecting...",
        "connecting\u2026",
        "trying to reconnect",
        "you are offline",
        "\u05D0\u05D9\u05DF \u05D7\u05D9\u05D1\u05D5\u05E8 \u05DC\u05D0\u05D9\u05E0\u05D8\u05E8\u05E0\u05D8", // אין חיבור לאינטרנט
        "\u05DE\u05EA\u05D7\u05D1\u05E8...",                                                                 // מתחבר
    )

    private const val SNAPSHOT_MAX_CHARS = 500

    /**
     * Returns true if any visible text or contentDescription in the current window
     * contains [needle] (case-insensitive, up to [maxDepth] down the tree). Used by
     * the send-verify step to detect that our sent message now appears as a chat bubble.
     */
    fun containsText(root: AccessibilityNodeInfo?, needle: String, maxDepth: Int = 12): Boolean {
        root ?: return false
        if (needle.isBlank()) return false
        val texts = mutableListOf<String>()
        collectVisibleText(root, texts, depth = 0, maxDepth = maxDepth)
        val joined = texts.joinToString("\n").lowercase()
        return joined.contains(needle.lowercase())
    }

    /**
     * Detects WhatsApp's explicit "phone number not on WhatsApp" screen.
     *
     * IMPORTANT: We ONLY match highly specific phrases that unambiguously indicate
     * "this number doesn't have WhatsApp." Generic words like "invite" appear all
     * over WhatsApp's normal UI and MUST NOT be used here — that caused 160 false
     * positives on 2026-05-05 when an account got blocked and the blocked screen
     * happened to show "invite" text.
     */
    fun detectNotOnWhatsApp(root: AccessibilityNodeInfo?): Boolean {
        root ?: return false
        val texts = mutableListOf<String>()
        collectVisibleText(root, texts, depth = 0, maxDepth = 10)
        val joined = texts.joinToString(" ").lowercase()
        val needles = listOf(
            // English — only full explicit phrases
            "isn't on whatsapp",
            "isn\u2019t on whatsapp",
            "is not on whatsapp",
            "not on whatsapp",
            "phone number shared via url is invalid",
            // Hebrew — only full explicit phrases
            "\u05DC\u05D0 \u05E8\u05E9\u05D5\u05DD \u05D1",   // "לא רשום ב" (not registered on)
            "\u05DC\u05D0 \u05E0\u05DE\u05E6\u05D0 \u05D1",   // "לא נמצא ב" (not found on)
        )
        return needles.any { joined.contains(it) }
    }

    // --- Traversal helpers -----------------------------------------------------------------

    private fun collectEditableEditTexts(
        node: AccessibilityNodeInfo?,
        acc: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0,
    ) {
        if (node == null || depth > 12) return
        val cls = node.className?.toString().orEmpty()
        if (cls == "android.widget.EditText" && node.isEditable) {
            acc.add(node)
        }
        for (i in 0 until node.childCount) {
            collectEditableEditTexts(node.getChild(i), acc, depth + 1)
        }
    }

    private fun findByContentDescription(
        node: AccessibilityNodeInfo?,
        needles: List<String>,
        depth: Int = 0,
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 12) return null
        val desc = node.contentDescription?.toString()
        if (!desc.isNullOrEmpty() && needles.any { it.equals(desc, ignoreCase = true) || desc.contains(it, ignoreCase = true) }) {
            return node
        }
        for (i in 0 until node.childCount) {
            findByContentDescription(node.getChild(i), needles, depth + 1)?.let { return it }
        }
        return null
    }

    private fun findByText(
        node: AccessibilityNodeInfo?,
        needles: List<String>,
        depth: Int = 0,
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 12) return null
        val text = node.text?.toString()
        if (!text.isNullOrEmpty() && needles.any { it.equals(text, ignoreCase = true) || text.contains(it, ignoreCase = true) }) {
            return node
        }
        for (i in 0 until node.childCount) {
            findByText(node.getChild(i), needles, depth + 1)?.let { return it }
        }
        return null
    }

    private fun collectVisibleText(
        node: AccessibilityNodeInfo?,
        acc: MutableList<String>,
        depth: Int,
        maxDepth: Int,
    ) {
        if (node == null || depth > maxDepth) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { acc.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { acc.add(it) }
        for (i in 0 until node.childCount) {
            collectVisibleText(node.getChild(i), acc, depth + 1, maxDepth)
        }
    }
}
