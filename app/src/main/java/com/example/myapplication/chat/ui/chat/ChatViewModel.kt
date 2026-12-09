package com.example.myapplication.chat.ui.chat

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.example.myapplication.R
import com.example.myapplication.auth.TokenManager
import com.example.myapplication.chat.model.ConversationUpdate
import com.example.myapplication.chat.model.Message
import com.example.myapplication.chat.realtime.PresenceSnapshot
import com.example.myapplication.chat.realtime.RealtimeChatCoordinator
import com.example.myapplication.chat.realtime.RealtimeStatus
import com.example.myapplication.chat.realtime.RealtimeUiEvent
import com.example.myapplication.chat.utils.Result
import com.example.myapplication.data.ApiResult
import com.example.myapplication.data.AppContainer
import com.example.myapplication.push.FcmService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val chat = AppContainer.chat

    private val _messages = MutableLiveData<Result<List<Message>>>()
    val messages: LiveData<Result<List<Message>>> = _messages

    private val _sendResult = MutableLiveData<Result<Message>>()
    val sendResult: LiveData<Result<Message>> = _sendResult

    /** True while an older page exists beyond what's loaded (meta.has_more). */
    private val _hasMoreOlder = MutableLiveData(false)

    private val _otherUserPresence = MutableLiveData<PresenceSnapshot>()
    val otherUserPresence: LiveData<PresenceSnapshot> = _otherUserPresence

    private var conversationId: String = ""
    private var otherUserId: Int = 0
    private val messageList = mutableListOf<Message>()
    private var isLoadingOlder = false
    private var pollingStarted = false
    private var realtimeStarted = false
    private var hasPendingReadOnResume = false

    fun init(
        convId: String,
        otherUserId: Int = 0,
        initialLastSeen: String? = null,
        initialIsOnline: Boolean? = null
    ) {
        if (conversationId == convId) return
        conversationId = convId
        this.otherUserId = otherUserId

        val cached = RealtimeChatCoordinator.getCachedPresence(otherUserId)
        val startOnline = cached?.isOnline ?: initialIsOnline
        val startLastSeen = cached?.lastSeenAt ?: initialLastSeen
        if (cached == null && otherUserId > 0 && (initialIsOnline != null || !initialLastSeen.isNullOrEmpty())) {
            RealtimeChatCoordinator.cachePresence(otherUserId, initialIsOnline, initialLastSeen)
        }
        _otherUserPresence.value = PresenceSnapshot(startOnline, startLastSeen)

        loadMessages()
        markRead()
        observeRealtimeEvents()
        startPolling()
    }

    fun onScreenResumed() {
        if (hasPendingReadOnResume && conversationId.isNotEmpty()) {
            hasPendingReadOnResume = false
            markRead()
        }
    }

    /** Initial/replace load — newest `limit` messages, oldest-first. */
    fun loadMessages() {
        _messages.value = Result.Loading
        viewModelScope.launch {
            when (val result = chat.messages(conversationId, limit = INITIAL_PAGE_SIZE)) {
                is ApiResult.Success -> {
                    messageList.clear()
                    val fetched = result.data?.data.orEmpty()
                    messageList.addAll(fetched)
                    learnOtherUserIdIfMissing(fetched)
                    _hasMoreOlder.value = result.data?.meta?.hasMore ?: false
                    _messages.value = Result.Success(messageList.toList())
                }
                is ApiResult.HttpError -> _messages.value = Result.Error(
                    when (result.code) {
                        401 -> getApplication<Application>().getString(R.string.error_unauthorized)
                        404 -> getApplication<Application>().getString(R.string.chat_not_found)
                        else -> getApplication<Application>().getString(R.string.chat_load_messages_failed)
                    }, result.code
                )
                is ApiResult.NetworkError -> _messages.value = Result.Error(
                    getApplication<Application>().getString(R.string.error_network_check_connection)
                )
            }
        }
    }

    /** Silent incremental sync for push wakeups when history is already visible. */
    fun refreshMessagesSilently() {
        if (messageList.isEmpty()) {
            loadMessages()
        } else {
            viewModelScope.launch { pollMessagesOnce() }
        }
    }

    /** Loads the previous page of history — call when the user scrolls to the top. */
    fun loadOlderMessages() {
        val oldestId = messageList.firstOrNull()?.id ?: return
        if (isLoadingOlder || _hasMoreOlder.value != true) return
        isLoadingOlder = true
        viewModelScope.launch {
            // On failure stay silent — the user can just scroll up again to retry.
            chat.messages(conversationId, before = oldestId).getOrNull()?.let { body ->
                val knownIds = messageList.map { it.id }.toSet()
                val older = body.data.orEmpty().filter { it.id !in knownIds }
                if (older.isNotEmpty()) {
                    messageList.addAll(0, older)
                    learnOtherUserIdIfMissing(older)
                    _messages.value = Result.Success(messageList.toList())
                }
                _hasMoreOlder.value = body.meta?.hasMore ?: false
            }
            isLoadingOlder = false
        }
    }

    fun sendMessage(body: String) {
        if (body.isBlank()) return
        _sendResult.value = Result.Loading
        viewModelScope.launch {
            when (val result = chat.send(conversationId, body)) {
                is ApiResult.Success -> result.data?.let { msg ->
                    // Deduplicate by id in case the WebSocket `message.new` frame arrived first.
                    if (upsertMessage(msg)) {
                        _messages.value = Result.Success(messageList.toList())
                    }
                    _sendResult.value = Result.Success(msg)
                }
                is ApiResult.HttpError -> _sendResult.value = Result.Error(
                    getApplication<Application>().getString(R.string.chat_send_failed)
                )
                is ApiResult.NetworkError -> _sendResult.value = Result.Error(
                    getApplication<Application>().getString(R.string.chat_send_network_failed)
                )
            }
        }
    }

    private fun markRead() {
        viewModelScope.launch {
            chat.markRead(conversationId)
        }
    }

    private fun observeRealtimeEvents() {
        if (realtimeStarted) return
        realtimeStarted = true
        viewModelScope.launch {
            RealtimeChatCoordinator.events.collect { event ->
                when (event) {
                    is RealtimeUiEvent.MessageNew -> {
                        if (event.conversationId != conversationId) return@collect
                        learnOtherUserIdIfMissing(listOf(event.message))
                        if (upsertMessage(event.message)) {
                            _messages.value = Result.Success(messageList.toList())
                        }
                        if (!event.isFromMe) {
                            if (event.isOpenInChatScreen || FcmService.activeConversationId == conversationId) {
                                markRead()
                            } else {
                                hasPendingReadOnResume = true
                            }
                        }
                    }
                    is RealtimeUiEvent.MessageStatusUpdated -> {
                        if (event.conversationId != conversationId) return@collect
                        val myUserId = TokenManager.getUserId(getApplication())
                        var changed = false
                        for (i in messageList.indices) {
                            val msg = messageList[i]
                            if (RealtimeChatCoordinator.isMessageFromMe(msg, myUserId)) {
                                val current = msg.status ?: if (msg.isRead) "read" else "sent"
                                val upgraded = RealtimeStatus.upgrade(current, event.status)
                                if (upgraded != msg.status) {
                                    messageList[i] = msg.copy(status = upgraded)
                                    changed = true
                                }
                            }
                        }
                        if (changed) {
                            _messages.value = Result.Success(messageList.toList())
                        }
                    }
                    is RealtimeUiEvent.UserPresenceChanged -> {
                        if (otherUserId > 0 && event.userId == otherUserId) {
                            val current = _otherUserPresence.value
                            _otherUserPresence.value = PresenceSnapshot(
                                isOnline = event.online,
                                lastSeenAt = event.lastSeenAt ?: current?.lastSeenAt
                            )
                        }
                    }
                    is RealtimeUiEvent.ConversationUpdatesSynced -> {
                        event.updates.find { it.id == conversationId }?.let { applyConversationUpdate(it) }
                        if (event.isRejoinCatchUp) {
                            pollMessagesOnce()
                        }
                    }
                }
            }
        }
    }

    /**
     * Polls for new messages every 5s when realtime is disconnected/disabled, or slows down
     * to 30s as a safety net while the WebSocket channel is joined.
     */
    private fun startPolling() {
        if (pollingStarted) return
        pollingStarted = true
        viewModelScope.launch {
            while (true) {
                if (RealtimeChatCoordinator.isSocketJoined.value) {
                    // Wait 30s while joined, or wake immediately if the socket drops mid-interval.
                    withTimeoutOrNull(JOINED_POLL_INTERVAL_MS) {
                        RealtimeChatCoordinator.isSocketJoined.first { !it }
                    }
                    if (!RealtimeChatCoordinator.isSocketJoined.value) {
                        delay(FALLBACK_POLL_INTERVAL_MS)
                    }
                } else {
                    delay(FALLBACK_POLL_INTERVAL_MS)
                }

                try {
                    val updates = chat.conversationUpdates().getOrNull()
                    updates?.find { it.id == conversationId }?.let { applyConversationUpdate(it) }
                } catch (_: Exception) {}

                pollMessagesOnce()
            }
        }
    }

    private suspend fun pollMessagesOnce() {
        val body = chat.messages(conversationId, limit = INITIAL_PAGE_SIZE).getOrNull() ?: return
        val responseMessages = body.data.orEmpty()
        if (responseMessages.isEmpty()) return

        learnOtherUserIdIfMissing(responseMessages)
        val myUserId = TokenManager.getUserId(getApplication())
        var hasChanges = false
        var hasNewIncoming = false

        val knownIds = messageList.map { it.id }.toSet()
        for (incoming in responseMessages) {
            if (incoming.id !in knownIds) {
                messageList.add(incoming)
                hasChanges = true
                if (!RealtimeChatCoordinator.isMessageFromMe(incoming, myUserId)) {
                    hasNewIncoming = true
                }
            } else {
                val idx = messageList.indexOfFirst { it.id == incoming.id }
                if (idx != -1) {
                    val existing = messageList[idx]
                    val mergedStatus = RealtimeStatus.upgrade(existing.status, incoming.status)
                    val merged = incoming.copy(status = mergedStatus)
                    if (merged != existing) {
                        messageList[idx] = merged
                        hasChanges = true
                    }
                }
            }
        }

        if (hasNewIncoming) {
            if (FcmService.activeConversationId == conversationId) {
                markRead()
            } else {
                hasPendingReadOnResume = true
            }
        }
        if (hasChanges) {
            _messages.value = Result.Success(messageList.toList())
        }
    }

    private fun applyConversationUpdate(update: ConversationUpdate) {
        if (update.otherUserLastSeenAt == null && update.otherUserOnline == null) return
        val current = _otherUserPresence.value
        val nextOnline = update.otherUserOnline ?: current?.isOnline
        val nextLastSeen = update.otherUserLastSeenAt ?: current?.lastSeenAt
        if (otherUserId > 0) {
            RealtimeChatCoordinator.cachePresence(otherUserId, nextOnline, nextLastSeen)
        }
        val next = PresenceSnapshot(nextOnline, nextLastSeen)
        if (next != current) {
            _otherUserPresence.value = next
        }
    }

    private fun upsertMessage(msg: Message): Boolean {
        val idx = messageList.indexOfFirst { it.id == msg.id }
        return if (idx == -1) {
            messageList.add(msg)
            true
        } else {
            val existing = messageList[idx]
            val mergedStatus = RealtimeStatus.upgrade(existing.status, msg.status)
            val merged = msg.copy(status = mergedStatus)
            if (merged != existing) {
                messageList[idx] = merged
                true
            } else {
                false
            }
        }
    }

    private fun learnOtherUserIdIfMissing(messages: List<Message>) {
        if (otherUserId > 0) return
        val myUserId = TokenManager.getUserId(getApplication())
        val peerId = messages.firstOrNull {
            !RealtimeChatCoordinator.isMessageFromMe(it, myUserId) && (it.senderUserId ?: 0) > 0
        }?.senderUserId ?: return
        otherUserId = peerId
        RealtimeChatCoordinator.getCachedPresence(peerId)?.let { cached ->
            val current = _otherUserPresence.value
            _otherUserPresence.value = PresenceSnapshot(
                isOnline = cached.isOnline ?: current?.isOnline,
                lastSeenAt = cached.lastSeenAt ?: current?.lastSeenAt
            )
        }
    }

    suspend fun setFavorite(isFavorite: Boolean): Boolean =
        chat.setFavorite(conversationId, isFavorite).isSuccess

    suspend fun deleteConversation(): Boolean =
        chat.delete(conversationId).isSuccess

    private companion object {
        const val INITIAL_PAGE_SIZE = 50
        const val FALLBACK_POLL_INTERVAL_MS = 5_000L
        const val JOINED_POLL_INTERVAL_MS = 30_000L
    }
}
