package com.example.myapplication.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.example.myapplication.R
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

        fun ensureChannel(context: Context) {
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

        /**
         * Full-color white background (#FFFFFF) + black Finds mark (#000000) bitmap
         * for notification largeIcon and legacy conversation icons.
         */
        fun getAppIconBitmap(context: Context): Bitmap? {
            return try {
                val size = 192
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.WHITE)
                val fg = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_foreground)
                if (fg != null) {
                    // Crop out the 18/108 (1/6) adaptive outer bleed so the black symbol fills cleanly
                    val bleed = size / 4
                    fg.setBounds(-bleed, -bleed, size + bleed, size + bleed)
                    fg.draw(canvas)
                } else {
                    val legacy = ContextCompat.getDrawable(context, R.mipmap.ic_launcher) ?: return null
                    legacy.setBounds(0, 0, size, size)
                    legacy.draw(canvas)
                }
                bitmap
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Adaptive white-background + black-symbol IconCompat so every Android 8+ OEM mask
         * (rounded square on ColorOS/One UI/HyperOS, circle on Pixel) renders a pure white
         * background with the black Finds symbol inside.
         */
        private fun getWhiteBgBlackSymbolIcon(context: Context): IconCompat? {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val size = 288
                    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(Color.WHITE)
                    val fg = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_foreground)
                    if (fg != null) {
                        fg.setBounds(0, 0, size, size)
                        fg.draw(canvas)
                        return IconCompat.createWithAdaptiveBitmap(bitmap)
                    }
                }
                getAppIconBitmap(context)?.let { IconCompat.createWithBitmap(it) }
            } catch (_: Exception) {
                getAppIconBitmap(context)?.let { IconCompat.createWithBitmap(it) }
            }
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
            val shortcutId = "chat_${conversationId?.takeIf { it.isNotBlank() } ?: "general"}"
            val brandIcon = getWhiteBgBlackSymbolIcon(appContext)
            val senderLabel = title.ifBlank { appContext.getString(R.string.app_name) }
            val sender = Person.Builder()
                .setName(senderLabel)
                .setKey(shortcutId)
                .apply { if (brandIcon != null) setIcon(brandIcon) }
                .build()

            runCatching {
                val shortcutIntent = Intent(openIntent).apply { action = Intent.ACTION_VIEW }
                val shortcut = ShortcutInfoCompat.Builder(appContext, shortcutId)
                    .setShortLabel(senderLabel)
                    .setLongLived(true)
                    .setPerson(sender)
                    .apply { if (brandIcon != null) setIcon(brandIcon) }
                    .setIntent(shortcutIntent)
                    .build()
                ShortcutManagerCompat.pushDynamicShortcut(appContext, shortcut)
            }

            val messagingStyle = NotificationCompat.MessagingStyle(sender)
                .addMessage(body, System.currentTimeMillis(), sender)

            val notification = NotificationCompat.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(getAppIconBitmap(appContext))
                .setColor(Color.WHITE)
                .setStyle(messagingStyle)
                .setShortcutId(shortcutId)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentTitle(senderLabel)
                .setContentText(body)
                .setNumber(safeBadge)
                .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()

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
         * Ensures Android 8+ launchers (such as Infinix XOS, Pixel, One UI, MIUI) always see an
         * active notification carrying `.setNumber(unreadCount)` whenever unread messages > 0,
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
            val shortcutId = "chat_summary"
            val brandIcon = getWhiteBgBlackSymbolIcon(appContext)
            val sender = Person.Builder()
                .setName(summaryTitle)
                .setKey(shortcutId)
                .apply { if (brandIcon != null) setIcon(brandIcon) }
                .build()

            runCatching {
                val shortcut = ShortcutInfoCompat.Builder(appContext, shortcutId)
                    .setShortLabel(summaryTitle)
                    .setLongLived(true)
                    .setPerson(sender)
                    .apply { if (brandIcon != null) setIcon(brandIcon) }
                    .setIntent(Intent(openIntent).apply { action = Intent.ACTION_VIEW })
                    .build()
                ShortcutManagerCompat.pushDynamicShortcut(appContext, shortcut)
            }

            val messagingStyle = NotificationCompat.MessagingStyle(sender)
                .addMessage(summaryBody, System.currentTimeMillis(), sender)

            val notification = NotificationCompat.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(getAppIconBitmap(appContext))
                .setColor(Color.WHITE)
                .setStyle(messagingStyle)
                .setShortcutId(shortcutId)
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
                .build()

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