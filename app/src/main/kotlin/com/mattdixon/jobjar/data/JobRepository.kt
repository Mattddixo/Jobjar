package com.mattdixon.jobjar.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.time.ZoneId
import kotlin.random.Random

private const val MINUTE_MILLIS = 60L * 1000

/** The rows a change touched, as they were before it. Pass to [JobRepository.undo]. */
/** The rows a change touched, as they were before it, plus any history entries it added. */
data class UndoSnapshot(val rows: List<Job>, val completionIds: List<Long> = emptyList())

/**
 * All the job rules live here.
 *
 * Writes always re-read the rows from the database rather than trusting whatever copy the
 * screen passed in, and each write is one transaction. Calendar calls happen after the
 * transaction commits (see [writeThenSync]) since they're slow and can't be rolled back.
 */
class JobRepository(
    private val dao: JobDao,
    private val completions: CompletionDao,
    private val calendar: CalendarGateway,
    private val transactions: TransactionRunner,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val random: Random = Random.Default
) {
    val allJobsFlat: Flow<List<Job>> = dao.getAllJobsFlow()

    val categories: Flow<List<String>> = dao.getCategories()

    fun jobById(id: Long): Flow<Job?> = dao.getJobById(id)
    fun subtasksOf(parentId: Long): Flow<List<Job>> = dao.getSubtasks(parentId)

    suspend fun removeCategory(category: String) = dao.clearCategory(category)

    /** History, newest first, from [from] (inclusive) to [to] (exclusive). */
    fun completionsBetween(from: Long, to: Long): Flow<List<Completion>> = completions.between(from, to)

    /** The job's last few completions, newest first. */
    fun recentCompletions(jobId: Long, limit: Int = 5): Flow<List<Completion>> = completions.recentFor(jobId, limit)

    /** Adds the job to the history. */
    private suspend fun logCompletion(job: Job, at: Long): Long = completions.insert(
        Completion(jobId = job.id, title = job.title, estimatedMinutes = job.estimatedMinutes, category = job.category, completedAt = at)
    )

    private class CalendarSync {
        val actions = mutableListOf<suspend (CalendarGateway) -> Unit>()
        fun deleteEvent(eventId: Long, owner: Job) {
            actions += { it.deleteEvent(eventId, owner) }
        }
    }

    private suspend fun <R> writeThenSync(block: suspend (CalendarSync) -> R): R {
        val sync = CalendarSync()
        val result = transactions.run { block(sync) }
        sync.actions.forEach { it(calendar) }
        return result
    }

    /** Match the spelling other jobs already use ("home" -> "Home"). Ignores [jobId] itself. */
    private suspend fun canonicalCategory(raw: String, jobId: Long = 0): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return dao.getCategoriesOfOtherJobs(jobId).firstOrNull { it.equals(trimmed, ignoreCase = true) } ?: trimmed
    }

    /** Merges categories that only differ by case. Runs on every launch, cheap. */
    suspend fun mergeCategoryCase() = transactions.run {
        dao.getAllJobs()
            .filter { it.category.isNotBlank() }
            .groupBy { it.category.trim().lowercase() }
            .values
            .forEach { group ->
                val spellings = group.groupingBy { it.category }.eachCount()
                if (spellings.size > 1) {
                    val winner = spellings.maxBy { it.value }.key
                    spellings.keys.filter { it != winner }.forEach { dao.renameCategory(it, winner) }
                }
            }
    }

    /**
     * Repeating jobs can't have subtasks. The UI never offers it; this is just a backstop.
     * [firstDue]: when a repeat starts, if you picked it (on set days, snapped to the rule's dates).
     */
    suspend fun addJob(job: Job, firstDue: Long? = null): Long = transactions.run {
        val parent = job.parentId?.let { dao.getJob(it) }
        require(job.parentId == null || parent != null) { "Parent job no longer exists" }
        require(parent?.parentId == null) { "Subtasks can't have subtasks" }
        require(parent?.recurrenceDays == null) { "A repeating job can't have subtasks" }
        val rule = job.repeatRule(zone())?.takeIf { job.parentId == null }
        val id = dao.insert(
            job.withRepeatRule(rule).copy(
                id = 0,
                title = job.title.trim(),
                category = canonicalCategory(job.category),
                nextDueAt = rule?.let { startingDue(it, firstDue) },
                dependsOnSubtaskId = if (job.parentId != null) job.dependsOnSubtaskId else null
            )
        )
        if (job.parentId != null) growParentToFitSubtasks(job.parentId)
        id
    }

    /**
     * Saves the edit form onto the current row. Only the form's fields change; done/started/booked
     * state is left alone.
     *
     * - Jobs with subtasks can't repeat.
     * - Turning repeat on clears done. A booking stays, as the booking for the first round.
     * - Changing the kind of repeat (set days or after finishing, the days or the date) restarts
     *   the cycle. Changing just the number or the lead window doesn't. Picking when it starts
     *   ([firstDue]) sets the next due date.
     * - If it's booked, the calendar event gets the new title, length and notes.
     */
    suspend fun updateJob(edited: Job, firstDue: Long? = null) = writeThenSync { sync ->
        val fresh = dao.getJob(edited.id) ?: return@writeThenSync
        val hasSubtasks = dao.getSubtasksSnapshot(fresh.id).isNotEmpty()
        val rule = edited.repeatRule(zone())?.takeIf { fresh.parentId == null && !hasSubtasks }
        val oldRule = fresh.repeatRule(zone())
        val nextDueAt = when {
            rule == null -> null
            firstDue != null -> startingDue(rule, firstDue)
            oldRule == null || !rule.sameShapeAs(oldRule) -> startingDue(rule, null)
            else -> fresh.nextDueAt
        }
        var merged = fresh.withRepeatRule(rule).copy(
            title = edited.title.trim(),
            notes = edited.notes.trim(),
            estimatedMinutes = edited.estimatedMinutes,
            category = canonicalCategory(edited.category, fresh.id),
            priority = edited.priority,
            costCents = edited.costCents,
            nextDueAt = nextDueAt,
            dependsOnSubtaskId = if (fresh.parentId != null) edited.dependsOnSubtaskId?.takeIf { it != fresh.id } else null
        )
        if (rule != null) merged = merged.copy(isDone = false)
        dao.update(merged)
        if (merged.parentId != null) growParentToFitSubtasks(merged.parentId)

        val eventId = merged.calendarEventId
        val start = merged.scheduledDate
        val eventChanged = merged.title != fresh.title || merged.estimatedMinutes != fresh.estimatedMinutes || merged.notes != fresh.notes
        if (eventId != null && start != null && eventChanged) {
            val end = start + merged.estimatedMinutes * MINUTE_MILLIS
            sync.actions += { it.updateEvent(eventId, fresh, merged.title, merged.notes, start, end) }
        }
    }

    /** Parent estimate grows to cover its subtasks. Never shrinks. */
    private suspend fun growParentToFitSubtasks(parentId: Long) {
        val parent = dao.getJob(parentId) ?: return
        val subtaskTotal = dao.getSubtasksSnapshot(parentId).sumOf { it.estimatedMinutes }
        if (subtaskTotal > parent.estimatedMinutes) {
            dao.setEstimatedMinutes(parentId, subtaskTotal)
        }
    }

    /**
     * Deletes the job (and its subtasks, if it's a parent) plus any calendar events. Siblings that
     * depended on a deleted subtask lose the dependency. Returns an undo snapshot, or null if the
     * job was already gone.
     */
    suspend fun deleteJob(jobId: Long): UndoSnapshot? = writeThenSync { sync ->
        val job = dao.getJob(jobId) ?: return@writeThenSync null
        val removed = if (job.parentId == null) listOf(job) + dao.getSubtasksSnapshot(job.id) else listOf(job)
        val dependents = if (job.parentId != null) {
            dao.getSubtasksSnapshot(job.parentId).filter { it.dependsOnSubtaskId == job.id }
        } else {
            emptyList()
        }
        dao.clearDependenciesOn(job.id)
        removed.forEach { row ->
            removeUpcomingEvent(row, sync)
            dao.delete(row)
        }
        UndoSnapshot(removed + dependents)
    }

    /** Puts the rows back and re-adds any calendar events the change removed. */
    suspend fun undo(snapshot: UndoSnapshot) {
        transactions.run {
            dao.upsertAll(snapshot.rows)
            if (snapshot.completionIds.isNotEmpty()) completions.deleteIds(snapshot.completionIds)
        }
        val now = clock()
        snapshot.rows.forEach { row ->
            // Past slots were never deleted (see removeUpcomingEvent), so there's nothing to re-add.
            if (row.bookingIsOver(now)) return@forEach
            val start = row.scheduledDate ?: return@forEach
            val eventId = row.calendarEventId
            if (eventId == null || !calendar.ownsEvent(eventId, row)) {
                val newId = calendar.insertEvent(row, start, start + row.estimatedMinutes * MINUTE_MILLIS)
                if (newId != eventId) dao.setCalendarEventId(row.id, newId)
            }
        }
    }

    /** Rows [toggleDone] might change: the job plus its subtasks, or its parent and siblings. */
    private suspend fun familyOf(job: Job): List<Job> =
        if (job.parentId == null) {
            listOf(job) + dao.getSubtasksSnapshot(job.id)
        } else {
            listOfNotNull(dao.getJob(job.parentId)) + dao.getSubtasksSnapshot(job.parentId)
        }

    /**
     * Done/not done.
     *
     * - Repeating: completes the cycle, or if it's resting, makes it due now.
     * - Otherwise flips isDone. Completing clears any booking, and a parent takes its open subtasks
     *   with it. Reopening the parent reopens just those (see [reopenSubtasksCompletedWith]).
     *
     * Returns an undo snapshot, or null if the job doesn't exist.
     */
    suspend fun toggleDone(jobId: Long): UndoSnapshot? = writeThenSync { sync ->
        val job = dao.getJob(jobId) ?: return@writeThenSync null
        val before = UndoSnapshot(familyOf(job))
        val now = clock()
        val logged = mutableListOf<Long>()
        when {
            job.recurrenceDays != null ->
                if (job.isPending(now, zone())) logged += cycleRepeatingJob(job, now, sync) else dao.setNextDueAt(job.id, null)
            job.isDone -> {
                markNotDone(job)
                if (job.parentId != null) {
                    reopenParentIfDone(job.parentId)
                } else {
                    job.completedAt?.let { reopenSubtasksCompletedWith(job.id, it) }
                }
            }
            else -> {
                clearSchedule(job, sync)
                dao.markDone(job.id, now)
                logged += logCompletion(job, now)
                if (job.parentId != null) {
                    autoCompleteParentIfFinished(job.parentId, now)?.let { logged += it }
                } else {
                    completeOpenSubtasks(job.id, now, sync)
                }
            }
        }
        before.copy(completionIds = logged)
    }

    /** Reopens a job and takes its completion back out of the history. */
    private suspend fun markNotDone(job: Job) {
        dao.markNotDone(job.id)
        job.completedAt?.let { completions.deleteFor(job.id, it) }
    }

    /**
     * Finishes a repeating job's current cycle even if it isn't due yet (ticking it on Coming up).
     * Null if it's gone or doesn't repeat.
     */
    suspend fun completeCycle(jobId: Long): UndoSnapshot? = writeThenSync { sync ->
        val job = dao.getJob(jobId)?.takeIf { it.recurrenceDays != null } ?: return@writeThenSync null
        val before = UndoSnapshot(familyOf(job))
        before.copy(completionIds = listOf(cycleRepeatingJob(job, clock(), sync)))
    }

    private suspend fun clearSchedule(job: Job, sync: CalendarSync) {
        if (job.scheduledDate == null && job.calendarEventId == null) return
        removeUpcomingEvent(job, sync)
        dao.clearSchedule(job.id)
    }

    /**
     * Deletes the job's calendar event, unless its slot is already over. A past event is a record
     * of when you'd planned it, so unbooking only unlinks it.
     */
    private fun removeUpcomingEvent(job: Job, sync: CalendarSync) {
        val eventId = job.calendarEventId ?: return
        if (!job.bookingIsOver(clock())) sync.deleteEvent(eventId, job)
    }

    /**
     * Picks up changes made in the calendar app, for every booked job with an event: a moved event
     * moves the booking, a deleted one unbooks the job, and an event whose id changed gets
     * relinked. Anything the calendar can't vouch for is left alone. Run when the app comes to the
     * front.
     */
    suspend fun syncCalendar() {
        // Changes made in the calendar app can take a sync to reach the phone's calendar storage.
        // This asks for one now, so the next check sees them sooner; this one uses what's there.
        calendar.refresh()
        val linked = dao.getAllJobs().filter { it.scheduledDate != null && it.calendarEventId != null }
        linked.forEach { job ->
            val eventId = job.calendarEventId ?: return@forEach
            val lookup = calendar.findEvent(eventId, job)
            if (lookup == EventLookup.Unknown) return@forEach
            transactions.run {
                // Only act if nothing has changed the booking since we looked.
                val current = dao.getJob(job.id)
                    ?.takeIf { it.calendarEventId == eventId && it.scheduledDate == job.scheduledDate }
                    ?: return@run
                when (lookup) {
                    EventLookup.Missing -> dao.clearSchedule(current.id)
                    is EventLookup.Found ->
                        if (lookup.eventId != eventId || lookup.startMillis != current.scheduledDate) {
                            dao.setSchedule(current.id, lookup.startMillis, lookup.eventId)
                        }
                    EventLookup.Unknown -> Unit
                }
            }
        }
    }

    /**
     * Ticks off the parent's open subtasks. They get the parent's exact completedAt, which is how
     * [reopenSubtasksCompletedWith] knows which ones to put back.
     */
    private suspend fun completeOpenSubtasks(parentId: Long, completedAt: Long, sync: CalendarSync) {
        dao.getSubtasksSnapshot(parentId)
            .filterNot { it.isDone }
            .forEach { subtask ->
                clearSchedule(subtask, sync)
                dao.markDone(subtask.id, completedAt)
            }
    }

    /**
     * Reopens the subtasks that were ticked off by the parent (same completedAt). Ones you'd
     * finished yourself stay done.
     */
    private suspend fun reopenSubtasksCompletedWith(parentId: Long, completedAt: Long) {
        dao.getSubtasksSnapshot(parentId)
            .filter { it.isDone && it.completedAt == completedAt }
            .forEach { markNotDone(it) }
    }

    /** A new cycle's first due date: from [firstDue] if one was picked, else from today. */
    private fun startingDue(rule: RepeatRule, firstDue: Long?): Long? =
        if (firstDue != null) rule.firstDueFrom(firstDue, zone()) else rule.initialDue(clock(), zone())

    /**
     * Next cycle: bump the count, set the next due date, clear in-progress, the checklist ticks and
     * this round's booking (an upcoming calendar event goes too, a past one stays as a record).
     * Returns the history entry's id.
     */
    private suspend fun cycleRepeatingJob(job: Job, now: Long, sync: CalendarSync): Long {
        val nextDue = job.repeatRule(zone())!!.nextDue(job.nextDueAt, now, zone())
        clearSchedule(job, sync)
        dao.cycleRepeating(job.id, completedAt = now, nextDueAt = nextDue)
        if (job.checklist.any { it.checked }) {
            dao.setChecklist(job.id, job.checklist.map { it.copy(checked = false) })
        }
        return logCompletion(job, now)
    }

    /** Saves the job's checklist as given (trimmed, blank lines dropped). Empty removes it. */
    suspend fun setChecklist(jobId: Long, items: List<ChecklistItem>) = updateChecklist(jobId) { items }

    /**
     * Applies [change] to the checklist as it is in the database right now, so quick edits in a
     * row (adding items one after another) can't overwrite each other.
     */
    suspend fun updateChecklist(jobId: Long, change: (List<ChecklistItem>) -> List<ChecklistItem>) = transactions.run {
        val job = dao.getJob(jobId) ?: return@run
        dao.setChecklist(jobId, cleanChecklist(change(job.checklist)))
    }

    /** Removes the whole checklist. Returns an undo snapshot, or null if there wasn't one. */
    suspend fun deleteChecklist(jobId: Long): UndoSnapshot? = transactions.run {
        val job = dao.getJob(jobId)?.takeIf { it.checklist.isNotEmpty() } ?: return@run null
        dao.setChecklist(jobId, emptyList())
        UndoSnapshot(listOf(job))
    }

    /** Finishing the last subtask finishes the parent too. Returns its history entry's id, if it did. */
    private suspend fun autoCompleteParentIfFinished(parentId: Long, now: Long): Long? {
        val siblings = dao.getSubtasksSnapshot(parentId)
        if (siblings.isEmpty() || !siblings.all { it.isDone }) return null
        val parent = dao.getJob(parentId) ?: return null
        if (parent.isDone || parent.recurrenceDays != null) return null

        // +1ms past the last subtask, so the parent never shares a timestamp with one you ticked
        // yourself (see reopenSubtasksCompletedWith).
        val latestSubtask = siblings.maxOf { it.completedAt ?: 0L }
        val completedAt = maxOf(now, latestSubtask + 1)
        dao.markDone(parentId, completedAt)
        return logCompletion(parent, completedAt)
    }

    /** Reopening a subtask reopens its parent. */
    private suspend fun reopenParentIfDone(parentId: Long) {
        val parent = dao.getJob(parentId) ?: return
        if (parent.isDone) markNotDone(parent)
    }

    /** Start/stop. Starting a booked job unbooks it. */
    suspend fun toggleInProgress(jobId: Long) = writeThenSync { sync ->
        val job = dao.getJob(jobId) ?: return@writeThenSync
        if (job.isInProgress) {
            dao.markNotInProgress(job.id)
        } else {
            clearSchedule(job, sync)
            dao.markInProgress(job.id)
        }
    }

    /**
     * Books a job and writes a calendar event for it. Booked jobs stay out of the jar and aren't
     * in progress. A repeating job's booking is for its current round, due yet or not, and
     * finishing that round clears it (see [cycleRepeatingJob]).
     *
     * Rescheduling writes a fresh event and removes the old one rather than moving it: if the old
     * one was deleted in the calendar app and that hasn't synced to the phone yet, moving it would
     * be undone moments later by the sync, leaving the booking with no event. A missed booking's
     * past event stays as a record, like everywhere else (see removeUpcomingEvent).
     *
     * Returns whether a calendar event was written. The booking is saved either way.
     */
    suspend fun scheduleJob(jobId: Long, dateTimeMillis: Long): Boolean {
        val job = dao.getJob(jobId) ?: return false
        val end = dateTimeMillis + job.estimatedMinutes * MINUTE_MILLIS
        val eventId = calendar.insertEvent(job, dateTimeMillis, end)
        val previous = job.calendarEventId
        if (previous != null && previous != eventId && !job.bookingIsOver(clock())) {
            calendar.deleteEvent(previous, job)
        }
        val stillExists = transactions.run {
            val current = dao.getJob(jobId)
            if (current != null) dao.setSchedule(jobId, dateTimeMillis, eventId)
            current != null
        }
        // Deleted while we were talking to the calendar, so clean up the event.
        if (!stillExists && eventId != null) {
            calendar.deleteEvent(eventId, job.copy(scheduledDate = dateTimeMillis))
        }
        return stillExists && eventId != null
    }

    suspend fun unscheduleJob(jobId: Long) = writeThenSync { sync ->
        val job = dao.getJob(jobId) ?: return@writeThenSync
        clearSchedule(job, sync)
    }

    /**
     * Picks a random job that fits [maxMinutes], or with [longOnly] a random job of
     * [LONG_JOB_MINUTES] or more.
     *
     * Skips anything done, not due, started or booked, plus subtasks whose prerequisite isn't done
     * or whose parent has been started. Parents count by their remaining minutes, so a big job gets
     * drawable for shorter slots as you chip away at it.
     *
     * Priority always counts ([priorityWeight]). With [favourFill], jobs closer to a fair share of
     * the time ([maxMinutes] over [picksLeft], see [drawWeight]) are also more likely; 4+ hrs draws
     * ignore length, since every candidate is long.
     */
    suspend fun drawJob(
        maxMinutes: Int,
        categories: Set<String>,
        excludeIds: List<Long>,
        longOnly: Boolean = false,
        picksLeft: Int? = 1,
        favourFill: Boolean = false
    ): DrawPick? {
        val now = clock()
        val all = allJobsFlat.first()
        val allById = all.associateBy { it.id }
        val subtasksByParent = all.filter { it.parentId != null }.groupBy { it.parentId }
        val subtasksById = subtasksByParent.values.flatten().associateBy { it.id }

        val candidates = all.filter { job ->
            job.isAvailableToDraw(now, zone()) &&
                job.id !in excludeIds &&
                (categories.isEmpty() || job.category in categories) &&
                (job.parentId == null || job.isUnblocked(subtasksById)) &&
                (job.parentId == null || job.isParentAvailable(allById[job.parentId])) &&
                minutesNeeded(job, subtasksByParent).let { needed ->
                    if (longOnly) needed >= LONG_JOB_MINUTES else needed <= maxMinutes
                }
        }

        val weighByFit = favourFill && !longOnly
        val picked = pickWeighted(candidates, random) { job ->
            val fit = if (weighByFit) drawWeight(minutesNeeded(job, subtasksByParent), maxMinutes, picksLeft) else 1.0
            // Overdue repeating jobs count as high priority, whatever they're set to.
            fit * priorityWeight(if (job.isOverdue(now, zone())) Priority.HIGH else job.priority)
        } ?: return null
        dao.incrementDrawCount(picked.id)
        // A parent whose subtasks ran over has nothing left; it mustn't give time back to a batch.
        return DrawPick(picked, minutesNeeded(picked, subtasksByParent).coerceAtLeast(0))
    }

    private fun minutesNeeded(job: Job, subtasksByParent: Map<Long?, List<Job>>): Int =
        if (job.parentId == null) {
            job.remainingMinutes(subtasksByParent[job.id].orEmpty())
        } else {
            job.estimatedMinutes
        }

    suspend fun exportJobs(): List<Job> = dao.getAllJobs()

    suspend fun exportCompletions(): List<Completion> = completions.getAll()

    /** Everything, as a backup file's text (Settings > Export and the weekly backup). */
    suspend fun backupText(exportedAt: Long): String = JobExport.write(exportJobs(), exportedAt, exportCompletions())

    /**
     * Import: replaces everything, keeping the ids so links survive. Then the calendar is brought
     * in line: events for jobs that are gone (or no longer booked) are deleted, and upcoming
     * bookings that don't have an event on this phone get one. Calendar ids in the file are only
     * ever used after the ownership check. The history is replaced by the file's.
     */
    suspend fun replaceAllJobs(jobs: List<Job>, history: List<Completion> = emptyList()) {
        val old = transactions.run {
            val previous = dao.getAllJobs()
            dao.deleteAll()
            dao.upsertAll(jobs)
            completions.deleteAll()
            completions.insertAll(history.map { it.copy(id = 0) })
            previous
        }
        val keptEvents = jobs.mapNotNullTo(mutableSetOf()) { job ->
            job.calendarEventId?.takeIf { job.scheduledDate != null }?.let { job.id to it }
        }
        val now = clock()
        old.forEach { row ->
            val eventId = row.calendarEventId ?: return@forEach
            if ((row.id to eventId) !in keptEvents && !row.bookingIsOver(now)) calendar.deleteEvent(eventId, row)
        }
        jobs.forEach { row ->
            val start = row.scheduledDate?.takeIf { it > now } ?: return@forEach
            val eventId = row.calendarEventId
            if (eventId == null || !calendar.ownsEvent(eventId, row)) {
                val newId = calendar.insertEvent(row, start, start + row.estimatedMinutes * MINUTE_MILLIS)
                if (newId != eventId) dao.setCalendarEventId(row.id, newId)
            }
        }
    }
}

data class DrawPick(val job: Job, val minutesUsed: Int)
