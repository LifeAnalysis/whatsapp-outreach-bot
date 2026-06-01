package com.whatsapp.sender.data

import com.whatsapp.sender.automation.WaAccount
import com.whatsapp.sender.data.models.DeviceSettings
import com.whatsapp.sender.data.models.DeviceSettingsPatch
import com.whatsapp.sender.data.models.DryRunLog
import com.whatsapp.sender.data.models.DryRunRecipient
import com.whatsapp.sender.data.models.ErrorCode
import com.whatsapp.sender.data.models.LogAction
import com.whatsapp.sender.data.models.MessageVariation
import com.whatsapp.sender.data.models.OutboundMessage
import com.whatsapp.sender.data.models.OutboundMessageStatusUpdate
import com.whatsapp.sender.data.models.Recipient
import com.whatsapp.sender.data.models.RecipientStatusUpdate
import com.whatsapp.sender.data.models.SendLog
import com.whatsapp.sender.utils.Constants
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.rpc
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Central, thin wrapper over [SupabaseClient] that speaks only in domain models.
 *
 * 03.05.26 overhaul: the repository now exposes `countSentTodayByAccount` which is the
 * SOURCE OF TRUTH for quota enforcement. The foreground service cross-checks this against
 * its own in-memory counters before every send, so even if a write to `device_settings`
 * fails silently we can never overshoot 40/account/day.
 */
class SupabaseRepository(
    supabaseUrl: String,
    supabaseAnonKey: String,
) {

    val client: SupabaseClient = createSupabaseClient(
        supabaseUrl = supabaseUrl,
        supabaseKey = supabaseAnonKey,
    ) {
        install(Postgrest)
    }

    // ---------------------------------------------------------------------------------------
    // Recipients
    // ---------------------------------------------------------------------------------------

    /**
     * Calls the atomic `claim_next_recipient(p_device_id, p_account_type)` RPC. Under the
     * hood the function auto-releases any row stuck in `processing` for >2 min, then hands
     * out the oldest pending row while flipping it to `processing` under
     * FOR UPDATE SKIP LOCKED. Returns null if the queue is empty.
     */
    suspend fun claimNextRecipient(deviceId: String, account: WaAccount): Recipient? {
        val args: JsonObject = buildJsonObject {
            put("p_device_id", deviceId)
            put("p_account_type", account.wire())
        }
        val list = client.postgrest
            .rpc("claim_next_recipient", args)
            .decodeList<Recipient>()
        return list.firstOrNull()
    }

    suspend fun markRecipientSent(id: String, sentAtIso: String, account: WaAccount) {
        client.from("recipients").update(
            RecipientStatusUpdate(
                status = "sent",
                sentAt = sentAtIso,
                accountType = account.wire(),
            )
        ) {
            filter { eq("id", id) }
        }
    }

    suspend fun markRecipientFailed(id: String, error: String, account: WaAccount?) {
        client.from("recipients").update(
            RecipientStatusUpdate(
                status = "failed",
                errorMessage = error.take(500),
                accountType = account?.wire(),
            )
        ) {
            filter { eq("id", id) }
        }
    }

    suspend fun countRecipientsByStatus(status: String): Long {
        return client.from("recipients")
            .select(Columns.list("id")) {
                filter { eq("status", status) }
            }
            .decodeList<IdOnly>()
            .size.toLong()
    }

    suspend fun listRecipients(limit: Long = 200): List<Recipient> =
        client.from("recipients")
            .select {
                order("created_at", Order.DESCENDING)
                limit(limit)
            }
            .decodeList()

    /**
     * Resets any currently-`failed` recipient that was never actually sent back to
     * `pending` so the sender retries it next active window. Returns the number of rows
     * the update touched. Safe to call anytime — idempotent.
     *
     * Implementation: we rely on the migration-era repair SQL having already promoted the
     * real sends to `sent`; here we simply flip remaining `failed` rows back to `pending`.
     */
    suspend fun resetFailedToPending(): Long {
        val result = client.from("recipients").update(
            RecipientStatusUpdate(status = "pending", errorMessage = null),
        ) {
            filter { eq("status", "failed") }
            select()
        }.decodeList<IdOnly>()
        return result.size.toLong()
    }

    /**
     * 08.05.26: re-queue rows that failed for TECHNICAL reasons (phone hiccupped,
     * WhatsApp loaded slowly, browser intercepted the wa.me URL, etc.) so the loop
     * can try them again in the same workday. We deliberately exclude rows whose
     * `error_message` matches a TERMINAL code (NOT_ON_WHATSAPP, BAN_WARNING,
     * SCREEN_LOGIN_REQUIRED, etc.) — those should never come back automatically.
     *
     * The 48-hour `claim_next_recipient` dedup guard already prevents re-claiming a
     * number that DID get a `sent` / `chat_opened` / `send_clicked` log, so a row that
     * actually delivered but was logged as `send_verify_timeout` is still safe.
     *
     * Returns the number of rows flipped back to `pending`. Idempotent — running it
     * twice in a row will only flip rows once because the second call won't see them
     * in `failed` anymore.
     */
    suspend fun requeueRecentTechnicalFailures(): Long {
        // Cutoff: rows older than the retry window are left alone (we assume the
        // problem was real or the lead is stale).
        val cutoff = ZonedDateTime.now(ZoneId.of("UTC"))
            .minusHours(Constants.TECHNICAL_FAILURE_RETRY_WINDOW_HOURS.toLong())
            .format(DateTimeFormatter.ISO_INSTANT)

        // PostgREST doesn't expose `error_message IN (...)` directly via the Kotlin DSL
        // in a single call across an arbitrary set, so we run one update per technical
        // code and sum the result. The set is small (<10 codes) so this is cheap.
        var total = 0L
        for (code in ErrorCode.TECHNICAL_FAILURE_CODES) {
            val touched = client.from("recipients").update(
                RecipientStatusUpdate(status = "pending", errorMessage = null),
            ) {
                filter {
                    eq("status", "failed")
                    eq("error_message", code)
                    gte("updated_at", cutoff)
                }
                select()
            }.decodeList<IdOnly>()
            total += touched.size
        }
        return total
    }

    // ---------------------------------------------------------------------------------------
    // Variations
    // ---------------------------------------------------------------------------------------

    suspend fun getActiveVariations(): List<MessageVariation> =
        client.from("message_variations")
            .select {
                filter { eq("is_active", true) }
                order("created_at", Order.ASCENDING)
            }
            .decodeList()

    suspend fun listAllVariations(): List<MessageVariation> =
        client.from("message_variations")
            .select {
                order("created_at", Order.ASCENDING)
            }
            .decodeList()

    // ---------------------------------------------------------------------------------------
    // Logs
    // ---------------------------------------------------------------------------------------

    suspend fun insertLog(
        deviceId: String,
        action: String,
        recipientId: String? = null,
        phone: String? = null,
        variationId: String? = null,
        status: String? = null,
        messageText: String? = null,
        errorMessage: String? = null,
        errorCode: String? = null,
        account: WaAccount? = null,
    ) {
        val row = SendLog(
            recipientId = recipientId,
            deviceId = deviceId,
            phone = phone,
            variationId = variationId,
            action = action,
            status = status,
            accountType = account?.wire(),
            messageText = messageText?.take(1000),
            errorMessage = errorMessage?.take(500),
            errorCode = errorCode,
        )
        client.from("send_logs").insert(row)
    }

    suspend fun listRecentLogs(limit: Long = 200): List<SendLog> =
        client.from("send_logs")
            .select {
                order("timestamp", Order.DESCENDING)
                limit(limit)
            }
            .decodeList()

    /**
     * 08.05.26: returns the last [limit] [LogAction.SCREEN_STATE] rows for this
     * device. Used by the Diagnostics screen so we can read the snapshot of every
     * unexpected screen WhatsApp showed without leaving the phone.
     */
    suspend fun listRecentScreenStateLogs(deviceId: String, limit: Long = 20): List<SendLog> =
        client.from("send_logs")
            .select {
                filter {
                    eq("device_id", deviceId)
                    eq("action", LogAction.SCREEN_STATE)
                }
                order("timestamp", Order.DESCENDING)
                limit(limit)
            }
            .decodeList()

    suspend fun listTodayLogsForDevice(deviceId: String, limit: Long = 500): List<SendLog> {
        val since = todayWorkdayStartUtcIso()
        return client.from("send_logs")
            .select {
                filter {
                    eq("device_id", deviceId)
                    gte("timestamp", since)
                }
                order("timestamp", Order.DESCENDING)
                limit(limit)
            }
            .decodeList()
    }

    /**
     * 13.05.26 — Stats used by the shadow-block detector.
     *
     * Returns (totalAttempts, notOnWhatsAppCount) for the given (device, account) over
     * the last [windowMinutes] minutes. An "attempt" is a `sent` row OR a `failed` row
     * (any error code). A "not_on_whatsapp" is specifically a row whose [SendLog.errorCode]
     * equals [ErrorCode.NOT_ON_WHATSAPP].
     *
     * Only `sent` and `failed` are counted — `claimed`, `chat_opened`, `recovered`,
     * `screen_state`, etc. are breadcrumbs that don't represent terminal outcomes.
     *
     * Notes on cost: this is one PostgREST call per loop tick per enabled account.
     * Compared to the existing `countSentTodayByAccount` call we already do every tick,
     * the additional cost is negligible.
     */
    suspend fun recentAccountFailureStats(
        deviceId: String,
        account: WaAccount,
        windowMinutes: Long,
    ): Pair<Int, Int> {
        val since = ZonedDateTime.now(ZoneId.of("UTC"))
            .minusMinutes(windowMinutes)
            .format(DateTimeFormatter.ISO_INSTANT)
        // Fetch (action, error_code) tuples for terminal rows only — we'll split the
        // counts client-side. The result set is tiny (at most ~hour of activity, one
        // phone tops out at ~80 rows / day / account) so doing the math here is cheap
        // and keeps the query expressible in a single PostgREST call.
        val rows: List<TerminalRow> = client.from("send_logs")
            .select(Columns.list("action", "error_code")) {
                filter {
                    eq("device_id", deviceId)
                    eq("account_type", account.wire())
                    gte("timestamp", since)
                    isIn("action", listOf(LogAction.SENT, LogAction.FAILED))
                }
                limit(500)
            }
            .decodeList()

        val total = rows.size
        val notOnWa = rows.count { it.errorCode == ErrorCode.NOT_ON_WHATSAPP }
        return total to notOnWa
    }

    /**
     * SOURCE OF TRUTH for today's quota. Counts how many `sent` actions this device has
     * logged for the given account since today's 10:00 local time. Used every loop tick
     * by the foreground service so we can't overshoot even if the `device_settings`
     * counter ever gets desynced.
     */
    suspend fun countSentTodayByAccount(deviceId: String, account: WaAccount): Int {
        val since = todayWorkdayStartUtcIso()
        return client.from("send_logs")
            .select(Columns.list("id")) {
                filter {
                    eq("device_id", deviceId)
                    eq("action", LogAction.SENT)
                    eq("account_type", account.wire())
                    gte("timestamp", since)
                }
            }
            .decodeList<IdOnly>()
            .size
    }

    // ---------------------------------------------------------------------------------------
    // Approval-gated reply queue
    // ---------------------------------------------------------------------------------------

    /**
     * Claims one approved outbound reply from `public.outbound_messages`. This is separate
     * from campaign `recipients` so AI-assisted replies never mutate campaign queue state.
     */
    suspend fun claimNextOutboundMessage(deviceId: String, account: WaAccount): OutboundMessage? {
        val args: JsonObject = buildJsonObject {
            put("p_device_id", deviceId)
            put("p_account_type", account.wire())
        }
        val list = client.postgrest
            .rpc("claim_next_outbound_message", args)
            .decodeList<OutboundMessage>()
        return list.firstOrNull()
    }

    suspend fun markOutboundSent(id: String, sentAtIso: String, account: WaAccount) {
        client.from("outbound_messages").update(
            OutboundMessageStatusUpdate(
                status = "sent",
                sentAt = sentAtIso,
                accountType = account.wire(),
            )
        ) {
            filter { eq("id", id) }
        }
    }

    suspend fun markOutboundFailed(id: String, error: String, account: WaAccount?) {
        client.from("outbound_messages").update(
            OutboundMessageStatusUpdate(
                status = "failed",
                errorMessage = error.take(500),
                accountType = account?.wire(),
            )
        ) {
            filter { eq("id", id) }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Device settings
    // ---------------------------------------------------------------------------------------

    suspend fun getOrCreateDeviceSettings(deviceId: String): DeviceSettings {
        val existing = client.from("device_settings")
            .select {
                filter { eq("device_id", deviceId) }
                limit(1)
            }
            .decodeList<DeviceSettings>()
        if (existing.isNotEmpty()) return existing.first()

        val row = DeviceSettings.defaultsFor(deviceId)
        client.from("device_settings").insert(row)
        return row
    }

    suspend fun patchDeviceSettings(deviceId: String, patch: DeviceSettingsPatch): DeviceSettings? {
        val result = client.from("device_settings").update(patch) {
            filter { eq("device_id", deviceId) }
            select()
        }.decodeList<DeviceSettings>()
        return result.firstOrNull()
    }

    suspend fun upsertDeviceSettings(settings: DeviceSettings) {
        client.from("device_settings").upsert(settings) {
            onConflict = "device_id"
        }
    }

    // ---------------------------------------------------------------------------------------
    // Stats for Dashboard / Diagnostics
    // ---------------------------------------------------------------------------------------

    @Serializable
    data class DashboardStats(
        val pending: Long,
        val sentTotal: Long,
        val failedTotal: Long,
        val sentTodayRegular: Int,
        val sentTodayBusiness: Int,
        val dailyLimitPerAccount: Int,
        val accountRegularEnabled: Boolean,
        val accountBusinessEnabled: Boolean,
        val isPaused: Boolean,
    )

    suspend fun getStats(deviceId: String): DashboardStats {
        val ds = getOrCreateDeviceSettings(deviceId)
        return DashboardStats(
            pending = countRecipientsByStatus("pending"),
            sentTotal = countRecipientsByStatus("sent"),
            failedTotal = countRecipientsByStatus("failed"),
            sentTodayRegular = countSentTodayByAccount(deviceId, WaAccount.REGULAR),
            sentTodayBusiness = countSentTodayByAccount(deviceId, WaAccount.BUSINESS),
            dailyLimitPerAccount = ds.dailyLimitPerAccount,
            accountRegularEnabled = ds.accountRegularEnabled,
            accountBusinessEnabled = ds.accountBusinessEnabled,
            isPaused = ds.isPaused,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Health check
    // ---------------------------------------------------------------------------------------

    suspend fun testConnection(): Result<Unit> = runCatching {
        client.from("message_variations")
            .select(Columns.list("id")) { limit(1) }
            .decodeList<IdOnly>()
        Unit
    }

    // ---------------------------------------------------------------------------------------
    // Dry-run mode (09.05.26)
    // ---------------------------------------------------------------------------------------
    // Fully isolated from production tables. Reads from `dry_run_recipients`, writes to
    // `dry_run_logs`. Production queries (quota counters, 48h dedup guard, forensics) never
    // see this data.

    /**
     * Atomic claim of the next test recipient. Wraps the `claim_next_dry_run_recipient`
     * RPC which uses `FOR UPDATE SKIP LOCKED` so two phones can run dry-mode in parallel
     * without grabbing the same row.
     *
     * Returns null if [com.whatsapp.sender.data.models.DryRunRecipient] table is empty
     * or all rows are inactive.
     */
    suspend fun claimNextDryRunRecipient(deviceId: String): DryRunRecipient? {
        val args = buildJsonObject { put("p_device_id", deviceId) }
        val response = client.postgrest.rpc("claim_next_dry_run_recipient", args)
        val rows = response.decodeList<DryRunClaimResult>()
        return rows.firstOrNull()?.let {
            DryRunRecipient(id = it.id, phone = it.phone)
        }
    }

    /**
     * Mirrors [insertLog] but writes to `dry_run_logs` and accepts a [wouldHaveSent]
     * flag. Production tables are NEVER touched.
     */
    suspend fun insertDryRunLog(
        deviceId: String,
        action: String,
        recipientId: String? = null,
        phone: String? = null,
        variationId: String? = null,
        status: String? = null,
        messageText: String? = null,
        errorMessage: String? = null,
        errorCode: String? = null,
        account: WaAccount? = null,
        wouldHaveSent: Boolean = false,
    ) {
        val row = DryRunLog(
            recipientId = recipientId,
            deviceId = deviceId,
            phone = phone,
            variationId = variationId,
            action = action,
            status = status,
            accountType = account?.wire(),
            messageText = messageText?.take(1000),
            errorMessage = errorMessage?.take(500),
            errorCode = errorCode,
            wouldHaveSent = wouldHaveSent,
        )
        client.from("dry_run_logs").insert(row)
    }

    /**
     * Recent dry-run logs for the diagnostics screen. Defaults to 200 most-recent rows.
     */
    suspend fun listRecentDryRunLogs(limit: Long = 200): List<DryRunLog> =
        client.from("dry_run_logs")
            .select {
                order("timestamp", Order.DESCENDING)
                limit(limit)
            }
            .decodeList()

    /** Active test phones — used for the Diagnostics "Dry-run targets" panel. */
    suspend fun listDryRunRecipients(): List<DryRunRecipient> =
        client.from("dry_run_recipients")
            .select {
                order("created_at", Order.ASCENDING)
            }
            .decodeList()

    /** How many dry-run rows currently active — drives the "test list empty" warning. */
    suspend fun countActiveDryRunRecipients(): Int =
        client.from("dry_run_recipients")
            .select(Columns.list("id")) {
                filter { eq("is_active", true) }
            }
            .decodeList<IdOnly>()
            .size

    @Serializable
    private data class DryRunClaimResult(val id: String, val phone: String)

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    @Serializable
    private data class IdOnly(val id: String)

    /**
     * Tiny projection used by [recentAccountFailureStats]. Only two columns travel over
     * the wire; the rest of `send_logs` is ignored. Kept @Serializable so the same row
     * shape works for both successful sends (errorCode == null) and failures.
     */
    @Serializable
    private data class TerminalRow(
        val action: String? = null,
        @kotlinx.serialization.SerialName("error_code")
        val errorCode: String? = null,
    )

    companion object {
        val LOG = LogAction

        private val ISO_UTC = DateTimeFormatter.ISO_INSTANT

        /**
         * Anchored to Israel local time: the most recent "today at 10:00" (or "yesterday
         * 10:00" if we're before 10:00 this morning). This is the "workday window" that
         * `count_sent_today_by_account` uses so the counter matches what the user sees on
         * the phone.
         */
        fun todayWorkdayStartUtcIso(): String {
            val zone = ZoneId.of("Asia/Jerusalem")
            val now = ZonedDateTime.now(zone)
            val todayAt10 = now.with(LocalTime.of(10, 0))
            val anchor = if (now.isBefore(todayAt10)) todayAt10.minusDays(1) else todayAt10
            return ISO_UTC.format(anchor.toInstant())
        }

        fun localDateIsoToday(): String = LocalDate.now(ZoneId.of("Asia/Jerusalem")).toString()
    }
}

/** `com.whatsapp` / `com.whatsapp.w4b` labels used in DB columns. */
fun WaAccount.wire(): String = when (this) {
    WaAccount.REGULAR -> "regular"
    WaAccount.BUSINESS -> "business"
}
