package com.example.myapplication.auth

import android.content.Context
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import com.example.myapplication.R
import com.example.myapplication.utils.PolicyLinks

/**
 * "I agree to the Terms and the Privacy Policy" checkbox on the login screen.
 * The send-code button is off until it is ticked; the choice is remembered on
 * this phone (same behaviour as the iOS TermsConsentRow).
 */
object TermsConsent {
    private const val PREFS = "auth_prefs"
    private const val KEY = "terms_accepted"
    private val LINK_BLUE = Color.parseColor("#007AFF")

    fun isAccepted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    /** Fills the sentence with tappable links and wires the checkbox. */
    fun setup(checkBox: CheckBox, label: TextView, onChange: (Boolean) -> Unit) {
        val ctx = checkBox.context
        checkBox.isChecked = isAccepted(ctx)
        checkBox.setOnCheckedChangeListener { _, checked ->
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, checked).apply()
            onChange(checked)
        }
        val text = SpannableStringBuilder(ctx.getString(R.string.auth_agree_prefix))
        appendLink(text, ctx.getString(R.string.auth_agree_terms), PolicyLinks.TERMS_URL)
        text.append(ctx.getString(R.string.auth_agree_and))
        appendLink(text, ctx.getString(R.string.auth_agree_privacy), PolicyLinks.PRIVACY_URL)
        label.text = text
        label.movementMethod = LinkMovementMethod.getInstance()
        label.highlightColor = Color.TRANSPARENT
        // Tapping the plain words toggles the box, like a normal checkbox label.
        label.setOnClickListener { checkBox.toggle() }
    }

    private fun appendLink(out: SpannableStringBuilder, word: String, url: String) {
        val start = out.length
        out.append(word)
        out.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) = PolicyLinks.open(widget.context, url)
            override fun updateDrawState(ds: TextPaint) {
                ds.color = LINK_BLUE
                ds.isUnderlineText = true
            }
        }, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
