package com.example.myapplication.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import com.example.myapplication.R

/**
 * Menu > "Contact us": opens the support chat when WhatsApp is installed. Without it,
 * shows the number and email inside the app: without WhatsApp a wa.me page can stay
 * blank or fail, and AppGallery rejected 1.0.0 because this row did nothing.
 * Same number as the iOS app and the server config urls.support_whatsapp.
 */
object SupportContact {
    private const val WHATSAPP = "+966581214241"
    private const val EMAIL = "admin@finds.sa"

    fun open(context: Context) {
        val chat = whatsAppIntent(WHATSAPP, context.getString(R.string.contact_whatsapp_message))
        if (!context.tryOpenInWhatsApp(chat)) showDetails(context)
    }

    private fun showDetails(context: Context) {
        AlertDialog.Builder(context)
            .setTitle(R.string.menu_contact)
            // Left-to-right marks keep the "+" in front of the number in Arabic.
            .setMessage("\u200E$WHATSAPP\n\u200E$EMAIL")
            .setPositiveButton(R.string.contact_copy_number) { _, _ -> context.copyText(WHATSAPP) }
            .setNeutralButton(R.string.contact_email) { _, _ ->
                if (!context.tryOpen(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$EMAIL")))) context.copyText(EMAIL)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
