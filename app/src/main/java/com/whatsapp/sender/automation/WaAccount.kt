package com.whatsapp.sender.automation

/**
 * One of the two WhatsApp accounts that can co-exist on a single device.
 * Each has its own daily quota (40 messages, 4 rounds x 10) on the 02.05.26 schedule.
 */
enum class WaAccount {
    REGULAR,
    BUSINESS,
}
