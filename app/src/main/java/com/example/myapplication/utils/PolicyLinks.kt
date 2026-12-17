package com.example.myapplication.utils

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Privacy policy + terms pages (App Store / Play: the privacy policy must be
 * reachable inside the app). Same URLs as the server config urls.privacy_ar /
 * urls.terms_ar and the iOS app.
 */
object PolicyLinks {
    const val PRIVACY_URL = "https://finds.sa/privacy"
    const val TERMS_URL = "https://finds.sa/terms"

    fun open(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            // No browser on the phone: nothing to open, never crash.
        }
    }
}
