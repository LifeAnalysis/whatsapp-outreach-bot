package com.whatsapp.sender.utils

import android.content.Context
import android.content.pm.PackageManager

/**
 * Thin wrapper around PackageManager for the two WhatsApp flavors the sender supports.
 *
 * 02.05.26: the caller now passes an explicit package and the service keeps per-account
 * quotas, so we no longer need a fallback-picker helper.
 */
object WhatsAppUtils {

    fun isInstalled(context: Context, pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun isWhatsAppInstalled(context: Context): Boolean =
        isInstalled(context, Constants.PKG_WHATSAPP)

    fun isWhatsAppBusinessInstalled(context: Context): Boolean =
        isInstalled(context, Constants.PKG_WHATSAPP_BUSINESS)
}
