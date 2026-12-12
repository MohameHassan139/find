package com.example.myapplication.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.example.myapplication.R
import java.util.Locale
import com.example.myapplication.chat.ui.conversations.ConversationsActivity
import com.example.myapplication.data.AppContainer
import com.example.myapplication.utils.AppBadgeHelper
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android counterpart to the iOS AppDelegate's UNUserNotificationCenter handling: caches/
 * uploads the push token, and on a new-message push, shows a notification that deep-links
 * into the conversation on tap (mirroring iOS's `conversation_id` / openConversationFromPush
 * handling). Inert until google-services.json is added — see app/build.gradle.kts.
 */
class FcmService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        const val EXTRA_OPEN_CONVERSATION_ID = "extra_open_conversation_id"
        private const val SUMMARY_NOTIFICATION_ID = 0x46494E44 // "FIND"

        @Volatile
        var activeConversationId: String? = null

        /**
         * Returns `true` when the device's SystemUI natively displays the full-color Launcher
         * App Icon (`@mipmap/ic_launcher`) on standard notifications (so we should NOT use
         * `MessagingStyle`, avoiding Android's secondary bottom-corner conversation badge).
         *
         * Returns `false` on Stock AOSP / Material You notification shades (such as Pixel on
         * Android 12–15 or Xiaomi HyperOS when set to "Android" notification style), where
         * standard notifications render a monochrome wallpaper-tinted circle unless
         * `MessagingStyle` provides the full-color white-and-black brand icon.
         */
        private fun systemShowsNativeAppIcon(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 36) return true

            val oem = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.ROOT)
            if (oem.contains("infinix") ||
                oem.contains("tecno") ||
                oem.contains("itel") ||
                oem.contains("transsion") ||
                oem.contains("oppo") ||
                oem.contains("realme") ||
                oem.contains("oneplus") ||
                oem.contains("vivo") ||
                oem.contains("iqoo") ||
                oem.contains("huawei") ||
                oem.contains("honor")
            ) {
                return true
            }

            if (oem.contains("samsung")) {
                val defaultVal = if (Build.VERSION.SDK_INT >= 34) 1 else 0
                val showAppIcon = runCatching {
                    Settings.System.getInt(
                        context.contentResolver,
                        "show_notification_app_icon",
                        defaultVal
                    )
                }.getOrDefault(defaultVal)
                return showAppIcon == 1
            }

            if (oem.contains("xiaomi") || oem.contains("redmi") || oem.contains("poco")) {
                val style = runCatching {
                    Settings.System.getInt(
                        context.contentResolver,
                        "status_bar_notification_style",
                        1
                    )
                }.getOrDefault(1)
                return style == 0
            }

            return false
        }

        private fun purgeLegacyBitmapShortcuts(context: Context) {
            runCatching {
                val legacyIds = ShortcutManagerCompat.getDynamicShortcuts(context)
                    .map { it.id }
                    .filter { it.startsWith("chat_") }
                if (legacyIds.isNotEmpty()) {
                    ShortcutManagerCompat.removeDynamicShortcuts(context, legacyIds)
                }
            }
        }

        fun ensureChannel(context: Context) {
            purgeLegacyBitmapShortcuts(context.applicationContext)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channelId = context.getString(R.string.notif_channel_chat_id)
            if (manager.getNotificationChannel(channelId) != null) return
            val channel = NotificationChannel(
                channelId,
                context.getString(R.string.notif_channel_chat_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_chat_description)
                setShowBadge(true)
            }
            manager.createNotificationChannel(channel)
        }

        fun postChatNotification(
            context: Context,
            conversationId: String?,
            title: String,
            body: String,
            badgeCount: Int
        ) {
            val appContext = context.applicationContext
            ensureChannel(appContext)

            val openIntent = Intent(appContext, ConversationsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (!conversationId.isNullOrBlank()) {
                    putExtra(EXTRA_OPEN_CONVERSATION_ID, conversationId)
                }
            }
            val requestCode = conversationId?.takeIf { it.isNotBlank() }?.hashCode()
                ?: System.currentTimeMillis().toInt()
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                requestCode,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val safeBadge = badgeCount.coerceAtLeast(1)
            val channelId = appContext.getString(R.string.notif_channel_chat_id)
            val senderLabel = title.ifBlank { appContext.getString(R.string.app_name) }

            val builder = NotificationCompat.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(Color.BLACK)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentTitle(senderLabel)
                .setContentText(body)
                .setNumber(safeBadge)
                .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)

            if (systemShowsNativeAppIcon(appContext)) {
                runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(appContext) }
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
            } else {
                val shortcutId = "finds_chat_${conversationId?.takeIf { it.isNotBlank() } ?: "general"}"
                val brandIcon = IconCompat.createWithResource(appContext, R.drawable.ic_notification_brand)
                val sender = Person.Builder()
                    .setName(senderLabel)
                    .setKey(shortcutId)
                    .setIcon(brandIcon)
                    .build()

                runCatching {
                    val shortcutIntent = Intent(openIntent).apply { action = Intent.ACTION_VIEW }
                    val shortcut = ShortcutInfoCompat.Builder(appContext, shortcutId)
                        .setShortLabel(senderLabel)
                        .setLongLived(true)
                        .setPerson(sender)
                        .setIcon(brandIcon)
                        .setIntent(shortcutIntent)
                        .build()
                    ShortcutManagerCompat.pushDynamicShortcut(appContext, shortcut)
                }

                val messagingStyle = NotificationCompat.MessagingStyle(sender)
                    .addMessage(body, System.currentTimeMillis(), sender)
                builder.setStyle(messagingStyle).setShortcutId(shortcutId)
            }

            val notification = builder.build()

            AppBadgeHelper.updateBadge(appContext, safeBadge, notification)

            val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    appContext,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            if (hasPermission) {
                NotificationManagerCompat.from(appContext).cancel(SUMMARY_NOTIFICATION_ID)
                NotificationManagerCompat.from(appContext).notify(requestCode, notification)
            }
        }

        /**
         * Ensures Android 8+ launchers (such as Infinix XOS, Pixel, One UI, MIUI/HyperOS) always see
         * an active notification carrying `.setNumber(unreadCount)` whenever unread messages > 0,
         * even if the app was launched before any push arrived in this session.
         */
        fun syncUnreadSummaryNotification(context: Context, unreadCount: Int) {
            val appContext = context.applicationContext
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            if (unreadCount <= 0) {
                nm.cancelAll()
                AppBadgeHelper.updateBadge(appContext, 0)
                return
            }

            val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    appContext,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                AppBadgeHelper.updateBadge(appContext, unreadCount)
                return
            }

            // If there is already a live chat notification in the tray (other than our silent summary),
            // check whether we only need to update the silent summary or keep existing ones.
            val otherActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.activeNotifications.any { it.id != SUMMARY_NOTIFICATION_ID }
            } else {
                false
            }
            if (otherActive) {
                nm.cancel(SUMMARY_NOTIFICATION_ID)
                AppBadgeHelper.updateBadge(appContext, unreadCount)
                return
            }

            ensureChannel(appContext)
            val openIntent = Intent(appContext, ConversationsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                SUMMARY_NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val channelId = appContext.getString(R.string.notif_channel_chat_id)
            val summaryTitle = appContext.getString(R.string.app_name)
            val summaryBody = appContext.getString(R.string.notif_unread_messages_summary, unreadCount)

            val builder = NotificationCompat.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(Color.BLACK)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentTitle(summaryTitle)
                .setContentText(summaryBody)
                .setNumber(unreadCount)
                .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            if (systemShowsNativeAppIcon(appContext)) {
                runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(appContext) }
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(summaryBody))
            } else {
                val shortcutId = "finds_chat_summary"
                val brandIcon = IconCompat.createWithResource(appContext, R.drawable.ic_notification_brand)
                val sender = Person.Builder()
                    .setName(summaryTitle)
                    .setKey(shortcutId)
                    .setIcon(brandIcon)
                    .build()

                runCatching {
                    val shortcut = ShortcutInfoCompat.Builder(appContext, shortcutId)
                        .setShortLabel(summaryTitle)
                        .setLongLived(true)
                        .setPerson(sender)
                        .setIcon(brandIcon)
                        .setIntent(Intent(openIntent).apply { action = Intent.ACTION_VIEW })
                        .build()
                    ShortcutManagerCompat.pushDynamicShortcut(appContext, shortcut)
                }

                val messagingStyle = NotificationCompat.MessagingStyle(sender)
                    .addMessage(summaryBody, System.currentTimeMillis(), sender)
                builder.setStyle(messagingStyle).setShortcutId(shortcutId)
            }

            val notification = builder.build()

            AppBadgeHelper.updateBadge(appContext, unreadCount, notification)
            NotificationManagerCompat.from(appContext).notify(SUMMARY_NOTIFICATION_ID, notification)
        }
    }

    /**
     * Routes hybrid `notification` + `data` FCM payloads through [onMessageReceived] even when
     * the app is in the background, so every push uses our white-background + black-symbol
     * MessagingStyle icon, badge counter, and conversation deep-link instead of the plain
     * system fallback circle.
     */
    override fun handleIntent(intent: Intent?) {
        if (intent == null) {
            super.handleIntent(null)
            return
        }
        val extras = intent.extras
        val isFcmNotif = extras != null &&
            (extras.getString("gcm.n.e") == "1" || extras.getString("gcm.notification.e") == "1")
        if (isFcmNotif) {
            val cleanIntent = Intent(intent)
            val notifTitle = extras.getString("gcm.n.title") ?: extras.getString("gcm.notification.title")
            val notifBody = extras.getString("gcm.n.body") ?: extras.getString("gcm.notification.body")
            if (extras.getString("title").isNullOrEmpty() && !notifTitle.isNullOrEmpty()) {
                cleanIntent.putExtra("title", notifTitle)
            }
            if (extras.getString("body").isNullOrEmpty() && !notifBody.isNullOrEmpty()) {
                cleanIntent.putExtra("body", notifBody)
            }
            cleanIntent.removeExtra("gcm.n.e")
            cleanIntent.removeExtra("gcm.notification.e")
            super.handleIntent(cleanIntent)
            return
        }
        super.handleIntent(intent)
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        PushTokenManager.cacheToken(applicationContext, token)
        serviceScope.launch { PushTokenManager.uploadIfNeeded(applicationContext) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val conversationId = message.data["conversation_id"] ?: message.data["target_id"]
        PushEvents.notifyMessageReceived(conversationId ?: "")

        // If the user is currently looking at this conversation, do not show a notification banner
        if (!conversationId.isNullOrBlank() && conversationId == activeConversationId) {
            return
        }

        val body = message.notification?.body ?: message.data["body"] ?: return
        val title = message.notification?.title ?: message.data["title"] ?: getString(R.string.app_name)

        val payloadBadge = (message.data["unread_count"] ?: message.data["badge"])?.toIntOrNull()
        val fetchedUnread = payloadBadge ?: runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(2500L) {
                runCatching {
                    val convs = AppContainer.chat.conversations().getOrNull()
                    val nm = applicationContext.getSystemService(NotificationManager::class.java)
                    convs?.filter { it.myUnread == 0 }?.forEach { readConv ->
                        nm?.cancel(readConv.id.hashCode())
                    }
                    convs?.sumOf { it.myUnread }
                }.getOrNull()
            }
        }
        val badgeCount = (fetchedUnread ?: (AppBadgeHelper.lastKnownCount + 1)).coerceAtLeast(1)

        postChatNotification(
            context = applicationContext,
            conversationId = conversationId,
            title = title,
            body = body,
            badgeCount = badgeCount
        )
    }
}