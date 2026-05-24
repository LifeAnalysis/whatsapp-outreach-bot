package com.whatsapp.sender.automation

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * 02.05.26 replacement for char-by-char typing.
 *
 * Puts the message on the system clipboard, focuses the WhatsApp input field, fires
 * `ACTION_PASTE`, and waits a short jittered pause so the send button has time to switch
 * from the voice-record glyph to the plane glyph before we click it.
 *
 * Paste is far faster than typing and much less fingerprintable as automation, which is
 * why WhatsApp itself never fights it on the a11y channel.
 */
object PasteSender {

    /**
     * @return true if the clipboard was set and `ACTION_PASTE` succeeded on the input.
     */
    suspend fun pasteAndSettle(
        service: AccessibilityService,
        root: AccessibilityNodeInfo?,
        message: String,
    ): Boolean {
        val input = WaNodeFinder.findInputField(root) ?: return false

        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("wa_msg", message))

        // Some OEM skins need the text already available before ACTION_PASTE is serviced.
        delay(120)

        val focused = input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        // Fallback: some builds require us to explicitly set selection before PASTE is honored.
        if (!focused) {
            input.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        val pasted = input.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (!pasted) {
            // Ultimate fallback: write the whole string in one shot via ACTION_SET_TEXT.
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    message,
                )
            }
            val setOk = input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!setOk) return false
        }

        // Human-like pause between paste and send tap (300-800ms).
        delay(Random.nextLong(300L, 801L))
        return true
    }
}
