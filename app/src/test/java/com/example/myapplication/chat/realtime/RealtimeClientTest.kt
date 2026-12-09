package com.example.myapplication.chat.realtime

import com.example.myapplication.chat.model.Message
import com.example.myapplication.chat.model.RealtimeConfig
import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealtimeClientTest {

    @Test
    fun buildWebSocketUrl_formatsHttpsAndHttpCorrectly() {
        val httpsConfig = RealtimeConfig(
            enabled = true,
            key = "app-key-123",
            host = "api.finds.sa",
            port = 443,
            scheme = "https",
            authEndpoint = "https://api.finds.sa/api/broadcasting/auth"
        )
        assertEquals(
            "wss://api.finds.sa:443/app/app-key-123?protocol=7&client=finds-android&version=1.0",
            RealtimeClient.buildWebSocketUrl(httpsConfig)
        )

        val httpConfig = httpsConfig.copy(host = "10.0.2.2", port = 8080, scheme = "http")
        assertEquals(
            "ws://10.0.2.2:8080/app/app-key-123?protocol=7&client=finds-android&version=1.0",
            RealtimeClient.buildWebSocketUrl(httpConfig)
        )

        assertNull(RealtimeClient.buildWebSocketUrl(httpsConfig.copy(enabled = false)))
        assertNull(RealtimeClient.buildWebSocketUrl(httpsConfig.copy(key = "")))
    }

    @Test
    fun computeBackoffSeconds_capsAt30Seconds() {
        val delays = (0..7).map { RealtimeClient.computeBackoffSeconds(it) }
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L), delays)
    }

    @Test
    fun buildSubscribeFrame_matchesPusherProtocol7() {
        val json = RealtimeClient.buildSubscribeFrame("private-user.8", "key123:sig456")
        val obj = Gson().fromJson(json, JsonObject::class.java)
        assertEquals("pusher:subscribe", obj.get("event").asString)
        val data = obj.getAsJsonObject("data")
        assertEquals("private-user.8", data.get("channel").asString)
        assertEquals("key123:sig456", data.get("auth").asString)
    }

    @Test
    fun parsePusherFrame_handlesDoubleEncodedStringAndDirectJsonPayloads() {
        val connFrame = """{"event":"pusher:connection_established","data":"{\"socket_id\":\"1234.5678\",\"activity_timeout\":30}"}"""
        val parsedConn = RealtimeClient.parsePusherFrame(connFrame) as ParsedPusherFrame.ConnectionEstablished
        assertEquals("1234.5678", parsedConn.socketId)
        assertEquals(30L, parsedConn.activityTimeoutSeconds)

        assertEquals(
            ParsedPusherFrame.ServerPing,
            RealtimeClient.parsePusherFrame("""{"event":"pusher:ping","data":{}}""")
        )
        assertEquals(
            ParsedPusherFrame.SubscriptionSucceeded,
            RealtimeClient.parsePusherFrame("""{"event":"pusher_internal:subscription_succeeded","data":"{}","channel":"private-user.8"}""")
        )

        // Double-encoded `data` for message.new
        val msgNewFrame = """{"event":"message.new","channel":"private-user.8","data":"{\"conversation_id\":\"99\",\"message\":{\"id\":\"501\",\"conversation_id\":\"99\",\"sender_user_id\":12,\"text\":\"مرحبا\",\"status\":\"sent\",\"created_at\":\"2026-12-08T20:35:00.123456Z\"}}"}"""
        val parsedMsg = (RealtimeClient.parsePusherFrame(msgNewFrame) as ParsedPusherFrame.AppEvent).event as RealtimeEvent.MessageNew
        assertEquals("99", parsedMsg.conversationId)
        assertEquals("501", parsedMsg.message.id)
        assertEquals(12, parsedMsg.message.senderUserId)
        assertEquals("مرحبا", parsedMsg.message.text)
        assertEquals("sent", parsedMsg.message.status)

        // Direct object `data` for message.status
        val statusFrame = """{"event":"message.status","channel":"private-user.8","data":{"conversation_id":"99","status":"read"}}"""
        val parsedStatus = (RealtimeClient.parsePusherFrame(statusFrame) as ParsedPusherFrame.AppEvent).event as RealtimeEvent.MessageStatus
        assertEquals("99", parsedStatus.conversationId)
        assertEquals("read", parsedStatus.status)

        // Double-encoded `data` for presence
        val presenceFrame = """{"event":"presence","channel":"private-user.8","data":"{\"user_id\":8,\"online\":false,\"last_seen_at\":\"2026-12-08T20:35:00Z\"}"}"""
        val parsedPresence = (RealtimeClient.parsePusherFrame(presenceFrame) as ParsedPusherFrame.AppEvent).event as RealtimeEvent.Presence
        assertEquals(8, parsedPresence.userId)
        assertFalse(parsedPresence.online)
        assertEquals("2026-12-08T20:35:00Z", parsedPresence.lastSeenAt)
    }

    @Test
    fun realtimeStatus_neverMovesBackwards() {
        assertEquals("delivered", RealtimeStatus.upgrade("sent", "delivered"))
        assertEquals("read", RealtimeStatus.upgrade("delivered", "read"))
        assertEquals("read", RealtimeStatus.upgrade("sent", "read"))
        assertEquals("read", RealtimeStatus.upgrade("read", "delivered"))
        assertEquals("read", RealtimeStatus.upgrade("read", "sent"))
        assertEquals("delivered", RealtimeStatus.upgrade("delivered", "sent"))
        assertEquals("delivered", RealtimeStatus.upgrade(null, "delivered"))
    }

    @Test
    fun isMessageFromMe_checksSenderUserIdAndLegacySenderId() {
        val mineByInt = Message(
            id = "1",
            conversationId = "10",
            text = "hi",
            senderId = null,
            senderUserId = 8,
            status = "sent",
            createdAt = null
        )
        assertTrue(RealtimeChatCoordinator.isMessageFromMe(mineByInt, "8"))
        assertFalse(RealtimeChatCoordinator.isMessageFromMe(mineByInt, "9"))

        val mineByLegacy = mineByInt.copy(senderUserId = null, senderId = "8")
        assertTrue(RealtimeChatCoordinator.isMessageFromMe(mineByLegacy, "8"))
    }
}
