package com.mdhasibulislam.pingchat.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelsTest {

    @Test
    fun `formatCompactCount keeps plain numbers under 1000`() {
        assertEquals("0", formatCompactCount(0))
        assertEquals("999", formatCompactCount(999))
    }

    @Test
    fun `formatCompactCount abbreviates thousands and millions`() {
        assertEquals("1K", formatCompactCount(1_000))
        assertEquals("1.2K", formatCompactCount(1_200))
        assertEquals("1.5K", formatCompactCount(1_500))
        assertEquals("1M", formatCompactCount(1_000_000))
        assertEquals("2.5M", formatCompactCount(2_500_000))
    }

    @Test
    fun `messageDisplayText never returns blank`() {
        fun message(body: String = "", kind: String = "text", mediaPath: String? = null) =
            ChatMessage(
                id = "m1",
                conversationId = "c1",
                senderId = "u1",
                body = body,
                kind = kind,
                mediaPath = mediaPath
            )

        assertEquals("hello", messageDisplayText(message(body = "hello")))
        assertEquals("Photo", messageDisplayText(message(kind = "photo")))
        assertEquals("Voice message", messageDisplayText(message(kind = "voice")))
        // Legacy rows: kind stayed "text" but the media is a voice file.
        assertEquals(
            "Voice message",
            messageDisplayText(message(mediaPath = "voice/abc.m4a"))
        )
        assertEquals("Message", messageDisplayText(message()))
    }

    @Test
    fun `friendState fromRpc maps known values and defaults to NONE`() {
        assertEquals(FriendState.PENDING_OUT, FriendState.fromRpc("pending_out"))
        assertEquals(FriendState.PENDING_IN, FriendState.fromRpc("pending_in"))
        assertEquals(FriendState.FRIENDS, FriendState.fromRpc("friends"))
        assertEquals(FriendState.DECLINED, FriendState.fromRpc("declined"))
        assertEquals(FriendState.NONE, FriendState.fromRpc("something-else"))
        assertEquals(FriendState.NONE, FriendState.fromRpc(null))
    }
}
