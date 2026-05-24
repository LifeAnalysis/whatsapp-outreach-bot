package com.whatsapp.sender.automation

import android.view.accessibility.AccessibilityNodeInfo

/**
 * What WhatsApp is currently showing on screen.
 *
 * The classifier ([WaNodeFinder.classifyScreen]) walks the accessibility tree once
 * and returns one of these states. The orchestrator in
 * [com.whatsapp.sender.WhatsAppAccessibilityService] then decides what to do:
 *
 *  - [InputReady]     -> proceed with paste + send
 *  - [NotOnWhatsApp]  -> mark recipient as terminal failure, no recovery, no pause
 *  - [BanWarning]     -> hard-pause the account for the day
 *  - [LoginRequired]  -> hard-pause the account for the day
 *  - [Captcha]        -> hard-pause the account for the day
 *  - [UpdateRequired] -> hard-pause the account for the day
 *  - [NoNetwork]      -> soft-pause briefly and retry; not the account's fault
 *  - [WrongPackage]   -> recovery (back + relaunch); browser intercepted the wa.me URL
 *  - [Loading]        -> recovery (back + relaunch); WhatsApp didn't reach chat in time
 *  - [Unknown]        -> recovery (back + relaunch); capture snapshot for diagnosis
 *
 * Each non-success state carries a `snapshot` (truncated visible screen text) so we
 * can store it in `send_logs.error_message` and figure out next week what was
 * actually happening on the phone.
 */
sealed class ScreenState {
    data class InputReady(val node: AccessibilityNodeInfo) : ScreenState()
    data class NotOnWhatsApp(val snapshot: String) : ScreenState()
    data class BanWarning(val keyword: String, val snapshot: String) : ScreenState()
    data class LoginRequired(val snapshot: String) : ScreenState()
    data class Captcha(val snapshot: String) : ScreenState()
    data class UpdateRequired(val snapshot: String) : ScreenState()
    data class NoNetwork(val snapshot: String) : ScreenState()
    data class WrongPackage(val pkg: String, val snapshot: String) : ScreenState()
    data class Loading(val snapshot: String) : ScreenState()
    data class Unknown(val snapshot: String) : ScreenState()
}
