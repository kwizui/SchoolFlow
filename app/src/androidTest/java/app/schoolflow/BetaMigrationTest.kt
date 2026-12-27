package app.schoolflow

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.MIGRATION_2_3
import app.schoolflow.data.MIGRATION_3_4
import app.schoolflow.data.MIGRATION_4_5
import app.schoolflow.data.MIGRATION_5_6
import app.schoolflow.data.MIGRATION_6_7
import app.schoolflow.data.MIGRATION_7_8
import app.schoolflow.data.MIGRATION_8_9
import app.schoolflow.data.SchoolDatabase
import app.schoolflow.data.SchoolRepository
import app.schoolflow.domain.TimedBreak
import app.schoolflow.domain.day
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class BetaMigrationTest {
    @Test fun roomOneMigratesAndKeepsAssignmentsGradesAndHomework() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = "schoolflow-beta-migration.db"
        context.deleteDatabase(file)
        val schema = instrumentation.context.assets.open("app.schoolflow.data.SchoolDatabase/1.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val day = LocalDate.of(2026, 12, 7)
        context.openOrCreateDatabase(file, 0, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indexes = entity.optJSONArray("indices") ?: continue
                for (i in 0 until indexes.length()) {
                    db.execSQL(indexes.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val queries = schema.getJSONArray("setupQueries")
            for (i in 0 until queries.length()) db.execSQL(queries.getString(i))
            db.execSQL("INSERT INTO subjects(id,name) VALUES ('math','Математика')")
            db.execSQL("INSERT INTO grade_types(id,name,standard) VALUES ('answer','answer',1)")
            db.execSQL("INSERT INTO bells(id,name) VALUES ('bell','Шаблон')")
            db.execSQL("INSERT INTO bell_days(weekday,week,bellId) VALUES (1,0,'bell')")
            db.execSQL("INSERT INTO bell_slots(bellId,position,startMinute,endMinute) VALUES ('bell',1,480,525), ('bell',2,540,585)")
            db.execSQL("INSERT INTO academic_years(id,startDay,endDay) VALUES ('year',?,?)", arrayOf(day.toEpochDay(), day.plusMonths(4).toEpochDay()))
            db.execSQL("INSERT INTO lessons(id,subjectId,weekday,week,position,room,teacher,notes) VALUES ('lesson','math',1,1,1,'7','Иван','Запись'), ('lesson2','math',1,1,2,'8','',''), ('alternate','math',1,2,1,'9','Анна','Другой урок')")
            db.execSQL("INSERT INTO grades(id,subjectId,value,weight,typeId,epochDay,comment,lessonId,createdAt,updatedAt) VALUES ('grade','math',5,1,'answer',?,'Тест','lesson',1,1)", arrayOf(day.toEpochDay()))
            db.execSQL("INSERT INTO homework(id,subjectId,text,dueDay,priority,notes,done) VALUES ('homework','math','Задача',?,'NORMAL','',0)", arrayOf(day.toEpochDay()))
            val exceptionDay = day.plusDays(2).toEpochDay()
            db.execSQL("INSERT INTO bells(id,name) VALUES ('custom','Особый день')")
            db.execSQL("INSERT INTO bell_slots(bellId,position,startMinute,endMinute) VALUES ('custom',1,600,645)")
            db.execSQL("INSERT INTO overrides(id,epochDay,dayOff,bellId) VALUES ('custom-date',?,0,'custom')", arrayOf(exceptionDay))
            db.execSQL(
                "INSERT INTO lessons(id,subjectId,weekday,week,position,room,teacher,notes,overrideId) " +
                    "VALUES ('custom-lesson','math',3,1,1,'10','','','custom-date')"
            )
            db.execSQL(
                "INSERT INTO grades(id,subjectId,value,weight,typeId,epochDay,comment,lessonId,createdAt,updatedAt) " +
                    "VALUES ('alternative-grade','math',4,1,'answer',?,'Архив','alternate',1,1)",
                arrayOf(day.plusWeeks(1).toEpochDay())
            )
            db.version = 1
        }
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, file).addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9).build()
        try {
            val repository = SchoolRepository(db)
            val state = repository.snapshot()
            val grades = state.grades.associateBy { it.id }
            assertEquals(5, grades.getValue("grade").value)
            assertEquals("lesson", grades.getValue("grade").lessonId)
            assertEquals(4, grades.getValue("alternative-grade").value)
            assertNull(grades.getValue("alternative-grade").lessonId)
            assertEquals(listOf("alternative-grade"), state.config.scheduleArchive.single().gradeIds)
            assertEquals(600, state.day(day.plusDays(2)).single().start)
            assertTrue(state.day(day.plusDays(2).plusWeeks(1)).isEmpty())
            assertEquals("Задача", state.homework.single().text)
            assertEquals(TimedBreak(525, 540), state.day(day).first().breakAfter)
            assertEquals(state.day(day), state.day(day.plusWeeks(1)))
            assertEquals("Другой урок", state.config.scheduleArchive.single().lesson.notes)
            assertEquals("9", state.config.scheduleArchive.single().lesson.room)
            assertEquals(480, state.config.scheduleArchive.single().lesson.startMinute)
            db.openHelper.writableDatabase.query(
                "SELECT name FROM sqlite_master WHERE name IN ('bells', 'bell_slots', 'bell_days')"
            ).use { assertFalse(it.moveToFirst()) }
            db.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            db.close()
            context.deleteDatabase(file)
        }
        Unit
    }
}
