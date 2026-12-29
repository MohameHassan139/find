package com.example.myapplication.utils

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.example.myapplication.R

/** Short/long toast in one call instead of `Toast.makeText(...).show()` everywhere. */
fun Context.toast(message: CharSequence, long: Boolean = false) {
    Toast.makeText(this, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
}

fun Context.toast(@StringRes message: Int, long: Boolean = false) {
    toast(getString(message), long)
}

/** False instead of a crash when no app on the phone can handle [intent]. */
fun Context.tryOpen(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
}

/** Copies [text] and says so in a dialog (a toast is easy to miss) — for phones with no app to open it. */
fun Context.copyText(text: String) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(text, text))
    AlertDialog.Builder(this)
        // Left-to-right mark keeps the "+" of a phone number in front in Arabic.
        .setMessage(getString(R.string.contact_copied, "\u200E$text"))
        .setPositiveButton(R.string.action_ok, null)
        .show()
}

/** wa.me link for a phone number in any format, with an optional ready message. */
fun whatsAppIntent(phone: String, message: String? = null): Intent {
    val text = message?.let { "?text=" + Uri.encode(it) }.orEmpty()
    return Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + phone.filter(Char::isDigit) + text))
}

/** Opens [intent] in WhatsApp or WhatsApp Business; false when neither is installed. */
fun Context.tryOpenInWhatsApp(intent: Intent): Boolean =
    listOf("com.whatsapp", "com.whatsapp.w4b").any { tryOpen(Intent(intent).setPackage(it)) }
