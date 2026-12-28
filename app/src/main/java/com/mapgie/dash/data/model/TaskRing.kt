package com.mapgie.dash.data.model

import java.time.Duration
import java.time.Instant

/**
 * How long after its time a missed task reminder is still worth ringing. The
 * record of rings is per phone, so a phone that has just joined the household
 * has none; without a limit it would ring for every old reminder at once.
 */
val MISSED_TASK_REMINDER_WINDOW: Duration = Duration.ofDays(7)

/**
 * True when this phone still owes the task a ring: it has a reminder time, is
 * neither done nor archived, nobody has marked it reminded, and this phone has
 * not rung for it at or since that time ([rangAt], from `TaskRingStore`). A ring
 * from before the reminder time (an extra memo on the same task, or an earlier
 * time since changed) does not count. A time already past is owed for
 * [MISSED_TASK_REMINDER_WINDOW].
 */
fun TaskDto.awaitsReminder(rangAt: Instant?, now: Instant): Boolean {
    if (reminded == true || completedAt != null || archivedAt != null) return false
    val at = reminderInstant() ?: return false
    if (at.isBefore(now.minus(MISSED_TASK_REMINDER_WINDOW))) return false
    // Alarms are set in whole milliseconds, so compare in them too.
    return rangAt == null || rangAt.toEpochMilli() < at.toEpochMilli()
}

/**
 * The rings by task id with [taskId] rung at [at]. Entries older than
 * [MISSED_TASK_REMINDER_WINDOW] are dropped: the reminder they answer is older
 * still, so [awaitsReminder] turns it down without them.
 */
fun Map<String, Instant>.withRing(taskId: String, at: Instant): Map<String, Instant> =
    filterValues { !it.isBefore(at.minus(MISSED_TASK_REMINDER_WINDOW)) } + (taskId to at)
