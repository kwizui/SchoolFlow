package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.*
import app.schoolflow.widget.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class BackupTest {
    private val subject = SubjectEntity("history", "История", 4, "clock")
    private val today = LocalDate.of(2026, 12, 3).toEpochDay()
    private val lesson = LessonEntity("lesson", subject.id, 4, 1, startMinute = 480, endMinute = 525)
    private val data = SchoolData(subjects = listOf(subject), lessons = listOf(lesson), grades = listOf(
        GradeEntity("grade", subject.id, 5, 2.5, "exam", today, "Тема «Россия»", lesson.id, 11, 15)
    ), homework = listOf(HomeworkEntity("work", subject.id, "Страница 7", today, done = true)),
        config = AppConfig(weighted = true, theme = ThemeMode.GRAPHITE))

    @Test fun roundTripPreservesRelationsAndSettings() {
        assertEquals(data, BackupFormat.decode(BackupFormat.encode(data)))
        val restored = BackupFormat.decode(BackupFormat.encode(data))
        assertEquals(5.0, restored.average(restored.grades)!!, .001)
        assertEquals(SchoolData(), BackupFormat.decode(BackupFormat.encode(SchoolData())))
    }

    @Test fun backupsWithoutSessionKindDefaultToLessonsAndNewBackupsKeepPairs() {
        val legacy = BackupFormat.encode(data).replace("\"version\": 5", "\"version\": 2")
            .replace(Regex(",\\s*\"sessionKind\": \"LESSONS\""), "")
        assertEquals(data.copy(subjects = listOf(SubjectCatalog.upgradeLegacy(subject))), BackupFormat.decode(legacy))
        val pairs = data.copy(config = data.config.copy(sessionKind = SessionKind.PAIRS))
        assertEquals(pairs, BackupFormat.decode(BackupFormat.encode(pairs)))
    }

    @Test fun corruptUnsupportedAndDanglingReferencesAreRejected() {
        assertEquals(Issue.FORMAT, assertThrows(InvalidData::class.java) { BackupFormat.decode("{") }.issue)
        assertEquals(Issue.VERSION, assertThrows(InvalidData::class.java) {
            BackupFormat.decode(BackupFormat.encode(data).replace("\"version\": 5", "\"version\": 99"))
        }.issue)
        assertEquals(Issue.RELATION, assertThrows(InvalidData::class.java) {
            BackupFormat.decode(BackupFormat.encode(data.copy(subjects = emptyList())))
        }.issue)
    }

    @Test fun overlappingAndMissingIntervalsAreRejected() {
        val overlap = lesson.copy(id = "later", position = 2, startMinute = 515, endMinute = 550)
        assertEquals(Issue.TIMES, assertThrows(InvalidData::class.java) { data.copy(lessons = listOf(lesson, overlap)).validate() }.issue)
        val missing = lesson.copy(startMinute = null, endMinute = null)
        assertEquals(Issue.MISSING_TIME, assertThrows(InvalidData::class.java) { data.copy(lessons = listOf(missing)).validate() }.issue)
    }

    @Test fun backupBundlePreservesAndSanitizesWidgetsAndLegacyDropsThem() {
        val style = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.GRAPHITE)
            .copy(opacity = mapOf(WidgetInk.BACKGROUND to 35))
        val library = WidgetLibrary().apply(null, style).apply(42, WidgetStyle.forKind(WidgetKind.SMALL).theme(WidgetPreset.SNOW))
            .saveTheme("Учебная", style)
        val encoded = BackupFormat.encode(data, library)
        val bundle = BackupFormat.decodeBundle(encoded)
        assertEquals(data, bundle.data)
        assertEquals(library, bundle.widgets)
        assertEquals(data, BackupFormat.decode(encoded))

        val dirty = encoded.replace("\"radius\": 24", "\"radius\": 999")
        val sanitized = BackupFormat.decodeBundle(dirty)
        assertEquals(data, sanitized.data)
        val restoredWidgets = checkNotNull(sanitized.widgets)
        assertEquals(0, restoredWidgets.themes.size)
        assertNull(restoredWidgets.default)

        val v2 = BackupFormat.encode(data).replace("\"version\": 5", "\"version\": 2")
        assertNull(BackupFormat.decodeBundle(v2).widgets)
    }
}
