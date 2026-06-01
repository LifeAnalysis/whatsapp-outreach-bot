package com.whatsapp.sender

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.whatsapp.sender.automation.SchedulePolicy
import com.whatsapp.sender.automation.WaAccount
import com.whatsapp.sender.automation.WaLauncher
import com.whatsapp.sender.data.SupabaseRepository
import com.whatsapp.sender.data.models.DeviceSettings
import com.whatsapp.sender.data.models.DeviceSettingsPatch
import com.whatsapp.sender.data.models.ErrorCode
import com.whatsapp.sender.data.models.LogAction
import com.whatsapp.sender.data.wire
import com.whatsapp.sender.utils.Constants
import com.whatsapp.sender.utils.TimeUtils
import com.whatsapp.sender.utils.WaLog
import com.whatsapp.sender.utils.WhatsAppUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime

/**
 * 03.05.26 overhauled foreground service.
 *
 * Core invariants (none of these can be violated by any code path):
 *  1. Quota source of truth is `send_logs`, not `device_settings`. Before every send we
 *     ask Supabase "how many `sent` rows do I have for this account since today's 10:00?"
 *     If that number >= 40 we stop for that account, full stop.
 *  2. Every claimed recipient lands in a TERMINAL state (`sent` or `failed`) within at
 *     most ~30 seconds. The `claim_next_recipient` RPC auto-releases anything stuck in
 *     `processing` for >2 min, so even a crash can't permanently lock a number.
 *  3. One attempt per claim. No per-recipient retries that could pile up multiple log
 *     entries for the same phone.
 *  4. 60-90 s between messages. 80-90 min between rounds.
 *  5. If both accounts hit their cap OR business isn't installed + regular is capped,
 *     we sleep until the next Sun-Thu 10:00.
 */
class WhatsAppSenderForegroundService : Service() {

    enum class State {
        IDLE,
        WEEKEND_PAUSE,
        WAITING_WORKDAY,
        IN_ROUND,
        ROUND_PAUSE,
        DAY_DONE,
        PAUSED_BY_WARNING,
        ERROR,
    }

    data class UiStatus(
        val state: State = State.IDLE,
        val message: String = "",
        val activeAccount: WaAccount? = null,
        val sentRegular: Int = 0,
        val sentBusiness: Int = 0,
        val dailyLimit: Int = DeviceSettings.MAX_DAILY_LIMIT_PER_ACCOUNT,
        val nextActionAtEpochMs: Long? = null,
        val lastPhone: String? = null,
        val consecutiveFailures: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Bypasses the day/hour gate for exactly one send. Set by ACTION_FORCE_START. */
    @Volatile
    private var forceStartOnce: Boolean = false

    override fun onCreate() {
        super.onCreate()
        SenderNotifications.ensureChannels(this)
        startAsForeground(getString(R.string.status_idle))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        WaLog.svc("onStartCommand action=${intent?.action ?: "<null>"} flags=$flags startId=$startId")
        when (intent?.action) {
            Constants.ACTION_STOP -> stopLoop()
            Constants.ACTION_FORCE_START -> {
                forceStartOnce = true
                ensureLoopStarted()
            }
            Constants.ACTION_START, null -> ensureLoopStarted()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        WaLog.svc("onDestroy")
        releaseWakeLock()
        scope.cancel()
        _status.value = UiStatus(state = State.IDLE)
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "WhatsAppSenderPro:Loop",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) { /* best effort */ }
        wakeLock = null
    }

    private fun startAsForeground(text: String) {
        val notif = SenderNotifications.senderNotification(
            this,
            getString(R.string.notif_title_running),
            text,
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    Constants.NOTIF_ID_SENDER,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(Constants.NOTIF_ID_SENDER, notif)
            }
        } catch (_: Throwable) {
            startForeground(Constants.NOTIF_ID_SENDER, notif)
        }
    }

    private fun updateNotification(text: String) {
        val notif = SenderNotifications.senderNotification(
            this,
            getString(R.string.notif_title_running),
            text,
        )
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.notify(Constants.NOTIF_ID_SENDER, notif)
    }

    // ---------------------------------------------------------------------------------------
    // Loop
    // ---------------------------------------------------------------------------------------

    private fun ensureLoopStarted() {
        if (loopJob?.isActive == true) return
        acquireWakeLock()
        loopJob = scope.launch {
            // 09.05.26: dispatch on dry-run flag. Dry-run uses a completely separate
            // pipeline that reads from `dry_run_recipients` and writes to `dry_run_logs`,
            // never touching production tables. The flag is read once per loop start so
            // toggling it requires the user to Stop + Start.
            val app = application as SenderApp
            if (app.secureConfig.dryRunMode) runDryRunLoop() else runMainLoop()
        }
    }

    private fun stopLoop() {
        loopJob?.cancel()
        loopJob = null
        releaseWakeLock()
        _status.value = _status.value.copy(
            state = State.IDLE,
            message = getString(R.string.status_idle),
            nextActionAtEpochMs = null,
            activeAccount = null,
        )
        updateNotification(getString(R.string.notif_title_idle))
        stopSelf()
    }

    private suspend fun runMainLoop() {
        val app = application as SenderApp
        val repo = app.requireRepository()
        val deviceId = app.deviceId
        val secureConfig = app.secureConfig
        // Per-account consecutive failures (soft-pause breaker uses this).
        val consecutiveFailures = mutableMapOf<WaAccount, Int>()
        val accountPausedForDay = mutableSetOf<WaAccount>()
        // 08.05.26: accounts on a temporary cooldown. Cleared at day-start.
        val accountSoftPausedUntil = mutableMapOf<WaAccount, Instant>()
        // 08.05.26: accounts that just came off soft-pause and are on probation —
        // one more failure promotes them to a full day-pause.
        val accountOnProbation = mutableSetOf<WaAccount>()
        var msgsInCurrentRound = 0
        var roundsDoneToday = 0
        var lastActiveDate: String? = null

        // 16.05.26 — restore persisted pause state. Day pauses survive a Samsung
        // service-kill so we don't hammer a known-bad account again after restart.
        val todayAtBoot = SchedulePolicy.todayIso()
        for (acc in WaAccount.entries) {
            val savedDate = secureConfig.getDayPauseDate(acc.wire())
            if (savedDate == todayAtBoot) {
                accountPausedForDay.add(acc)
                WaLog.state("restored day-pause acc=${acc.wire()} date=$savedDate")
            } else if (savedDate != null) {
                // Stale entry — different day, clear it so we don't carry it forever.
                secureConfig.clearDayPause(acc.wire())
                WaLog.state("cleared stale day-pause acc=${acc.wire()} date=$savedDate")
            }
            val softUntilMs = secureConfig.getSoftPauseUntilMs(acc.wire())
            if (softUntilMs > 0L && softUntilMs > System.currentTimeMillis()) {
                accountSoftPausedUntil[acc] = Instant.ofEpochMilli(softUntilMs)
                WaLog.state("restored soft-pause acc=${acc.wire()} until=$softUntilMs")
            } else if (softUntilMs > 0L) {
                secureConfig.clearSoftPause(acc.wire())
            }
        }
        WaLog.svc("runMainLoop start deviceId=$deviceId day=$todayAtBoot")

        while (scope.isActive) {
            try {
                val settings = repo.getOrCreateDeviceSettings(deviceId)

                if (settings.isPaused) {
                    setStatus(State.PAUSED_BY_WARNING, getString(R.string.status_paused))
                    delay(60_000)
                    continue
                }

                // ---- Day / hour gate ------------------------------------------------
                val bypass = forceStartOnce
                if (!SchedulePolicy.canSendNow(settings) && !bypass) {
                    val next = SchedulePolicy.nextActiveMoment(settings)
                    val dow = ZonedDateTime.now(SchedulePolicy.zone()).dayOfWeek
                    val state =
                        if (!SchedulePolicy.isActiveDay(dow)) State.WEEKEND_PAUSE
                        else State.WAITING_WORKDAY
                    val label =
                        if (state == State.WEEKEND_PAUSE) getString(R.string.status_weekend_pause)
                        else getString(R.string.status_waiting_workday)
                    setStatus(state, label, nextAt = next.toInstant().toEpochMilli())
                    sleepUntil(next.toInstant())
                    continue
                }

                // ---- Daily reset: clear round/pause state when a new day starts ------
                val todayStr = SchedulePolicy.todayIso()
                if (lastActiveDate != null && lastActiveDate != todayStr) {
                    accountPausedForDay.clear()
                    accountSoftPausedUntil.clear()
                    accountOnProbation.clear()
                    consecutiveFailures.clear()
                    msgsInCurrentRound = 0
                    roundsDoneToday = 0
                    // 16.05.26: drop the persisted pause state too, so a fresh
                    // workday starts clean on disk and not just in memory.
                    for (acc in WaAccount.entries) {
                        secureConfig.clearDayPause(acc.wire())
                        secureConfig.clearSoftPause(acc.wire())
                    }
                    WaLog.state("daily reset prev=$lastActiveDate -> today=$todayStr")
                }
                lastActiveDate = todayStr

                // ---- Auto-requeue technical failures from earlier today --------------
                runCatching {
                    val n = repo.requeueRecentTechnicalFailures()
                    if (n > 0) {
                        repo.insertLog(
                            deviceId = deviceId,
                            action = LogAction.REQUEUE_TECHNICAL,
                            errorMessage = "requeued=$n",
                        )
                    }
                }

                // ---- Lift expired soft pauses ----------------------------------------
                val now = Instant.now()
                accountSoftPausedUntil.entries
                    .filter { (_, until) -> now.isAfter(until) }
                    .forEach { (acc, _) ->
                        accountSoftPausedUntil.remove(acc)
                        accountOnProbation.add(acc)
                        secureConfig.clearSoftPause(acc.wire())
                        WaLog.limit("SOFT_PAUSE_EXPIRED acc=${acc.wire()} -> probation")
                        runCatching {
                            repo.insertLog(
                                deviceId = deviceId,
                                action = LogAction.ACCOUNT_RESUMED,
                                account = acc,
                                errorMessage = "soft_pause_expired",
                            )
                        }
                    }

                // ---- Authoritative counts from send_logs (source of truth) ----------
                val sentRegular = repo.countSentTodayByAccount(deviceId, WaAccount.REGULAR)
                val sentBusiness = repo.countSentTodayByAccount(deviceId, WaAccount.BUSINESS)
                refreshCountersInStatus(sentRegular, sentBusiness, settings.dailyLimitPerAccount)

                // ---- Shadow-block detector (13.05.26) -------------------------------
                // For each enabled account that isn't already in a hard day-pause,
                // look at the last SHADOW_BLOCK_WINDOW_MINUTES of activity. If the
                // not_on_whatsapp rate has crossed the threshold over a meaningful
                // sample, day-pause that account only — the OTHER account on this
                // device keeps sending. This is the missing escalation from the
                // existing 5-consec-failure soft pause: that lifts after 30 min and
                // lets the loop hammer the same dead account again. The detector
                // catches the macro pattern instead and pulls the plug cleanly.
                for (acc in listOf(WaAccount.REGULAR, WaAccount.BUSINESS)) {
                    if (acc in accountPausedForDay) continue
                    val enabled = when (acc) {
                        WaAccount.REGULAR -> settings.accountRegularEnabled
                        WaAccount.BUSINESS -> settings.accountBusinessEnabled
                    }
                    if (!enabled) continue
                    val (attempts, notOnWa) = runCatching {
                        repo.recentAccountFailureStats(
                            deviceId,
                            acc,
                            Constants.SHADOW_BLOCK_WINDOW_MINUTES,
                        )
                    }.getOrDefault(0 to 0)
                    if (attempts >= Constants.SHADOW_BLOCK_MIN_ATTEMPTS) {
                        val ratio = notOnWa.toDouble() / attempts.toDouble()
                        if (ratio >= Constants.SHADOW_BLOCK_NOT_ON_WA_RATIO) {
                            accountPausedForDay.add(acc)
                            accountOnProbation.remove(acc)
                            consecutiveFailures.remove(acc)
                            accountSoftPausedUntil.remove(acc)
                            secureConfig.setDayPauseDate(acc.wire(), todayStr)
                            secureConfig.clearSoftPause(acc.wire())
                            WaLog.limit("SHADOW_BLOCK acc=${acc.wire()} ratio=${"%.2f".format(ratio)} ${notOnWa}/${attempts}")
                            runCatching {
                                repo.insertLog(
                                    deviceId = deviceId,
                                    action = LogAction.PAUSED,
                                    errorCode = ErrorCode.SHADOW_BLOCKED,
                                    errorMessage = "not_on_wa=$notOnWa/$attempts " +
                                        "ratio=${"%.2f".format(ratio)} " +
                                        "window_min=${Constants.SHADOW_BLOCK_WINDOW_MINUTES}",
                                    account = acc,
                                )
                            }
                            setStatus(
                                State.PAUSED_BY_WARNING,
                                "${acc.wire()} shadow-blocked — paused for the day " +
                                    "($notOnWa/$attempts not_on_whatsapp in last " +
                                    "${Constants.SHADOW_BLOCK_WINDOW_MINUTES} min)",
                                account = acc,
                            )
                        }
                    }
                }

                // ---- Pick account under HARD caps + pause states --------------------
                var account = SchedulePolicy.pickAccount(settings, sentRegular, sentBusiness)

                // Skip an account that's day-paused or currently in a soft cooldown.
                if (account != null && (account in accountPausedForDay ||
                                        account in accountSoftPausedUntil)) {
                    val other = if (account == WaAccount.REGULAR) WaAccount.BUSINESS else WaAccount.REGULAR
                    val otherCap = SchedulePolicy.effectiveDailyLimitPerAccount(settings)
                    val otherSent = if (other == WaAccount.REGULAR) sentRegular else sentBusiness
                    val otherEnabled = when (other) {
                        WaAccount.REGULAR -> settings.accountRegularEnabled
                        WaAccount.BUSINESS -> settings.accountBusinessEnabled
                    }
                    account = if (otherEnabled &&
                                  otherSent < otherCap &&
                                  other !in accountPausedForDay &&
                                  other !in accountSoftPausedUntil) other else null
                }

                // If business is chosen but not installed on this phone, permanently
                // disable it for this device and re-pick. Never silently send from
                // the other account without updating state.
                if (account == WaAccount.BUSINESS &&
                    !WhatsAppUtils.isInstalled(this, Constants.PKG_WHATSAPP_BUSINESS)) {
                    repo.patchDeviceSettings(
                        deviceId,
                        DeviceSettingsPatch(accountBusinessEnabled = false),
                    )
                    account = null
                }
                if (account == WaAccount.REGULAR &&
                    !WhatsAppUtils.isInstalled(this, Constants.PKG_WHATSAPP)) {
                    repo.patchDeviceSettings(
                        deviceId,
                        DeviceSettingsPatch(accountRegularEnabled = false),
                    )
                    account = null
                }

                if (account == null) {
                    // No account is currently usable. If a soft-pause is still in
                    // effect for either account, sleep until that wake-time so we
                    // can resume the same workday. Otherwise the day is done.
                    val nextSoftWake = accountSoftPausedUntil.values.minOrNull()
                    if (nextSoftWake != null && nextSoftWake.isAfter(Instant.now())) {
                        setStatus(
                            State.PAUSED_BY_WARNING,
                            "Both accounts on cooldown. Resuming at ${nextSoftWake}",
                            nextAt = nextSoftWake.toEpochMilli(),
                        )
                        sleepUntil(nextSoftWake)
                        continue
                    }
                    val target = SchedulePolicy.nextWorkdayStartAfter(settings)
                    setStatus(
                        State.DAY_DONE,
                        getString(R.string.status_day_done),
                        nextAt = target.toInstant().toEpochMilli(),
                    )
                    runCatching { repo.insertLog(deviceId, LogAction.DAY_COMPLETE) }
                    sleepUntil(target.toInstant())
                    continue
                }

                // One-shot force-start consumed now that we have an account selected.
                if (bypass) forceStartOnce = false

                // ---- Do exactly one send attempt ------------------------------------
                WaLog.send("tick acc=${account.wire()} sentR=$sentRegular sentB=$sentBusiness msgsInRound=$msgsInCurrentRound")
                val replyOutcome = sendOneOutboundReply(repo, deviceId, settings, account)
                val outcome = if (replyOutcome == SendOutcome.NothingToClaim) {
                    sendOne(repo, deviceId, settings, account)
                } else {
                    replyOutcome
                }
                WaLog.send("outcome acc=${account.wire()} -> ${outcome.javaClass.simpleName}")

                // Update per-account consecutive failure count.
                val curFailures = consecutiveFailures.getOrDefault(account, 0)
                val newFailures = when (outcome) {
                    SendOutcome.Success -> 0
                    is SendOutcome.Failure -> curFailures + 1
                    is SendOutcome.HardPauseRequired -> 0   // hard pause handled below
                    SendOutcome.NothingToClaim, SendOutcome.SkipTick -> curFailures
                }
                consecutiveFailures[account] = newFailures
                _status.value = _status.value.copy(consecutiveFailures = newFailures)

                // -- HARD PAUSE: ban / login / captcha / update ----------------------
                if (outcome is SendOutcome.HardPauseRequired) {
                    accountPausedForDay.add(account)
                    accountOnProbation.remove(account)
                    consecutiveFailures.remove(account)
                    secureConfig.setDayPauseDate(account.wire(), todayStr)
                    secureConfig.clearSoftPause(account.wire())
                    WaLog.limit("HARD_PAUSE acc=${account.wire()} reason=${outcome.errorCode}")
                    runCatching {
                        repo.insertLog(
                            deviceId = deviceId,
                            action = LogAction.PAUSED,
                            errorCode = outcome.errorCode,
                            errorMessage = "hard_pause_${outcome.errorCode}",
                            account = account,
                        )
                    }
                    setStatus(
                        State.PAUSED_BY_WARNING,
                        "${account.wire()} hard-paused: ${outcome.errorCode}",
                        account = account,
                    )
                    delay(5_000)
                    continue
                }

                // -- SOFT PAUSE BREAKER: 5 consecutive recoverable failures ---------
                if (newFailures >= 5) {
                    val lastErr = (outcome as? SendOutcome.Failure)?.errorCode ?: "unknown"

                    if (account in accountOnProbation) {
                        // Account already failed once after coming off cooldown — promote
                        // to a full day-pause so we stop hammering it.
                        accountPausedForDay.add(account)
                        accountOnProbation.remove(account)
                        consecutiveFailures.remove(account)
                        secureConfig.setDayPauseDate(account.wire(), todayStr)
                        secureConfig.clearSoftPause(account.wire())
                        WaLog.limit("HARD_PAUSE_AFTER_PROBATION acc=${account.wire()} reason=$lastErr")
                        runCatching {
                            repo.insertLog(
                                deviceId = deviceId,
                                action = LogAction.PAUSED,
                                errorCode = lastErr,
                                errorMessage = "promoted_to_hard_pause_after_probation",
                                account = account,
                            )
                        }
                        setStatus(
                            State.PAUSED_BY_WARNING,
                            "${account.wire()} day-paused after probation",
                            account = account,
                        )
                    } else {
                        // First soft pause for this account today.
                        val until = Instant.now().plusMillis(Constants.ACCOUNT_SOFT_PAUSE_COOLDOWN_MS)
                        accountSoftPausedUntil[account] = until
                        consecutiveFailures.remove(account)
                        secureConfig.setSoftPauseUntilMs(account.wire(), until.toEpochMilli())
                        WaLog.limit("SOFT_PAUSE acc=${account.wire()} until=$until reason=$lastErr")
                        runCatching {
                            repo.insertLog(
                                deviceId = deviceId,
                                action = LogAction.PAUSED,
                                errorCode = lastErr,
                                errorMessage = "soft_pause_until=${until}",
                                account = account,
                            )
                        }
                        setStatus(
                            State.PAUSED_BY_WARNING,
                            "${account.wire()} soft-paused for ${Constants.ACCOUNT_SOFT_PAUSE_COOLDOWN_MS / 60_000}m",
                            nextAt = until.toEpochMilli(),
                            account = account,
                        )
                    }
                    delay(3_000)
                    continue
                }

                // -- Success path: clear probation if applicable -------------------
                if (outcome is SendOutcome.Success) {
                    accountOnProbation.remove(account)
                }

                when (outcome) {
                    SendOutcome.NothingToClaim -> {
                        setStatus(
                            State.IN_ROUND,
                            "No pending recipients. Rechecking in 60s",
                            account = account,
                        )
                        delay(60_000)
                    }
                    SendOutcome.SkipTick -> {
                        delay(15_000)
                    }
                    SendOutcome.Success, is SendOutcome.Failure -> {
                        val isSuccess = outcome is SendOutcome.Success
                        val newSentRegular = if (account == WaAccount.REGULAR) sentRegular + (if (isSuccess) 1 else 0) else sentRegular
                        val newSentBusiness = if (account == WaAccount.BUSINESS) sentBusiness + (if (isSuccess) 1 else 0) else sentBusiness
                        refreshCountersInStatus(
                            newSentRegular,
                            newSentBusiness,
                            settings.dailyLimitPerAccount,
                        )

                        // --- ROUND ENFORCEMENT ---
                        // Count successful sends as progress within the current round.
                        // After 10 successful sends in this round, pause 80-90 min.
                        if (isSuccess) {
                            msgsInCurrentRound++
                        }
                        val perRound = SchedulePolicy.effectiveMessagesPerRound(settings)
                        if (msgsInCurrentRound >= perRound) {
                            msgsInCurrentRound = 0
                            roundsDoneToday++
                            runCatching {
                                repo.insertLog(
                                    deviceId = deviceId,
                                    action = LogAction.ROUND_COMPLETE,
                                    errorMessage = "round_$roundsDoneToday",
                                    account = account,
                                )
                            }
                            val pauseMs = SchedulePolicy.randomRoundPauseMs(settings)
                            val wakeAt = Instant.now().plusMillis(pauseMs)
                            setStatus(
                                State.ROUND_PAUSE,
                                "Round $roundsDoneToday done. Pausing ${pauseMs / 60_000} min",
                                nextAt = wakeAt.toEpochMilli(),
                                account = account,
                            )
                            sleepUntil(wakeAt)
                        } else {
                            // Normal inter-message delay (60-90s)
                            val delayMs = SchedulePolicy.randomIntraMessageDelayMs(settings)
                            val wakeAt = Instant.now().plusMillis(delayMs)
                            setStatus(
                                State.IN_ROUND,
                                "Msg $msgsInCurrentRound/$perRound • next in ${TimeUtils.formatDuration(delayMs)}",
                                nextAt = wakeAt.toEpochMilli(),
                                account = account,
                            )
                            sleepUntil(wakeAt)
                        }
                    }
                    is SendOutcome.HardPauseRequired -> { /* handled above */ }
                }
            } catch (t: Throwable) {
                WaLog.err("svc", "main loop tick threw — backing off 15s", t)
                setStatus(State.ERROR, t.message ?: "error")
                try {
                    val appRef = application as SenderApp
                    appRef.requireRepository().insertLog(
                        deviceId = appRef.deviceId,
                        action = LogAction.FAILED,
                        errorMessage = t.message ?: t::class.simpleName,
                        errorCode = ErrorCode.UNEXPECTED_EXCEPTION,
                    )
                } catch (_: Throwable) { /* best effort */ }
                delay(15_000)
            }
        }
        WaLog.svc("runMainLoop exited (scope inactive)")
    }

    // =======================================================================================
    // DRY-RUN LOOP (09.05.26)
    // =======================================================================================
    //
    // Completely separate from runMainLoop so production code paths can never accidentally
    // be reached via dry-run state. Reads from `dry_run_recipients`, writes to `dry_run_logs`,
    // skips: workday gate, quotas, round breaks, soft/hard pause logic.
    //
    // Keeps: copy/paste pipeline, screen classifier, recovery layer, adaptive timeout,
    //        60-90 s inter-message delay (so the test FEELS like a real run).
    //
    // The accessibility service is told `dryRun=true` on the Job so it stops after locating
    // the send button instead of clicking it.

    private suspend fun runDryRunLoop() {
        val app = application as SenderApp
        val repo = app.requireRepository()
        val deviceId = app.deviceId

        runCatching {
            repo.insertDryRunLog(
                deviceId = deviceId,
                action = com.whatsapp.sender.data.models.DryRunAction.DRY_RUN_START,
                errorMessage = "dry_run_session_started",
            )
        }

        while (scope.isActive) {
            try {
                // Empty test list -> stop and tell the user to populate dry_run_recipients.
                val activeCount = repo.countActiveDryRunRecipients()
                if (activeCount == 0) {
                    setStatus(
                        State.IDLE,
                        "DRY RUN — no active rows in dry_run_recipients. Add a phone in Supabase.",
                    )
                    delay(30_000)
                    continue
                }

                val variations = repo.getActiveVariations()
                if (variations.isEmpty()) {
                    setStatus(State.IDLE, "DRY RUN — no active message_variations")
                    delay(30_000)
                    continue
                }

                // Alternate accounts every cycle so the dry-run exercises both packages.
                // Falls back to whichever is installed; if neither is, bail out cleanly.
                val account = pickDryRunAccount()
                if (account == null) {
                    setStatus(State.ERROR, "DRY RUN — no WhatsApp installed")
                    delay(60_000)
                    continue
                }

                val recipient = repo.claimNextDryRunRecipient(deviceId)
                if (recipient == null) {
                    setStatus(State.IDLE, "DRY RUN — no claimable test recipients")
                    delay(15_000)
                    continue
                }

                val pkg = WaLauncher.packageFor(account)
                val variation = variations.random()
                val message = variation.text.replace("{phone}", recipient.phone)

                runCatching {
                    repo.insertDryRunLog(
                        deviceId = deviceId,
                        action = LogAction.CLAIMED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        account = account,
                    )
                }

                setStatus(
                    State.IN_ROUND,
                    "DRY RUN — opening ${recipient.phone} (${account.wire()})",
                    lastPhone = recipient.phone,
                    account = account,
                )

                val launched = WaLauncher.openChat(this, recipient.phone, pkg)
                if (!launched) {
                    runCatching {
                        repo.insertDryRunLog(
                            deviceId = deviceId,
                            action = LogAction.FAILED,
                            recipientId = recipient.id,
                            phone = recipient.phone,
                            errorCode = ErrorCode.LAUNCH_FAILED,
                            account = account,
                        )
                    }
                    delay(10_000)
                    continue
                }

                runCatching {
                    repo.insertDryRunLog(
                        deviceId = deviceId,
                        action = LogAction.CHAT_OPENED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        account = account,
                    )
                }

                val service = WhatsAppAccessibilityService.instance
                if (service == null) {
                    setStatus(State.ERROR, "DRY RUN — accessibility off")
                    runCatching {
                        repo.insertDryRunLog(
                            deviceId = deviceId,
                            action = LogAction.FAILED,
                            recipientId = recipient.id,
                            phone = recipient.phone,
                            errorCode = ErrorCode.ACCESSIBILITY_OFF,
                            account = account,
                        )
                    }
                    delay(20_000)
                    continue
                }

                val job = WhatsAppAccessibilityService.Job(
                    phone = recipient.phone,
                    message = message,
                    packageName = pkg,
                    settings = repo.getOrCreateDeviceSettings(deviceId),
                    dryRun = true,
                )

                val result = runCatching { service.runJob(job) }
                    .getOrElse { WhatsAppAccessibilityService.SendResult.Failure(ErrorCode.UNEXPECTED_EXCEPTION) }

                logDryRunResult(repo, deviceId, recipient, variation.id, message, account, result)

                // Inter-message delay matches production so the test exercises the same
                // timing the real run will use.
                val gapMs = SchedulePolicy.randomIntraMessageDelayMs(
                    repo.getOrCreateDeviceSettings(deviceId),
                )
                val wakeAt = Instant.now().plusMillis(gapMs)
                setStatus(
                    State.IN_ROUND,
                    "DRY RUN — next test in ${TimeUtils.formatDuration(gapMs)}",
                    nextAt = wakeAt.toEpochMilli(),
                    account = account,
                )
                sleepUntil(wakeAt)
            } catch (t: Throwable) {
                setStatus(State.ERROR, "DRY RUN error: ${t.message}")
                runCatching {
                    repo.insertDryRunLog(
                        deviceId = deviceId,
                        action = LogAction.FAILED,
                        errorCode = ErrorCode.UNEXPECTED_EXCEPTION,
                        errorMessage = t.message ?: t::class.simpleName,
                    )
                }
                delay(15_000)
            }
        }
    }

    /**
     * Picks an account to use for the next dry-run cycle. Alternates between Regular and
     * Business based on current epoch second so consecutive cycles exercise both packages.
     * Falls back to whichever is installed if only one is present.
     */
    private fun pickDryRunAccount(): WaAccount? {
        val regularInstalled = WhatsAppUtils.isInstalled(this, Constants.PKG_WHATSAPP)
        val businessInstalled = WhatsAppUtils.isInstalled(this, Constants.PKG_WHATSAPP_BUSINESS)
        return when {
            regularInstalled && businessInstalled ->
                if ((Instant.now().epochSecond / 60) % 2 == 0L) WaAccount.REGULAR
                else WaAccount.BUSINESS
            regularInstalled -> WaAccount.REGULAR
            businessInstalled -> WaAccount.BUSINESS
            else -> null
        }
    }

    /**
     * Maps a [WhatsAppAccessibilityService.SendResult] into the appropriate dry-run log
     * row(s). The big difference vs production: a "would have sent" result is stored as
     * a single dedicated [DryRunAction.WOULD_HAVE_SENT] entry with `would_have_sent=true`
     * — there is no `sent` row written and no recipient state mutation.
     */
    private suspend fun logDryRunResult(
        repo: SupabaseRepository,
        deviceId: String,
        recipient: com.whatsapp.sender.data.models.DryRunRecipient,
        variationId: String?,
        message: String,
        account: WaAccount,
        result: WhatsAppAccessibilityService.SendResult,
    ) {
        when (result) {
            is WhatsAppAccessibilityService.SendResult.DryRunWouldHaveSent -> {
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = com.whatsapp.sender.data.models.DryRunAction.WOULD_HAVE_SENT,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    variationId = variationId,
                    status = "would_have_sent",
                    messageText = message,
                    account = account,
                    wouldHaveSent = true,
                )
            }
            is WhatsAppAccessibilityService.SendResult.Failure -> {
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = LogAction.FAILED,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    variationId = variationId,
                    errorCode = result.reason,
                    errorMessage = result.reason,
                    account = account,
                )
            }
            is WhatsAppAccessibilityService.SendResult.ScreenFailure -> {
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = LogAction.SCREEN_STATE,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    errorCode = result.errorCode,
                    errorMessage = result.snapshot,
                    account = account,
                )
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = LogAction.FAILED,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    errorCode = result.errorCode,
                    account = account,
                )
            }
            is WhatsAppAccessibilityService.SendResult.HardPause -> {
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = LogAction.SCREEN_STATE,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    errorCode = result.errorCode,
                    errorMessage = result.snapshot,
                    account = account,
                )
            }
            is WhatsAppAccessibilityService.SendResult.BanWarning -> {
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = LogAction.BANNED_WARNING,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    errorCode = ErrorCode.BAN_WARNING,
                    errorMessage = result.keyword,
                    account = account,
                )
            }
            // Production-only outcomes — should never occur in dry-run because we bail
            // out at the send-button-located point. Logged defensively just in case.
            is WhatsAppAccessibilityService.SendResult.Success,
            is WhatsAppAccessibilityService.SendResult.RecoveredAndSent -> {
                repo.insertDryRunLog(
                    deviceId = deviceId,
                    action = LogAction.FAILED,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    errorCode = "dry_run_unexpected_send",
                    errorMessage = "service returned production-only result during dry run",
                    account = account,
                )
            }
        }
    }

    /**
     * One-shot send result carrying the error code so the main loop can differentiate:
     *  - [Success]            ok, count toward quota / round
     *  - [Failure]            recoverable / terminal recipient failure — counts toward
     *                         the per-account soft-pause breaker
     *  - [HardPauseRequired]  ban / login / captcha / update — pause this account for
     *                         the full day, no breaker count needed
     *  - [NothingToClaim]     queue empty
     *  - [SkipTick]           transient (no a11y, no variations) — back off + retry
     */
    private sealed class SendOutcome {
        data object Success : SendOutcome()
        data class Failure(val errorCode: String) : SendOutcome()
        data class HardPauseRequired(val errorCode: String) : SendOutcome()
        data object NothingToClaim : SendOutcome()
        data object SkipTick : SendOutcome()
    }

    /**
     * One claim -> launch -> paste -> send -> update cycle for [account]. Guaranteed to
     * leave the recipient in a TERMINAL state (`sent` or `failed`) unless no row was
     * claimed in the first place.
     */
    private suspend fun sendOne(
        repo: SupabaseRepository,
        deviceId: String,
        settings: DeviceSettings,
        account: WaAccount,
    ): SendOutcome {
        val service = WhatsAppAccessibilityService.instance
        if (service == null) {
            setStatus(
                State.ERROR,
                "Accessibility service is off — enable it in Settings",
                account = account,
            )
            runCatching {
                repo.insertLog(
                    deviceId = deviceId,
                    action = LogAction.FAILED,
                    errorMessage = "accessibility_off",
                    errorCode = ErrorCode.ACCESSIBILITY_OFF,
                    account = account,
                )
            }
            delay(20_000)
            return SendOutcome.SkipTick
        }

        val variations = repo.getActiveVariations()
        if (variations.isEmpty()) {
            setStatus(
                State.IN_ROUND,
                "No active message_variations in Supabase",
                account = account,
            )
            delay(60_000)
            return SendOutcome.SkipTick
        }

        val recipient = repo.claimNextRecipient(deviceId, account) ?: return SendOutcome.NothingToClaim

        // From this point on, the recipient is locked in `processing`. Every code path
        // MUST flip it to a terminal state.
        val pkg = WaLauncher.packageFor(account)
        val variation = variations.random()
        val message = variation.text.replace("{phone}", recipient.phone)

        runCatching {
            repo.insertLog(
                deviceId = deviceId,
                action = LogAction.CLAIMED,
                recipientId = recipient.id,
                phone = recipient.phone,
                account = account,
            )
        }

        setStatus(
            State.IN_ROUND,
            "Opening chat with ${recipient.phone} (${account.wire()})",
            lastPhone = recipient.phone,
            account = account,
        )

        val launched = WaLauncher.openChat(this, recipient.phone, pkg)
        if (!launched) {
            repo.markRecipientFailed(recipient.id, ErrorCode.LAUNCH_FAILED, account)
            runCatching {
                repo.insertLog(
                    deviceId = deviceId,
                    action = LogAction.FAILED,
                    recipientId = recipient.id,
                    phone = recipient.phone,
                    errorCode = ErrorCode.LAUNCH_FAILED,
                    errorMessage = "wa.me intent refused",
                    account = account,
                )
            }
            return SendOutcome.Failure(ErrorCode.LAUNCH_FAILED)
        }

        runCatching {
            repo.insertLog(
                deviceId = deviceId,
                action = LogAction.CHAT_OPENED,
                recipientId = recipient.id,
                phone = recipient.phone,
                account = account,
            )
        }

        val job = WhatsAppAccessibilityService.Job(
            phone = recipient.phone,
            message = message,
            packageName = pkg,
            settings = settings,
        )

        val result = runCatching { service.runJob(job) }
            .getOrElse { WhatsAppAccessibilityService.SendResult.Failure(ErrorCode.UNEXPECTED_EXCEPTION) }

        val nowIso = TimeUtils.nowIsoUtc()
        return when (result) {
            is WhatsAppAccessibilityService.SendResult.Success -> {
                repo.markRecipientSent(recipient.id, nowIso, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SENT,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        variationId = variation.id,
                        status = "sent",
                        messageText = message,
                        account = account,
                    )
                }
                SendOutcome.Success
            }
            is WhatsAppAccessibilityService.SendResult.RecoveredAndSent -> {
                repo.markRecipientSent(recipient.id, nowIso, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.RECOVERED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        account = account,
                    )
                }
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SENT,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        variationId = variation.id,
                        status = "sent",
                        messageText = message,
                        account = account,
                    )
                }
                SendOutcome.Success
            }
            is WhatsAppAccessibilityService.SendResult.Failure -> {
                val code = result.reason.ifBlank { ErrorCode.UNEXPECTED_EXCEPTION }
                repo.markRecipientFailed(recipient.id, code, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.FAILED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        variationId = variation.id,
                        status = "failed",
                        errorCode = code,
                        errorMessage = code,
                        account = account,
                    )
                }
                SendOutcome.Failure(code)
            }
            is WhatsAppAccessibilityService.SendResult.ScreenFailure -> {
                // Recoverable screen state we couldn't paste through (loading_stuck,
                // wrong_package, no_network, unknown). Mark the recipient as failed
                // with the SCREEN_* code; the auto-requeue path will pick it back up
                // within 4 hours so we don't lose the lead.
                repo.markRecipientFailed(recipient.id, result.errorCode, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SCREEN_STATE,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        errorCode = result.errorCode,
                        errorMessage = result.snapshot,
                        account = account,
                    )
                }
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.FAILED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        variationId = variation.id,
                        status = "failed",
                        errorCode = result.errorCode,
                        errorMessage = result.errorCode,
                        account = account,
                    )
                }
                SendOutcome.Failure(result.errorCode)
            }
            is WhatsAppAccessibilityService.SendResult.HardPause -> {
                // Login required / captcha / update required. Mark the recipient as
                // failed with the matching code AND signal the loop to pause the
                // account for the full day.
                repo.markRecipientFailed(recipient.id, result.errorCode, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SCREEN_STATE,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        errorCode = result.errorCode,
                        errorMessage = result.snapshot,
                        account = account,
                    )
                }
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.FAILED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        variationId = variation.id,
                        status = "failed",
                        errorCode = result.errorCode,
                        errorMessage = result.errorCode,
                        account = account,
                    )
                }
                SendOutcome.HardPauseRequired(result.errorCode)
            }
            is WhatsAppAccessibilityService.SendResult.BanWarning -> {
                repo.markRecipientFailed(recipient.id, "${ErrorCode.BAN_WARNING}:${result.keyword}", account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.BANNED_WARNING,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        errorCode = ErrorCode.BAN_WARNING,
                        errorMessage = result.keyword,
                        account = account,
                    )
                }
                setStatus(
                    State.PAUSED_BY_WARNING,
                    getString(R.string.status_paused),
                    account = account,
                )
                // Day-pause this account but keep the device usable for the OTHER
                // account. Old behaviour was to set is_paused=true on the device,
                // which killed the entire phone — too aggressive given we now have
                // the per-account day-pause set.
                SendOutcome.HardPauseRequired(ErrorCode.BAN_WARNING)
            }
            is WhatsAppAccessibilityService.SendResult.DryRunWouldHaveSent -> {
                // Defensive: production sendOne always sets dryRun=false on the Job, so
                // the service should never return this. If it ever does, treat as a
                // technical failure rather than a fake-success — refusing to write a
                // bogus `sent` row to send_logs is the safer failure mode.
                repo.markRecipientFailed(recipient.id, "dry_run_in_production", account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.FAILED,
                        recipientId = recipient.id,
                        phone = recipient.phone,
                        errorCode = ErrorCode.UNEXPECTED_EXCEPTION,
                        errorMessage = "dry_run_result_in_production_path",
                        account = account,
                    )
                }
                SendOutcome.Failure(ErrorCode.UNEXPECTED_EXCEPTION)
            }
        }
    }

    /**
     * Sends one approved AI/human-reviewed reply from `outbound_messages` before falling
     * back to the campaign queue. The body is exact text approved by the server; Android
     * never writes or edits reply copy.
     */
    private suspend fun sendOneOutboundReply(
        repo: SupabaseRepository,
        deviceId: String,
        settings: DeviceSettings,
        account: WaAccount,
    ): SendOutcome {
        val service = WhatsAppAccessibilityService.instance
        if (service == null) {
            setStatus(
                State.ERROR,
                "Accessibility service is off — enable it in Settings",
                account = account,
            )
            return SendOutcome.SkipTick
        }

        val outbound = repo.claimNextOutboundMessage(deviceId, account)
            ?: return SendOutcome.NothingToClaim

        val pkg = WaLauncher.packageFor(account)
        val message = outbound.body

        runCatching {
            repo.insertLog(
                deviceId = deviceId,
                action = LogAction.CLAIMED,
                phone = outbound.phone,
                messageText = message,
                account = account,
            )
        }

        setStatus(
            State.IN_ROUND,
            "Opening reply to ${outbound.phone} (${account.wire()})",
            lastPhone = outbound.phone,
            account = account,
        )

        val launched = WaLauncher.openChat(this, outbound.phone, pkg)
        if (!launched) {
            repo.markOutboundFailed(outbound.id, ErrorCode.LAUNCH_FAILED, account)
            runCatching {
                repo.insertLog(
                    deviceId = deviceId,
                    action = LogAction.FAILED,
                    phone = outbound.phone,
                    errorCode = ErrorCode.LAUNCH_FAILED,
                    errorMessage = "wa.me intent refused for outbound reply",
                    messageText = message,
                    account = account,
                )
            }
            return SendOutcome.Failure(ErrorCode.LAUNCH_FAILED)
        }

        runCatching {
            repo.insertLog(
                deviceId = deviceId,
                action = LogAction.CHAT_OPENED,
                phone = outbound.phone,
                messageText = message,
                account = account,
            )
        }

        val job = WhatsAppAccessibilityService.Job(
            phone = outbound.phone,
            message = message,
            packageName = pkg,
            settings = settings,
        )

        val result = runCatching { service.runJob(job) }
            .getOrElse { WhatsAppAccessibilityService.SendResult.Failure(ErrorCode.UNEXPECTED_EXCEPTION) }

        val nowIso = TimeUtils.nowIsoUtc()
        return when (result) {
            is WhatsAppAccessibilityService.SendResult.Success,
            is WhatsAppAccessibilityService.SendResult.RecoveredAndSent -> {
                repo.markOutboundSent(outbound.id, nowIso, account)
                if (result is WhatsAppAccessibilityService.SendResult.RecoveredAndSent) {
                    runCatching {
                        repo.insertLog(
                            deviceId = deviceId,
                            action = LogAction.RECOVERED,
                            phone = outbound.phone,
                            account = account,
                        )
                    }
                }
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SENT,
                        phone = outbound.phone,
                        status = "sent",
                        messageText = message,
                        account = account,
                    )
                }
                SendOutcome.Success
            }
            is WhatsAppAccessibilityService.SendResult.Failure -> {
                val code = result.reason.ifBlank { ErrorCode.UNEXPECTED_EXCEPTION }
                repo.markOutboundFailed(outbound.id, code, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.FAILED,
                        phone = outbound.phone,
                        status = "failed",
                        errorCode = code,
                        errorMessage = code,
                        messageText = message,
                        account = account,
                    )
                }
                SendOutcome.Failure(code)
            }
            is WhatsAppAccessibilityService.SendResult.ScreenFailure -> {
                repo.markOutboundFailed(outbound.id, result.errorCode, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SCREEN_STATE,
                        phone = outbound.phone,
                        errorCode = result.errorCode,
                        errorMessage = result.snapshot,
                        account = account,
                    )
                }
                SendOutcome.Failure(result.errorCode)
            }
            is WhatsAppAccessibilityService.SendResult.HardPause -> {
                repo.markOutboundFailed(outbound.id, result.errorCode, account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.SCREEN_STATE,
                        phone = outbound.phone,
                        errorCode = result.errorCode,
                        errorMessage = result.snapshot,
                        account = account,
                    )
                }
                SendOutcome.HardPauseRequired(result.errorCode)
            }
            is WhatsAppAccessibilityService.SendResult.BanWarning -> {
                repo.markOutboundFailed(outbound.id, "${ErrorCode.BAN_WARNING}:${result.keyword}", account)
                runCatching {
                    repo.insertLog(
                        deviceId = deviceId,
                        action = LogAction.BANNED_WARNING,
                        phone = outbound.phone,
                        errorCode = ErrorCode.BAN_WARNING,
                        errorMessage = result.keyword,
                        account = account,
                    )
                }
                SendOutcome.HardPauseRequired(ErrorCode.BAN_WARNING)
            }
            is WhatsAppAccessibilityService.SendResult.DryRunWouldHaveSent -> {
                repo.markOutboundFailed(outbound.id, "dry_run_in_production", account)
                SendOutcome.Failure(ErrorCode.UNEXPECTED_EXCEPTION)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private suspend fun sleepUntil(target: Instant) {
        while (scope.isActive) {
            val remaining = Duration.between(Instant.now(), target).toMillis()
            if (remaining <= 0) return
            val chunk = remaining.coerceAtMost(30_000)
            updateNotification(_status.value.message + " \u2022 " + TimeUtils.formatDuration(remaining))
            delay(chunk)
        }
    }

    private fun setStatus(
        state: State,
        message: String,
        nextAt: Long? = null,
        lastPhone: String? = _status.value.lastPhone,
        account: WaAccount? = _status.value.activeAccount,
    ) {
        val prev = _status.value
        _status.value = prev.copy(
            state = state,
            message = message,
            nextActionAtEpochMs = nextAt,
            lastPhone = lastPhone,
            activeAccount = account,
        )
        updateNotification(message)
    }

    private fun refreshCountersInStatus(sentRegular: Int, sentBusiness: Int, dailyLimit: Int) {
        val prev = _status.value
        _status.value = prev.copy(
            sentRegular = sentRegular,
            sentBusiness = sentBusiness,
            dailyLimit = dailyLimit,
        )
    }

    companion object {
        private val _status = MutableStateFlow(UiStatus())
        val status: StateFlow<UiStatus> = _status.asStateFlow()
    }
}
