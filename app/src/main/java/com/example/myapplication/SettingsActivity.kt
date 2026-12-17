package com.example.myapplication

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.viewModels
import com.example.myapplication.BaseActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.myapplication.utils.ThemeStore
import com.example.myapplication.SharedCategoriesViewModel
import com.example.myapplication.auth.TokenManager
import com.example.myapplication.utils.HomeHeaderHelper
import com.example.myapplication.utils.LocaleHelper
import com.example.myapplication.BottomNavHelper
import com.example.myapplication.NavScreen
import kotlinx.coroutines.launch
import com.example.myapplication.utils.toast
import com.example.myapplication.data.AppContainer
import com.example.myapplication.data.ApiResult

class SettingsActivity : BaseActivity() {

    private val sharedVm: SharedCategoriesViewModel by viewModels()

    companion object {
        const val THEME_LIGHT = ThemeStore.LIGHT
        const val THEME_DARK = ThemeStore.DARK
        const val THEME_SYSTEM = ThemeStore.SYSTEM

        /** Guards against re-applying the same appearance repeatedly. */
        private var lastAppliedTheme: String? = null
        private var lastAppliedAt = 0L

        fun saveTheme(context: Context, theme: String) {
            ThemeStore.save(context, theme)
        }

        fun getSavedTheme(context: Context): String {
            return ThemeStore.get(context)
        }

        fun applyTheme(context: Context) {
            val theme = getSavedTheme(context)
            val mode = when (theme) {
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }

            // Already in the requested mode — recreating the whole activity
            // stack again would be pointless (and used to loop on some OEMs).
            if (AppCompatDelegate.getDefaultNightMode() == mode) return

            // Extra safety net: never push the same appearance twice in quick
            // succession, even if something re-enters this method.
            val now = SystemClock.elapsedRealtime()
            if (theme == lastAppliedTheme && now - lastAppliedAt < 1500L) return
            lastAppliedTheme = theme
            lastAppliedAt = now

            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        LocaleHelper.applyLocale(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        HomeHeaderHelper.attach(this, findViewById(android.R.id.content), sharedVm.categories)
        BottomNavHelper.setup(this, NavScreen.NONE)

        setupAppBar()
        setupNavigation()
        setupNightMode()
        setupDeleteAccount()
    }

    override fun onResume() {
        super.onResume()
        setupNavigation()
        setupDeleteAccount()
        // State restoration can bring back a stale switch value after the
        // activity is recreated for a theme change; re-sync it from the saved
        // preference without applying anything.
        findViewById<SwitchCompat>(R.id.switchNightMode)?.let { syncNightModeSwitch(it) }
    }

    private fun setupAppBar() {
        findViewById<android.widget.ImageButton>(R.id.btnBack).setOnClickListener { finishWithPop() }
        findViewById<android.widget.ImageButton>(R.id.btnMenu).setOnClickListener { finishWithPop() }
    }

    private fun setupNavigation() {
        findViewById<android.view.View>(R.id.rowLanguage).setOnClickListener {
            startWithPush(Intent(this, LanguageActivity::class.java))
        }

        findViewById<android.view.View>(R.id.rowChannels).setOnClickListener {
            val target = Intent(this, CommunicationChannelsActivity::class.java)
            com.example.myapplication.utils.AuthGuard.requireLogin(this, target) {
                startWithPush(target)
            }
        }

        val rowBlocked = findViewById<android.view.View>(R.id.rowBlockedUsers)
        rowBlocked.visibility = android.view.View.VISIBLE
        rowBlocked.setOnClickListener {
            val target = Intent(this, com.example.myapplication.moderation.BlockedUsersActivity::class.java)
            com.example.myapplication.utils.AuthGuard.requireLogin(this, target) {
                startWithPush(target)
            }
        }

        // Privacy policy + terms: open for everyone, guests included.
        findViewById<android.view.View>(R.id.rowPrivacy).setOnClickListener {
            com.example.myapplication.utils.PolicyLinks.open(this, com.example.myapplication.utils.PolicyLinks.PRIVACY_URL)
        }
        findViewById<android.view.View>(R.id.rowTerms).setOnClickListener {
            com.example.myapplication.utils.PolicyLinks.open(this, com.example.myapplication.utils.PolicyLinks.TERMS_URL)
        }
    }

    private fun setupNightMode() {
        val switchNightMode = findViewById<SwitchCompat>(R.id.switchNightMode)

        // Initial value + tint come from the saved preference. Setting these
        // programmatically must never apply the theme.
        syncNightModeSwitch(switchNightMode)

        // A CompoundButton toggles itself before invoking its OnClickListener,
        // so this fires only for genuine user taps — never for state
        // restoration or programmatic updates. Using OnCheckedChangeListener
        // here meant a recreate could re-enter setDefaultNightMode() and loop
        // forever on some devices.
        switchNightMode.setOnClickListener {
            val dark = switchNightMode.isChecked
            updateSwitchTint(switchNightMode, dark)
            val theme = if (dark) THEME_DARK else THEME_LIGHT
            saveTheme(this, theme)
            applyTheme(this)
        }
    }

    /** Point the switch at the saved appearance without applying it. */
    private fun syncNightModeSwitch(switchNightMode: SwitchCompat) {
        val dark = getSavedTheme(this) == THEME_DARK
        if (switchNightMode.isChecked != dark) {
            switchNightMode.isChecked = dark
        }
        updateSwitchTint(switchNightMode, dark)
    }

    private fun updateSwitchTint(switchNightMode: SwitchCompat, dark: Boolean) {
        val color = ContextCompat.getColor(
            this,
            if (dark) R.color.toggle_active_green else R.color.switch_inactive_track
        )
        switchNightMode.trackTintList = ColorStateList.valueOf(color)
    }

    private fun setupDeleteAccount() {
        val btnDeleteAccount = findViewById<android.view.View>(R.id.btnDeleteAccount) ?: return
        if (!TokenManager.isLoggedIn(this)) {
            btnDeleteAccount.visibility = android.view.View.GONE
            return
        }
        btnDeleteAccount.visibility = android.view.View.VISIBLE
        btnDeleteAccount.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.settings_delete_account))
                .setMessage(getString(R.string.settings_delete_account_message))
                .setPositiveButton(getString(R.string.action_delete)) { _, _ ->
                    deleteAccountFromServer()
                }
                .setNegativeButton(getString(R.string.action_cancel), null)
                .show()
        }
    }

    private fun deleteAccountFromServer() {
        if (TokenManager.getToken(this).isNullOrEmpty()) {
            toast(R.string.login_required_first)
            return
        }

        lifecycleScope.launch {
            when (val result = AppContainer.auth.deleteAccount()) {
                is ApiResult.Success -> {
                    toast(result.data ?: getString(R.string.account_deleted_success))
                    TokenManager.clear(this@SettingsActivity)
                    startActivity(Intent(this@SettingsActivity, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                    })
                    finish()
                }
                is ApiResult.HttpError -> toast(result.message ?: getString(R.string.error_generic))
                is ApiResult.NetworkError -> toast(R.string.error_server_unreachable)
            }
        }
    }

}
