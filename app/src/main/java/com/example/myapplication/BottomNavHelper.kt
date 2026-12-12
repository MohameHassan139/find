package com.example.myapplication

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.example.myapplication.auth.TokenManager
import com.example.myapplication.chat.ui.conversations.ConversationsActivity
import com.example.myapplication.data.AppContainer
import com.example.myapplication.push.FcmService
import com.example.myapplication.utils.AppBadgeHelper
import com.example.myapplication.utils.AuthGuard
import com.example.myapplication.utils.SwipeRefreshHelper
import com.example.myapplication.widgets.LiquidGlassBottomBar
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class NavScreen { HOME, ADD, CHAT, NONE }

object BottomNavHelper {

    val chatBadgeCount = mutableIntStateOf(0)

    fun updateChatBadge(count: Int, context: Context? = null) {
        val safe = count.coerceAtLeast(0)
        chatBadgeCount.intValue = safe
        val effectiveContext = context ?: runCatching { App.instance }.getOrNull()
        if (effectiveContext != null) {
            FcmService.syncUnreadSummaryNotification(effectiveContext, safe)
        }
    }

    fun refreshChatBadge(activity: AppCompatActivity) {
        if (!TokenManager.isLoggedIn(activity)) {
            chatBadgeCount.intValue = 0
            (activity.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
            AppBadgeHelper.updateBadge(activity, 0)
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val result = AppContainer.chat.conversations()
                val list = result.getOrNull() ?: return@launch
                val totalUnread = list.sumOf { it.myUnread }
                withContext(Dispatchers.Main) {
                    chatBadgeCount.intValue = totalUnread
                    val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    if (totalUnread == 0) {
                        nm?.cancelAll()
                    } else {
                        list.filter { it.myUnread == 0 }.forEach { conv ->
                            nm?.cancel(conv.id.hashCode())
                        }
                    }
                    FcmService.syncUnreadSummaryNotification(activity, totalUnread)
                }
            } catch (_: Exception) {}
        }
    }

    fun setup(
        activity: AppCompatActivity,
        current: NavScreen,
        hazeState: HazeState? = null
    ) {
        val composeView = activity.findViewById<ComposeView>(R.id.cvBottomNav) ?: return

        refreshChatBadge(activity)

        composeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        composeView.setContent {
            val isDark = when (SettingsActivity.getSavedTheme(activity)) {
                SettingsActivity.THEME_DARK -> true
                SettingsActivity.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            LiquidGlassBottomBar(
                selectedTab = if (current == NavScreen.NONE) null else current,
                onTabSelected = { target ->
                    onTabClick(activity, current, target)
                },
                chatBadge = chatBadgeCount.intValue,
                hazeState = hazeState,
                isDark = isDark
            )
        }
    }

    private fun onTabClick(activity: AppCompatActivity, current: NavScreen, target: NavScreen) {
        when (target) {
            NavScreen.HOME -> {
                if (current == NavScreen.HOME) {
                    if (activity is MainActivity) {
                        SwipeRefreshHelper.performRefreshHaptic(activity)
                        activity.resetToHome()
                    }
                    return
                }
                val intent = Intent(activity, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("EXTRA_NAV_SCREEN", "HOME")
                }
                activity.startActivity(intent)
                @Suppress("DEPRECATION")
                activity.overridePendingTransition(0, 0)
            }
            NavScreen.ADD -> {
                if (current == NavScreen.ADD) return
                val targetIntent = Intent(activity, AddAdActivity::class.java)
                AuthGuard.requireLogin(activity, targetIntent) {
                    activity.startActivity(targetIntent)
                    @Suppress("DEPRECATION")
                    activity.overridePendingTransition(0, 0)
                }
            }
            NavScreen.CHAT -> {
                if (current == NavScreen.CHAT) {
                    if (activity is ConversationsActivity) {
                        activity.refreshFromTabTap()
                    }
                    return
                }
                val targetIntent = Intent(activity, ConversationsActivity::class.java)
                AuthGuard.requireLogin(activity, targetIntent) {
                    activity.startActivity(targetIntent)
                    @Suppress("DEPRECATION")
                    activity.overridePendingTransition(0, 0)
                }
            }
            NavScreen.NONE -> { /* no-op */ }
        }
    }
}
