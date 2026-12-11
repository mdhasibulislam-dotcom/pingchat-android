package com.mdhasibulislam.pingchat.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TimeFormat is pure java.time logic. Assertions avoid depending on
 * the machine's time zone (CI runs in UTC, phones do not), so exact
 * clock labels are not asserted here.
 */
class TimeFormatTest {

    @Test
    fun `parse accepts the backend offset format`() {
        // Postgres returns "+00:00", not "Z" — Instant.parse alone
        // rejects this, which once blanked every time label.
        assertNotNull(TimeFormat.parse("2026-11-17T02:53:10.123456+00:00"))
        assertNotNull(TimeFormat.parse("2026-11-17T02:53:10Z"))
    }

    @Test
    fun `parse returns null for blank or garbage input`() {
        assertNull(TimeFormat.parse(null))
        assertNull(TimeFormat.parse(""))
        assertNull(TimeFormat.parse("   "))
        assertNull(TimeFormat.parse("not a date"))
    }

    @Test
    fun `parse treats equal instants in different offsets as equal`() {
        val utc = TimeFormat.parse("2026-11-17T02:53:10+00:00")
        val dhaka = TimeFormat.parse("2026-11-17T08:53:10+06:00")
        assertEquals(utc, dhaka)
    }

    @Test
    fun `fmtDuration formats minutes and hours`() {
        assertEquals("0:00", TimeFormat.fmtDuration(0))
        assertEquals("0:42", TimeFormat.fmtDuration(42))
        assertEquals("12:34", TimeFormat.fmtDuration(754))
        assertEquals("1:02:03", TimeFormat.fmtDuration(3723))
    }

    @Test
    fun `minutesBetween measures the gap and is null-safe`() {
        assertEquals(
            90L,
            TimeFormat.minutesBetween(
                "2026-11-17T02:00:00+00:00",
                "2026-11-17T03:30:00+00:00"
            )
        )
        assertEquals(0L, TimeFormat.minutesBetween(null, "2026-11-17T03:30:00+00:00"))
        assertEquals(0L, TimeFormat.minutesBetween("2026-11-17T02:00:00+00:00", null))
    }

    @Test
    fun `isSameDay compares local calendar days`() {
        // Midday UTC keeps both instants on one local day in every zone.
        assertTrue(
            TimeFormat.isSameDay(
                "2026-11-17T12:00:00+00:00",
                "2026-11-17T13:00:00+00:00"
            )
        )
        assertFalse(
            TimeFormat.isSameDay(
                "2026-11-17T12:00:00+00:00",
                "2026-11-19T12:00:00+00:00"
            )
        )
        assertFalse(TimeFormat.isSameDay(null, "2026-11-17T12:00:00+00:00"))
    }

    @Test
    fun `labels are empty for unparseable input`() {
        assertEquals("", TimeFormat.fmtTime(null))
        assertEquals("", TimeFormat.fmtListTime("garbage"))
        assertEquals("", TimeFormat.dayLabel(null))
        assertEquals("", TimeFormat.dayLabelWhatsApp(""))
    }
}
