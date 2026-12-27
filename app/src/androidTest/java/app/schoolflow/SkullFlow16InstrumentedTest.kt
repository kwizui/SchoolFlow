package app.schoolflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.*
import app.schoolflow.ocr.CyrillicOcrEngine
import app.schoolflow.ocr.ImportParsers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class SkullFlow16InstrumentedTest {

    private fun renderLinesBitmap(lines: List<String>, width: Int = 1100, height: Int = 620): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 42f
        }
        var y = 80f
        for (line in lines) {
            canvas.drawText(line, 48f, y, paint)
            y += 66f
        }
        return bmp
    }

    @Test
    fun cyrillicOcrRecognizesRussianScheduleAndHomework() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ocr = CyrillicOcrEngine(context)

        val scheduleBmp = renderLinesBitmap(
            listOf(
                "Понедельник",
                "1. 08:30-09:15 Алгебра каб. 204",
                "2. 09:25-10:10 Физика каб. 301"
            )
        )
        try {
            val res = ocr.recognizeBitmap(scheduleBmp)
            assertTrue("Expected Cyrillic OCR output, got: ${res.text}", res.text.isNotBlank())
            val parsed = ImportParsers.parseScheduleFromOcrTexts(listOf(res.text))
            assertTrue("Expected at least 1 parsed day from OCR text: ${res.text}", parsed.days.isNotEmpty())
        } finally {
            scheduleBmp.recycle()
        }

        // Tiny / invalid bitmap must return warning gracefully without throwing
        val tiny = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            val tinyRes = ocr.recognizeBitmap(tiny)
            assertNotNull(tinyRes.warning)
        } finally {
            tiny.recycle()
        }
    }

    @Test
    fun roomV4MigratesToV5WithoutLosingUserData() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dbName = "skullflow-v4-to-v5-test.db"
        context.deleteDatabase(dbName)
        val schema = instrumentation.context.assets.open("app.schoolflow.data.SchoolDatabase/4.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val day = LocalDate.of(2026, 12, 7).toEpochDay()
        context.openOrCreateDatabase(dbName, 0, null).use { db ->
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

            db.execSQL("INSERT INTO subjects(id,name,color,icon) VALUES ('s1','Алгебра',0,'math')")
            db.execSQL("INSERT INTO grade_types(id,name,standard) VALUES ('answer','answer',1)")
            db.execSQL("INSERT INTO lessons(id,subjectId,weekday,position,room,teacher,notes,startMinute,endMinute) VALUES ('l1','s1',1,1,'204','','',510,555)")
            db.execSQL("INSERT INTO grades(id,subjectId,value,weight,typeId,epochDay,comment,lessonId,createdAt,updatedAt) VALUES ('g1','s1',5,1.0,'answer',?,'Отлично','l1',1,1)", arrayOf(day))
            db.execSQL("INSERT INTO homework(id,subjectId,text,dueDay,priority,notes,done) VALUES ('h1','s1','Упр. 10',?,'HIGH','Тетрадь',0)", arrayOf(day))
            db.version = 4
        }

        val roomDb = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        try {
            val repo = SchoolRepository(roomDb)
            val snap = repo.snapshot()
            assertEquals(1, snap.lessons.size)
            assertEquals(1, snap.grades.size)
            assertEquals("Упр. 10", snap.homework.single().displayTitle)
            assertEquals(TaskStatus.NOT_STARTED, snap.homework.single().status)

            // AI tables work post-migration
            val session = AiSessionEntity(title = "Тест", mode = "LOCAL")
            roomDb.ai().putSession(session)
            roomDb.ai().putMessage(AiMessageEntity(sessionId = session.id, role = "user", content = "Привет"))
            assertEquals(1, roomDb.ai().messages(session.id).size)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomV5MigratesToV6PreservingAiSessionsAndOwnerIsolation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dbName = "schoolflow-v5-to-v6-test.db"
        context.deleteDatabase(dbName)
        val schema = instrumentation.context.assets.open("app.schoolflow.data.SchoolDatabase/5.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val day = LocalDate.of(2026, 12, 9).toEpochDay()
        context.openOrCreateDatabase(dbName, 0, null).use { db ->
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

            db.execSQL("INSERT INTO subjects(id,name,color,icon) VALUES ('s1','Физика',1,'subject_physics')")
            db.execSQL("INSERT INTO ai_sessions(id,title,mode,modelId,reasoningLevel,taskId,createdAt,updatedAt) VALUES ('sess-v5','Законы Ньютона','CLOUD','auto','HIGH',NULL,1000,2000)")
            db.execSQL("INSERT INTO ai_messages(id,sessionId,role,content,authorLabel,attachmentsJson,inputTokens,outputTokens,createdAt) VALUES ('msg-v5','sess-v5','user','Объясни 2-й закон','Вы','[]',10,0,1500)")
            db.execSQL("INSERT INTO homework(id,subjectId,text,dueDay,priority,notes,done,title,status,archived,attachmentsJson,subtasksJson,createdAt,updatedAt) VALUES ('hw-v5','s1','Параграф 12',?,'MEDIUM','',0,'Параграф 12','NOT_STARTED',0,'[]','[]',1000,1000)", arrayOf(day))
            db.version = 5
        }

        val roomDb = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        try {
            val localSessions = roomDb.ai().sessionsForOwner("local")
            assertEquals(1, localSessions.size)
            assertEquals("sess-v5", localSessions.single().id)
            assertEquals("local", localSessions.single().ownerKey)
            assertEquals(1, roomDb.ai().messages("sess-v5").size)

            // Per-user isolation: another owner sees zero local sessions, and clearing their history keeps local intact!
            val otherOwnerSession = AiSessionEntity(title = "Алиса: Алгебра", mode = "CLOUD", ownerKey = "user:alice@schoolflow.app")
            roomDb.ai().putSession(otherOwnerSession)
            assertEquals(1, roomDb.ai().sessionsForOwner("local").size)
            assertEquals(1, roomDb.ai().sessionsForOwner("user:alice@schoolflow.app").size)

            roomDb.ai().renameSession("sess-v5", "Второй закон Ньютона", 3000L)
            assertEquals("Второй закон Ньютона", roomDb.ai().session("sess-v5")?.title)

            roomDb.ai().clearSessionsForOwner("user:alice@schoolflow.app")
            assertEquals(0, roomDb.ai().sessionsForOwner("user:alice@schoolflow.app").size)
            assertEquals(1, roomDb.ai().sessionsForOwner("local").size)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomV6MigratesToV7AddingCompositeIndicesWithoutDataLoss() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dbName = "schoolflow-v6-to-v7-test.db"
        context.deleteDatabase(dbName)
        val schema = instrumentation.context.assets.open("app.schoolflow.data.SchoolDatabase/6.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val day = LocalDate.of(2026, 12, 11).toEpochDay()
        context.openOrCreateDatabase(dbName, 0, null).use { db ->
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

            db.execSQL("INSERT INTO subjects(id,name,color,icon) VALUES ('s1','Математика',0,'math')")
            db.execSQL("INSERT INTO grade_types(id,name,standard) VALUES ('answer','answer',1)")
            db.execSQL("INSERT INTO grades(id,subjectId,value,weight,typeId,epochDay,comment,lessonId,createdAt,updatedAt) VALUES ('g-v6','s1',5,1.0,'answer',?,'Контрольная',NULL,5000,5000)", arrayOf(day))
            db.execSQL("INSERT INTO ai_sessions(id,title,mode,modelId,reasoningLevel,taskId,ownerKey,createdAt,updatedAt) VALUES ('sess-v6','Интегралы','CLOUD','auto','HIGH',NULL,'local',1000,4000)")
            db.execSQL("INSERT INTO ai_messages(id,sessionId,role,content,authorLabel,attachmentsJson,inputTokens,outputTokens,createdAt) VALUES ('msg-v6','sess-v6','user','Помоги с интегралом','Вы','[]',12,0,4100)")
            db.version = 6
        }

        val roomDb = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        try {
            val repo = SchoolRepository(roomDb)
            val snap = repo.snapshot()
            assertEquals(1, snap.grades.size)
            assertEquals("Математика", snap.subject("s1")?.name)
            assertEquals("sess-v6", roomDb.ai().sessionsForOwner("local").single().id)
            assertEquals("msg-v6", roomDb.ai().messages("sess-v6").single().id)

            val indexNames = buildSet {
                roomDb.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { c ->
                    while (c.moveToNext()) add(c.getString(0))
                }
            }
            assertTrue("index_ai_sessions_ownerKey_updatedAt" in indexNames)
            assertTrue("index_ai_messages_sessionId_createdAt" in indexNames)
            assertTrue("index_grades_epochDay_createdAt" in indexNames)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomV7MigratesToV8AddingCloudSyncTablesLosslessly() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dbName = "schoolflow-v7-to-v8-test.db"
        context.deleteDatabase(dbName)
        val schema = instrumentation.context.assets.open("app.schoolflow.data.SchoolDatabase/7.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val day = LocalDate.of(2026, 12, 12).toEpochDay()
        context.openOrCreateDatabase(dbName, 0, null).use { db ->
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

            db.execSQL("INSERT INTO subjects(id,name,color,icon) VALUES ('s-v7','Информатика',2,'subject_informatics')")
            db.execSQL("INSERT INTO grade_types(id,name,standard) VALUES ('answer','answer',1)")
            db.execSQL("INSERT INTO lessons(id,subjectId,weekday,position,room,teacher,notes,startMinute,endMinute) VALUES ('l-v7','s-v7',2,1,'404','','Алгоритмы',510,555)")
            db.execSQL("INSERT INTO grades(id,subjectId,value,weight,typeId,epochDay,comment,lessonId,createdAt,updatedAt) VALUES ('g-v7','s-v7',5,1.0,'answer',?,'Проект','l-v7',6000,6000)", arrayOf(day))
            db.execSQL("INSERT INTO homework(id,subjectId,text,dueDay,priority,notes,done,title,status,archived,attachmentsJson,subtasksJson,createdAt,updatedAt) VALUES ('hw-v7','s-v7','Сделать лабу',?,'HIGH','',0,'Лабораторная','IN_PROGRESS',0,'[]','[]',6000,6000)", arrayOf(day))
            db.execSQL("INSERT INTO ai_sessions(id,title,mode,modelId,reasoningLevel,taskId,ownerKey,createdAt,updatedAt) VALUES ('sess-v7','Графы','CLOUD','auto','HIGH',NULL,'local',6000,6100)")
            db.execSQL("INSERT INTO ai_messages(id,sessionId,role,content,authorLabel,attachmentsJson,inputTokens,outputTokens,createdAt) VALUES ('msg-v7','sess-v7','user','BFS vs DFS','Вы','[]',10,0,6100)")
            db.version = 7
        }

        val roomDb = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        try {
            val repo = SchoolRepository(roomDb)
            val snap = repo.snapshot()
            assertEquals("Информатика", snap.subject("s-v7")?.name)
            assertEquals(1, snap.lessons.size)
            assertEquals(1, snap.grades.size)
            assertEquals("Лабораторная", snap.homework.single().displayTitle)
            assertEquals("sess-v7", roomDb.ai().sessionsForOwner("local").single().id)
            assertEquals("msg-v7", roomDb.ai().messages("sess-v7").single().id)

            // Verify new v8 sync_outbox & sync_state tables work atomically
            roomDb.sync().putOutbox(
                listOf(
                    SyncOutboxEntity(
                        ownerKey = "user:sub-123",
                        entityType = "grade",
                        entityClientId = "g-v7",
                        operation = "UPSERT",
                        payloadJson = """{"value":5}""",
                        updatedAt = 7000L
                    )
                )
            )
            assertEquals(1, roomDb.sync().pendingCountForOwner("user:sub-123"))
            roomDb.sync().putState(SyncStateEntity(ownerKey = "user:sub-123", lastServerSeq = 42L, lastSyncedAtMs = 7000L, localDataMigrated = true))
            assertEquals(42L, roomDb.sync().state("user:sub-123")?.lastServerSeq)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomV8MigratesToV9AddingDiaryTablesLosslessly() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dbName = "schoolflow-v8-to-v9-test.db"
        context.deleteDatabase(dbName)
        val schema = instrumentation.context.assets.open("app.schoolflow.data.SchoolDatabase/8.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val day = LocalDate.of(2026, 12, 12).toEpochDay()
        context.openOrCreateDatabase(dbName, 0, null).use { db ->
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

            db.execSQL("INSERT INTO subjects(id,name,color,icon) VALUES ('s-v8','Алгебра',0,'subject_algebra')")
            db.execSQL("INSERT INTO grade_types(id,name,standard) VALUES ('answer','answer',1)")
            db.execSQL("INSERT INTO grades(id,subjectId,value,weight,typeId,epochDay,comment,lessonId,createdAt,updatedAt) VALUES ('g-v8','s-v8',5,2.0,'answer',?,'Контрольная',NULL,8000,8000)", arrayOf(day))
            db.execSQL("INSERT INTO ai_sessions(id,title,mode,modelId,reasoningLevel,taskId,ownerKey,createdAt,updatedAt) VALUES ('sess-v8','Уравнения','CLOUD','auto','HIGH',NULL,'local',8000,8100)")
            db.execSQL("INSERT INTO sync_state(ownerKey,lastServerSeq,lastSyncedAtMs,localDataMigrated,entityVersionsJson) VALUES ('user:sub-8',99,8200,1,'{}')")
            db.version = 8
        }

        val roomDb = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName)
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
            .build()
        try {
            val repo = SchoolRepository(roomDb)
            val snap = repo.snapshot()
            assertEquals("Алгебра", snap.subject("s-v8")?.name)
            assertEquals(5, snap.grades.single().value)
            assertEquals("sess-v8", roomDb.ai().sessionsForOwner("local").single().id)
            assertEquals(99L, roomDb.sync().state("user:sub-8")?.lastServerSeq)

            // Verify new v9 diary tables + cascading FK constraints work cleanly
            val acc = DiaryAccountEntity(ownerKey = "local", providerId = "mesh", externalStudentId = "st-1", displayName = "Тест")
            roomDb.diary().putAccount(acc)
            roomDb.diary().putAttendance(listOf(AttendanceRecordEntity(accountId = acc.id, ownerKey = "local", externalId = "att-1", epochDay = day, status = "PRESENT")))
            roomDb.diary().putPeriodFinalGrades(listOf(PeriodFinalGradeEntity(accountId = acc.id, ownerKey = "local", externalId = "pg-1", subjectId = "s-v8", subjectName = "Алгебра", periodName = "1 четверть", periodKind = "QUARTER", gradeValue = 5, weightedAverage = 4.8)))
            roomDb.diary().putStudyMaterials(listOf(StudyMaterialEntity(accountId = acc.id, ownerKey = "local", externalId = "mat-1", subjectId = "s-v8", subjectName = "Алгебра", title = "ЦДЗ", materialType = "CDZ")))
            assertEquals(1, roomDb.diary().attendanceForOwner("local").size)
            assertEquals(1, roomDb.diary().periodFinalGradesForOwner("local").size)
            assertEquals(1, roomDb.diary().studyMaterialsForOwner("local").size)

            // Deleting diary account cascades attendance, finals & materials while preserving subject/grade/AI!
            roomDb.diary().deleteAccountById(acc.id)
            assertEquals(0, roomDb.diary().attendanceForOwner("local").size)
            assertEquals(0, roomDb.diary().periodFinalGradesForOwner("local").size)
            assertEquals(0, roomDb.diary().studyMaterialsForOwner("local").size)
            assertEquals(1, repo.snapshot().grades.size)
            assertEquals(1, roomDb.ai().sessionsForOwner("local").size)
            roomDb.openHelper.writableDatabase.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
