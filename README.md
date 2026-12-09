# Job Jar

A to-do app for people who'd rather not stare at a list. You put jobs in the jar with a rough
time estimate, then when you've got a spare half hour you draw something that fits.

There's an Android app (Kotlin, Jetpack Compose, Room) in `app/` and an iOS version (SwiftUI,
SwiftData) in `ios/`. They have the same features, follow the same rules and use the same backup
format. See [ios/README.md](ios/README.md).

## What it does

**Jar tab.** Pick how much time you have (or "4+ hrs" for a big one), optionally a category
or two and how many jobs you want, then draw. You get random jobs that fit. From a drawn card
you can start the job or schedule it. Your settings are remembered between launches.

**Jobs tab.** Everything, split into To do / Done / Scheduled, with filters for repeating,
in-progress and category, plus search and sorting. Completing or deleting something gives you
a few seconds to undo.

**Subtasks.** Big jobs can be split into subtasks (one level deep). A parent's estimate grows
to cover its subtasks, and the jar treats a half-finished parent as a shorter job. A subtask can
be set to wait for a sibling, which just keeps it out of the draw until then. Ticking off the
last subtask finishes the parent; finishing the parent ticks off whatever's left, and reopening
the parent puts back only the ones it ticked off.

**Repeating jobs.** Quick picks (daily, weekly, every 2 weeks, monthly, every 3 months, yearly),
then two kinds:

- **On set days**: every N days, every N weeks on chosen weekdays (every other Wednesday, Mon
  and Thu), every N months on a date (or the last day) or a weekday ("the first Monday", "the
  last Friday"), or every N years on a date. Finishing early or late doesn't move it.
- **After I finish it**: every N days/weeks/months/years from the day you tick it off.

Both show the next due date as one date button, which is also how you pick when it starts. Dates
come from it: monthly offers what that date could mean ("On the 29th" or "On the last Thursday")
and yearly uses the date itself, so there are no long lists of day numbers.

Either can come back into the jar a few days early (never longer than the gap between due dates).
Overdue ones are drawn as if they were high priority. Finishing one sends it to Done until it's
due again. Repeating jobs can't have subtasks, because the two schedules never line up.

**Coming up.** Optional (Settings), off by default: a slim line under the jar showing what's
overdue, due today and due in the next week, two weeks or month. Tap it for the first few, tick
them off there, or open the full list.

**Scheduling.** Any job can be booked for a date and time. It's added to the
phone's calendar (and from there to Google Calendar if that's synced), and stays out of the
jar until you start or finish it. A repeating job's booking is for its current round only. You
can book it before it's due, and it won't come out of the jar or show up in the reminder while
it's booked. Ticking it off clears the booking, so the next round starts unbooked.

**Drawing.** Each draw gives the jar a quick shake and the cards fade in. Draw again swaps them
in place, easing to the new size instead of jumping. With Reduce Motion (iPhone) or Remove
animations (Android) on, there's no shake. Finishing a job gives a small buzz
(unless the phone's own touch feedback / system haptics are off).

**Stats.** This week first: what you finished each day, with arrows to look back at earlier
weeks. Then jobs done and time spent, overall and by category. A job's page shows when it was
last done.

**Spending.** Give jobs a cost and Stats shows what you've spent; tap it for where the money went.
All time or a year at a time, grouped by category (biggest first, with each one's share), and
within each the jobs that cost the most, how many times they were done and when last. Repeating
jobs count every time they're finished. Categories show their top five with Show all for the
rest, so it stays readable after years of jobs. Tap a job to open it.

**Reminders.** Off by default. In Settings you can turn on a notification when repeating jobs
come due (or start showing early), a daily nudge to draw a job, or both, at a time you choose.
Tapping the nudge opens the app and draws.

**Widgets.** Two home screen widgets. Draw a job: on Android it draws right there with your Jar
settings and shows the job (tap it to open); on iPhone it opens the app and draws. Coming up: the
next few overdue and due-soon repeating jobs.

**Settings.** Light / dark / auto, reminders, export and import, weekly backups, version.

## Your data

Everything stays on the phone. There's no account and the app doesn't have internet
permission. Settings > Export writes a JSON file you can keep anywhere, and Import reads one
back (it asks before replacing anything). The same file works in the iOS app, and it includes
the history of what you've finished.

Weekly backups: on Android, pick a folder once in Settings > Backup (Downloads, or one a cloud
drive syncs) and a backup lands there each week. On iPhone they're on by default and go in the
Files app under On My iPhone > Job Jar > Backups. Either way the last four are kept and Settings
shows when the last one was. Restore one with Import.

## Building

You need Android Studio Ladybug or newer and JDK 17.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest          # repository and recurrence rules, export format
./gradlew connectedDebugAndroidTest  # database migrations, needs a device or emulator
```

GitHub Actions runs the unit tests, lint and both builds on every push, plus the migration
tests on an emulator.

Room writes each schema version to `app/schemas/`. Commit those; the migration tests check
against them. Releasing is covered in [docs/RELEASE.md](docs/RELEASE.md) and the privacy policy
is [docs/PRIVACY.md](docs/PRIVACY.md).

## How it's put together

```
app/src/main/kotlin/com/mattdixon/jobjar/
├── data/        Job, Room DAO + migrations, JobRepository, calendar, backup format, prefs
├── util/        Duration and date formatting
└── ui/
    ├── draw/        Jar tab
    ├── joblist/     Jobs tab
    ├── jobdetail/   Job page
    ├── addedit/     Add / edit form
    ├── stats/       Stats tab
    ├── settings/    Settings
    ├── components/  Shared bits (badges, subtasks list, schedule dialog...)
    └── theme/       Colours, type, spacing
```

Plain MVVM: one ViewModel per screen, no DI framework. All the job rules live in
`JobRepository`, which only depends on interfaces for the calendar and transactions, so it's
tested on the JVM with fakes (`app/src/test`).

A few things worth knowing before changing it:

- Repeating jobs never stay done. Completing one sets `nextDueAt` and bumps
  `completionCount`; `isPending()` is what decides whether it shows as to do.
- Every repository write re-reads the rows it changes and runs as one transaction. Calendar
  calls happen after the transaction commits.
- Calendar event ids are only unique per device, so after restoring a backup on a new phone a
  stored id might point at someone else's event. Events are tagged with the app's package and
  a job URI, and nothing is edited or deleted without checking that tag.
- When a parent's completion ticks off its subtasks, they get the parent's exact `completedAt`.
  That's how reopening the parent knows which ones to put back.

### Data model

```kotlin
data class Job(
    val id: Long = 0,
    val title: String,
    val notes: String = "",
    val estimatedMinutes: Int,
    val category: String = "",
    val priority: Priority = Priority.NORMAL,
    val isDone: Boolean = false,
    val isInProgress: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val timesDrawn: Int = 0,
    val parentId: Long? = null,           // set = subtask
    val recurrenceDays: Int? = null,      // set = repeats every N repeatUnits
    val repeatWeekdays: Int? = null,      // weekly: these days; monthly by weekday: the one day (Mon = bit 0)
    val repeatUnit: RepeatUnit = DAY,     // DAY, WEEK, MONTH, YEAR
    val repeatAnchor: RepeatAnchor = COMPLETION, // after finishing, or SCHEDULE: on set days
    val repeatMonthDay: Int? = null,      // monthly/yearly on a schedule, -1 = last day
    val repeatMonth: Int? = null,         // yearly on a schedule
    val repeatWeekOfMonth: Int? = null,   // monthly on "the first Monday": 1..4, -1 = last
    val leadDays: Int = 0,                // back in the jar this many days early
    val nextDueAt: Long? = null,          // repeating only, null = due now
    val completionCount: Int = 0,         // repeating only
    val dependsOnSubtaskId: Long? = null, // subtask only, a sibling to wait for
    val scheduledDate: Long? = null,
    val calendarEventId: Long? = null
)
```

## Ideas

- Home screen widget with a drawn job
- History for repeating jobs
- Tablet / landscape layouts
