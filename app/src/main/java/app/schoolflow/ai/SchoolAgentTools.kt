package app.schoolflow.ai

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SchoolRepository
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.TaskStatus
import app.schoolflow.data.styledSubject
import app.schoolflow.domain.Forecast
import app.schoolflow.domain.Phase
import app.schoolflow.domain.RangeKind
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.average
import app.schoolflow.domain.day
import app.schoolflow.domain.during
import app.schoolflow.domain.elapsedFraction
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.neededGrades
import app.schoolflow.domain.parseMinute
import app.schoolflow.domain.predictedGrade
import app.schoolflow.domain.ranges
import app.schoolflow.domain.replaceDay
import app.schoolflow.domain.resolve
import app.schoolflow.domain.secondsLeft
import app.schoolflow.domain.status
import app.schoolflow.domain.template
import app.schoolflow.domain.validate
import app.schoolflow.widget.BackgroundUpdates
import app.schoolflow.widget.GlowPreset
import app.schoolflow.widget.InstalledWidgetInfo
import app.schoolflow.widget.ProgressMode
import app.schoolflow.widget.TimerFormat
import app.schoolflow.widget.WidgetAiCustomizer
import app.schoolflow.widget.WidgetAiProposal
import app.schoolflow.widget.WidgetConfigurationEngine
import app.schoolflow.widget.WidgetConfigurationPlanner
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetLibrary
import app.schoolflow.widget.WidgetPreset
import app.schoolflow.widget.WidgetStyle
import app.schoolflow.widget.WidgetTemplate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Pending write/mutation action staged by an AI Agent tool call.
 * Read operations execute immediately; ALL write/delete/widget-apply operations
 * require explicit user confirmation in the UI before modifying app state.
 */
internal sealed interface PendingAgentAction {
    val id: String
    val title: String
    val summary: String
    val details: List<String>

    data class ScheduleChange(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val summary: String,
        override val details: List<String>,
        val transform: (SchoolData) -> SchoolData
    ) : PendingAgentAction

    data class HomeworkChange(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val summary: String,
        override val details: List<String>,
        val transform: (SchoolData) -> SchoolData
    ) : PendingAgentAction

    data class WidgetChange(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String,
        override val summary: String,
        override val details: List<String>,
        val targetKind: WidgetKind,
        val explicitTargetKind: WidgetKind? = null,
        val targetInstanceId: Int? = null,
        val applyToAll: Boolean,
        val proposedStyle: WidgetStyle,
        val proposal: WidgetAiProposal,
        val userPromptHint: String = ""
    ) : PendingAgentAction

    data class RestoreWidget(
        override val id: String = UUID.randomUUID().toString(),
        override val title: String = "Восстановить предыдущий стиль виджетов",
        override val summary: String = "Вернуть виджеты к конфигурации до последнего изменения.",
        override val details: List<String> = emptyList(),
        val targetLibrary: WidgetLibrary
    ) : PendingAgentAction
}

internal data class AgentToolCall(
    val name: String,
    val args: JsonObject,
    val callId: String? = null
)

internal data class AgentToolExecutionResult(
    val toolName: String,
    val response: JsonObject,
    val stagedAction: PendingAgentAction? = null
)

/**
 * Pure, deterministic, strictly validated AI Agent tool engine (Section 2).
 *
 * - Provides 20 structured Function Calling tools across Schedule, Homework, Grades, and Widgets.
 * - Executes all math (averages, weighted means, grade forecasts, remaining lesson time, breaks)
 *   deterministically using School Flow's own domain functions.
 * - Never leaks secret keys, raw database internals, or arbitrary code execution.
 * - Stages every mutation as a validated [PendingAgentAction] requiring user confirmation.
 */
internal class SchoolAgentToolEngine(
    private val dataProvider: suspend () -> SchoolData,
    private val widgetLibraryProvider: suspend () -> WidgetLibrary,
    private val previousWidgetSnapshotProvider: suspend () -> WidgetLibrary?,
    private val installedWidgetsProvider: suspend () -> List<InstalledWidgetInfo> = { emptyList() },
    private val nowProvider: () -> ZonedDateTime = { ZonedDateTime.now() }
) {

    suspend fun execute(call: AgentToolCall): AgentToolExecutionResult {
        val now = nowProvider()
        val today = now.toLocalDate()
        return runCatching {
            when (call.name) {
                "get_current_lesson" -> execGetCurrentLesson(dataProvider(), now)
                "get_next_lesson" -> execGetNextLesson(dataProvider(), now)
                "get_schedule" -> execGetSchedule(dataProvider(), today, call.args)
                "get_breaks" -> execGetBreaks(dataProvider(), now, call.args)
                "get_lesson_remaining_time" -> execGetLessonRemainingTime(dataProvider(), now)
                "get_subjects" -> execGetSubjects(dataProvider())
                "update_schedule" -> execUpdateSchedule(dataProvider(), call.args)

                "get_homework" -> execGetHomework(dataProvider(), today, call.args)
                "get_pending_homework" -> execGetPendingHomework(dataProvider(), today, call.args)
                "add_homework" -> execAddHomework(dataProvider(), today, call.args)
                "update_homework" -> execUpdateHomework(dataProvider(), today, call.args)
                "complete_homework" -> execCompleteHomework(dataProvider(), call.args)

                "get_grades" -> execGetGrades(dataProvider(), today, call.args)
                "get_subject_average" -> execGetSubjectAverage(dataProvider(), call.args)
                "get_overall_average" -> execGetOverallAverage(dataProvider())
                "calculate_grade_prediction" -> execCalculateGradePrediction(dataProvider(), call.args)

                "get_widget_configuration" -> execGetWidgetConfig(dataProvider(), widgetLibraryProvider(), call.args)
                "get_available_widget_settings" -> execGetAvailableWidgetSettings()
                "preview_widget_configuration",
                "update_widget_configuration" -> execProposeWidgetConfig(dataProvider(), widgetLibraryProvider(), call.args)
                "restore_widget_configuration" -> execRestoreWidgetConfig()

                else -> AgentToolExecutionResult(
                    toolName = call.name,
                    response = errorJson("Неизвестный инструмент: ${call.name}")
                )
            }
        }.getOrElse { err ->
            AgentToolExecutionResult(
                toolName = call.name,
                response = errorJson("Ошибка выполнения инструмента ${call.name}: ${err.message ?: "некорректные параметры"}")
            )
        }
    }

    // ========================== SCHEDULE TOOLS ==========================

    private fun execGetCurrentLesson(data: SchoolData, now: ZonedDateTime): AgentToolExecutionResult {
        val st = data.status(now)
        val obj = buildJsonObject {
            put("ok", true)
            put("localDate", st.date.toString())
            put("localTime", "%02d:%02d".format(now.hour, now.minute))
            put("weekday", weekdayNameRu(st.date.dayOfWeek.value))
            put("phase", st.phase.name)
            put("phaseLabelRu", phaseLabelRu(st.phase))
            put("configured", st.configured)
            put("totalLessonsToday", st.today.size)
            put("completedLessonsToday", st.completedLessons)
            put("remainingLessonsToday", st.remainingLessons)
            st.current?.let { cur ->
                val leftSec = secondsLeft(now, cur.endAt(now))
                put("currentLesson", lessonJson(data, cur, now))
                put("remainingMinutes", (leftSec + 59) / 60)
                put("remainingSeconds", leftSec)
                put("progressPercent", (elapsedFraction(now, cur) * 100f).roundToInt().coerceIn(0, 100))
            }
            st.activeBreak?.let { br ->
                val leftSec = secondsLeft(now, br.endAt(now))
                put("activeBreak", buildJsonObject {
                    put("start", minuteText(br.start))
                    put("end", minuteText(br.end))
                    put("durationMinutes", br.duration)
                    put("remainingMinutes", (leftSec + 59) / 60)
                })
            }
            st.next?.let { nxt ->
                val untilSec = secondsLeft(now, nxt.startAt(now))
                put("nextLesson", lessonJson(data, nxt, now))
                put("minutesUntilNextLesson", (untilSec + 59) / 60)
            }
            st.lastEnd?.let { end ->
                put("schoolDayEndsAt", "%02d:%02d".format(end.hour, end.minute))
            }
        }
        return AgentToolExecutionResult("get_current_lesson", obj)
    }

    private fun execGetNextLesson(data: SchoolData, now: ZonedDateTime): AgentToolExecutionResult {
        val st = data.status(now)
        val future = st.today.filter { now < it.startAt(now) }
        val next = future.getOrNull(0)
        val afterNext = future.getOrNull(1)
        val obj = buildJsonObject {
            put("ok", true)
            put("localDate", st.date.toString())
            put("localTime", "%02d:%02d".format(now.hour, now.minute))
            put("phase", st.phase.name)
            put("phaseLabelRu", phaseLabelRu(st.phase))
            put("hasNextToday", next != null)
            if (next != null) {
                put("nextLesson", lessonJson(data, next, now))
                put("minutesUntilNext", (secondsLeft(now, next.startAt(now)) + 59) / 60)
            }
            if (afterNext != null) {
                put("lessonAfterNext", lessonJson(data, afterNext, now))
            }
            st.nextStudyDay?.let { nd ->
                put("nextStudyDay", buildJsonObject {
                    put("date", nd.date.toString())
                    put("weekday", weekdayNameRu(nd.date.dayOfWeek.value))
                    put("firstLesson", lessonJson(data, nd.first, now))
                })
            }
        }
        return AgentToolExecutionResult("get_next_lesson", obj)
    }

    private fun execGetSchedule(data: SchoolData, today: LocalDate, args: JsonObject): AgentToolExecutionResult {
        val includeWeek = args.bool("include_full_week") == true ||
            args.str("day")?.lowercase() in setOf("week", "неделя", "all", "все")
        if (includeWeek) {
            val counts = mutableListOf<Pair<Int, Int>>()
            val weekArr = buildJsonArray {
                for (wd in 1..7) {
                    val isStudyDay = wd in data.config.studyDays
                    val timed = if (isStudyDay) data.resolve(data.template(wd)) else emptyList()
                    if (timed.isNotEmpty()) counts += wd to timed.size
                    add(buildJsonObject {
                        put("weekdayNumber", wd)
                        put("weekday", weekdayNameRu(wd))
                        put("isStudyDay", isStudyDay)
                        put("lessonCount", timed.size)
                        timed.firstOrNull()?.let { put("firstStart", minuteText(it.start)) }
                        timed.lastOrNull()?.let { put("lastEnd", minuteText(it.end)) }
                        put("lessons", buildJsonArray {
                            timed.forEach { add(lessonJson(data, it, null)) }
                        })
                    })
                }
            }
            val minCount = counts.minOfOrNull { it.second }
            val maxCount = counts.maxOfOrNull { it.second }
            return AgentToolExecutionResult(
                "get_schedule",
                buildJsonObject {
                    put("ok", true)
                    put("scope", "full_week")
                    put("today", today.toString())
                    put("todayWeekday", weekdayNameRu(today.dayOfWeek.value))
                    put("days", weekArr)
                    if (minCount != null) {
                        put("lightestStudyDays", buildJsonArray {
                            counts.filter { it.second == minCount }.forEach { (wd, c) ->
                                add(buildJsonObject {
                                    put("weekday", weekdayNameRu(wd))
                                    put("lessonCount", c)
                                })
                            }
                        })
                    }
                    if (maxCount != null) {
                        put("heaviestStudyDays", buildJsonArray {
                            counts.filter { it.second == maxCount }.forEach { (wd, c) ->
                                add(buildJsonObject {
                                    put("weekday", weekdayNameRu(wd))
                                    put("lessonCount", c)
                                })
                            }
                        })
                    }
                }
            )
        }

        val targetDate = resolveDateArg(args.str("day"), args.int("weekday"), today)
        val rows = data.day(targetDate)
        val obj = buildJsonObject {
            put("ok", true)
            put("date", targetDate.toString())
            put("weekdayNumber", targetDate.dayOfWeek.value)
            put("weekday", weekdayNameRu(targetDate.dayOfWeek.value))
            put("lessonCount", rows.size)
            rows.firstOrNull()?.let { put("firstLessonStart", minuteText(it.start)) }
            rows.lastOrNull()?.let { put("lastLessonEnd", minuteText(it.end)) }
            put("lessons", buildJsonArray {
                rows.forEach { add(lessonJson(data, it, null)) }
            })
            if (rows.isEmpty()) {
                put("note", "На выбранный день уроков не запланировано.")
            }
        }
        return AgentToolExecutionResult("get_schedule", obj)
    }

    private fun execGetBreaks(data: SchoolData, now: ZonedDateTime, args: JsonObject): AgentToolExecutionResult {
        val targetDate = resolveDateArg(args.str("day"), args.int("weekday"), now.toLocalDate())
        val rows = data.day(targetDate)
        val breaks = rows.mapIndexedNotNull { idx, lesson ->
            val br = lesson.breakAfter ?: return@mapIndexedNotNull null
            val next = rows.getOrNull(idx + 1)
            Triple(lesson, br, next)
        }
        val longest = breaks.maxByOrNull { it.second.duration }
        val obj = buildJsonObject {
            put("ok", true)
            put("date", targetDate.toString())
            put("weekday", weekdayNameRu(targetDate.dayOfWeek.value))
            put("breakCount", breaks.size)
            put("breaks", buildJsonArray {
                breaks.forEach { (before, br, after) ->
                    add(buildJsonObject {
                        put("afterLessonPosition", before.lesson.position)
                        put("afterSubject", subjectName(data, before.lesson.subjectId))
                        if (after != null) put("beforeSubject", subjectName(data, after.lesson.subjectId))
                        put("start", minuteText(br.start))
                        put("end", minuteText(br.end))
                        put("durationMinutes", br.duration)
                    })
                }
            })
            if (longest != null) {
                val (before, br, after) = longest
                put("longestBreak", buildJsonObject {
                    put("afterLessonPosition", before.lesson.position)
                    put("afterSubject", subjectName(data, before.lesson.subjectId))
                    if (after != null) put("beforeSubject", subjectName(data, after.lesson.subjectId))
                    put("start", minuteText(br.start))
                    put("end", minuteText(br.end))
                    put("durationMinutes", br.duration)
                    if (targetDate == now.toLocalDate()) {
                        val untilSec = secondsLeft(now, br.startAt(now))
                        if (now < br.startAt(now)) put("minutesUntilStart", (untilSec + 59) / 60)
                        else if (now < br.endAt(now)) put("inProgress", true)
                        else put("alreadyPassed", true)
                    }
                })
            } else {
                put("note", "Перемены на выбранный день не заданы.")
            }
        }
        return AgentToolExecutionResult("get_breaks", obj)
    }

    private fun execGetLessonRemainingTime(data: SchoolData, now: ZonedDateTime): AgentToolExecutionResult {
        val st = data.status(now)
        val leftSec = secondsLeft(now, st.countdownEnd)
        val obj = buildJsonObject {
            put("ok", true)
            put("localTime", "%02d:%02d".format(now.hour, now.minute))
            put("phase", st.phase.name)
            put("phaseLabelRu", phaseLabelRu(st.phase))
            put("remainingMinutes", (leftSec + 59) / 60)
            put("remainingSeconds", leftSec)
            st.current?.let { cur ->
                put("currentSubject", subjectName(data, cur.lesson.subjectId))
                val curRoom = app.schoolflow.domain.RoomFormat.sanitizeRoom(cur.lesson.room)
                if (curRoom.isNotBlank()) put("currentRoom", curRoom)
                put("lessonEndsAt", minuteText(cur.end))
                put("progressPercent", (elapsedFraction(now, cur) * 100f).roundToInt().coerceIn(0, 100))
            }
            st.next?.let { nxt ->
                put("nextSubject", subjectName(data, nxt.lesson.subjectId))
                val nextRoom = app.schoolflow.domain.RoomFormat.sanitizeRoom(nxt.lesson.room)
                if (nextRoom.isNotBlank()) put("nextRoom", nextRoom)
                put("nextStartsAt", minuteText(nxt.start))
            }
            st.lastEnd?.let { end ->
                put("schoolDayEndsAt", "%02d:%02d".format(end.hour, end.minute))
                if (now < end) {
                    put("minutesUntilDayEnd", (secondsLeft(now, end) + 59) / 60)
                }
            }
        }
        return AgentToolExecutionResult("get_lesson_remaining_time", obj)
    }

    private fun execGetSubjects(data: SchoolData): AgentToolExecutionResult {
        val arr = buildJsonArray {
            data.subjects.sortedBy { it.name.lowercase() }.forEach { s ->
                add(buildJsonObject {
                    put("id", s.id)
                    put("name", s.name)
                    put("lessonsInWeek", data.lessons.count { it.overrideId == null && it.subjectId == s.id })
                    put("gradesCount", data.grades.count { it.subjectId == s.id })
                    put("pendingHomeworkCount", data.homework.count { !it.done && !it.archived && it.subjectId == s.id })
                })
            }
        }
        return AgentToolExecutionResult(
            "get_subjects",
            buildJsonObject {
                put("ok", true)
                put("count", data.subjects.size)
                put("subjects", arr)
            }
        )
    }

    private fun execUpdateSchedule(data: SchoolData, args: JsonObject): AgentToolExecutionResult {
        val action = args.str("action")?.lowercase().orEmpty()
        val weekday = resolveWeekdayNumber(args.str("day"), args.int("weekday"))
            ?: return AgentToolExecutionResult("update_schedule", errorJson("Укажите корректный день недели (1–7 или название дня)."))
        val dayName = weekdayNameRu(weekday)
        val existingDay = data.template(weekday)

        return when (action) {
            "swap_lessons" -> {
                if (existingDay.size < 2) {
                    return AgentToolExecutionResult("update_schedule", errorJson("В день «$dayName» меньше двух уроков для обмена."))
                }
                val s1Query = args.str("subject_a")
                val s2Query = args.str("subject_b")
                val pos1 = args.int("position_a")
                val pos2 = args.int("position_b")
                val idx1 = when {
                    pos1 != null -> existingDay.indexOfFirst { it.position == pos1 }
                    !s1Query.isNullOrBlank() -> existingDay.indexOfFirst { matchesSubjectName(data, it.subjectId, s1Query) }
                    else -> -1
                }
                val idx2 = when {
                    pos2 != null -> existingDay.indexOfFirst { it.position == pos2 }
                    !s2Query.isNullOrBlank() -> existingDay.indexOfLast { it != existingDay.getOrNull(idx1) && matchesSubjectName(data, it.subjectId, s2Query) }
                    else -> -1
                }
                if (idx1 < 0 || idx2 < 0 || idx1 == idx2) {
                    return AgentToolExecutionResult("update_schedule", errorJson("Не удалось найти оба урока в расписании на «$dayName»."))
                }
                val l1 = existingDay[idx1]
                val l2 = existingDay[idx2]
                val n1 = subjectName(data, l1.subjectId)
                val n2 = subjectName(data, l2.subjectId)

                val transform: (SchoolData) -> SchoolData = { current ->
                    val rows = current.template(weekday).toMutableList()
                    if (idx1 in rows.indices && idx2 in rows.indices) {
                        val a = rows[idx1]
                        val b = rows[idx2]
                        // Swap subjects & rooms while keeping the day's time slots intact
                        rows[idx1] = a.copy(subjectId = b.subjectId, room = b.room, teacher = b.teacher, notes = b.notes)
                        rows[idx2] = b.copy(subjectId = a.subjectId, room = a.room, teacher = a.teacher, notes = a.notes)
                        current.replaceDay(weekday, null, rows)
                    } else current
                }
                // Dry-run validation before proposing!
                transform(data).validate()
                val staged = PendingAgentAction.ScheduleChange(
                    title = "Изменить расписание ($dayName)",
                    summary = "Поменять местами «$n1» (урок ${l1.position}) и «$n2» (урок ${l2.position}) в $dayName.",
                    details = listOf(
                        "Урок ${l1.position}: $n1 → $n2",
                        "Урок ${l2.position}: $n2 → $n1"
                    ),
                    transform = transform
                )
                AgentToolExecutionResult("update_schedule", confirmationJson(staged), staged)
            }

            "add_lesson" -> {
                val subjQuery = args.str("subject")?.trim().orEmpty()
                if (subjQuery.isEmpty()) {
                    return AgentToolExecutionResult("update_schedule", errorJson("Укажите название предмета для добавления урока."))
                }
                val resolvedSubj = findSubject(data, subjQuery) ?: styledSubject(subjQuery)
                val durationMin = (args.int("duration_minutes") ?: 45).coerceIn(15, 120)
                val startMin = args.str("start_time")?.let(::parseMinute) ?: run {
                    val last = existingDay.lastOrNull()
                    if (last?.endMinute != null) last.endMinute + 10 else 8 * 60 + 30
                }
                val endMin = args.str("end_time")?.let(::parseMinute) ?: (startMin + durationMin)
                if (endMin <= startMin || endMin > 1440) {
                    return AgentToolExecutionResult("update_schedule", errorJson("Некорректный интервал времени урока (${minuteText(startMin)}–${minuteText(endMin)})."))
                }
                val room = app.schoolflow.domain.RoomFormat.sanitizeRoom(args.str("room"))
                val roomLabel = app.schoolflow.domain.RoomFormat.formatRoomShort(room)
                val transform: (SchoolData) -> SchoolData = { current ->
                    val existingSubj = findSubject(current, subjQuery)
                    val subj = existingSubj ?: resolvedSubj
                    val updatedSubjects = if (existingSubj == null) current.subjects + subj else current.subjects
                    val nextDayRows = current.template(weekday) + LessonEntity(
                        subjectId = subj.id,
                        weekday = weekday,
                        position = current.template(weekday).size + 1,
                        room = room,
                        startMinute = startMin,
                        endMinute = endMin
                    )
                    val withStudyDay = if (weekday in current.config.studyDays) current.config
                    else current.config.copy(studyDays = current.config.studyDays + weekday)
                    current.copy(subjects = updatedSubjects, config = withStudyDay)
                        .replaceDay(weekday, null, nextDayRows.sortedBy { it.startMinute ?: Int.MAX_VALUE })
                }
                transform(data).validate()
                val staged = PendingAgentAction.ScheduleChange(
                    title = "Добавить урок ($dayName)",
                    summary = "Добавить «${resolvedSubj.name}» в $dayName (${minuteText(startMin)}–${minuteText(endMin)}${if (roomLabel.isNotBlank()) ", $roomLabel" else ""}).",
                    details = buildList {
                        add("День: $dayName")
                        add("Время: ${minuteText(startMin)}–${minuteText(endMin)}")
                        if (roomLabel.isNotBlank()) add("Кабинет: $roomLabel")
                    },
                    transform = transform
                )
                AgentToolExecutionResult("update_schedule", confirmationJson(staged), staged)
            }

            "update_lesson_room" -> {
                val pos = args.int("position")
                val subjQuery = args.str("subject")
                val target = when {
                    pos != null -> existingDay.firstOrNull { it.position == pos }
                    !subjQuery.isNullOrBlank() -> existingDay.firstOrNull { matchesSubjectName(data, it.subjectId, subjQuery) }
                    else -> null
                } ?: return AgentToolExecutionResult("update_schedule", errorJson("Урок в день «$dayName» не найден."))
                val targetName = subjectName(data, target.subjectId)
                val newRoom = app.schoolflow.domain.RoomFormat.sanitizeRoom(args.str("room"))
                val roomLabel = app.schoolflow.domain.RoomFormat.formatRoomFull(newRoom).ifBlank { "не указан" }
                val transform: (SchoolData) -> SchoolData = { current ->
                    val updated = current.template(weekday).map { l ->
                        if (l.id == target.id) l.copy(room = newRoom) else l
                    }
                    current.replaceDay(weekday, null, updated)
                }
                transform(data).validate()
                val staged = PendingAgentAction.ScheduleChange(
                    title = "Изменить кабинет ($dayName)",
                    summary = "Указать для урока ${target.position} «$targetName» ($dayName): $roomLabel.",
                    details = listOf("Урок ${target.position}: $targetName", "Кабинет: $roomLabel"),
                    transform = transform
                )
                AgentToolExecutionResult("update_schedule", confirmationJson(staged), staged)
            }

            "remove_lesson" -> {
                val pos = args.int("position")
                val subjQuery = args.str("subject")
                val target = when {
                    pos != null -> existingDay.firstOrNull { it.position == pos }
                    !subjQuery.isNullOrBlank() -> existingDay.firstOrNull { matchesSubjectName(data, it.subjectId, subjQuery) }
                    else -> null
                } ?: return AgentToolExecutionResult("update_schedule", errorJson("Урок для удаления в день «$dayName» не найден."))
                val targetName = subjectName(data, target.subjectId)
                val transform: (SchoolData) -> SchoolData = { current ->
                    val filtered = current.template(weekday).filterNot { it.id == target.id }
                    current.replaceDay(weekday, null, filtered)
                }
                transform(data).validate()
                val staged = PendingAgentAction.ScheduleChange(
                    title = "Удалить урок ($dayName)",
                    summary = "Удалить урок ${target.position} «$targetName» из расписания на $dayName.",
                    details = listOf("Урок ${target.position}: $targetName"),
                    transform = transform
                )
                AgentToolExecutionResult("update_schedule", confirmationJson(staged), staged)
            }

            "shift_day_start", "update_lesson_time" -> {
                if (existingDay.isEmpty()) {
                    return AgentToolExecutionResult("update_schedule", errorJson("В день «$dayName» нет уроков для изменения времени."))
                }
                val newStartStr = args.str("start_time")
                    ?: return AgentToolExecutionResult("update_schedule", errorJson("Укажите новое время начала в формате ЧЧ:ММ (например, 09:00)."))
                val newStart = parseMinute(newStartStr)
                    ?: return AgentToolExecutionResult("update_schedule", errorJson("Некорректный формат времени: $newStartStr. Используйте ЧЧ:ММ."))
                val targetPos = args.int("position")
                val transform: (SchoolData) -> SchoolData = { current ->
                    val rows = current.template(weekday)
                    val updated = if (action == "update_lesson_time" && targetPos != null) {
                        val customEnd = args.str("end_time")?.let(::parseMinute)
                        rows.map { row ->
                            if (row.position == targetPos) {
                                val oldDur = ((row.endMinute ?: (newStart + 45)) - (row.startMinute ?: newStart)).coerceIn(15, 120)
                                row.copy(startMinute = newStart, endMinute = customEnd ?: (newStart + oldDur))
                            } else row
                        }.sortedBy { it.startMinute ?: Int.MAX_VALUE }
                    } else {
                        val firstStart = rows.firstOrNull()?.startMinute ?: newStart
                        val delta = newStart - firstStart
                        rows.map { row ->
                            row.copy(
                                startMinute = row.startMinute?.plus(delta),
                                endMinute = row.endMinute?.plus(delta),
                                breakStartMinute = row.breakStartMinute?.plus(delta),
                                breakEndMinute = row.breakEndMinute?.plus(delta)
                            )
                        }
                    }
                    current.replaceDay(weekday, null, updated)
                }
                transform(data).validate()
                val summary = if (action == "update_lesson_time" && targetPos != null) {
                    "Изменить время урока $targetPos в $dayName на $newStartStr."
                } else {
                    "Сдвинуть начало уроков в $dayName на $newStartStr с сохранением длительности и перемен."
                }
                val staged = PendingAgentAction.ScheduleChange(
                    title = "Изменить время уроков ($dayName)",
                    summary = summary,
                    details = listOf("Новое время начала: $newStartStr", "Затронуто уроков: ${existingDay.size}"),
                    transform = transform
                )
                AgentToolExecutionResult("update_schedule", confirmationJson(staged), staged)
            }

            else -> AgentToolExecutionResult(
                "update_schedule",
                errorJson("Поддерживаемые действия update_schedule: swap_lessons, add_lesson, remove_lesson, shift_day_start, update_lesson_time.")
            )
        }
    }

    // ========================== HOMEWORK TOOLS ==========================

    private fun execGetHomework(data: SchoolData, today: LocalDate, args: JsonObject): AgentToolExecutionResult {
        val subjFilter = args.str("subject")?.trim()
        val dayStr = args.str("day")?.trim()
        val includeCompleted = args.bool("include_completed") ?: true
        val targetDate = if (!dayStr.isNullOrBlank()) resolveDateArg(dayStr, null, today) else null

        val list = data.homework
            .filter { !it.archived }
            .filter { includeCompleted || !it.done }
            .filter { subjFilter.isNullOrBlank() || matchesSubjectName(data, it.subjectId, subjFilter) }
            .filter { targetDate == null || it.dueDay == targetDate.toEpochDay() }
            .sortedWith(compareBy<HomeworkEntity> { it.done }.thenBy { it.dueDay })

        return AgentToolExecutionResult(
            "get_homework",
            buildJsonObject {
                put("ok", true)
                put("today", today.toString())
                if (targetDate != null) put("filterDate", targetDate.toString())
                if (!subjFilter.isNullOrBlank()) put("filterSubject", subjFilter)
                put("count", list.size)
                put("tasks", buildJsonArray {
                    list.take(30).forEach { add(homeworkJson(data, it, today)) }
                })
                if (list.isEmpty()) put("note", "Домашних заданий по заданному фильтру не найдено.")
            }
        )
    }

    private fun execGetPendingHomework(data: SchoolData, today: LocalDate, args: JsonObject): AgentToolExecutionResult {
        val subjFilter = args.str("subject")?.trim()
        val list = data.homework
            .filter { !it.archived && !it.done }
            .filter { subjFilter.isNullOrBlank() || matchesSubjectName(data, it.subjectId, subjFilter) }
            .sortedBy { it.dueDay }

        val overdue = list.count { it.dueDay < today.toEpochDay() }
        val dueTomorrow = list.count { it.dueDay == today.plusDays(1).toEpochDay() }
        return AgentToolExecutionResult(
            "get_pending_homework",
            buildJsonObject {
                put("ok", true)
                put("today", today.toString())
                put("pendingCount", list.size)
                put("overdueCount", overdue)
                put("dueTomorrowCount", dueTomorrow)
                put("tasks", buildJsonArray {
                    list.take(30).forEach { add(homeworkJson(data, it, today)) }
                })
                if (list.isEmpty()) put("note", "Все домашние задания выполнены!")
            }
        )
    }

    private fun execAddHomework(data: SchoolData, today: LocalDate, args: JsonObject): AgentToolExecutionResult {
        val subjQuery = args.str("subject")?.trim().orEmpty()
        val title = args.str("title")?.trim().orEmpty()
        if (subjQuery.isEmpty() || title.isEmpty()) {
            return AgentToolExecutionResult("add_homework", errorJson("Для добавления ДЗ укажите предмет (subject) и текст задания (title)."))
        }
        val resolvedSubj = findSubject(data, subjQuery) ?: styledSubject(subjQuery)
        val dueDate = args.str("due_date")?.let { resolveDateArg(it, null, today) } ?: today.plusDays(1)
        val notes = args.str("notes").orEmpty().trim()
        val transform: (SchoolData) -> SchoolData = { current ->
            val existingSubj = findSubject(current, subjQuery)
            val subj = existingSubj ?: resolvedSubj
            val nextSubjects = if (existingSubj == null) current.subjects + subj else current.subjects
            val nowMs = System.currentTimeMillis()
            val entity = HomeworkEntity(
                subjectId = subj.id,
                text = title,
                title = title,
                dueDay = dueDate.toEpochDay(),
                notes = notes,
                done = false,
                status = TaskStatus.NOT_STARTED,
                createdAt = nowMs,
                updatedAt = nowMs
            )
            current.copy(subjects = nextSubjects, homework = current.homework + entity)
        }
        transform(data).validate()
        val staged = PendingAgentAction.HomeworkChange(
            title = "Добавить домашнее задание",
            summary = "${resolvedSubj.name}: «$title» (срок: $dueDate).",
            details = listOfNotNull(
                "Предмет: ${resolvedSubj.name}",
                "Срок: $dueDate",
                notes.takeIf { it.isNotBlank() }?.let { "Заметка: $it" }
            ),
            transform = transform
        )
        return AgentToolExecutionResult("add_homework", confirmationJson(staged), staged)
    }

    private fun execUpdateHomework(data: SchoolData, today: LocalDate, args: JsonObject): AgentToolExecutionResult {
        val task = locateHomework(data, args.str("task_id"), args.str("subject"), args.str("title_query"))
            ?: return AgentToolExecutionResult("update_homework", errorJson("Домашнее задание не найдено."))
        val newTitle = args.str("new_title")?.trim()?.takeIf { it.isNotEmpty() }
        val newDue = args.str("new_due_date")?.let { resolveDateArg(it, null, today) }
        val newNotes = args.str("new_notes")?.trim()
        if (newTitle == null && newDue == null && newNotes == null) {
            return AgentToolExecutionResult("update_homework", errorJson("Укажите хотя бы одно поле для обновления (new_title, new_due_date или new_notes)."))
        }
        val subjName = subjectName(data, task.subjectId)
        val transform: (SchoolData) -> SchoolData = { current ->
            current.copy(
                homework = current.homework.map { h ->
                    if (h.id == task.id) {
                        h.copy(
                            title = newTitle ?: h.title,
                            text = newTitle ?: h.text,
                            dueDay = newDue?.toEpochDay() ?: h.dueDay,
                            notes = newNotes ?: h.notes,
                            updatedAt = System.currentTimeMillis()
                        )
                    } else h
                }
            )
        }
        transform(data).validate()
        val changes = listOfNotNull(
            newTitle?.let { "Новый текст: «$it»" },
            newDue?.let { "Новый срок: $it" },
            newNotes?.let { "Заметки обновлены" }
        )
        val staged = PendingAgentAction.HomeworkChange(
            title = "Обновить домашнее задание",
            summary = "Обновить задание по предмету «$subjName» («${task.displayTitle}»).",
            details = changes,
            transform = transform
        )
        return AgentToolExecutionResult("update_homework", confirmationJson(staged), staged)
    }

    private fun execCompleteHomework(data: SchoolData, args: JsonObject): AgentToolExecutionResult {
        val completed = args.bool("completed") ?: true
        val task = locateHomework(data, args.str("task_id"), args.str("subject"), args.str("title_query"), preferPending = completed)
            ?: return AgentToolExecutionResult("complete_homework", errorJson("Подходящее домашнее задание не найдено."))
        val subjName = subjectName(data, task.subjectId)
        val transform: (SchoolData) -> SchoolData = { current ->
            current.copy(
                homework = current.homework.map { h ->
                    if (h.id == task.id) {
                        h.copy(
                            done = completed,
                            status = if (completed) TaskStatus.DONE else TaskStatus.NOT_STARTED,
                            updatedAt = System.currentTimeMillis()
                        )
                    } else h
                }
            )
        }
        transform(data).validate()
        val staged = PendingAgentAction.HomeworkChange(
            title = if (completed) "Отметить задание выполненным" else "Вернуть задание в работу",
            summary = "$subjName: «${task.displayTitle}» → ${if (completed) "выполнено" else "не выполнено"}.",
            details = listOf("Предмет: $subjName", "Задание: ${task.displayTitle}"),
            transform = transform
        )
        return AgentToolExecutionResult("complete_homework", confirmationJson(staged), staged)
    }

    // ========================== GRADES TOOLS (DETERMINISTIC MATH) ==========================

    private fun execGetGrades(data: SchoolData, today: LocalDate, args: JsonObject): AgentToolExecutionResult {
        val subjFilter = args.str("subject")?.trim()
        val period = args.str("period")?.lowercase() ?: "all"
        val rangeKind = when (period) {
            "today", "сегодня" -> RangeKind.TODAY
            "week", "неделя", "на этой неделе" -> RangeKind.WEEK
            "month", "месяц" -> RangeKind.MONTH
            "quarter", "четверть" -> RangeKind.QUARTER
            "trimester", "триместр" -> RangeKind.TRIMESTER
            "half", "полугодие" -> RangeKind.HALF
            "year", "год" -> RangeKind.YEAR
            else -> null
        }
        val scoped = if (rangeKind != null) {
            val span = data.ranges(rangeKind, today).current
            data.grades.during(span)
        } else {
            data.grades
        }
        val filtered = scoped
            .filter { subjFilter.isNullOrBlank() || matchesSubjectName(data, it.subjectId, subjFilter) }
            .sortedByDescending { it.epochDay }

        val mean = data.average(filtered)
        return AgentToolExecutionResult(
            "get_grades",
            buildJsonObject {
                put("ok", true)
                put("period", period)
                if (!subjFilter.isNullOrBlank()) put("subject", subjFilter)
                put("count", filtered.size)
                put("weightedEnabled", data.config.weighted)
                if (mean != null) put("average", formatMean(mean, data.config.decimals))
                put("grades", buildJsonArray {
                    filtered.take(40).forEach { g ->
                        add(buildJsonObject {
                            put("subject", subjectName(data, g.subjectId))
                            put("value", g.value)
                            put("weight", g.weight)
                            put("date", g.knownDate()?.toString() ?: "не указана")
                            if (g.comment.isNotBlank()) put("comment", g.comment)
                        })
                    }
                })
                if (filtered.isEmpty()) put("note", "Оценок за выбранный период не найдено.")
            }
        )
    }

    private fun execGetSubjectAverage(data: SchoolData, args: JsonObject): AgentToolExecutionResult {
        val query = args.str("subject")?.trim().orEmpty()
        if (query.isEmpty()) {
            return AgentToolExecutionResult("get_subject_average", errorJson("Укажите название предмета."))
        }
        val subject = findSubject(data, query)
            ?: return AgentToolExecutionResult("get_subject_average", errorJson("Предмет «$query» не найден в списке предметов пользователя."))
        val grades = data.grades.filter { it.subjectId == subject.id }.sortedBy { it.epochDay }
        val numericGrades = grades.filter { it.numericValue != null }
        val mean = average(grades, data.config.weighted)
        return AgentToolExecutionResult(
            "get_subject_average",
            buildJsonObject {
                put("ok", true)
                put("subject", subject.name)
                put("gradesCount", numericGrades.size)
                put("nonNumericCount", grades.size - numericGrades.size)
                put("weightedEnabled", data.config.weighted)
                if (mean != null) {
                    put("average", formatMean(mean, data.config.decimals))
                    put("averageNumeric", (mean * 1000.0).roundToInt() / 1000.0)
                    put("predictedFinalGrade", predictedGrade(mean, data.config.thresholds))
                    put("recentValues", buildJsonArray {
                        numericGrades.takeLast(8).forEach { add(JsonPrimitive(it.numericValue!!)) }
                    })
                } else {
                    put("note", "По предмету «${subject.name}» пока нет числовых оценок.")
                }
            }
        )
    }

    private fun execGetOverallAverage(data: SchoolData): AgentToolExecutionResult {
        val overall = data.average(data.grades)
        val totalNumeric = data.grades.count { it.numericValue != null }
        val perSubject = data.subjects.mapNotNull { subj ->
            val list = data.grades.filter { it.subjectId == subj.id }
            val numericCount = list.count { it.numericValue != null }
            val mean = average(list, data.config.weighted) ?: return@mapNotNull null
            Triple(subj.name, mean, numericCount)
        }.sortedByDescending { it.second }

        return AgentToolExecutionResult(
            "get_overall_average",
            buildJsonObject {
                put("ok", true)
                put("totalGrades", totalNumeric)
                put("weightedEnabled", data.config.weighted)
                put("subjectMeanEnabled", data.config.subjectMean)
                if (overall != null) {
                    put("overallAverage", formatMean(overall, data.config.decimals))
                    put("overallAverageNumeric", (overall * 1000.0).roundToInt() / 1000.0)
                } else {
                    put("note", "Оценок пока нет.")
                }
                put("subjectsByAverage", buildJsonArray {
                    perSubject.forEach { (name, mean, count) ->
                        add(buildJsonObject {
                            put("subject", name)
                            put("average", formatMean(mean, data.config.decimals))
                            put("averageNumeric", (mean * 1000.0).roundToInt() / 1000.0)
                            put("gradesCount", count)
                            put("predictedFinalGrade", predictedGrade(mean, data.config.thresholds))
                        })
                    }
                })
                if (perSubject.isNotEmpty()) {
                    put("bestSubject", perSubject.first().first)
                    put("weakestSubject", perSubject.last().first)
                }
            }
        )
    }

    private fun execCalculateGradePrediction(data: SchoolData, args: JsonObject): AgentToolExecutionResult {
        val query = args.str("subject")?.trim().orEmpty()
        val subject = if (query.isNotEmpty()) findSubject(data, query) else null
        if (query.isNotEmpty() && subject == null) {
            return AgentToolExecutionResult("calculate_grade_prediction", errorJson("Предмет «$query» не найден."))
        }
        val baseGrades = if (subject != null) data.grades.filter { it.subjectId == subject.id } else data.grades
        val hypotheticalValue = (args.int("hypothetical_grade") ?: 5).coerceIn(1, 5)
        val hypotheticalWeight = (args.dbl("hypothetical_weight") ?: 1.0).coerceIn(0.1, 10.0)
        val targetAvg = args.dbl("target_average")?.coerceIn(1.0, 5.0)

        val currentMean = average(baseGrades, data.config.weighted)
        val simulatedGrade = app.schoolflow.data.GradeEntity(
            subjectId = subject?.id ?: "general",
            value = hypotheticalValue,
            weight = hypotheticalWeight,
            typeId = "answer",
            epochDay = LocalDate.now().toEpochDay()
        )
        val newMean = average(baseGrades + simulatedGrade, data.config.weighted)

        return AgentToolExecutionResult(
            "calculate_grade_prediction",
            buildJsonObject {
                put("ok", true)
                put("scope", subject?.name ?: "Общий средний балл")
                put("existingGradesCount", baseGrades.count { it.numericValue != null })
                put("hypotheticalGrade", hypotheticalValue)
                put("hypotheticalWeight", hypotheticalWeight)
                if (currentMean != null) {
                    put("currentAverage", formatMean(currentMean, data.config.decimals))
                    put("currentAverageNumeric", (currentMean * 1000.0).roundToInt() / 1000.0)
                }
                if (newMean != null) {
                    put("newAverage", formatMean(newMean, data.config.decimals))
                    put("newAverageNumeric", (newMean * 1000.0).roundToInt() / 1000.0)
                    if (currentMean != null) {
                        val delta = ((newMean - currentMean) * 1000.0).roundToInt() / 1000.0
                        put("delta", delta)
                    }
                    put("predictedFinalAfterGrade", predictedGrade(newMean, data.config.thresholds))
                }
                if (targetAvg != null) {
                    val forecast = neededGrades(baseGrades, data.config.weighted, targetAvg, hypotheticalValue, hypotheticalWeight)
                    put("targetAverage", targetAvg)
                    when (forecast) {
                        Forecast.Reached -> put("neededStatus", "already_reached")
                        Forecast.Impossible -> put("neededStatus", "impossible_with_this_grade")
                        is Forecast.Needed -> {
                            put("neededStatus", "needed")
                            put("neededCount", forecast.count.toString())
                        }
                    }
                }
            }
        )
    }

    // ========================== WIDGET TOOLS ==========================

    private suspend fun execGetWidgetConfig(data: SchoolData, lib: WidgetLibrary, args: JsonObject): AgentToolExecutionResult {
        val migrated = lib.migrate(data.config)
        val installed = installedWidgetsProvider()
        val reqInstanceId = args.int("app_widget_id")
        val reqKind = parseWidgetKind(args.str("widget_kind"))
        val (resolvedKind, style) = WidgetConfigurationPlanner.resolveCurrentStyle(
            library = migrated,
            installed = installed,
            targetInstanceId = reqInstanceId,
            targetKind = reqKind
        )
        return AgentToolExecutionResult(
            "get_widget_configuration",
            buildJsonObject {
                put("ok", true)
                put("targetKind", resolvedKind.name)
                put("installedCount", installed.size)
                put("installedWidgets", buildJsonArray {
                    installed.forEach { w ->
                        add(buildJsonObject {
                            put("appWidgetId", w.appWidgetId)
                            put("kind", w.kind.name)
                            put("kindLabelRu", widgetKindLabelRu(w.kind))
                            put("widthDp", w.widthDp)
                            put("heightDp", w.heightDp)
                            put("hasCustomStyle", w.hasCustomInstanceStyle)
                        })
                    }
                })
                put("currentStyleSummary", WidgetAiCustomizer.describeCurrentStyle(style, resolvedKind))
                put("savedThemesCount", migrated.themes.size)
                put("hasPreviousBackupToRestore", previousWidgetSnapshotProvider() != null)
            }
        )
    }

    private fun execGetAvailableWidgetSettings(): AgentToolExecutionResult {
        return AgentToolExecutionResult(
            "get_available_widget_settings",
            buildJsonObject {
                put("ok", true)
                put("presets", buildJsonArray { WidgetPreset.entries.filter { it != WidgetPreset.CUSTOM }.forEach { add(JsonPrimitive(it.name)) } })
                put("templates", buildJsonArray { WidgetTemplate.entries.filter { it != WidgetTemplate.CUSTOM }.forEach { add(JsonPrimitive(it.name)) } })
                put("progressModes", buildJsonArray { ProgressMode.entries.forEach { add(JsonPrimitive(it.name)) } })
                put("timerFormats", buildJsonArray { TimerFormat.entries.forEach { add(JsonPrimitive(it.name)) } })
                put("glowPresets", buildJsonArray { GlowPreset.entries.filter { it != GlowPreset.CUSTOM }.forEach { add(JsonPrimitive(it.name)) } })
                put("widgetKinds", buildJsonArray { WidgetKind.entries.forEach { add(JsonPrimitive(it.name)) } })
                put("compositionSchema", app.schoolflow.widget.WidgetCompositionPatch.schema)
                put("patchSchemaHint", "Передавайте JSON с нужными полями: summary, preset, template, layout, density (COMPACT|BALANCED|SPACIOUS), backgroundOpacity (0..100), overallOpacity (25..100), cornerRadius (0..48), innerRadius (0..24), border (0..4), paddingHorizontal (4..20), paddingVertical (4..18), gap (1..10), accentColor/backgroundColor/cardColor/borderColor/primaryTextColor/secondaryTextColor/timerColor/progressColor (#RRGGBB), subjectTextSize (12..30), nextTextSize (11..22), timerTextSize (14..32), timeTextSize (10..18), scale (75..125), font, progressMode, progressHeight (2..16), timerFormat, showCurrentLesson, showNextLesson, showRemainingTime, showProgress, showRoom, showIcon, showHeader, showDate, showTime, showLessonNumber, showTable, rows (2..16), iconSize (14..32), iconRadius (0..21), iconMono, glowEnabled, glowPreset, glowColor, widgetKind, applyToAll.")
            }
        )
    }

    private suspend fun execProposeWidgetConfig(data: SchoolData, lib: WidgetLibrary, args: JsonObject): AgentToolExecutionResult {
        val patchJson = args.str("patch_json")?.trim().orEmpty()
        if (patchJson.isEmpty()) {
            return AgentToolExecutionResult("update_widget_configuration", errorJson("Передайте JSON-объект параметров в поле patch_json."))
        }
        val migrated = lib.migrate(data.config)
        val installed = installedWidgetsProvider()
        val reqInstanceId = args.int("app_widget_id")
        val explicitKind = parseWidgetKind(args.str("target_kind"))
        val (previewKind, base) = WidgetConfigurationPlanner.resolveCurrentStyle(
            library = migrated,
            installed = installed,
            targetInstanceId = reqInstanceId,
            targetKind = explicitKind
        )
        val userHint = args.str("description_hint").orEmpty()
        val batchRequested = args.bool("apply_to_all") == true
        val parsed = WidgetAiCustomizer.applyValidatedPatch(base, patchJson, userHint, previewKind,
            keepMatchingChanges = batchRequested || explicitKind == null && reqInstanceId == null && installed.size > 1)
        return parsed.fold(
            onSuccess = { proposal ->
                if (proposal.patches.isEmpty()) return AgentToolExecutionResult(
                    "update_widget_configuration",
                    buildJsonObject {
                        put("ok", true)
                        put("message", proposal.summary)
                        put("changed", false)
                    }
                )
                val effectiveExplicitKind = explicitKind ?: proposal.requestedKind
                val applyAll = batchRequested || proposal.applyToAllRequested
                val title = when {
                    applyAll -> "Оформление всех виджетов"
                    reqInstanceId != null -> "Оформление виджета #$reqInstanceId (${widgetKindLabelRu(previewKind)})"
                    effectiveExplicitKind != null -> "Оформление виджета (${widgetKindLabelRu(effectiveExplicitKind)})"
                    installed.size > 1 -> "Оформление всех установленных виджетов (${installed.size})"
                    installed.size == 1 -> "Оформление виджета (${widgetKindLabelRu(installed.first().kind)} #${installed.first().appWidgetId})"
                    else -> "Оформление виджета (${widgetKindLabelRu(previewKind)})"
                }
                val staged = PendingAgentAction.WidgetChange(
                    title = title,
                    summary = proposal.summary,
                    details = proposal.changes,
                    targetKind = effectiveExplicitKind ?: previewKind,
                    explicitTargetKind = effectiveExplicitKind,
                    targetInstanceId = reqInstanceId,
                    applyToAll = applyAll,
                    proposedStyle = proposal.style,
                    proposal = proposal,
                    userPromptHint = userHint
                )
                AgentToolExecutionResult("update_widget_configuration", confirmationJson(staged), staged)
            },
            onFailure = { err ->
                AgentToolExecutionResult("update_widget_configuration", errorJson("Конфигурация виджета не прошла валидацию: ${err.message}"))
            }
        )
    }

    private suspend fun execRestoreWidgetConfig(): AgentToolExecutionResult {
        val prev = previousWidgetSnapshotProvider()
            ?: return AgentToolExecutionResult("restore_widget_configuration", errorJson("Сохранённой предыдущей конфигурации виджетов для отката пока нет."))
        val staged = PendingAgentAction.RestoreWidget(targetLibrary = prev)
        return AgentToolExecutionResult("restore_widget_configuration", confirmationJson(staged), staged)
    }

    // ========================== HELPERS ==========================

    private fun lessonJson(data: SchoolData, row: TimedLesson, now: ZonedDateTime?): JsonObject = buildJsonObject {
        put("position", row.lesson.position)
        put("subject", subjectName(data, row.lesson.subjectId))
        put("start", minuteText(row.start))
        put("end", minuteText(row.end))
        put("durationMinutes", row.duration)
        val cleanRoom = app.schoolflow.domain.RoomFormat.sanitizeRoom(row.lesson.room)
        if (cleanRoom.isNotBlank()) put("room", cleanRoom)
        if (row.lesson.teacher.isNotBlank()) put("teacher", row.lesson.teacher)
        row.breakAfter?.let { br ->
            put("breakAfterMinutes", br.duration)
        }
    }

    private fun homeworkJson(data: SchoolData, h: HomeworkEntity, today: LocalDate): JsonObject = buildJsonObject {
        put("id", h.id)
        put("subject", subjectName(data, h.subjectId))
        put("title", h.displayTitle)
        if (h.displayDescription.isNotBlank()) put("description", h.displayDescription)
        if (h.notes.isNotBlank()) put("notes", h.notes)
        put("dueDate", LocalDate.ofEpochDay(h.dueDay).toString())
        put("done", h.done)
        put("overdue", !h.done && h.dueDay < today.toEpochDay())
    }

    private fun locateHomework(
        data: SchoolData,
        taskId: String?,
        subjectQuery: String?,
        titleQuery: String?,
        preferPending: Boolean = true
    ): HomeworkEntity? {
        val active = data.homework.filter { !it.archived }
        if (!taskId.isNullOrBlank()) {
            active.firstOrNull { it.id == taskId }?.let { return it }
        }
        val candidates = active.filter { h ->
            val subjOk = subjectQuery.isNullOrBlank() || matchesSubjectName(data, h.subjectId, subjectQuery)
            val titleOk = titleQuery.isNullOrBlank() ||
                h.displayTitle.contains(titleQuery, ignoreCase = true) ||
                h.text.contains(titleQuery, ignoreCase = true)
            subjOk && titleOk
        }
        return if (preferPending) {
            candidates.sortedWith(compareBy<HomeworkEntity> { it.done }.thenBy { it.dueDay }).firstOrNull()
        } else {
            candidates.sortedByDescending { it.updatedAt }.firstOrNull()
        }
    }

    private fun findSubject(data: SchoolData, query: String): SubjectEntity? {
        val norm = query.trim().lowercase()
        if (norm.isEmpty()) return null
        // 1. Exact or catalog match
        SubjectCatalog.existing(data.subjects, query)?.let { return it }
        // 2. Substring match on existing subjects
        return data.subjects.firstOrNull {
            it.name.lowercase() == norm ||
                it.name.lowercase().contains(norm) ||
                norm.contains(it.name.lowercase())
        }
    }

    private fun matchesSubjectName(data: SchoolData, subjectId: String, query: String): Boolean {
        val found = findSubject(data, query)
        if (found != null) return found.id == subjectId
        val name = data.subject(subjectId)?.name.orEmpty().lowercase()
        val q = query.trim().lowercase()
        return name.contains(q) || q.contains(name)
    }

    private fun subjectName(data: SchoolData, subjectId: String): String =
        data.subject(subjectId)?.name ?: "Предмет"

    private fun formatMean(value: Double, decimals: Int): String =
        String.format(Locale.US, "%.${decimals.coerceIn(0, 3)}f", value)

    private fun confirmationJson(staged: PendingAgentAction): JsonObject = buildJsonObject {
        put("ok", true)
        put("status", "confirmation_required")
        put("proposalId", staged.id)
        put("title", staged.title)
        put("summary", staged.summary)
        put("note", "Изменение подготовлено и ожидает подтверждения пользователя через карточку в чате. НЕ сообщай, что оно уже применено — попроси пользователя нажать кнопку подтверждения.")
    }

    private fun errorJson(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
    }

    companion object {
        fun resolveDateArg(day: String?, weekday: Int?, today: LocalDate): LocalDate {
            if (weekday != null && weekday in 1..7) {
                return nextOrSameWeekday(today, weekday)
            }
            val raw = day?.trim()?.lowercase()?.replace('ё', 'е').orEmpty()
            if (raw.isEmpty() || raw in setOf("today", "сегодня")) return today
            if (raw in setOf("tomorrow", "завтра")) return today.plusDays(1)
            if (raw in setOf("yesterday", "вчера")) return today.minusDays(1)
            if (raw in setOf("day_after_tomorrow", "послезавтра")) return today.plusDays(2)
            runCatching { LocalDate.parse(raw) }.getOrNull()?.let { return it }
            resolveWeekdayNumber(raw, null)?.let { wd -> return nextOrSameWeekday(today, wd) }
            return today
        }

        fun resolveWeekdayNumber(day: String?, weekday: Int?): Int? {
            if (weekday != null && weekday in 1..7) return weekday
            val raw = day?.trim()?.lowercase()?.replace('ё', 'е').orEmpty()
            return when {
                raw.startsWith("пон") || raw == "пн" || raw.startsWith("mon") -> 1
                raw.startsWith("вто") || raw == "вт" || raw.startsWith("tue") -> 2
                raw.startsWith("сре") || raw == "ср" || raw.startsWith("wed") -> 3
                raw.startsWith("чет") || raw == "чт" || raw.startsWith("thu") -> 4
                raw.startsWith("пят") || raw == "пт" || raw.startsWith("fri") -> 5
                raw.startsWith("суб") || raw == "сб" || raw.startsWith("sat") -> 6
                raw.startsWith("вос") || raw == "вс" || raw.startsWith("sun") -> 7
                else -> raw.toIntOrNull()?.takeIf { it in 1..7 }
            }
        }

        private fun nextOrSameWeekday(today: LocalDate, targetWeekday: Int): LocalDate {
            val diff = (targetWeekday - today.dayOfWeek.value + 7) % 7
            return today.plusDays(diff.toLong())
        }

        fun weekdayNameRu(weekday: Int): String = when (weekday) {
            1 -> "Понедельник"
            2 -> "Вторник"
            3 -> "Среда"
            4 -> "Четверг"
            5 -> "Пятница"
            6 -> "Суббота"
            7 -> "Воскресенье"
            else -> DayOfWeek.MONDAY.name
        }

        private fun phaseLabelRu(phase: Phase): String = when (phase) {
            Phase.BEFORE -> "До начала уроков"
            Phase.LESSON -> "Идёт урок"
            Phase.BREAK -> "Идёт перемена"
            Phase.WAITING -> "Ожидание следующего урока"
            Phase.AFTER -> "Учебный день завершён"
            Phase.FREE -> "Выходной / нет уроков"
        }

        private fun parseWidgetKind(raw: String?): WidgetKind? =
            raw?.trim()?.let { r -> WidgetKind.entries.firstOrNull { it.name.equals(r, ignoreCase = true) } }

        private fun widgetKindLabelRu(kind: WidgetKind): String = when (kind) {
            WidgetKind.SMALL -> "Малый 2×2"
            WidgetKind.STRIP -> "Полоса 4×1"
            WidgetKind.WIDE -> "Широкий 4×2"
            WidgetKind.DAY -> "Расписание дня 4×4"
            WidgetKind.GRADES -> "Оценки 4×1"
        }

        private fun JsonObject.str(key: String): String? =
            (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.roundToInt() }

        private fun JsonObject.dbl(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull

        private fun JsonObject.bool(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull

        private fun decl(
            name: String,
            description: String,
            properties: Map<String, Pair<String, String>> = emptyMap(),
            required: List<String> = emptyList()
        ): JsonObject = buildJsonObject {
            put("name", name)
            put("description", description)
            if (properties.isNotEmpty()) {
                put("parameters", buildJsonObject {
                    put("type", "OBJECT")
                    put("properties", buildJsonObject {
                        properties.forEach { (propName, spec) ->
                            put(propName, buildJsonObject {
                                put("type", spec.first)
                                put("description", spec.second)
                            })
                        }
                    })
                    if (required.isNotEmpty()) {
                        put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
                    }
                })
            }
        }

        /**
         * Official Gemini `v1beta` `tools` array with all 20 validated Function Calling declarations.
         */
        val GEMINI_TOOLS_ARRAY: JsonArray = buildJsonArray {
            add(buildJsonObject {
                put("functionDeclarations", buildJsonArray {
                    // Schedule Tools
                    add(decl("get_current_lesson", "Возвращает текущий статус учебного дня, идущий сейчас урок (или перемену), оставшееся время и следующий урок с учётом локального времени пользователя."))
                    add(decl("get_next_lesson", "Возвращает следующий урок, урок после следующего и время до начала, а если учебный день окончен — первый урок следующего учебного дня."))
                    add(decl(
                        "get_schedule",
                        "Возвращает расписание уроков на конкретный день или всю учебную неделю (включая подсчёт уроков по дням для ответа, в какой день меньше всего уроков и во сколько заканчиваются уроки).",
                        properties = mapOf(
                            "day" to ("STRING" to "День: 'today', 'tomorrow', 'yesterday', название дня недели ('пятница', 'понедельник') или дата YYYY-MM-DD."),
                            "weekday" to ("INTEGER" to "Номер дня недели: 1 (Пн) .. 7 (Вс)."),
                            "include_full_week" to ("BOOLEAN" to "true — вернуть расписание на всю неделю и статистику загруженности дней.")
                        )
                    ))
                    add(decl(
                        "get_breaks",
                        "Возвращает все перемены дня, их длительность и выделяет большую (самую длинную) перемену и время до её начала.",
                        properties = mapOf(
                            "day" to ("STRING" to "День: 'today', 'tomorrow', день недели или дата YYYY-MM-DD."),
                            "weekday" to ("INTEGER" to "Номер дня недели 1..7.")
                        )
                    ))
                    add(decl("get_lesson_remaining_time", "Возвращает точное время, оставшееся до конца текущего урока/перемены и до конца учебного дня."))
                    add(decl("get_subjects", "Возвращает список предметов пользователя, число уроков в неделю, оценок и активных ДЗ."))
                    add(decl(
                        "update_schedule",
                        "Подготавливает изменение расписания (всегда требует подтверждения пользователя!). Поддерживает: swap_lessons, add_lesson, remove_lesson, shift_day_start, update_lesson_time, update_lesson_room.",
                        properties = mapOf(
                            "action" to ("STRING" to "Действие: swap_lessons, add_lesson, remove_lesson, shift_day_start, update_lesson_time, update_lesson_room."),
                            "day" to ("STRING" to "День недели (например, 'понедельник', 'пятница')."),
                            "weekday" to ("INTEGER" to "Номер дня недели 1..7."),
                            "subject" to ("STRING" to "Название предмета (для add_lesson/remove_lesson/update_lesson_room)."),
                            "subject_a" to ("STRING" to "Первый предмет (для swap_lessons)."),
                            "subject_b" to ("STRING" to "Второй предмет (для swap_lessons)."),
                            "position" to ("INTEGER" to "Номер урока 1..24 (для remove_lesson/update_lesson_time/update_lesson_room)."),
                            "position_a" to ("INTEGER" to "Номер первого урока (для swap_lessons)."),
                            "position_b" to ("INTEGER" to "Номер второго урока (для swap_lessons)."),
                            "start_time" to ("STRING" to "Время начала в формате ЧЧ:ММ."),
                            "end_time" to ("STRING" to "Время окончания в формате ЧЧ:ММ."),
                            "duration_minutes" to ("INTEGER" to "Длительность урока в минутах (по умолчанию 45)."),
                            "room" to ("STRING" to "Кабинет, корпус или помещение (например: '204А', 'корп. 2, 105', 'Спортзал', 'Лаборатория').")
                        ),
                        required = listOf("action")
                    ))

                    // Homework Tools
                    add(decl(
                        "get_homework",
                        "Возвращает домашние задания пользователя с фильтрацией по предмету, дате и статусу выполнения.",
                        properties = mapOf(
                            "subject" to ("STRING" to "Фильтр по предмету (опционально)."),
                            "day" to ("STRING" to "Фильтр по дате сдачи: 'today', 'tomorrow', день недели или YYYY-MM-DD."),
                            "include_completed" to ("BOOLEAN" to "Включать ли выполненные задания (по умолчанию true).")
                        )
                    ))
                    add(decl(
                        "get_pending_homework",
                        "Возвращает все невыполненные (активные и просроченные) домашние задания.",
                        properties = mapOf(
                            "subject" to ("STRING" to "Фильтр по предмету (опционально).")
                        )
                    ))
                    add(decl(
                        "add_homework",
                        "Подготавливает добавление нового домашнего задания (требует подтверждения пользователя).",
                        properties = mapOf(
                            "subject" to ("STRING" to "Название предмета."),
                            "title" to ("STRING" to "Текст домашнего задания."),
                            "due_date" to ("STRING" to "Срок сдачи: 'tomorrow', день недели или YYYY-MM-DD (по умолчанию завтра)."),
                            "notes" to ("STRING" to "Дополнительные заметки (опционально)."),
                        ),
                        required = listOf("subject", "title")
                    ))
                    add(decl(
                        "update_homework",
                        "Подготавливает изменение существующего домашнего задания (требует подтверждения пользователя).",
                        properties = mapOf(
                            "task_id" to ("STRING" to "ID задания, если известен."),
                            "subject" to ("STRING" to "Предмет для поиска задания."),
                            "title_query" to ("STRING" to "Фрагмент названия для поиска задания."),
                            "new_title" to ("STRING" to "Новый текст задания."),
                            "new_due_date" to ("STRING" to "Новый срок сдачи."),
                            "new_notes" to ("STRING" to "Новые заметки.")
                        )
                    ))
                    add(decl(
                        "complete_homework",
                        "Подготавливает отметку домашнего задания как выполненного (или возврат в работу); требует подтверждения пользователя.",
                        properties = mapOf(
                            "task_id" to ("STRING" to "ID задания, если известен."),
                            "subject" to ("STRING" to "Предмет задания."),
                            "title_query" to ("STRING" to "Фрагмент текста задания."),
                            "completed" to ("BOOLEAN" to "true — отметить выполненным (по умолчанию true), false — вернуть в работу.")
                        )
                    ))

                    // Grades Tools
                    add(decl(
                        "get_grades",
                        "Возвращает фактические оценки пользователя за период (today, week, month, quarter, half, year, all) и/или по предмету.",
                        properties = mapOf(
                            "subject" to ("STRING" to "Предмет (опционально)."),
                            "period" to ("STRING" to "Период: today, week, month, quarter, half, year, all.")
                        )
                    ))
                    add(decl(
                        "get_subject_average",
                        "Детерминированно рассчитывает средний балл и прогнозируемую итоговую оценку по конкретному предмету.",
                        properties = mapOf(
                            "subject" to ("STRING" to "Название предмета.")
                        ),
                        required = listOf("subject")
                    ))
                    add(decl("get_overall_average", "Детерминированно рассчитывает общий средний балл и рейтинг всех предметов от лучшего к самому слабому."))
                    add(decl(
                        "calculate_grade_prediction",
                        "Детерминированно рассчитывает, как изменится средний балл после получения заданной оценки (например, 5), и сколько оценок нужно до целевого балла.",
                        properties = mapOf(
                            "subject" to ("STRING" to "Предмет (если не указан — расчёт по всем оценкам)."),
                            "hypothetical_grade" to ("INTEGER" to "Предполагаемая оценка 1..5 (по умолчанию 5)."),
                            "hypothetical_weight" to ("NUMBER" to "Вес оценки (по умолчанию 1.0)."),
                            "target_average" to ("NUMBER" to "Целевой средний балл 1.0..5.0 (опционально).")
                        )
                    ))

                    // Widget Tools
                    add(decl(
                        "get_widget_configuration",
                        "Возвращает список реально установленных Android-виджетов рабочего стола (appWidgetId, тип, размер) и текущие настройки их оформления.",
                        properties = mapOf(
                            "app_widget_id" to ("INTEGER" to "ID конкретного установленного виджета (опционально)."),
                            "widget_kind" to ("STRING" to "Тип виджета: SMALL, STRIP, WIDE, DAY, GRADES (опционально).")
                        )
                    ))
                    add(decl("get_available_widget_settings", "Возвращает список доступных пресетов (AMOLED, LIQUID_GLASS и др.), плотности, форматов таймера, прогресс-бара и параметров JSON-патча виджетов."))
                    add(decl(
                        "preview_widget_configuration",
                        "Формирует и валидирует новую конфигурацию виджета (Liquid Glass, AMOLED, цвета, таймер, размеры, отступы, элементы) и показывает живой предпросмотр пользователю в чате для подтверждения.",
                        properties = mapOf(
                            "patch_json" to ("STRING" to "Строка валидного JSON-патча виджета (summary, preset, density, backgroundOpacity, cornerRadius, border, accentColor, timerColor, timerTextSize, progressMode, showNextLesson, showProgress, showRoom, applyToAll и др.)."),
                            "app_widget_id" to ("INTEGER" to "ID конкретного установленного виджета (если нужно изменить один конкретный экземпляр)."),
                            "target_kind" to ("STRING" to "Тип виджета: SMALL, STRIP, WIDE, DAY, GRADES (если не указан — применяется к установленному виджету пользователя)."),
                            "apply_to_all" to ("BOOLEAN" to "true — применить единый стиль ко всем виджетам."),
                            "description_hint" to ("STRING" to "Краткое описание запроса пользователя (например, 'Liquid Glass').")
                        ),
                        required = listOf("patch_json")
                    ))
                    add(decl(
                        "update_widget_configuration",
                        "Подготавливает обновление стиля реальных Android-виджетов через валидируемый JSON-патч с предпросмотром и обязательным подтверждением пользователя.",
                        properties = mapOf(
                            "patch_json" to ("STRING" to "Строка валидного JSON-патча виджета."),
                            "app_widget_id" to ("INTEGER" to "ID конкретного установленного виджета (опционально)."),
                            "target_kind" to ("STRING" to "Тип виджета: SMALL, STRIP, WIDE, DAY, GRADES (опционально)."),
                            "apply_to_all" to ("BOOLEAN" to "true — применить единый стиль ко всем виджетам."),
                            "description_hint" to ("STRING" to "Краткое описание стиля.")
                        ),
                        required = listOf("patch_json")
                    ))
                    add(decl("restore_widget_configuration", "Подготавливает восстановление предыдущей конфигурации виджетов до последнего изменения (требует подтверждения)."))
                })
            })
        }
    }
}

@Singleton
class SchoolAgentTools @Inject constructor(
    private val repository: SchoolRepository,
    private val widgetEngine: WidgetConfigurationEngine,
    private val backgroundUpdates: BackgroundUpdates
) {
    private val engine = SchoolAgentToolEngine(
        dataProvider = { repository.displaySnapshot() },
        widgetLibraryProvider = { widgetEngine.currentLibrary() },
        previousWidgetSnapshotProvider = { if (widgetEngine.hasBackup()) widgetEngine.currentLibrary() else null },
        installedWidgetsProvider = { widgetEngine.installedWidgets() }
    )

    internal suspend fun execute(call: AgentToolCall): AgentToolExecutionResult = engine.execute(call)

    internal suspend fun hasPreviousWidgetBackup(): Boolean = widgetEngine.hasBackup()

    /**
     * Commits a user-confirmed [PendingAgentAction] into live Room DB or [WidgetConfigurationEngine]
     * and refreshes real Android desktop AppWidgets & reminders immediately.
     */
    internal suspend fun applyConfirmedAction(
        action: PendingAgentAction,
        onStage: (String) -> Unit = {}
    ): Result<String> = runCatching {
        when (action) {
            is PendingAgentAction.ScheduleChange -> {
                onStage("Сохраняю изменения расписания…")
                repository.edit(action.transform)
                onStage("Обновляю расписание и виджеты…")
                backgroundUpdates.refresh(force = true)
                "Готово! Расписание обновлено: ${action.summary}"
            }
            is PendingAgentAction.HomeworkChange -> {
                onStage("Сохраняю изменения домашних заданий…")
                repository.edit(action.transform)
                onStage("Обновляю напоминания и виджеты…")
                backgroundUpdates.refresh(force = true)
                "Готово! ${action.summary}"
            }
            is PendingAgentAction.WidgetChange -> {
                val res = widgetEngine.applyAiProposal(
                    proposal = action.proposal,
                    userPromptHint = action.userPromptHint,
                    targetInstanceId = action.targetInstanceId,
                    targetKind = action.explicitTargetKind,
                    applyToAll = action.applyToAll,
                    onStage = onStage
                )
                if (!res.success) error(res.message)
                res.message
            }
            is PendingAgentAction.RestoreWidget -> {
                val res = widgetEngine.restorePrevious(onStage)
                if (!res.success) error(res.message)
                res.message
            }
        }
    }

    internal suspend fun restorePreviousWidgets(onStage: (String) -> Unit = {}): Result<String> = runCatching {
        val res = widgetEngine.restorePrevious(onStage)
        if (!res.success) error(res.message)
        res.message
    }
}
