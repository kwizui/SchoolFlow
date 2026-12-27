package app.schoolflow

import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class StudyTimeToneTest {
    @Test fun tonesRespectTheLengthAndPhaseOfTheEvent() {
        assertEquals(StudyTimeTone.ACTIVE, studyTimeTone(Phase.LESSON, 301, 2700))
        assertEquals(StudyTimeTone.WARNING, studyTimeTone(Phase.LESSON, 300, 2700))
        assertEquals(StudyTimeTone.WARNING, studyTimeTone(Phase.LESSON, 121, 2700))
        assertEquals(StudyTimeTone.URGENT, studyTimeTone(Phase.LESSON, 120, 2700))
        assertEquals(StudyTimeTone.WARNING, studyTimeTone(Phase.BREAK, 11, 120))
        assertEquals(StudyTimeTone.URGENT, studyTimeTone(Phase.BREAK, 10, 120))
        assertEquals(StudyTimeTone.UPCOMING, studyTimeTone(Phase.BEFORE, 121, null))
        assertEquals(StudyTimeTone.WARNING, studyTimeTone(Phase.WAITING, 31, null))
        assertEquals(StudyTimeTone.URGENT, studyTimeTone(Phase.BEFORE, 30, null))
        assertNull(studyTimeTone(Phase.AFTER, 0, null))
        assertEquals(StudyTimeThresholds(null, 4), studyTimeThresholds(Phase.BREAK, 12))
    }

    @Test fun nextAlarmUsesTheActualBoundaryAndDoesNotSurviveTheEvent() {
        val lesson = LessonEntity(subjectId = "algebra", weekday = 1, position = 1, startMinute = 480, endMinute = 525)
        val data = SchoolData(lessons = listOf(lesson))
        val now = ZonedDateTime.parse("2026-12-07T08:30:00+03:00")
        assertEquals(now.plusMinutes(10), data.status(now).nextToneChange())
        assertEquals(now.plusMinutes(13), data.status(now.plusMinutes(10)).nextToneChange())
        assertNull(data.status(now.plusMinutes(15)).nextToneChange())
    }
}
