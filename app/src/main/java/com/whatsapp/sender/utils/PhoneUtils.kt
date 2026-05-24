package com.whatsapp.sender.utils

object PhoneUtils {
    /**
     * Normalizes a phone number to international digits-only form expected by wa.me
     * (e.g. "+972-50 1234567" -> "972501234567").
     *
     * Does not guess the country code if the input has no leading '+' and no country prefix —
     * it just strips non-digit characters. The operator is expected to ingest E.164 numbers
     * into Supabase already.
     */
    fun normalize(raw: String): String =
        raw.filter { it.isDigit() }

    /** Returns true if the number is likely valid for wa.me (7..15 digits). */
    fun looksValid(raw: String): Boolean {
        val n = normalize(raw)
        return n.length in 7..15
    }
}
