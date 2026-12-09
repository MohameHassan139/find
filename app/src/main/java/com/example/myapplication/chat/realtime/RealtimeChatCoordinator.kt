package com.example.myapplication.chat.realtime

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.example.myapplication.App
import com.example.myapplication.BottomNavHelper
import com.example.myapplication.auth.TokenManager
import com.example.myapplication.chat.model.ConversationUpdate
import com.example.myapplication.chat.model.Message
import com.example.myapplication.chat.utils.LastSentManager
import com.example.myapplication.data.AppContainer
import com.example.myapplication.push.FcmService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Ordering helper for sent-message delivery/read ticks (`sent < delivered < read`).
 */
object RealtimeStatus {
    fun rank(status: String?): Int = when (status) {
        "read" -> 2
        "delivered" -> 1
        else -> 0 // "sent" or null
    }

    /** Returns the higher-progressed status so ticks never move backwards. */
    fun upgrade(current: String?, incoming: String?): String? {
        if (incoming.isNullOrBlank()) return current
        if (current.isNullOrBlank()) return incoming
        return if (rank(incoming) > rank(current)) incoming else current
    }
}

sealed interface RealtimeUiEvent {
    data class MessageNew(
        val conversationId: String,
        val message: Message,
        val isFromMe: Boolean,
        val isOpenInChatScreen: Boolean
    ) : RealtimeUiEvent

    data class MessageStatusUpdated(
        val conversationId: String,
        val status: String
    ) : RealtimeUiEvent

    data class UserPresenceChanged(
        val userId: Int,
        val online: Boolean,
        val lastSeenAt: String?
    ) : RealtimeUiEvent

    data class ConversationUpdatesSynced(
        val updates: List<ConversationUpdate>,
        val isRejoinCatchUp: Boolean
    ) : RealtimeUiEvent
}

data class PresenceSnapshot(
    val isOnline: Boolean?,
    val lastSeenAt: String?
)

/**
 * Bridges [ProcessLifecycleOwner] foreground/background presence, [RealtimeClient] WebSocket
 * events, catch-up `/conversations/updates` calls, and active chat ViewModels.
 */
object RealtimeChatCoordinator {

    private const val PRESENCE_HEARTBEAT_MS = 30_000L
    private const val MAX_DEDUPE_IDS = 128

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = RealtimeClient(
        chatRepositoryProvider = { AppContainer.chat },
        onEvent = ::handleClientEvent
    )

    val isSocketJoined: StateFlow<Boolean> = client.isJoined

    private val _events = MutableSharedFlow<RealtimeUiEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<RealtimeUiEvent> = _events.asSharedFlow()

    private val presenceCache = ConcurrentHashMap<Int, PresenceSnapshot>()
    private val seenRealtimeMessageIds = LinkedHashSet<String>()

    @Volatile
    private var initialized = false

    @Volatile
    private var isForeground = false

    private var foregroundSessionJob: Job? = null

    fun init(application: Application) {
        if (initialized) return
        initialized = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                isForeground = true
                startForegroundSessionIfLoggedIn()
            }

            override fun onStop(owner: LifecycleOwner) {
                isForeground = false
                onAppBackgrounded()
            }
        })
    }

    /** Called immediately after OTP login succeeds while already in the foreground. */
    fun onLogin() {
        if (isForeground) {
            startForegroundSessionIfLoggedIn()
        }
    }

    /** Called when `GET /auth/me` populates a previously missing numeric user id. */
    fun onUserIdUpdated(userId: Int) {
        if (userId > 0 && isForeground && TokenManager.isLoggedIn(App.instance)) {
            client.start(userId)
        }
    }

    /**
     * Call right before revoking the token on explicit logout so the backend receives
     * `POST /presence {"online": false}` while the bearer token is still valid.
     */
    suspend fun reportOfflineBeforeLogout() {
        foregroundSessionJob?.cancel()
        foregroundSessionJob = null
        client.stop(clearConfig = true)
        if (TokenManager.isLoggedIn(App.instance)) {
            withTimeoutOrNull(2_000L) {
                runCatching { AppContainer.chat.reportPresence(online = false) }
            }
        }
    }

    /** Called from [TokenManager.clear] on logout, account deletion, or 401 session expiry. */
    fun onSessionCleared() {
        foregroundSessionJob?.cancel()
        foregroundSessionJob = null
        client.stop(clearConfig = true)
        presenceCache.clear()
        synchronized(seenRealtimeMessageIds) { seenRealtimeMessageIds.clear() }
        ioScope.launch(Dispatchers.Main) {
            BottomNavHelper.updateChatBadge(0)
        }
    }

    fun cachePresence(userId: Int, isOnline: Boolean?, lastSeenAt: String?) {
        if (userId <= 0) return
        val existing = presenceCache[userId]
        presenceCache[userId] = PresenceSnapshot(
            isOnline = isOnline ?: existing?.isOnline,
            lastSeenAt = lastSeenAt ?: existing?.lastSeenAt
        )
    }

    fun getCachedPresence(userId: Int): PresenceSnapshot? =
        if (userId > 0) presenceCache[userId] else null

    fun isMessageFromMe(msg: Message, myUserIdStr: String): Boolean {
        if (myUserIdStr.isEmpty()) return false
        val myIdInt = myUserIdStr.toIntOrNull()
        if (myIdInt != null && msg.senderUserId != null && msg.senderUserId != 0) {
            return msg.senderUserId == myIdInt
        }
        if (!msg.senderId.isNullOrEmpty()) {
            return msg.senderId == myUserIdStr
        }
        return false
    }

    private fun startForegroundSessionIfLoggedIn() {
        val context = App.instance
        if (!TokenManager.isLoggedIn(context)) return

        foregroundSessionJob?.cancel()
        foregroundSessionJob = ioScope.launch {
            // 1. Report online immediately, then open the WebSocket.
            runCatching { AppContainer.chat.reportPresence(online = true) }
            if (!isActive || !isForeground || !TokenManager.isLoggedIn(context)) return@launch

            var uid = TokenManager.getUserId(context).toIntOrNull() ?: 0
            if (uid <= 0) {
                uid = AppContainer.auth.fetchMe().getOrNull()?.id ?: 0
            }
            if (!isActive || !isForeground || !TokenManager.isLoggedIn(context)) return@launch
            if (uid > 0) {
                client.start(uid)
            }

            // Keep last_seen_at fresh within the 45-second online window while foregrounded.
            while (isActive && isForeground && TokenManager.isLoggedIn(context)) {
                delay(PRESENCE_HEARTBEAT_MS)
                if (!isActive || !isForeground || !TokenManager.isLoggedIn(context)) break
                runCatching { AppContainer.chat.reportPresence(online = true) }
            }
        }
    }

    private fun onAppBackgrounded() {
        foregroundSessionJob?.cancel()
        foregroundSessionJob = null
        client.stop(clearConfig = false)

        val context = App.instance
        if (TokenManager.isLoggedIn(context)) {
            // Application-scoped coroutine so it completes even after all Activities stop.
            ioScope.launch {
                runCatching { AppContainer.chat.reportPresence(online = false) }
            }
        }
    }

    private fun handleClientEvent(event: RealtimeEvent) {
        val context = App.instance
        if (!TokenManager.isLoggedIn(context)) return

        when (event) {
            is RealtimeEvent.ConnectedAndJoined -> {
                // Each time we (re)join, catch up once via GET /conversations/updates.
                ioScope.launch {
                    fetchAndPublishUpdates(isRejoinCatchUp = true)
                }
            }
            is RealtimeEvent.Disconnected -> Unit
            is RealtimeEvent.MessageNew -> {
                val myUserId = TokenManager.getUserId(context)
                val isFromMe = isMessageFromMe(event.message, myUserId)
                val isOpenInChat = FcmService.activeConversationId == event.conversationId

                if (isFromMe) {
                    LastSentManager.recordSent(
                        context,
                        event.conversationId,
                        event.message.text.orEmpty(),
                        event.message.isRead
                    )
                } else {
                    LastSentManager.recordReceived(
                        context,
                        event.conversationId,
                        event.message.text.orEmpty()
                    )
                }

                val firstTimeSeen = markMessageSeen(event.message.id)
                if (!firstTimeSeen && !isOpenInChat) return

                _events.tryEmit(
                    RealtimeUiEvent.MessageNew(
                        conversationId = event.conversationId,
                        message = event.message,
                        isFromMe = isFromMe,
                        isOpenInChatScreen = isOpenInChat
                    )
                )

                if (!isOpenInChat) {
                    val nextBadge = BottomNavHelper.chatBadgeCount.intValue + 1
                    if (!isFromMe) {
                        ioScope.launch(Dispatchers.Main) {
                            BottomNavHelper.updateChatBadge(nextBadge)
                        }
                        val msgText = event.message.text?.takeIf { it.isNotBlank() }
                        if (msgText != null) {
                            val title = context.getString(com.example.myapplication.R.string.app_name)
                            FcmService.postChatNotification(
                                context = context,
                                conversationId = event.conversationId,
                                title = title,
                                body = msgText,
                                badgeCount = nextBadge
                            )
                        }
                    }
                    // Calling GET /conversations/updates marks incoming messages delivered on the
                    // server (so the sender immediately sees grey ✓✓) and syncs exact unread total.
                    ioScope.launch {
                        fetchAndPublishUpdates(isRejoinCatchUp = false)
                    }
                }
            }
            is RealtimeEvent.MessageStatus -> {
                if (event.status == "read") {
                    LastSentManager.recordReadStatus(context, event.conversationId, true)
                }
                _events.tryEmit(
                    RealtimeUiEvent.MessageStatusUpdated(
                        conversationId = event.conversationId,
                        status = event.status
                    )
                )
            }
            is RealtimeEvent.Presence -> {
                val effectiveLastSeen = event.lastSeenAt?.takeIf { it.isNotBlank() }
                    ?: if (event.online) nowUtcIsoString() else presenceCache[event.userId]?.lastSeenAt
                cachePresence(event.userId, event.online, effectiveLastSeen)
                _events.tryEmit(
                    RealtimeUiEvent.UserPresenceChanged(
                        userId = event.userId,
                        online = event.online,
                        lastSeenAt = effectiveLastSeen
                    )
                )
            }
        }
    }

    private suspend fun fetchAndPublishUpdates(isRejoinCatchUp: Boolean) {
        if (!TokenManager.isLoggedIn(App.instance)) return
        val updates = AppContainer.chat.conversationUpdates().getOrNull() ?: return
        val totalUnread = updates.sumOf { it.myUnread ?: 0 }
        withContext(Dispatchers.Main) {
            BottomNavHelper.updateChatBadge(totalUnread)
        }
        _events.tryEmit(
            RealtimeUiEvent.ConversationUpdatesSynced(
                updates = updates,
                isRejoinCatchUp = isRejoinCatchUp
            )
        )
    }

    private fun markMessageSeen(messageId: String): Boolean = synchronized(seenRealtimeMessageIds) {
        if (!seenRealtimeMessageIds.add(messageId)) return false
        while (seenRealtimeMessageIds.size > MAX_DEDUPE_IDS) {
            val iterator = seenRealtimeMessageIds.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        true
    }

    private fun nowUtcIsoString(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }
}
