package com.example.myapplication.chat.model

import android.os.Parcel
import android.os.Parcelable
import com.google.gson.annotations.SerializedName

// ─── Conversations ────────────────────────────────────────────────────────────

data class ConversationsResponse(
    val data: List<Conversation>?,
    val message: String?
)

data class SingleConversationResponse(
    val data: Conversation?,
    val message: String? = null
)

// `other_user` is always relative to the caller (never separate buyer/seller
// fields — see docs/API_REFERENCE.md § GET /conversations).
data class Conversation(
    val id: String,
    @SerializedName("listing_id") val listingId: String?,
    @SerializedName("listing_title") val listingTitle: String?,
    @SerializedName("other_user") val otherUser: OtherUser?,
    @SerializedName("last_message") val lastMessage: String?,
    @SerializedName("last_message_at") val lastMessageAt: String?,
    @SerializedName("my_unread") val myUnread: Int = 0,
    @SerializedName("is_favorite") val isFavorite: Boolean = false,
    @SerializedName("favorited_at") val favoritedAt: String? = null,
    @SerializedName("last_sender_id") val lastSenderId: String? = null,
    @SerializedName("last_message_sender_id") val lastMessageSenderId: String? = null,
    @SerializedName("last_message_sender_user_id") val lastMessageSenderUserId: Int? = null,
    @SerializedName("is_last_message_from_me") val isLastMessageFromMe: Boolean? = null,
    @SerializedName("last_message_status") val lastMessageStatus: String? = null
) : Parcelable {
    @Suppress("DEPRECATION")
    constructor(parcel: Parcel) : this(
        parcel.readString() ?: "",
        parcel.readString(),
        parcel.readString(),
        parcel.readParcelable(OtherUser::class.java.classLoader),
        parcel.readString(),
        parcel.readString(),
        parcel.readInt(),
        parcel.readByte() != 0.toByte(),
        parcel.readString(),
        parcel.readString(),
        parcel.readString(),
        parcel.readValue(Int::class.java.classLoader) as? Int,
        when (parcel.readByte().toInt()) {
            1 -> true
            0 -> false
            else -> null
        },
        parcel.readString()
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(id)
        parcel.writeString(listingId)
        parcel.writeString(listingTitle)
        parcel.writeParcelable(otherUser, flags)
        parcel.writeString(lastMessage)
        parcel.writeString(lastMessageAt)
        parcel.writeInt(myUnread)
        parcel.writeByte(if (isFavorite) 1 else 0)
        parcel.writeString(favoritedAt)
        parcel.writeString(lastSenderId)
        parcel.writeString(lastMessageSenderId)
        parcel.writeValue(lastMessageSenderUserId)
        parcel.writeByte(when (isLastMessageFromMe) {
            true -> 1
            false -> 0
            null -> -1
        }.toByte())
        parcel.writeString(lastMessageStatus)
    }

    override fun describeContents() = 0

    companion object CREATOR : Parcelable.Creator<Conversation> {
        override fun createFromParcel(parcel: Parcel) = Conversation(parcel)
        override fun newArray(size: Int) = arrayOfNulls<Conversation>(size)
    }
}

data class OtherUser(
    val id: Int = 0,
    val name: String?,
    val avatar: String?,
    @SerializedName("last_seen_at") val lastSeenAt: String?,
    @SerializedName("is_online") val isOnline: Boolean? = null
) : Parcelable {
    constructor(parcel: Parcel) : this(
        parcel.readInt(),
        parcel.readString(),
        parcel.readString(),
        parcel.readString(),
        when (parcel.readByte().toInt()) {
            1 -> true
            0 -> false
            else -> null
        }
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeInt(id)
        parcel.writeString(name)
        parcel.writeString(avatar)
        parcel.writeString(lastSeenAt)
        parcel.writeByte(when (isOnline) {
            true -> 1
            false -> 0
            null -> -1
        }.toByte())
    }

    override fun describeContents() = 0

    companion object CREATOR : Parcelable.Creator<OtherUser> {
        override fun createFromParcel(parcel: Parcel) = OtherUser(parcel)
        override fun newArray(size: Int) = arrayOfNulls<OtherUser>(size)
    }
}

// ─── Conversation updates (lightweight poll target) ────────────────────────────

data class ConversationUpdatesResponse(val data: List<ConversationUpdate>?)

data class ConversationUpdate(
    val id: String,
    @SerializedName("last_message_at") val lastMessageAt: String?,
    @SerializedName("my_unread") val myUnread: Int? = null,
    @SerializedName("other_user_last_seen_at") val otherUserLastSeenAt: String? = null,
    @SerializedName("other_user_online") val otherUserOnline: Boolean? = null,
    @SerializedName("is_favorite") val isFavorite: Boolean? = false,
    @SerializedName("last_message_sender_user_id") val lastMessageSenderUserId: Int? = null,
    @SerializedName("last_message_status") val lastMessageStatus: String? = null
)

// ─── Messages ─────────────────────────────────────────────────────────────────

data class MessagesResponse(
    val data: List<Message>?,
    val message: String?,
    val meta: MessagesMeta?
)

data class MessagesMeta(
    @SerializedName("has_more") val hasMore: Boolean? = null,
    @SerializedName("oldest_id") val oldestId: String? = null,
    @SerializedName("newest_id") val newestId: String? = null
)

data class Message(
    val id: String,
    @SerializedName("conversation_id") val conversationId: String? = null,
    val text: String?,
    // Deprecated but unchanged — kept alongside sender_user_id so old and new
    // backend builds both decode. See docs/API_REFERENCE.md "Deprecations".
    @SerializedName("sender_id") val senderId: String?,
    @SerializedName("sender_user_id") val senderUserId: Int? = null,
    val status: String? = null,
    @SerializedName("created_at") val createdAt: String?
) {
    val isRead: Boolean get() = status == "read"
}

// ─── Send Message ──────────────────────────────────────────────────────────────

data class SendMessageRequest(val text: String)

data class SendMessageResponse(
    val data: Message?,
    val message: String?
)

// ─── Create Conversation ───────────────────────────────────────────────────────

data class CreateConversationRequest(
    @SerializedName("listing_id") val listingId: String
)

data class CreateConversationResponse(
    val data: Conversation?,
    val message: String?
)

// ─── Notifications ────────────────────────────────────────────────────────────

// GET /notifications was removed server-side (never had a route — the
// notification list is served from GET /user-data, see docs/CHANGELOG.md's
// "hardening pass": "Removed NotificationController::index() — unreachable
// dead code"). Notifications + their unread count come from UserDataResponse
// below instead of a standalone endpoint.

data class UserDataResponse(val data: UserDataPayload?)

data class UserDataPayload(
    val notifications: List<AppNotification>?,
    @SerializedName("unread_notifications") val unreadNotifications: Int? = null
)

data class AppNotification(
    val id: String,
    val type: String?,
    @SerializedName("title_ar") val titleAr: String?,
    @SerializedName("body_ar") val bodyAr: String?,
    @SerializedName("title_en") val titleEn: String? = null,
    @SerializedName("body_en") val bodyEn: String? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("body") val body: String? = null,
    @SerializedName("target_type") val targetType: String? = null,
    @SerializedName("target_id") val targetId: String? = null,
    @SerializedName("is_read") val isRead: Boolean = false,
    @SerializedName("created_at") val createdAt: String?
) {
    val localizedTitle: String
        get() {
            val lang = java.util.Locale.getDefault().language
            return if (lang == "en") (titleEn ?: title ?: titleAr.orEmpty())
            else (titleAr ?: title ?: titleEn.orEmpty())
        }

    val localizedBody: String
        get() {
            val lang = java.util.Locale.getDefault().language
            return if (lang == "en") (bodyEn ?: body ?: bodyAr.orEmpty())
            else (bodyAr ?: body ?: bodyEn.orEmpty())
        }
}

// ─── Realtime & Presence ──────────────────────────────────────────────────────

data class RealtimeConfigResponse(
    @SerializedName("data") val data: RealtimeConfig?
)

data class RealtimeConfig(
    @SerializedName("enabled") val enabled: Boolean = false,
    @SerializedName("key") val key: String? = null,
    @SerializedName("host") val host: String? = null,
    @SerializedName("port") val port: Int? = null,
    @SerializedName("scheme") val scheme: String? = null,
    @SerializedName("auth_endpoint") val authEndpoint: String? = null
)

data class BroadcastingAuthRequest(
    @SerializedName("socket_id") val socketId: String,
    @SerializedName("channel_name") val channelName: String
)

data class BroadcastingAuthResponse(
    @SerializedName("auth") val auth: String?,
    @SerializedName("channel_data") val channelData: String? = null
)

data class PresenceUpdateRequest(
    @SerializedName("online") val online: Boolean
)
