package com.mapgie.dash.ui.screens.reminder

import android.content.Context
import android.net.Uri
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mapgie.dash.alarm.AlarmRingService
import com.mapgie.dash.alarm.AlarmScheduler
import com.mapgie.dash.data.model.ReminderLabelStyle
import com.mapgie.dash.data.model.isTagAlarm
import com.mapgie.dash.data.model.remindAtInstant
import com.mapgie.dash.data.model.reminderInstant
import com.mapgie.dash.data.preferences.SettingsRepository
import com.mapgie.dash.data.repository.ReminderRepository
import com.mapgie.dash.data.repository.TaskRepository
import com.mapgie.dash.notification.NotificationHelper
import com.mapgie.dash.tagalarm.TagAlarmService
import com.mapgie.dash.data.supabase.userFacingMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.inject.Inject

/** Route for the full-screen nudge opened from a reminder notification. */
const val REMINDER_VIEW_ROUTE = "reminder/{kind}/{id}"
const val REMINDER_VIEW_ARG_KIND = "kind"
const val REMINDER_VIEW_ARG_ID = "id"

/**
 * Optional: the subject as the alarm intent carried it. AlarmActivity passes it
 * so the ringing screen has words on it the instant it appears, before (or even
 * without) the network round trip that loads the record.
 */
const val REMINDER_VIEW_ARG_SUBJECT = "subject"

/** Optional: the memo's own ringtone URI, so AlarmActivity rings with it (default alarm tone when absent). */
const val REMINDER_VIEW_ARG_SOUND = "sound"

fun reminderViewRoute(kind: ReminderViewKind, id: String): String =
    "reminder/${kind.routeArg}/${Uri.encode(id)}"

data class ReminderViewUiState(
    val loading: Boolean = true,
    /** The record behind the notification no longer exists (or the route was malformed). */
    val missing: Boolean = false,
    val kind: ReminderViewKind? = null,
    val subject: String = "",
    val remindAt: Instant? = null,
    val next: UpcomingNudge? = null,
    /** Set once Done or Snooze has been applied; the screen pops back. */
    val finished: Boolean = false,
    val error: String? = null,
    /** The user's word for the reminders feature; names a standalone nudge on screen. */
    val featureLabel: ReminderLabelStyle = ReminderLabelStyle.REMINDERS,
    /**
     * A tag-alarm with follow-up rings still to come this morning: the screen then
     * offers Stop for today, since Done only dismisses the ring on screen.
     */
    val canStopForToday: Boolean = false,
)

/**
 * Backs [ReminderViewScreen]. Done and Snooze mirror the notification's own
 * action buttons in `AlarmActionReceiver` exactly (same repository calls, same
 * notification ids, same task link preserved across a reminder snooze), except
 * the snooze here is one hour rather than fifteen minutes.
 */
@HiltViewModel
class ReminderViewViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val reminderRepository: ReminderRepository,
    private val taskRepository: TaskRepository,
    private val alarmScheduler: AlarmScheduler,
    private val settingsRepository: SettingsRepository,
    private val tagAlarmService: TagAlarmService,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val kind: ReminderViewKind? =
        ReminderViewKind.fromRouteArg(savedStateHandle[REMINDER_VIEW_ARG_KIND])
    private val id: String? = savedStateHandle[REMINDER_VIEW_ARG_ID]
    private val seedSubject: String? = savedStateHandle.get<String>(REMINDER_VIEW_ARG_SUBJECT)?.takeIf { it.isNotBlank() }

    // Task id a standalone reminder is linked to; carried across Snooze so the
    // re-fired alarm still records the task's ring (see AlarmActionReceiver).
    private var linkedTaskId: String? = null

    // With a seeded subject the screen is content-ful from the first frame; the
    // load below only refines it (time, next nudge) or reports the record gone.
    private val _uiState = MutableStateFlow(
        if (seedSubject != null) ReminderViewUiState(loading = false, kind = kind, subject = seedSubject)
        else ReminderViewUiState()
    )
    val uiState: StateFlow<ReminderViewUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                _uiState.update { it.copy(featureLabel = settings.reminderLabel) }
            }
        }
        load()
    }

    private fun load() {
        val kind = kind
        val id = id
        if (kind == null || id.isNullOrBlank()) {
            _uiState.update { it.copy(loading = false, missing = true) }
            return
        }
        // The Settings test alarm has no record; it is whatever the intent said it was, ringing now.
        if (kind == ReminderViewKind.REMINDER && id == AlarmScheduler.TEST_REMINDER_ID) {
            _uiState.update {
                it.copy(loading = false, kind = kind, subject = seedSubject ?: "Test alarm", remindAt = Instant.now())
            }
            return
        }
        viewModelScope.launch {
            val result = runCatching {
                when (kind) {
                    ReminderViewKind.REMINDER -> {
                        val reminder = reminderRepository.loadReminders().firstOrNull { it.id == id }
                        reminder?.let {
                            linkedTaskId = it.taskId
                            // By the time this screen is up the ring has been recorded, so an
                            // armed tag-alarm here is one with a follow-up still pending.
                            _uiState.update { state -> state.copy(canStopForToday = it.isTagAlarm && it.armed) }
                            it.subject to it.remindAtInstant()
                        }
                    }
                    ReminderViewKind.TASK -> {
                        val task = taskRepository.loadTasks().firstOrNull { it.id == id }
                        task?.let { it.title to it.reminderInstant() }
                    }
                }
            }
            val loaded = result.getOrNull()
            if (loaded == null) {
                val failure = result.exceptionOrNull()
                // A load failure (offline, Supabase down) with a seeded subject is
                // not "gone": keep ringing with the words we have. Only a clean
                // "no such record" answer, or a failure with nothing to show, is.
                if (failure != null && seedSubject != null) {
                    _uiState.update { it.copy(error = failure.message) }
                    return@launch
                }
                _uiState.update {
                    it.copy(loading = false, missing = true, kind = kind, error = failure?.message)
                }
                return@launch
            }
            val (subject, remindAt) = loaded
            _uiState.update {
                it.copy(loading = false, kind = kind, subject = subject, remindAt = remindAt)
            }
            val next = ReminderViewText.nextAfter(kind, id, loadUpcoming())
            _uiState.update { it.copy(next = next) }
        }
    }

    // Each source degrades to empty on its own: a Supabase failure must not hide
    // the on-device reminders from the footer, and vice versa.
    private suspend fun loadUpcoming(): List<UpcomingNudge> = coroutineScope {
        val reminders = async {
            runCatching { reminderRepository.pendingReminders() }.getOrDefault(emptyList())
                .mapNotNull { r ->
                    r.remindAtInstant()?.let { UpcomingNudge(ReminderViewKind.REMINDER, r.id, r.subject, it) }
                }
        }
        val tasks = async {
            runCatching { taskRepository.pendingReminders() }.getOrDefault(emptyList())
                .mapNotNull { t ->
                    t.reminderInstant()?.let { UpcomingNudge(ReminderViewKind.TASK, t.id, t.title, it) }
                }
                // A shared task may have rung on another phone and not be marked: never "next".
                .filter { it.at.isAfter(Instant.now()) }
        }
        reminders.await() + tasks.await()
    }

    fun markDone() {
        val kind = kind ?: return
        val id = id ?: return
        viewModelScope.launch {
            cancelNotification(kind, id)
            runCatching {
                when (kind) {
                    ReminderViewKind.REMINDER -> reminderRepository.markDone(id)?.let { alarmScheduler.syncReminder(it) }
                    ReminderViewKind.TASK -> taskRepository.recordRing(id)
                }
            }.onFailure { e ->
                _uiState.update { it.copy(error = e.userFacingMessage()) }
            }
            _uiState.update { it.copy(finished = true) }
        }
    }

    /**
     * Stop for today on a tag-alarm: its remaining follow-ups are cancelled and it
     * goes dormant until the next tap. The ring on screen is dismissed with it.
     */
    fun stopForToday() {
        val kind = kind ?: return
        val id = id ?: return
        if (kind != ReminderViewKind.REMINDER) return
        viewModelScope.launch {
            cancelNotification(kind, id)
            runCatching { tagAlarmService.disarm(id) }
                .onFailure { e -> _uiState.update { it.copy(error = e.userFacingMessage()) } }
            _uiState.update { it.copy(finished = true) }
        }
    }

    fun snoozeOneHour() {
        val kind = kind ?: return
        val id = id ?: return
        val subject = _uiState.value.subject
        cancelNotification(kind, id)
        val fireAt = Instant.now().plus(1, ChronoUnit.HOURS)
        when (kind) {
            ReminderViewKind.REMINDER -> alarmScheduler.scheduleReminder(
                id,
                subject.ifBlank { _uiState.value.featureLabel.singular },
                fireAt,
                linkedTaskId
            )
            ReminderViewKind.TASK -> alarmScheduler.scheduleTask(
                id,
                subject.ifBlank { "Task" },
                fireAt
            )
        }
        _uiState.update { it.copy(finished = true) }
    }

    // Answering ends the ring and clears the alert. A ringing alert's notification
    // belongs to the ring service, which removes it; cancel covers the rest.
    private fun cancelNotification(kind: ReminderViewKind, id: String) {
        val notifyId = NotificationHelper.notifyId(kind, id)
        AlarmRingService.silence(notifyId, keepNotification = false)
        NotificationManagerCompat.from(context).cancel(notifyId)
    }
}
