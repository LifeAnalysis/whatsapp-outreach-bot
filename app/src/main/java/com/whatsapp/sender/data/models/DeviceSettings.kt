package com.whatsapp.sender.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A row from `public.device_settings`. Holds both the hard-capped schedule rules and the
 * runtime counters the foreground service updates after every automation-driven send.
 *
 * 02.05.26 changes:
 *  - Per-account quotas (regular + business) so one phone can drive two WhatsApp accounts.
 *  - Delay window is now 3-5 seconds between messages (was 5-15s).
 *  - Workday discipline moved from "24h gap" to "active day (Sun-Thu) + start at 10:00".
 *
 * Legacy fields (`useBusiness`, `sentToday`, `roundsCompletedToday`, `messagesInCurrentRound`,
 * `minHoursBetweenDays`, `typingMin/MaxMs`) are intentionally absent; the Supabase table still
 * has those columns for historical rows but the sender no longer reads or writes them.
 *
 * All fields are nullable / defaulted so partial rows coming back from Supabase decode cleanly.
 */
@Serializable
data class DeviceSettings(
    @SerialName("device_id")
    val deviceId: String,

    // --- Hard caps / schedule shape -------------------------------------------------------

    @SerialName("daily_limit_per_account")
    val dailyLimitPerAccount: Int = 40,

    @SerialName("messages_per_round")
    val messagesPerRound: Int = 10,

    @SerialName("rounds_per_day")
    val roundsPerDay: Int = 4,

    @SerialName("workday_start_hour")
    val workdayStartHour: Int = 10,

    // --- Delay windows --------------------------------------------------------------------

    /**
     * 03.05.26: per-message delay widened from 3-5s to 60-90s. This is safer for WhatsApp
     * account health and matches real human sending cadence. 40 sends at 60-90s averages
     * about 50 minutes per round, plus the 80-90 min round pause.
     */
    @SerialName("min_msg_delay_sec")
    val minMsgDelaySec: Int = 60,
    @SerialName("max_msg_delay_sec")
    val maxMsgDelaySec: Int = 90,

    @SerialName("min_round_pause_min")
    val minRoundPauseMin: Int = 80,
    @SerialName("max_round_pause_min")
    val maxRoundPauseMin: Int = 90,

    // --- Account toggles ------------------------------------------------------------------

    @SerialName("account_regular_enabled")
    val accountRegularEnabled: Boolean = true,
    @SerialName("account_business_enabled")
    val accountBusinessEnabled: Boolean = true,

    // --- Per-account runtime counters -----------------------------------------------------

    @SerialName("sent_today_regular")
    val sentTodayRegular: Int = 0,
    @SerialName("sent_today_business")
    val sentTodayBusiness: Int = 0,

    @SerialName("rounds_done_today_regular")
    val roundsDoneTodayRegular: Int = 0,
    @SerialName("rounds_done_today_business")
    val roundsDoneTodayBusiness: Int = 0,

    @SerialName("msg_in_round_regular")
    val msgInRoundRegular: Int = 0,
    @SerialName("msg_in_round_business")
    val msgInRoundBusiness: Int = 0,

    /** ISO local date (`yyyy-MM-dd`) of the day the current counters represent. */
    @SerialName("last_workday_date")
    val lastWorkdayDate: String? = null,

    @SerialName("is_paused")
    val isPaused: Boolean = false,

    @SerialName("updated_at")
    val updatedAt: String? = null,
) {
    companion object {
        const val MAX_DAILY_LIMIT_PER_ACCOUNT = 40
        const val MAX_MESSAGES_PER_ROUND = 10
        const val MAX_ROUNDS_PER_DAY = 4

        const val MIN_MSG_DELAY_FLOOR_SEC = 60
        const val MAX_MSG_DELAY_CEIL_SEC = 90

        const val MIN_ROUND_PAUSE_FLOOR_MIN = 80
        const val MAX_ROUND_PAUSE_CEIL_MIN = 90

        const val WORKDAY_START_HOUR_FIXED = 10

        fun defaultsFor(deviceId: String): DeviceSettings = DeviceSettings(deviceId = deviceId)
    }
}

/**
 * Partial patch used by the app when it wants to update a few columns without clobbering
 * server-side state it did not read first.
 */
@Serializable
data class DeviceSettingsPatch(
    @SerialName("last_workday_date")
    val lastWorkdayDate: String? = null,

    @SerialName("sent_today_regular")
    val sentTodayRegular: Int? = null,
    @SerialName("sent_today_business")
    val sentTodayBusiness: Int? = null,

    @SerialName("rounds_done_today_regular")
    val roundsDoneTodayRegular: Int? = null,
    @SerialName("rounds_done_today_business")
    val roundsDoneTodayBusiness: Int? = null,

    @SerialName("msg_in_round_regular")
    val msgInRoundRegular: Int? = null,
    @SerialName("msg_in_round_business")
    val msgInRoundBusiness: Int? = null,

    @SerialName("account_regular_enabled")
    val accountRegularEnabled: Boolean? = null,
    @SerialName("account_business_enabled")
    val accountBusinessEnabled: Boolean? = null,

    @SerialName("is_paused")
    val isPaused: Boolean? = null,

    @SerialName("min_msg_delay_sec")
    val minMsgDelaySec: Int? = null,
    @SerialName("max_msg_delay_sec")
    val maxMsgDelaySec: Int? = null,
    @SerialName("min_round_pause_min")
    val minRoundPauseMin: Int? = null,
    @SerialName("max_round_pause_min")
    val maxRoundPauseMin: Int? = null,
)
