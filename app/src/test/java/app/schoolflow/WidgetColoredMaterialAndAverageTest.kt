package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AppConfig
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.DayStatus
import app.schoolflow.domain.Phase
import app.schoolflow.domain.TimedLesson
import app.schoolflow.widget.QuietQuartzWidgetRenderer
import app.schoolflow.widget.WidgetField
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetSnapshot
import app.schoolflow.widget.WidgetStyle
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs

class WidgetColoredMaterialAndAverageTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun subjectAverageFieldIsOptInAndSupportedByQuietQuartz() {
        for (kind in listOf(WidgetKind.SMALL, WidgetKind.STRIP, WidgetKind.WIDE, WidgetKind.DAY)) {
            val base = WidgetStyle.forKind(kind)
            assertFalse("SUBJECT_AVERAGE must be opt-in on ${kind.name}", WidgetField.SUBJECT_AVERAGE in base.fields)
            val enabled = base.copy(fields = base.fields + WidgetField.SUBJECT_AVERAGE)
            assertTrue("QuietQuartz must render ${kind.name} with SUBJECT_AVERAGE", QuietQuartzWidgetRenderer.canRender(enabled))

            val encoded = json.encodeToString(WidgetStyle.serializer(), enabled)
            val decoded = json.decodeFromString(WidgetStyle.serializer(), encoded)
            assertTrue(WidgetField.SUBJECT_AVERAGE in decoded.fields)
        }
    }

    @Test fun legacyJsonWithoutSubjectAverageDeserializesCleanly() {
        val raw = """{"preset":"AMOLED","scale":100,"rows":8,"fields":["CURRENT","SUBJECT","TIMER"]}"""
        val decoded = json.decodeFromString(WidgetStyle.serializer(), raw)
        assertFalse(WidgetField.SUBJECT_AVERAGE in decoded.fields)
        assertTrue(WidgetField.SUBJECT in decoded.fields)
    }

    @Test fun harmonizedSubjectColorsAvoidNeonAndMeetWcagAa() {
        val extremes = listOf(
            0xFFFF0000.toInt(), // pure red
            0xFF00FF00.toInt(), // pure green
            0xFF0000FF.toInt(), // pure blue
            0xFFFFFF00.toInt(), // pure yellow
            0xFFFF00FF.toInt(), // pure magenta
            0xFF00FFFF.toInt(), // pure cyan
            0xFFFFFFFF.toInt(), // white fallback
            0xFF000000.toInt()  // black fallback
        )

        fun luminance(argb: Int): Double {
            fun ch(v: Int): Double {
                val s = v / 255.0
                return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * ch((argb ushr 16) and 0xFF) +
                0.7152 * ch((argb ushr 8) and 0xFF) +
                0.0722 * ch(argb and 0xFF)
        }

        fun contrast(fg: Int, bg: Int): Double {
            val l1 = maxOf(luminance(fg), luminance(bg))
            val l2 = minOf(luminance(fg), luminance(bg))
            return (l1 + 0.05) / (l2 + 0.05)
        }

        fun saturation(argb: Int): Float {
            val r = ((argb ushr 16) and 0xFF) / 255f
            val g = ((argb ushr 8) and 0xFF) / 255f
            val b = (argb and 0xFF) / 255f
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val d = max - min
            val l = (max + min) / 2f
            return if (d == 0f) 0f else d / (1f - abs(2f * l - 1f))
        }

        for (raw in extremes) {
            val dark = QuietQuartzWidgetRenderer.harmonizeSubjectColor(raw, isLight = false)
            val light = QuietQuartzWidgetRenderer.harmonizeSubjectColor(raw, isLight = true)
            assertTrue("Dark contrast for $raw -> $dark", contrast(dark, 0xFF000000.toInt()) >= 4.5)
            assertTrue("Light contrast for $raw -> $light", contrast(light, 0xFFFFFFFF.toInt()) >= 4.5)
            assertTrue("Dark saturation capped for $raw", saturation(dark) <= 0.61f)
            assertTrue("Light saturation capped for $raw", saturation(light) <= 0.67f)
        }
    }

    @Test fun coloredRimAlphaRemainsRestrainedPerAntiSlopSpec() {
        assertTrue(QuietQuartzWidgetRenderer.rimAlpha(isLight = false, isTranslucentDark = false) in 0x30..0x60)
        assertTrue(QuietQuartzWidgetRenderer.rimAlpha(isLight = true, isTranslucentDark = false) in 0x30..0x60)
        assertTrue(QuietQuartzWidgetRenderer.rimAlpha(isLight = false, isTranslucentDark = true) in 0x30..0x60)
    }

    @Test fun widgetSnapshotSubjectAveragePrefersOfficialPeriodMeanThenLocalWeighted() {
        val today = LocalDate.of(2026, 12, 28)
        val period = AcademicPeriodEntity(
            id = "p2",
            yearId = "y1",
            kind = PeriodKind.QUARTER,
            name = "2 четверть",
            startDay = today.minusDays(20).toEpochDay(),
            endDay = today.plusDays(20).toEpochDay(),
            isCurrent = true
        )
        val math = SubjectEntity("sub_math", "Алгебра", color = 0, icon = "subject_algebra")
        val phys = SubjectEntity("sub_phys", "Физика", color = 1, icon = "subject_physics")
        val empty = SubjectEntity("sub_art", "ИЗО", color = 2, icon = "subject_art")
        val grades = listOf(
            GradeEntity(id = "g1", subjectId = "sub_math", value = 5, weight = 1.0, typeId = "t1", epochDay = today.minusDays(2).toEpochDay(), periodId = "p2"),
            GradeEntity(id = "g2", subjectId = "sub_math", value = 3, weight = 1.0, typeId = "t1", epochDay = today.minusDays(1).toEpochDay(), periodId = "p2"),
            GradeEntity(id = "g3", subjectId = "sub_phys", value = 5, weight = 2.0, typeId = "t1", epochDay = today.minusDays(2).toEpochDay(), periodId = "p2"),
            GradeEntity(id = "g4", subjectId = "sub_phys", value = 4, weight = 1.0, typeId = "t1", epochDay = today.minusDays(1).toEpochDay(), periodId = "p2"),
            // Out-of-period grade must NOT pollute active period average
            GradeEntity(id = "g5", subjectId = "sub_phys", value = 2, weight = 1.0, typeId = "t1", epochDay = today.minusDays(60).toEpochDay(), periodId = "p1")
        )
        val finals = listOf(
            PeriodFinalGradeEntity(
                id = "f1",
                accountId = "acc1",
                ownerKey = "owner",
                externalId = "p2_math",
                subjectId = "sub_math",
                subjectName = "Алгебра",
                periodName = "2 четверть",
                periodKind = "QUARTER",
                gradeValue = 4,
                weightedAverage = 4.65,
                startEpochDay = period.startDay,
                endEpochDay = period.endDay
            )
        )
        val lesson = TimedLesson(LessonEntity(id = "l1", subjectId = "sub_math", weekday = 1, position = 1), 600, 645)
        val now = ZonedDateTime.of(today.atTime(10, 15), ZoneId.of("Europe/Moscow"))
        val status = DayStatus(
            now = now,
            configured = true,
            phase = Phase.LESSON,
            today = listOf(lesson),
            current = lesson,
            next = null,
            boundary = ZonedDateTime.of(today.atTime(10, 45), ZoneId.of("Europe/Moscow")),
            lastEnd = ZonedDateTime.of(today.atTime(10, 45), ZoneId.of("Europe/Moscow")),
            remainingLessons = 1,
            activeBreak = null,
            nextStudyDay = null
        )
        val data = SchoolData(
            config = AppConfig(weighted = true),
            periods = listOf(period),
            subjects = listOf(math, phys, empty),
            grades = grades,
            journalFinalGrades = finals
        )
        val snapshot = WidgetSnapshot(data, status)

        // Official weighted mean wins over local 4.00 for Math
        val mathAvg = snapshot.subjectAverage(lesson)
        assertNotNull(mathAvg)
        assertEquals(4.65, mathAvg!!, 0.001)

        // Weighted local mean for Physics: (5*2 + 4*1) / 3 = 4.6667 (excludes p1 grade 2)
        val physAvg = snapshot.subjectAverageById("sub_phys")
        assertNotNull(physAvg)
        assertEquals(14.0 / 3.0, physAvg!!, 0.001)

        // No grades -> null
        assertNull(snapshot.subjectAverageById("sub_art"))
    }
}
