package com.mdhasibulislam.pingchat.data

import org.junit.Assert.assertEquals
import org.junit.Test

class TickStateTest {

    private val sentAt = "2026-11-17T02:53:10+00:00"

    @Test
    fun `seen when peer read watermark reaches the message`() {
        assertEquals(
            TickState.SEEN,
            tickStateFor(sentAt, "2026-11-17T02:53:10+00:00", peerOnline = false, delivered = false)
        )
        assertEquals(
            TickState.SEEN,
            tickStateFor(sentAt, "2026-11-17T03:00:00+00:00", peerOnline = false, delivered = false)
        )
    }

    @Test
    fun `not seen when watermark is before the message`() {
        assertEquals(
            TickState.SENT,
            tickStateFor(sentAt, "2026-11-17T02:00:00+00:00", peerOnline = false, delivered = false)
        )
    }

    @Test
    fun `delivered when peer online or message marked delivered`() {
        assertEquals(
            TickState.DELIVERED,
            tickStateFor(sentAt, null, peerOnline = true, delivered = false)
        )
        assertEquals(
            TickState.DELIVERED,
            tickStateFor(sentAt, null, peerOnline = false, delivered = true)
        )
    }

    @Test
    fun `sent when offline and not delivered`() {
        assertEquals(
            TickState.SENT,
            tickStateFor(sentAt, null, peerOnline = false, delivered = false)
        )
    }

    @Test
    fun `unparseable timestamps never count as seen`() {
        assertEquals(
            TickState.SENT,
            tickStateFor("garbage", "also garbage", peerOnline = false, delivered = false)
        )
        assertEquals(
            TickState.DELIVERED,
            tickStateFor(null, null, peerOnline = true, delivered = false)
        )
    }
}
