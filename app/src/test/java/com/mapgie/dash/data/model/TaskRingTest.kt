package com.mapgie.dash.data.model

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskRingTest {

    private val now: Instant = Instant.parse("2026-07-10T12:00:00Z")
    private val anHourAgo: Instant = now.minus(Duration.ofHours(1))

    private fun task(reminderAt: Instant? = anHourAgo, reminded: Boolean? = false) =
        TaskDto(id = "t1", title = "title", reminderAt = reminderAt?.toString(), reminded = reminded)

    @Test
    fun `a task this phone rang for does not ring again after a restart, though the shared row is unmarked`() {
        assertFalse(task().awaitsReminder(rangAt = anHourAgo.plusSeconds(1), now = now))
        assertFalse(task().awaitsReminder(rangAt = anHourAgo, now = now))
    }

    @Test
    fun `a reminder missed while the phone was off still rings`() {
        assertTrue(task().awaitsReminder(rangAt = null, now = now))
    }

    @Test
    fun `a reminder still ahead is waiting to ring`() {
        assertTrue(task(reminderAt = now.plusSeconds(3600)).awaitsReminder(rangAt = null, now = now))
    }

    @Test
    fun `a ring before the reminder time does not use it up`() {
        val later = now.plusSeconds(3600)
        assertTrue(task(reminderAt = later).awaitsReminder(rangAt = anHourAgo, now = now))
    }

    @Test
    fun `an alarm set in whole milliseconds counts for a reminder time with microseconds`() {
        val at = Instant.parse("2026-07-10T11:00:00.123456Z")
        assertFalse(task(reminderAt = at).awaitsReminder(rangAt = Instant.parse("2026-07-10T11:00:00.123Z"), now = now))
    }

    @Test
    fun `a reminder already sent by the server does not ring late`() {
        assertFalse(task(reminded = true).awaitsReminder(rangAt = null, now = now))
    }

    @Test
    fun `done, archived and reminderless tasks never ring`() {
        assertFalse(task().copy(completedAt = now.toString()).awaitsReminder(null, now))
        assertFalse(task().copy(archivedAt = now.toString()).awaitsReminder(null, now))
        assertFalse(task(reminderAt = null).awaitsReminder(null, now))
    }

    @Test
    fun `a phone with no record of rings does not ring for reminders over a week old`() {
        assertTrue(task(reminderAt = now.minus(Duration.ofDays(6))).awaitsReminder(null, now))
        assertFalse(task(reminderAt = now.minus(Duration.ofDays(8))).awaitsReminder(null, now))
    }

    @Test
    fun `recording a ring keeps recent ones and drops those over a week old`() {
        val rings = mapOf("old" to now.minus(Duration.ofDays(8)), "recent" to anHourAgo, "t1" to anHourAgo)
        assertEquals(mapOf("recent" to anHourAgo, "t1" to now), rings.withRing("t1", now))
    }
}
