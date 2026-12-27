package app.schoolflow.domain

import app.schoolflow.data.LegacySchoolData
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.upgrade
import app.schoolflow.widget.WidgetLibrary
import app.schoolflow.widget.WidgetStyleFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate

enum class Issue { FORMAT, VERSION, SIZE, RELATION, TIMES, MISSING_TIME, DATE, NAME, VALUE }
class InvalidData(val issue: Issue) : IllegalArgumentException(issue.name)

private fun ensure(valid: Boolean, issue: Issue) {
    if (!valid) throw InvalidData(issue)
}

private val dateRange = app.schoolflow.data.schoolDateRange
private fun key(id: String) = id.isNotBlank() && id.length <= 120
private fun overlaps(intervals: List<Pair<Long, Long>>, inclusive: Boolean) =
    intervals.sortedBy { it.first }.zipWithNext().any { (x, y) ->
        if (inclusive) x.second >= y.first else x.second > y.first
    }

fun SchoolData.validate(): SchoolData {
    fun <T> unique(rows: List<T>, id: (T) -> Any) {
        ensure(rows.size == rows.distinctBy(id).size, Issue.RELATION)
    }
    fun names(rows: List<String>) {
        ensure(rows.all { it.isNotBlank() && it.length <= 200 }, Issue.NAME)
        ensure(rows.map { it.trim().lowercase(java.util.Locale.ROOT) }.distinct().size == rows.size, Issue.NAME)
    }
    fun interval(start: Long, end: Long) = start in dateRange && end in dateRange && start <= end
    fun time(start: Int, end: Int) = start in 0..1439 && end in 1..1440 && start < end
    fun validBreak(start: Int?, end: Int?) = when {
        start == null && end == null -> true
        start == null || end == null -> false
        else -> time(start, end)
    }
    val ids = listOf(subjects.map { it.id }, overrides.map { it.id }, lessons.map { it.id },
        gradeTypes.map { it.id }, grades.map { it.id }, years.map { it.id }, periods.map { it.id },
        holidays.map { it.id }, homework.map { it.id })
    ids.forEach { ensure(it.all(::key) && it.toSet().size == it.size, Issue.RELATION) }
    names(subjects.map { it.name })
    names(gradeTypes.map { it.name })
    ensure(subjects.all { it.color in SubjectCatalog.palette.indices && it.icon in SubjectCatalog.icons }, Issue.VALUE)
    val subjectIds = subjects.map { it.id }.toSet()
    val typeIds = gradeTypes.map { it.id }.toSet()
    ensure(app.schoolflow.data.standardTypes.all { standard ->
        gradeTypes.any { it.id == standard.id && it.standard && it.name == standard.name }
    } && gradeTypes.filter { it.standard }.all { row -> app.schoolflow.data.standardTypes.any { it.id == row.id } }, Issue.RELATION)
    val overrideIds = overrides.map { it.id }.toSet()
    val lessonIds = lessons.associateBy { it.id }
    val yearsById = years.associateBy { it.id }
    unique(overrides) { it.epochDay }
    ensure(overrides.all { it.epochDay in dateRange }, Issue.DATE)
    ensure(lessons.all {
        it.subjectId in subjectIds && (it.overrideId == null || it.overrideId in overrideIds) &&
            it.weekday in 1..7 && it.position in 1..MAX_LESSONS
    }, Issue.RELATION)
    ensure(lessons.all {
        it.startMinute != null && it.endMinute != null && time(it.startMinute, it.endMinute)
    }, Issue.MISSING_TIME)
    ensure(lessons.all { validBreak(it.breakStartMinute, it.breakEndMinute) }, Issue.TIMES)
    fun verifyRows(rows: List<app.schoolflow.data.LessonEntity>) {
        unique(rows) { it.position }
        val resolved = resolve(rows)
        ensure(resolved.size == rows.size, Issue.MISSING_TIME)
        val ordered = resolved.sortedBy { it.lesson.position }
        ensure(ordered.lastOrNull()?.lesson?.breakStartMinute == null && ordered.zipWithNext().all { (a, b) ->
            val gap = a.breakAfter
            a.end <= b.start && (gap == null || gap.start >= a.end && gap.end <= b.start)
        }, Issue.TIMES)
    }
    lessons.filter { it.overrideId == null }.groupBy { it.weekday }.values.forEach(::verifyRows)
    val exceptions = lessons.filter { it.overrideId != null }.groupBy { it.overrideId }
    overrides.filterNot { it.dayOff }.forEach {
        verifyRows(exceptions[it.id].orEmpty())
    }
    ensure(grades.all {
        it.subjectId in subjectIds && it.typeId in typeIds &&
            (it.lessonId == null || lessonIds[it.lessonId]?.subjectId == it.subjectId)
    }, Issue.RELATION)
    ensure(grades.all { (it.numericValue != null || (it.value == 0 && !it.textValue.isNullOrBlank())) && it.weight.isFinite() && it.weight > 0 &&
        (it.epochDay == app.schoolflow.data.UNKNOWN_GRADE_EPOCH_DAY || it.epochDay in dateRange) &&
        it.updatedAt >= it.createdAt }, Issue.VALUE)
    ensure(homework.all { it.subjectId in subjectIds }, Issue.RELATION)
    ensure(homework.all { (it.text.isNotBlank() || it.title.isNotBlank()) && it.dueDay in dateRange }, Issue.VALUE)
    ensure(years.all { interval(it.startDay, it.endDay) }, Issue.DATE)
    ensure(!overlaps(years.map { it.startDay to it.endDay }, true), Issue.DATE)
    ensure(periods.all {
        val year = yearsById[it.yearId]
        year != null && interval(it.startDay, it.endDay) && it.startDay >= year.startDay &&
            it.endDay <= year.endDay && it.name.isNotBlank()
    }, Issue.DATE)
    ensure(periods.groupBy { it.yearId to it.kind }.values.none { group ->
        overlaps(group.map { it.startDay to it.endDay }, true)
    }, Issue.DATE)
    ensure(holidays.all { interval(it.startDay, it.endDay) && it.name.isNotBlank() }, Issue.DATE)
    ensure(config.scheduleArchive.all { entry ->
        entry.lesson.weekday in 1..7 && (entry.epochDay == null || entry.epochDay in dateRange)
    }, Issue.DATE)
    ensure(config.studyDays.all { it in 1..7 } && config.decimals in 0..3 && config.accent in 0..3 &&
        config.glass in 0..100 && config.hapticIntensity in 0..100 && config.widgetOpacity in 25..100 && config.lessonNotice in 0..60 &&
        config.breakNotice in 0..60 && config.thresholds.size == 4 &&
        config.thresholds.all { it.isFinite() && it > 1 && it <= 5 } &&
        config.thresholds.zipWithNext().all { (a, b) -> a < b }, Issue.VALUE)
    return this
}

@Serializable
internal data class BackupBundle(val data: SchoolData, val widgets: WidgetLibrary? = null)

@Serializable
private data class Backup(val version: Int, val data: SchoolData)

@Serializable
private data class FullBackup(val version: Int, val data: SchoolData, val widgets: WidgetLibrary? = null)

@Serializable
private data class LegacyBackup(val version: Int, val data: LegacySchoolData)

object BackupFormat {
    const val MAX_BYTES = 16 * 1024 * 1024
    const val VERSION = 5
    val json = Json { encodeDefaults = true; prettyPrint = true }
    internal val tolerant = Json { encodeDefaults = true; prettyPrint = true; ignoreUnknownKeys = true }

    fun encode(data: SchoolData): String = json.encodeToString(Backup(VERSION, data))

    internal fun encode(data: SchoolData, widgets: WidgetLibrary?): String =
        if (widgets == null) encode(data)
        else json.encodeToString(FullBackup(VERSION, data, WidgetStyleFormat.sanitize(widgets)))

    fun decode(source: String): SchoolData = decodeBundle(source).data

    internal fun decodeBundle(source: String): BackupBundle {
        ensure(source.toByteArray(Charsets.UTF_8).size <= MAX_BYTES, Issue.SIZE)
        val root = try {
            tolerant.parseToJsonElement(source) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw InvalidData(Issue.FORMAT)
        val version = root["version"]?.jsonPrimitive?.intOrNull ?: throw InvalidData(Issue.FORMAT)
        ensure(version in 1..VERSION, Issue.VERSION)
        return try {
            if (version < 4) {
                val legacy = tolerant.decodeFromJsonElement<LegacyBackup>(root)
                ensure(legacy.version == version, Issue.VERSION)
                BackupBundle(legacy.data.upgrade().validate())
            } else {
                val restored = tolerant.decodeFromJsonElement<FullBackup>(root)
                val data = if (version == 4) restored.data.copy(subjects = restored.data.subjects.map(SubjectCatalog::upgradeLegacy))
                else restored.data
                val widgets = if (version >= 5) restored.widgets?.let { WidgetStyleFormat.sanitize(it) } else null
                BackupBundle(data.validate(), widgets)
            }
        } catch (e: InvalidData) {
            throw e
        } catch (_: IllegalArgumentException) {
            throw InvalidData(Issue.FORMAT)
        }
    }
}
