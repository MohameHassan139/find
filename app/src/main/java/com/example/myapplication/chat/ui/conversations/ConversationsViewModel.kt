package com.example.myapplication.chat.ui.conversations

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.example.myapplication.BottomNavHelper
import com.example.myapplication.R
import com.example.myapplication.auth.TokenManager
import com.example.myapplication.chat.model.Conversation
import com.example.myapplication.chat.model.ConversationUpdate
import com.example.myapplication.chat.realtime.RealtimeChatCoordinator
import com.example.myapplication.chat.realtime.RealtimeStatus
import com.example.myapplication.chat.realtime.RealtimeUiEvent
import com.example.myapplication.chat.utils.DateUtils
import com.example.myapplication.chat.utils.LastSentManager
import com.example.myapplication.chat.utils.Result
import com.example.myapplication.data.ApiResult
import com.example.myapplication.data.AppContainer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ConversationsViewModel(app: Application) : AndroidViewModel(app) {

    private val chat = AppContainer.chat

    private val _conversations = MutableLiveData<Result<List<Conversation>>>()
    val conversations: LiveData<Result<List<Conversation>>> = _conversations

    /** Full server conversation list before grouping multiple threads with the same user. */
    private var rawConversations: List<Conversation> = emptyList()
    private var allConversations: List<Conversation> = emptyList()
    private var currentFilter = Filter.ALL
    private var pollingStarted = false
    private var realtimeStarted = false

    enum class Filter { ALL, UNREAD, FAVORITE }

    init {
        loadConversations()
        observeRealtimeEvents()
        startPolling()
    }

    fun loadConversations(isPullToRefresh: Boolean = false, onComplete: (() -> Unit)? = null) {
        if (!isPullToRefresh && allConversations.isEmpty()) {
            _conversations.value = Result.Loading
        }
        viewModelScope.launch {
            try {
                when (val result = chat.conversations()) {
                    is ApiResult.Success -> {
                        val previous = rawConversations.associateBy { it.id }
                        val merged = result.data.map { fresh ->
                            val old = previous[fresh.id]
                            if (old != null && DateUtils.isSameInstant(old.lastMessageAt, fresh.lastMessageAt)) {
                                fresh.copy(
                                    lastMessageSenderUserId = fresh.lastMessageSenderUserId ?: old.lastMessageSenderUserId,
                                    lastMessageStatus = RealtimeStatus.upgrade(
                                        old.lastMessageStatus,
                                        fresh.lastMessageStatus
                                    )
                                )
                            } else fresh
                        }
                        publishRawConversations(merged)
                    }
                    is ApiResult.HttpError -> {
                        if (!isPullToRefresh && allConversations.isEmpty()) {
                            _conversations.value = Result.Error(
                                when (result.code) {
                                    401 -> getApplication<Application>().getString(R.string.error_unauthorized_relogin)
                                    404 -> getApplication<Application>().getString(R.string.chat_conversations_not_found)
                                    500 -> getApplication<Application>().getString(R.string.error_server_try_again)
                                    else -> getApplication<Application>().getString(R.string.error_failed_to_load, result.code)
                                }, result.code
                            )
                        }
                    }
                    is ApiResult.NetworkError -> {
                        if (!isPullToRefresh && allConversations.isEmpty()) {
                            _conversations.value = Result.Error(
                                getApplication<Application>().getString(R.string.error_network_check_connection)
                            )
                        }
                    }
                }
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun setFilter(filter: Filter) {
        currentFilter = filter
        applyFilter(filter)
    }

    fun getCurrentFilter(): Filter = currentFilter

    fun toggleFavorite(conversationId: String) {
        val original = rawConversations.find { it.id == conversationId } ?: return
        val nextFav = !original.isFavorite

        // Optimistic update
        publishRawConversations(
            rawConversations.map {
                if (it.id == conversationId) it.copy(isFavorite = nextFav) else it
            }
        )

        viewModelScope.launch {
            val result = chat.setFavorite(conversationId, nextFav)
            // Take the server's copy on success, otherwise revert the optimistic change.
            val replacement = if (result is ApiResult.Success) result.data else original
            if (replacement != null) {
                publishRawConversations(
                    rawConversations.map { if (it.id == conversationId) replacement else it }
                )
            }
        }
    }

    fun deleteConversation(conversationId: String, onResult: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch {
            val deleted = chat.delete(conversationId).isSuccess
            if (deleted) {
                publishRawConversations(rawConversations.filter { it.id != conversationId })
            }
            onResult?.invoke(deleted)
        }
    }

    private fun observeRealtimeEvents() {
        if (realtimeStarted) return
        realtimeStarted = true
        viewModelScope.launch {
            RealtimeChatCoordinator.events.collect { event ->
                when (event) {
                    is RealtimeUiEvent.MessageNew -> handleRealtimeMessageNew(event)
                    is RealtimeUiEvent.MessageStatusUpdated -> handleRealtimeMessageStatus(event)
                    is RealtimeUiEvent.UserPresenceChanged -> handleRealtimePresence(event)
                    is RealtimeUiEvent.ConversationUpdatesSynced ->
                        applyConversationUpdates(event.updates, isCatchUp = event.isRejoinCatchUp)
                }
            }
        }
    }

    private fun handleRealtimeMessageNew(event: RealtimeUiEvent.MessageNew) {
        val exists = rawConversations.any { it.id == event.conversationId }
        if (!exists) {
            // Unknown conversation id -> reload full list from GET /conversations.
            loadConversations(isPullToRefresh = true)
            return
        }
        val updated = rawConversations.map { conv ->
            if (conv.id != event.conversationId) return@map conv
            val nextUnread = when {
                event.isOpenInChatScreen -> 0
                !event.isFromMe -> conv.myUnread + 1
                else -> conv.myUnread
            }
            val nextStatus = if (event.isFromMe) {
                event.message.status ?: "sent"
            } else {
                conv.lastMessageStatus
            }
            conv.copy(
                lastMessage = event.message.text ?: conv.lastMessage,
                lastMessageAt = event.message.createdAt ?: conv.lastMessageAt,
                myUnread = nextUnread,
                lastMessageSenderUserId = event.message.senderUserId,
                lastSenderId = event.message.senderId ?: event.message.senderUserId?.toString(),
                isLastMessageFromMe = event.isFromMe,
                lastMessageStatus = nextStatus
            )
        }
        publishRawConversations(updated)
    }

    private fun handleRealtimeMessageStatus(event: RealtimeUiEvent.MessageStatusUpdated) {
        if (rawConversations.none { it.id == event.conversationId }) return
        val appContext = getApplication<Application>()
        val myUserId = TokenManager.getUserId(appContext)
        val myUserIdInt = myUserId.toIntOrNull()
        var changed = false

        val updated = rawConversations.map { conv ->
            if (conv.id != event.conversationId) return@map conv
            val isLastMine = when {
                conv.myUnread > 0 -> false
                myUserIdInt != null && conv.lastMessageSenderUserId != null ->
                    conv.lastMessageSenderUserId == myUserIdInt
                !conv.lastSenderId.isNullOrEmpty() && myUserId.isNotEmpty() ->
                    conv.lastSenderId == myUserId
                !conv.lastMessageSenderId.isNullOrEmpty() && myUserId.isNotEmpty() ->
                    conv.lastMessageSenderId == myUserId
                conv.isLastMessageFromMe != null -> conv.isLastMessageFromMe
                else -> LastSentManager.isLastMessageMine(appContext, conv.id, conv.lastMessage)
            }
            if (!isLastMine) return@map conv

            val currentStatus = conv.lastMessageStatus
                ?: if (LastSentManager.isLastMessageRead(appContext, conv.id)) "read" else "sent"
            val upgraded = RealtimeStatus.upgrade(currentStatus, event.status)
            if (upgraded != conv.lastMessageStatus) {
                changed = true
                conv.copy(lastMessageStatus = upgraded)
            } else {
                conv
            }
        }
        if (changed) {
            publishRawConversations(updated)
        }
    }

    private fun handleRealtimePresence(event: RealtimeUiEvent.UserPresenceChanged) {
        if (event.userId <= 0) return
        if (rawConversations.none { it.otherUser?.id == event.userId }) return
        val updated = rawConversations.map { conv ->
            val other = conv.otherUser
            if (other != null && other.id == event.userId) {
                conv.copy(
                    otherUser = other.copy(
                        isOnline = event.online,
                        lastSeenAt = event.lastSeenAt ?: other.lastSeenAt
                    )
                )
            } else {
                conv
            }
        }
        publishRawConversations(updated)
    }

    private fun applyConversationUpdates(
        updates: List<ConversationUpdate>,
        isCatchUp: Boolean = false
    ) {
        if (rawConversations.isEmpty()) {
            if (updates.isNotEmpty()) {
                loadConversations(isPullToRefresh = true)
            }
            return
        }
        val liveIds = updates.map { it.id }.toSet()
        val knownIds = rawConversations.map { it.id }.toSet()
        val hasNew = updates.any { it.id !in knownIds }
        if (hasNew) {
            loadConversations(isPullToRefresh = true)
            return
        }

        val byId = updates.associateBy { it.id }
        var needsPreviewReload = false
        val updated = rawConversations
            .filter { liveIds.contains(it.id) }
            .map { conv ->
                val update = byId[conv.id] ?: return@map conv
                val sameLastMsg = update.lastMessageAt == null ||
                    DateUtils.isSameInstant(update.lastMessageAt, conv.lastMessageAt)
                if (isCatchUp && !sameLastMsg) {
                    // A message arrived while disconnected — reload full list so preview text updates too.
                    needsPreviewReload = true
                }
                val updatedOtherUser = conv.otherUser?.copy(
                    lastSeenAt = update.otherUserLastSeenAt ?: conv.otherUser.lastSeenAt,
                    isOnline = update.otherUserOnline ?: conv.otherUser.isOnline
                )
                val mergedStatus = if (sameLastMsg) {
                    RealtimeStatus.upgrade(conv.lastMessageStatus, update.lastMessageStatus)
                } else {
                    update.lastMessageStatus
                }
                conv.copy(
                    lastMessageAt = update.lastMessageAt ?: conv.lastMessageAt,
                    myUnread = update.myUnread ?: conv.myUnread,
                    isFavorite = update.isFavorite ?: conv.isFavorite,
                    lastMessageSenderUserId = update.lastMessageSenderUserId
                        ?: if (sameLastMsg) conv.lastMessageSenderUserId else null,
                    lastMessageStatus = mergedStatus,
                    otherUser = updatedOtherUser
                )
            }
        publishRawConversations(updated)
        if (needsPreviewReload) {
            loadConversations(isPullToRefresh = true)
        }
    }

    private fun publishRawConversations(list: List<Conversation>) {
        rawConversations = list
        for (conv in list) {
            val other = conv.otherUser
            if (other != null && other.id > 0) {
                RealtimeChatCoordinator.cachePresence(other.id, other.isOnline, other.lastSeenAt)
            }
        }
        allConversations = unifyConversationsByOtherUser(list)
        BottomNavHelper.updateChatBadge(allConversations.sumOf { it.myUnread })
        applyFilter(currentFilter)
    }

    private fun applyFilter(filter: Filter) {
        val filtered = when (filter) {
            Filter.ALL -> allConversations
            Filter.UNREAD -> allConversations.filter { it.myUnread > 0 }
            Filter.FAVORITE -> allConversations.filter { it.isFavorite }
        }
        _conversations.value = Result.Success(filtered)
    }

    /**
     * Polls GET /conversations/updates every 30s so unread badges/previews
     * stay fresh without a full re-fetch. Drops conversations missing from
     * updates (deleted on another device) and syncs is_favorite.
     * Falls back to a full loadConversations() when a brand-new conversation shows up.
     */
    private fun startPolling() {
        if (pollingStarted) return
        pollingStarted = true
        viewModelScope.launch {
            while (true) {
                delay(30_000)
                // Offline/transient failures are ignored — the next tick retries.
                val updates = chat.conversationUpdates().getOrNull() ?: continue
                applyConversationUpdates(updates, isCatchUp = true)
            }
        }
    }

    private fun unifyConversationsByOtherUser(list: List<Conversation>): List<Conversation> {
        val grouped = list.groupBy { conv ->
            val userId = conv.otherUser?.id?.takeIf { it != 0 }?.toString()
            val userName = conv.otherUser?.name?.trim()?.lowercase()
            userId ?: userName ?: conv.id
        }
        return grouped.values.map { group ->
            if (group.size == 1) {
                group[0]
            } else {
                val sorted = group.sortedByDescending { convSortEpoch(it.lastMessageAt) }
                val primary = sorted.first()
                val totalUnread = group.sumOf { it.myUnread }
                val anyFav = group.any { it.isFavorite }
                primary.copy(
                    myUnread = totalUnread,
                    isFavorite = anyFav
                )
            }
        }.sortedByDescending { convSortEpoch(it.lastMessageAt) }
    }

    private fun convSortEpoch(lastMessageAt: String?): Long =
        DateUtils.parseTimestamp(lastMessageAt)?.time ?: Long.MIN_VALUE
}
