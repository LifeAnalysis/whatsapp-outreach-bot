package com.whatsapp.sender.automation

import com.whatsapp.sender.data.models.DeviceSettings
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.random.Random

/**
 * Pure functions that decide when the sender may send and how long to sleep between sends.
 *
 * 03.05.26 rules (Israel work-week):
 *  - Active days: Sunday through Thursday. Fri / Sat are hard off.
 *  - Each active day starts at 10:00 local time.
 *  - Each device drives up to two WhatsApp accounts (regular + business).
 *  - Each account has its own quota: 40 messages / day, 4 rounds x 10.
 *  - 60-90 seconds between messages.
 *  - 80-90 minutes between rounds.
 *  - Regular first: prefer regular while it has quota, then switch to business.
 *
 * The service cross-checks quota from `send_logs` (not `device_settings.sent_today_*`)
 * so silently-failed writes can never let us overshoot. This class keeps the policy
 * logic; the service supplies the authoritative counts.
 */
object SchedulePolicy {

    fun zone(): ZoneId = ZoneId.of("Asia/Jerusalem")

    // --- Day + hour gates -----------------------------------------------------------------

    fun isActiveDay(day: DayOfWeek): Boolean = when (day) {
        DayOfWeek.FRIDAY, DayOfWeek.SATURDAY -> false
        else -> true
    }

    fun nextActiveMoment(
        settings: DeviceSettings,
        clock: Clock = Clock.system(zone()),
    ): ZonedDateTime {
        val startHour = effectiveStartHour(settings)
        val now = ZonedDateTime.now(clock)
        val todayAtStart = now.with(LocalTime.of(startHour, 0))

        var candidate = when {
            isActiveDay(now.dayOfWeek) && !now.isBefore(todayAtStart) -> now
            isActiveDay(now.dayOfWeek) && now.isBefore(todayAtStart) -> todayAtStart
            else -> todayAtStart.plusDays(1)
        }
        while (!isActiveDay(candidate.dayOfWeek)) {
            candidate = candidate.plusDays(1).with(LocalTime.of(startHour, 0))
        }
        return candidate
    }

    fun canSendNow(
        settings: DeviceSettings,
        clock: Clock = Clock.system(zone()),
    ): Boolean {
        val now = ZonedDateTime.now(clock)
        if (!isActiveDay(now.dayOfWeek)) return false
        return now.hour >= effectiveStartHour(settings)
    }

    fun nextWorkdayStartAfter(
        settings: DeviceSettings,
        clock: Clock = Clock.system(zone()),
    ): ZonedDateTime {
        val startHour = effectiveStartHour(settings)
        val now = ZonedDateTime.now(clock)
        var candidate = now.plusDays(1).with(LocalTime.of(startHour, 0))
        while (!isActiveDay(candidate.dayOfWeek)) {
            candidate = candidate.plusDays(1).with(LocalTime.of(startHour, 0))
        }
        return candidate
    }

    fun todayIso(clock: Clock = Clock.system(zone())): String =
        LocalDate.now(clock).toString()

    fun shouldResetDaily(settings: DeviceSettings, today: String): Boolean {
        val last = settings.lastWorkdayDate
        return last.isNullOrBlank() || last != today
    }

    // --- Account selection ----------------------------------------------------------------

    /**
     * Picks the next account to send through given authoritative counts (from send_logs).
     *
     * 13.05.26 — INTERLEAVED selection (was "regular first, then business"). When both
     * accounts are eligible (enabled + under cap), we now pick whichever has fewer sends
     * so far today. This automatically interleaves Regular and Business within every
     * round so both accounts progress in parallel instead of Business waiting for
     * Regular to fully cap. On a tie (incl. first send of the day at 0/0) we prefer
     * REGULAR so behaviour is stable / reproducible.
     *
     * Hard caps, per-message delay (60-90 s), round pause (80-90 min), the 10-msgs-per-
     * round counter and all soft/hard pause logic are unchanged — only the per-tick
     * account choice changes.
     *
     * Returns null when both accounts are enabled+capped or both are disabled, in which
     * case the foreground service treats the workday as done for this device.
     *
     * @param sentRegular how many `sent` logs this device has for REGULAR since 10:00 today
     * @param sentBusiness likewise for BUSINESS
     */
    fun pickAccount(
        settings: DeviceSettings,
        sentRegular: Int,
        sentBusiness: Int,
    ): WaAccount? {
        val cap = effectiveDailyLimitPerAccount(settings)
        val regOk = settings.accountRegularEnabled && sentRegular < cap
        val bizOk = settings.accountBusinessEnabled && sentBusiness < cap
        return when {
            regOk && bizOk -> if (sentRegular <= sentBusiness) WaAccount.REGULAR else WaAccount.BUSINESS
            regOk -> WaAccount.REGULAR
            bizOk -> WaAccount.BUSINESS
            else -> null
        }
    }

    // --- Randomized delays ----------------------------------------------------------------

    fun randomIntraMessageDelayMs(settings: DeviceSettings, random: Random = Random.Default): Long {
        val (lo, hi) = effectiveMsgDelayRangeSec(settings)
        val sec = random.nextInt(lo, hi + 1)
        return sec * 1000L
    }

    fun randomRoundPauseMs(settings: DeviceSettings, random: Random = Random.Default): Long {
        val (lo, hi) = effectiveRoundPauseRangeMin(settings)
        val min = random.nextInt(lo, hi + 1)
        val extraSec = random.nextInt(0, 60)
        return (min * 60L + extraSec) * 1000L
    }

    // --- Effective (hard-capped) values ---------------------------------------------------

    fun effectiveStartHour(settings: DeviceSettings): Int =
        settings.workdayStartHour.coerceIn(0, 23)

    fun effectiveDailyLimitPerAccount(settings: DeviceSettings): Int =
        settings.dailyLimitPerAccount.coerceIn(1, DeviceSettings.MAX_DAILY_LIMIT_PER_ACCOUNT)

    fun effectiveMessagesPerRound(settings: DeviceSettings): Int =
        settings.messagesPerRound.coerceIn(1, DeviceSettings.MAX_MESSAGES_PER_ROUND)

    fun effectiveRoundsPerDay(settings: DeviceSettings): Int =
        settings.roundsPerDay.coerceIn(1, DeviceSettings.MAX_ROUNDS_PER_DAY)

    fun effectiveMsgDelayRangeSec(settings: DeviceSettings): Pair<Int, Int> {
        val lo = settings.minMsgDelaySec.coerceAtLeast(DeviceSettings.MIN_MSG_DELAY_FLOOR_SEC)
        val hi = settings.maxMsgDelaySec.coerceAtMost(DeviceSettings.MAX_MSG_DELAY_CEIL_SEC)
        return if (lo <= hi) lo to hi else DeviceSettings.MIN_MSG_DELAY_FLOOR_SEC to DeviceSettings.MAX_MSG_DELAY_CEIL_SEC
    }

    fun effectiveRoundPauseRangeMin(settings: DeviceSettings): Pair<Int, Int> {
        val lo = settings.minRoundPauseMin.coerceAtLeast(DeviceSettings.MIN_ROUND_PAUSE_FLOOR_MIN)
        val hi = settings.maxRoundPauseMin.coerceAtMost(DeviceSettings.MAX_ROUND_PAUSE_CEIL_MIN)
        return if (lo <= hi) lo to hi else DeviceSettings.MIN_ROUND_PAUSE_FLOOR_MIN to DeviceSettings.MAX_ROUND_PAUSE_CEIL_MIN
    }
}
