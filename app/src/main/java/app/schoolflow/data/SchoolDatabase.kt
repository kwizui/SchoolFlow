package app.schoolflow.data

import android.content.ContentValues
import android.database.Cursor
import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.schoolflow.domain.BackupFormat
import kotlinx.coroutines.flow.Flow

@Dao
interface SchoolDao {
    @Query("SELECT * FROM subjects ORDER BY name, id")
    suspend fun subjects(): List<SubjectEntity>
    @Upsert suspend fun putSubjects(rows: List<SubjectEntity>)
    @Delete suspend fun removeSubjects(rows: List<SubjectEntity>)

    @Query("SELECT * FROM overrides ORDER BY epochDay")
    suspend fun overrides(): List<ScheduleOverrideEntity>
    @Upsert suspend fun putOverrides(rows: List<ScheduleOverrideEntity>)
    @Delete suspend fun removeOverrides(rows: List<ScheduleOverrideEntity>)

    @Query("SELECT * FROM lessons ORDER BY weekday, position, id")
    suspend fun lessons(): List<LessonEntity>
    @Upsert suspend fun putLessons(rows: List<LessonEntity>)
    @Delete suspend fun removeLessons(rows: List<LessonEntity>)

    @Query("SELECT * FROM grade_types ORDER BY standard DESC, name, id")
    suspend fun gradeTypes(): List<GradeTypeEntity>
    @Upsert suspend fun putGradeTypes(rows: List<GradeTypeEntity>)
    @Delete suspend fun removeGradeTypes(rows: List<GradeTypeEntity>)

    @Query("SELECT DISTINCT subjectId FROM grades WHERE value BETWEEN 1 AND 5 OR length(trim(textValue)) > 0")
    suspend fun gradedSubjectIds(): List<String>

    @Query("SELECT * FROM grades ORDER BY epochDay DESC, createdAt DESC, id")
    suspend fun grades(): List<GradeEntity>
    @Query("SELECT * FROM grades WHERE diaryActivityKind IS NULL OR diaryActivityKind != 'extra' ORDER BY epochDay DESC, createdAt DESC, id LIMIT 5")
    suspend fun latestWidgetGrades(): List<GradeEntity>
    @Query("SELECT * FROM grades WHERE epochDay BETWEEN :startDay AND :endDay")
    suspend fun gradesInRange(startDay: Long, endDay: Long): List<GradeEntity>
    @Upsert suspend fun putGrades(rows: List<GradeEntity>)
    @Delete suspend fun removeGrades(rows: List<GradeEntity>)

    @Query("SELECT * FROM academic_years ORDER BY startDay")
    suspend fun years(): List<AcademicYearEntity>
    @Upsert suspend fun putYears(rows: List<AcademicYearEntity>)
    @Delete suspend fun removeYears(rows: List<AcademicYearEntity>)

    @Query("SELECT * FROM academic_periods ORDER BY startDay")
    suspend fun periods(): List<AcademicPeriodEntity>
    @Upsert suspend fun putPeriods(rows: List<AcademicPeriodEntity>)
    @Delete suspend fun removePeriods(rows: List<AcademicPeriodEntity>)

    @Query("SELECT * FROM holidays ORDER BY startDay, id")
    suspend fun holidays(): List<HolidayEntity>
    @Upsert suspend fun putHolidays(rows: List<HolidayEntity>)
    @Delete suspend fun removeHolidays(rows: List<HolidayEntity>)

    @Query("SELECT * FROM homework ORDER BY dueDay, id")
    suspend fun homework(): List<HomeworkEntity>
    @Upsert suspend fun putHomework(rows: List<HomeworkEntity>)
    @Delete suspend fun removeHomework(rows: List<HomeworkEntity>)

    @Query("SELECT * FROM app_config WHERE id = 1")
    suspend fun config(): ConfigEntity?
    @Upsert suspend fun putConfig(config: ConfigEntity)
}

@Dao
interface AiDao {
    @Query("SELECT * FROM ai_sessions ORDER BY updatedAt DESC")
    fun sessionsFlow(): Flow<List<AiSessionEntity>>

    @Query("SELECT * FROM ai_sessions WHERE ownerKey = :ownerKey ORDER BY updatedAt DESC")
    fun sessionsFlowForOwner(ownerKey: String): Flow<List<AiSessionEntity>>

    @Query("SELECT * FROM ai_sessions ORDER BY updatedAt DESC")
    suspend fun sessions(): List<AiSessionEntity>

    @Query("SELECT * FROM ai_sessions WHERE ownerKey = :ownerKey ORDER BY updatedAt DESC")
    suspend fun sessionsForOwner(ownerKey: String): List<AiSessionEntity>

    @Query("SELECT * FROM ai_sessions WHERE ownerKey = :ownerKey ORDER BY updatedAt DESC LIMIT 1")
    suspend fun latestSessionForOwner(ownerKey: String): AiSessionEntity?

    @Query("SELECT * FROM ai_sessions WHERE id = :id")
    suspend fun session(id: String): AiSessionEntity?

    @Upsert
    suspend fun putSession(session: AiSessionEntity)

    @Query("UPDATE ai_sessions SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun renameSession(id: String, title: String, updatedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM ai_sessions WHERE id = :id")
    suspend fun deleteSession(id: String)

    @Query("DELETE FROM ai_sessions WHERE id = :id AND ownerKey = :ownerKey")
    suspend fun deleteSessionForOwner(id: String, ownerKey: String)

    @Query("DELETE FROM ai_sessions")
    suspend fun clearAllSessions()

    @Query("DELETE FROM ai_sessions WHERE ownerKey = :ownerKey")
    suspend fun clearSessionsForOwner(ownerKey: String)

    @Query("SELECT * FROM ai_messages WHERE sessionId = :sessionId ORDER BY createdAt ASC, rowid ASC")
    fun messagesFlow(sessionId: String): Flow<List<AiMessageEntity>>

    @Query("SELECT * FROM ai_messages WHERE sessionId = :sessionId ORDER BY createdAt ASC, rowid ASC")
    suspend fun messages(sessionId: String): List<AiMessageEntity>

    @Upsert
    suspend fun putMessage(message: AiMessageEntity)

    @Query("DELETE FROM ai_messages WHERE id = :id")
    suspend fun deleteMessage(id: String)

    @Query("DELETE FROM ai_messages WHERE id = :id AND sessionId IN (SELECT id FROM ai_sessions WHERE ownerKey = :ownerKey)")
    suspend fun deleteMessageForOwner(id: String, ownerKey: String)

    @Query("DELETE FROM ai_messages WHERE sessionId = :sessionId")
    suspend fun clearMessages(sessionId: String)
}

@Dao
interface SyncDao {
    @Query("SELECT * FROM sync_outbox WHERE ownerKey = :ownerKey ORDER BY updatedAt ASC, rowid ASC LIMIT :limit")
    suspend fun pendingForOwner(ownerKey: String, limit: Int = 100): List<SyncOutboxEntity>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE ownerKey = :ownerKey")
    suspend fun pendingCountForOwner(ownerKey: String): Int

    @Query("SELECT * FROM sync_outbox WHERE ownerKey = :ownerKey AND entityType = :entityType AND entityClientId = :entityClientId LIMIT 1")
    suspend fun findOutboxItem(ownerKey: String, entityType: String, entityClientId: String): SyncOutboxEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putOutbox(items: List<SyncOutboxEntity>)

    @Query("DELETE FROM sync_outbox WHERE id IN (:ids)")
    suspend fun deleteOutboxByIds(ids: List<String>)

    @Query("DELETE FROM sync_outbox WHERE ownerKey = :ownerKey")
    suspend fun clearOutboxForOwner(ownerKey: String)

    @Query("SELECT * FROM sync_state WHERE ownerKey = :ownerKey")
    suspend fun state(ownerKey: String): SyncStateEntity?

    @Upsert
    suspend fun putState(state: SyncStateEntity)

    @Query("DELETE FROM sync_state WHERE ownerKey = :ownerKey")
    suspend fun clearStateForOwner(ownerKey: String)
}

@Dao
interface DiaryDao {
    @Query("SELECT * FROM diary_accounts WHERE ownerKey = :ownerKey ORDER BY updatedAt DESC")
    fun observeAccounts(ownerKey: String): Flow<List<DiaryAccountEntity>>

    @Query("SELECT * FROM diary_accounts WHERE ownerKey = :ownerKey ORDER BY updatedAt DESC")
    suspend fun accountsForOwner(ownerKey: String): List<DiaryAccountEntity>

    @Query("SELECT * FROM diary_accounts WHERE active = 1 AND autoSyncEnabled = 1 ORDER BY updatedAt DESC")
    suspend fun activeAutoSyncAccounts(): List<DiaryAccountEntity>

    @Query("SELECT * FROM diary_accounts WHERE id = :id LIMIT 1")
    suspend fun accountById(id: String): DiaryAccountEntity?

    @Query("SELECT * FROM diary_accounts WHERE ownerKey = :ownerKey AND providerId = :providerId AND externalStudentId = :externalStudentId LIMIT 1")
    suspend fun findAccount(ownerKey: String, providerId: String, externalStudentId: String): DiaryAccountEntity?

    @Upsert
    suspend fun putAccount(account: DiaryAccountEntity)

    @Query("DELETE FROM diary_accounts WHERE id = :id")
    suspend fun deleteAccountById(id: String)

    @Query("SELECT accountId, ownerKey, entityType, localEntityId, externalId FROM external_entity_links WHERE entityType IN ('grade', 'subject', 'academic_period', 'homework', 'lesson', 'override', 'homework_day', 'curriculum_subject')")
    suspend fun journalLinks(): List<JournalLinkRow>

    @Query("""
        SELECT localEntityId FROM external_entity_links WHERE providerId IN ('mesh', 'my_school') AND entityType = 'subject'
        UNION SELECT g.subjectId FROM grades g JOIN external_entity_links el
            ON el.localEntityId = g.id AND el.entityType = 'grade' WHERE el.providerId IN ('mesh', 'my_school')
        UNION SELECT l.subjectId FROM lessons l JOIN external_entity_links el
            ON el.localEntityId = l.id AND el.entityType = 'lesson' WHERE el.providerId IN ('mesh', 'my_school')
        UNION SELECT h.subjectId FROM homework h JOIN external_entity_links el
            ON el.localEntityId = h.id AND el.entityType = 'homework' WHERE el.providerId IN ('mesh', 'my_school')
        UNION SELECT f.subjectId FROM period_final_grades f JOIN diary_accounts a
            ON a.id = f.accountId WHERE a.providerId IN ('mesh', 'my_school')
    """)
    suspend fun managedSubjectIds(): List<String>

    @Query("SELECT * FROM study_materials WHERE id = :id LIMIT 1")
    suspend fun studyMaterialById(id: String): StudyMaterialEntity?

    @Query("SELECT * FROM external_entity_links WHERE accountId = :accountId")
    suspend fun linksForAccount(accountId: String): List<ExternalEntityLinkEntity>

    @Query("SELECT * FROM external_entity_links WHERE accountId = :accountId AND entityType = :entityType")
    suspend fun linksForAccountAndType(accountId: String, entityType: String): List<ExternalEntityLinkEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM external_entity_links WHERE ownerKey = :ownerKey AND entityType = :entityType AND localEntityId = :localEntityId)")
    suspend fun isEntityLinkedForOwner(ownerKey: String, entityType: String, localEntityId: String): Boolean

    @Upsert
    suspend fun putLinks(links: List<ExternalEntityLinkEntity>)

    @Query("DELETE FROM external_entity_links WHERE id IN (:ids)")
    suspend fun deleteLinksByIds(ids: List<String>)

    @Query("DELETE FROM external_entity_links WHERE accountId = :accountId")
    suspend fun clearLinksForAccount(accountId: String)

    @Query("SELECT * FROM attendance_records WHERE ownerKey = :ownerKey ORDER BY epochDay DESC, lessonNumber ASC")
    fun observeAttendance(ownerKey: String): Flow<List<AttendanceRecordEntity>>

    @Query("SELECT * FROM attendance_records WHERE ownerKey = :ownerKey ORDER BY epochDay DESC")
    suspend fun attendanceForOwner(ownerKey: String): List<AttendanceRecordEntity>

    @Query("SELECT * FROM attendance_records WHERE accountId = :accountId ORDER BY epochDay DESC")
    suspend fun attendanceForAccount(accountId: String): List<AttendanceRecordEntity>

    @Upsert
    suspend fun putAttendance(records: List<AttendanceRecordEntity>)

    @Query("DELETE FROM attendance_records WHERE accountId = :accountId")
    suspend fun clearAttendanceForAccount(accountId: String)

    @Query("DELETE FROM attendance_records WHERE id IN (:ids)")
    suspend fun deleteAttendanceByIds(ids: List<String>)

    @Query("SELECT itemKey FROM notification_ledger WHERE ownerKey = :ownerKey AND kind = :kind AND itemKey IN (:keys)")
    suspend fun existingNotifiedKeys(ownerKey: String, kind: String, keys: List<String>): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM notification_ledger WHERE ownerKey = :ownerKey AND kind = :kind AND itemKey = :itemKey)")
    suspend fun isNotified(ownerKey: String, kind: String, itemKey: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun recordNotifications(rows: List<NotificationLedgerEntity>)

    @Query("DELETE FROM notification_ledger WHERE ownerKey = :ownerKey AND kind = :kind AND notifiedAtMs < :beforeMs")
    suspend fun pruneNotifications(ownerKey: String, kind: String, beforeMs: Long)

    @Query("SELECT * FROM period_final_grades WHERE ownerKey = :ownerKey ORDER BY subjectName ASC, periodKind ASC, periodName ASC")
    fun observePeriodFinalGrades(ownerKey: String): Flow<List<PeriodFinalGradeEntity>>

    @Query("SELECT * FROM period_final_grades ORDER BY subjectName ASC, periodKind ASC, periodName ASC")
    suspend fun journalFinalGrades(): List<PeriodFinalGradeEntity>

    @Query("SELECT * FROM period_final_grades WHERE ownerKey = :ownerKey")
    suspend fun periodFinalGradesForOwner(ownerKey: String): List<PeriodFinalGradeEntity>

    @Query("SELECT * FROM period_final_grades WHERE accountId = :accountId")
    suspend fun periodFinalGradesForAccount(accountId: String): List<PeriodFinalGradeEntity>

    @Upsert
    suspend fun putPeriodFinalGrades(records: List<PeriodFinalGradeEntity>)

    @Query("DELETE FROM period_final_grades WHERE accountId = :accountId")
    suspend fun clearPeriodFinalGradesForAccount(accountId: String)

    @Query("SELECT * FROM study_materials WHERE ownerKey = :ownerKey ORDER BY dueEpochDay DESC, updatedAt DESC")
    fun observeStudyMaterials(ownerKey: String): Flow<List<StudyMaterialEntity>>

    @Query("SELECT * FROM study_materials WHERE ownerKey = :ownerKey")
    suspend fun studyMaterialsForOwner(ownerKey: String): List<StudyMaterialEntity>

    @Query("SELECT * FROM study_materials WHERE accountId = :accountId")
    suspend fun studyMaterialsForAccount(accountId: String): List<StudyMaterialEntity>

    @Upsert
    suspend fun putStudyMaterials(records: List<StudyMaterialEntity>)

    @Query("DELETE FROM study_materials WHERE accountId = :accountId")
    suspend fun clearStudyMaterialsForAccount(accountId: String)

    @Query("UPDATE diary_accounts SET ownerKey = :newOwner WHERE id = :accountId")
    suspend fun reassignAccountOwner(accountId: String, newOwner: String)

    @Query("UPDATE external_entity_links SET ownerKey = :newOwner WHERE accountId = :accountId")
    suspend fun reassignLinksOwner(accountId: String, newOwner: String)

    @Query("UPDATE attendance_records SET ownerKey = :newOwner WHERE accountId = :accountId")
    suspend fun reassignAttendanceOwner(accountId: String, newOwner: String)

    @Query("UPDATE period_final_grades SET ownerKey = :newOwner WHERE accountId = :accountId")
    suspend fun reassignFinalsOwner(accountId: String, newOwner: String)

    @Query("UPDATE study_materials SET ownerKey = :newOwner WHERE accountId = :accountId")
    suspend fun reassignMaterialsOwner(accountId: String, newOwner: String)
}

@Database(
    entities = [SubjectEntity::class, ScheduleOverrideEntity::class, LessonEntity::class,
        GradeTypeEntity::class, GradeEntity::class, AcademicYearEntity::class,
        AcademicPeriodEntity::class, HolidayEntity::class, HomeworkEntity::class, ConfigEntity::class,
        AiSessionEntity::class, AiMessageEntity::class, SyncOutboxEntity::class, SyncStateEntity::class,
        DiaryAccountEntity::class, ExternalEntityLinkEntity::class, AttendanceRecordEntity::class,
        PeriodFinalGradeEntity::class, StudyMaterialEntity::class,
        NotificationLedgerEntity::class],
    version = 17, exportSchema = true, autoMigrations = [AutoMigration(from = 1, to = 2)]
)
abstract class SchoolDatabase : RoomDatabase() {
    abstract fun school(): SchoolDao
    abstract fun ai(): AiDao
    abstract fun sync(): SyncDao
    abstract fun diary(): DiaryDao
}

/**
 * Version 3 removes the two-week templates and the bell-schedule tables.
 *
 * Legacy intervals become lesson times, and alternative lessons are saved in the archive.
 */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val legacy = LegacySchoolData(
            subjects = db.rows("SELECT id, name FROM subjects") {
                LegacySubject(it.string("id"), it.string("name"))
            },
            overrides = db.rows("SELECT id, epochDay, dayOff, bellId FROM overrides") {
                LegacyOverride(it.string("id"), it.long("epochDay"), it.int("dayOff") != 0, it.stringOrNull("bellId"))
            },
            lessons = db.rows(
                "SELECT id, subjectId, weekday, week, position, room, teacher, notes, " +
                    "startMinute, endMinute, overrideId, breakStartMinute, breakEndMinute FROM lessons"
            ) {
                LegacyLesson(
                    id = it.string("id"),
                    subjectId = it.string("subjectId"),
                    weekday = it.int("weekday"),
                    week = it.int("week"),
                    position = it.int("position"),
                    room = it.string("room"),
                    teacher = it.string("teacher"),
                    notes = it.string("notes"),
                    startMinute = it.intOrNull("startMinute"),
                    endMinute = it.intOrNull("endMinute"),
                    overrideId = it.stringOrNull("overrideId"),
                    breakStartMinute = it.intOrNull("breakStartMinute"),
                    breakEndMinute = it.intOrNull("breakEndMinute")
                )
            },
            slots = db.rows(
                "SELECT bellId, position, startMinute, endMinute, breakStartMinute, breakEndMinute FROM bell_slots"
            ) {
                LegacySlot(it.string("bellId"), it.int("position"), it.int("startMinute"), it.int("endMinute"),
                    it.intOrNull("breakStartMinute"), it.intOrNull("breakEndMinute"))
            },
            bellDays = db.rows("SELECT weekday, week, bellId FROM bell_days") {
                LegacyBellDay(it.int("weekday"), it.int("week"), it.string("bellId"))
            },
            years = db.rows("SELECT id, startDay, endDay FROM academic_years") {
                AcademicYearEntity(it.string("id"), it.long("startDay"), it.long("endDay"))
            }
        )
        val gradeLinks = db.rows("SELECT id, lessonId FROM grades") {
            it.string("id") to it.stringOrNull("lessonId")
        }
        val upgraded = legacy.upgradeSchedule(gradeLinks)
        if (upgraded.archive.isNotEmpty()) {
            val config = db.rows("SELECT json FROM app_config WHERE id = 1") {
                BackupFormat.tolerant.decodeFromString<AppConfig>(it.string("json"))
            }.firstOrNull() ?: AppConfig()
            val updated = config.copy(scheduleArchive = config.scheduleArchive + upgraded.archive)
            db.execSQL("INSERT OR REPLACE INTO app_config(id, json) VALUES (1, ?)",
                arrayOf(BackupFormat.json.encodeToString(updated)))
        }

        // Add the visual identity columns without rebuilding the parent table, because
        // grades and homework reference it with cascading deletes.
        val subjectColumns = db.rows("PRAGMA table_info(subjects)") { it.string("name") }.toSet()
        if ("color" !in subjectColumns) {
            db.execSQL("ALTER TABLE subjects ADD COLUMN color INTEGER NOT NULL DEFAULT 0")
        }
        if ("icon" !in subjectColumns) {
            db.execSQL("ALTER TABLE subjects ADD COLUMN icon TEXT NOT NULL DEFAULT '${SubjectCatalog.DEFAULT_ICON}'")
        }
        upgraded.subjects.forEach { subject ->
            val old = SubjectCatalog.legacyStyleFor(subject.name)
            db.execSQL("UPDATE subjects SET color = ?, icon = ? WHERE id = ?",
                arrayOf<Any>(old.color, old.icon, subject.id))
        }

        // Drop children before parents. Grades temporarily lose lessonId through SET NULL;
        // the associations are restored from gradeLinks below.
        db.execSQL("DROP TABLE IF EXISTS lessons")
        db.execSQL("DROP TABLE IF EXISTS overrides")
        db.execSQL("DROP TABLE IF EXISTS bell_days")
        db.execSQL("DROP TABLE IF EXISTS bell_slots")
        db.execSQL("DROP TABLE IF EXISTS bells")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `overrides` (" +
                "`id` TEXT NOT NULL, `epochDay` INTEGER NOT NULL, `dayOff` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`))"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_overrides_epochDay` ON `overrides` (`epochDay`)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `lessons` (" +
                "`id` TEXT NOT NULL, `subjectId` TEXT NOT NULL, `weekday` INTEGER NOT NULL, " +
                "`position` INTEGER NOT NULL, `room` TEXT NOT NULL, `teacher` TEXT NOT NULL, " +
                "`notes` TEXT NOT NULL, `startMinute` INTEGER, `endMinute` INTEGER, `overrideId` TEXT, " +
                "`breakStartMinute` INTEGER, `breakEndMinute` INTEGER, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`subjectId`) REFERENCES `subjects`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                "FOREIGN KEY(`overrideId`) REFERENCES `overrides`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_lessons_subjectId` ON `lessons` (`subjectId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_lessons_overrideId` ON `lessons` (`overrideId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_lessons_weekday` ON `lessons` (`weekday`)")

        upgraded.overrides.forEach { override ->
            db.insert("overrides", 0, ContentValues().apply {
                put("id", override.id)
                put("epochDay", override.epochDay)
                put("dayOff", if (override.dayOff) 1 else 0)
            })
        }
        upgraded.lessons.forEach { lesson ->
            db.insert("lessons", 0, ContentValues().apply {
                put("id", lesson.id)
                put("subjectId", lesson.subjectId)
                put("weekday", lesson.weekday)
                put("position", lesson.position)
                put("room", lesson.room)
                put("teacher", lesson.teacher)
                put("notes", lesson.notes)
                if (lesson.startMinute == null) putNull("startMinute") else put("startMinute", lesson.startMinute)
                if (lesson.endMinute == null) putNull("endMinute") else put("endMinute", lesson.endMinute)
                if (lesson.overrideId == null) putNull("overrideId") else put("overrideId", lesson.overrideId)
                if (lesson.breakStartMinute == null) putNull("breakStartMinute") else put("breakStartMinute", lesson.breakStartMinute)
                if (lesson.breakEndMinute == null) putNull("breakEndMinute") else put("breakEndMinute", lesson.breakEndMinute)
            })
        }

        val surviving = upgraded.lessons.mapTo(mutableSetOf()) { it.id }
        gradeLinks.forEach { (gradeId, oldLessonId) ->
            val newLessonId = oldLessonId?.let { old ->
                when {
                    upgraded.lessonIds.containsKey(old) -> upgraded.lessonIds[old]
                    old in surviving -> old
                    else -> null
                }
            }
            db.execSQL("UPDATE grades SET lessonId = ? WHERE id = ?", arrayOf(newLessonId, gradeId))
        }
    }
}

val MIGRATION_3_4: Migration = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE subjects ADD COLUMN catalogId TEXT")
        db.rows("SELECT id, name, color, icon FROM subjects") {
            SubjectCatalog.upgradeLegacy(SubjectEntity(it.string("id"), it.string("name"), it.int("color"), it.string("icon")))
        }.filter { it.catalogId != null }.forEach { subject ->
            db.execSQL("UPDATE subjects SET color = ?, icon = ?, catalogId = ? WHERE id = ?",
                arrayOf<Any?>(subject.color, subject.icon, subject.catalogId, subject.id))
        }
    }
}

val MIGRATION_4_5: Migration = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val hwCols = db.rows("PRAGMA table_info(homework)") { it.string("name") }.toSet()
        if ("title" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN title TEXT NOT NULL DEFAULT ''")
        if ("status" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN status TEXT NOT NULL DEFAULT 'NOT_STARTED'")
        db.execSQL("UPDATE homework SET status = 'DONE' WHERE done != 0")
        if ("archived" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
        if ("attachmentsJson" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN attachmentsJson TEXT NOT NULL DEFAULT '[]'")
        if ("subtasksJson" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN subtasksJson TEXT NOT NULL DEFAULT '[]'")
        if ("createdAt" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
        if ("updatedAt" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
        if ("sourceHash" !in hwCols) db.execSQL("ALTER TABLE homework ADD COLUMN sourceHash TEXT")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ai_sessions` (" +
                "`id` TEXT NOT NULL, `title` TEXT NOT NULL, `mode` TEXT NOT NULL, " +
                "`modelId` TEXT NOT NULL, `reasoningLevel` TEXT NOT NULL, `taskId` TEXT, " +
                "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ai_messages` (" +
                "`id` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `role` TEXT NOT NULL, " +
                "`content` TEXT NOT NULL, `authorLabel` TEXT NOT NULL, `attachmentsJson` TEXT NOT NULL, " +
                "`inputTokens` INTEGER NOT NULL, `outputTokens` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`sessionId`) REFERENCES `ai_sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_messages_sessionId` ON `ai_messages` (`sessionId`)")
    }
}

val MIGRATION_5_6: Migration = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val cols = db.rows("PRAGMA table_info(ai_sessions)") { it.string("name") }.toSet()
        if ("ownerKey" !in cols) {
            db.execSQL("ALTER TABLE ai_sessions ADD COLUMN ownerKey TEXT NOT NULL DEFAULT 'local'")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_sessions_ownerKey` ON `ai_sessions` (`ownerKey`)")
    }
}

/**
 * Version 7 adds composite read indices for AI session/message timelines and sorted grade queries.
 * Purely additive, zero table rebuild, 100% lossless migration.
 */
val MIGRATION_6_7: Migration = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_sessions_ownerKey_updatedAt` ON `ai_sessions` (`ownerKey`, `updatedAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ai_messages_sessionId_createdAt` ON `ai_messages` (`sessionId`, `createdAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_grades_epochDay_createdAt` ON `grades` (`epochDay`, `createdAt`)")
    }
}

/**
 * Version 8 adds offline incremental sync outbox & per-account sync cursor metadata.
 * Purely additive, zero data loss, full compatibility with all v1-v7 databases.
 */
val MIGRATION_7_8: Migration = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sync_outbox` (" +
                "`id` TEXT NOT NULL, `ownerKey` TEXT NOT NULL, `entityType` TEXT NOT NULL, " +
                "`entityClientId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, " +
                "`clientVersion` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                "`retryCount` INTEGER NOT NULL, `lastError` TEXT, PRIMARY KEY(`id`))"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_outbox_ownerKey_entityType_entityClientId` ON `sync_outbox` (`ownerKey`, `entityType`, `entityClientId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_outbox_ownerKey_updatedAt` ON `sync_outbox` (`ownerKey`, `updatedAt`)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sync_state` (" +
                "`ownerKey` TEXT NOT NULL, `lastServerSeq` INTEGER NOT NULL, `lastSyncedAtMs` INTEGER NOT NULL, " +
                "`localDataMigrated` INTEGER NOT NULL, `entityVersionsJson` TEXT NOT NULL, PRIMARY KEY(`ownerKey`))"
        )
    }
}

/**
 * Version 9 adds isolated external diary accounts, deduplication links, attendance records,
 * quarter/annual final grades, and digital homework (ЦДЗ) / study materials tables.
 * Purely additive, FK-enforced with cascading personal-data deletion, zero loss for v1–v8.
 */
val MIGRATION_8_9: Migration = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `diary_accounts` (" +
                "`id` TEXT NOT NULL, `ownerKey` TEXT NOT NULL, `providerId` TEXT NOT NULL, " +
                "`externalStudentId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `className` TEXT NOT NULL, " +
                "`schoolName` TEXT NOT NULL, `regionLabel` TEXT NOT NULL, `active` INTEGER NOT NULL, " +
                "`isSyntheticDemo` INTEGER NOT NULL, `autoSyncEnabled` INTEGER NOT NULL, " +
                "`notifyGrades` INTEGER NOT NULL, `notifyHomework` INTEGER NOT NULL, " +
                "`lastSyncedAtMs` INTEGER NOT NULL, `lastSyncStatus` TEXT NOT NULL, `lastSyncError` TEXT, " +
                "`syncCursor` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`))"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_diary_accounts_ownerKey_providerId_externalStudentId` ON `diary_accounts` (`ownerKey`, `providerId`, `externalStudentId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_diary_accounts_ownerKey_active` ON `diary_accounts` (`ownerKey`, `active`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `external_entity_links` (" +
                "`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `ownerKey` TEXT NOT NULL, " +
                "`providerId` TEXT NOT NULL, `entityType` TEXT NOT NULL, `externalId` TEXT NOT NULL, " +
                "`localEntityId` TEXT NOT NULL, `contentHash` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`accountId`) REFERENCES `diary_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_external_entity_links_accountId_entityType_externalId` ON `external_entity_links` (`accountId`, `entityType`, `externalId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_external_entity_links_accountId_entityType` ON `external_entity_links` (`accountId`, `entityType`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_external_entity_links_ownerKey_entityType_localEntityId` ON `external_entity_links` (`ownerKey`, `entityType`, `localEntityId`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `attendance_records` (" +
                "`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `ownerKey` TEXT NOT NULL, " +
                "`externalId` TEXT NOT NULL, `epochDay` INTEGER NOT NULL, `subjectId` TEXT, " +
                "`subjectName` TEXT NOT NULL, `lessonNumber` INTEGER, `status` TEXT NOT NULL, " +
                "`arrivalTime` TEXT NOT NULL, `departureTime` TEXT NOT NULL, `reason` TEXT NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`accountId`) REFERENCES `diary_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                "FOREIGN KEY(`subjectId`) REFERENCES `subjects`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_attendance_records_accountId_externalId` ON `attendance_records` (`accountId`, `externalId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_attendance_records_ownerKey_epochDay` ON `attendance_records` (`ownerKey`, `epochDay`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_attendance_records_subjectId` ON `attendance_records` (`subjectId`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `period_final_grades` (" +
                "`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `ownerKey` TEXT NOT NULL, " +
                "`externalId` TEXT NOT NULL, `subjectId` TEXT NOT NULL, `subjectName` TEXT NOT NULL, " +
                "`periodName` TEXT NOT NULL, `periodKind` TEXT NOT NULL, `gradeValue` INTEGER, " +
                "`weightedAverage` REAL, `startEpochDay` INTEGER, `endEpochDay` INTEGER, " +
                "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`accountId`) REFERENCES `diary_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                "FOREIGN KEY(`subjectId`) REFERENCES `subjects`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_period_final_grades_accountId_externalId` ON `period_final_grades` (`accountId`, `externalId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_period_final_grades_ownerKey_subjectId` ON `period_final_grades` (`ownerKey`, `subjectId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_period_final_grades_subjectId` ON `period_final_grades` (`subjectId`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `study_materials` (" +
                "`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `ownerKey` TEXT NOT NULL, " +
                "`externalId` TEXT NOT NULL, `subjectId` TEXT, `subjectName` TEXT NOT NULL, " +
                "`homeworkId` TEXT, `title` TEXT NOT NULL, `materialType` TEXT NOT NULL, " +
                "`url` TEXT NOT NULL, `status` TEXT NOT NULL, `dueEpochDay` INTEGER, " +
                "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`accountId`) REFERENCES `diary_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                "FOREIGN KEY(`subjectId`) REFERENCES `subjects`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL, " +
                "FOREIGN KEY(`homeworkId`) REFERENCES `homework`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_study_materials_accountId_externalId` ON `study_materials` (`accountId`, `externalId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_study_materials_ownerKey_dueEpochDay` ON `study_materials` (`ownerKey`, `dueEpochDay`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_study_materials_subjectId` ON `study_materials` (`subjectId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_study_materials_homeworkId` ON `study_materials` (`homeworkId`)")
    }
}

/**
 * Version 11 adds period-bound grade links (`grades.periodId`), academic period server metadata
 * (`externalId`, `isCurrent`, `orderIndex`), and lesson substitution flags (`replaced`, `replacementNote`).
 * Purely additive, zero table rebuilds, 100% lossless migration from v10.
 */
val MIGRATION_10_11: Migration = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val lessonCols = db.rows("PRAGMA table_info(lessons)") { it.string("name") }.toSet()
        if ("replaced" !in lessonCols) {
            db.execSQL("ALTER TABLE lessons ADD COLUMN replaced INTEGER NOT NULL DEFAULT 0")
        }
        if ("replacementNote" !in lessonCols) {
            db.execSQL("ALTER TABLE lessons ADD COLUMN replacementNote TEXT NOT NULL DEFAULT ''")
        }

        val gradeCols = db.rows("PRAGMA table_info(grades)") { it.string("name") }.toSet()
        if ("periodId" !in gradeCols) {
            db.execSQL("ALTER TABLE grades ADD COLUMN periodId TEXT")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_grades_periodId` ON `grades` (`periodId`)")

        val periodCols = db.rows("PRAGMA table_info(academic_periods)") { it.string("name") }.toSet()
        if ("externalId" !in periodCols) {
            db.execSQL("ALTER TABLE academic_periods ADD COLUMN externalId TEXT NOT NULL DEFAULT ''")
        }
        if ("isCurrent" !in periodCols) {
            db.execSQL("ALTER TABLE academic_periods ADD COLUMN isCurrent INTEGER NOT NULL DEFAULT 0")
        }
        if ("orderIndex" !in periodCols) {
            db.execSQL("ALTER TABLE academic_periods ADD COLUMN orderIndex INTEGER NOT NULL DEFAULT 0")
        }
    }
}

val MIGRATION_11_12: Migration = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE grades ADD COLUMN textValue TEXT")
        db.execSQL(
            "UPDATE grades SET epochDay = ? WHERE epochDay NOT BETWEEN ? AND ? AND epochDay != ?",
            arrayOf(UNKNOWN_GRADE_EPOCH_DAY, schoolDateRange.first, schoolDateRange.last, UNKNOWN_GRADE_EPOCH_DAY)
        )
        db.execSQL("ALTER TABLE grades ADD COLUMN workLabel TEXT")
        db.execSQL("ALTER TABLE grades ADD COLUMN teacherName TEXT")
        db.execSQL("ALTER TABLE grades ADD COLUMN lessonTopic TEXT")
        db.execSQL("ALTER TABLE period_final_grades ADD COLUMN textValue TEXT")
        db.execSQL("ALTER TABLE period_final_grades ADD COLUMN periodExternalId TEXT")
    }
}

private fun <T> SupportSQLiteDatabase.rows(sql: String, map: (Cursor) -> T): List<T> =
    query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(map(cursor))
        }
    }

private fun Cursor.index(name: String): Int = getColumnIndexOrThrow(name)
private fun Cursor.string(name: String): String = getString(index(name))
private fun Cursor.stringOrNull(name: String): String? = index(name).let { if (isNull(it)) null else getString(it) }
private fun Cursor.int(name: String): Int = getInt(index(name))
private fun Cursor.intOrNull(name: String): Int? = index(name).let { if (isNull(it)) null else getInt(it) }
private fun Cursor.long(name: String): Long = getLong(index(name))

val MIGRATION_12_13: Migration = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE homework ADD COLUMN diaryAssignedAt TEXT")
        db.execSQL("ALTER TABLE homework ADD COLUMN diaryModifiedAt TEXT")
        db.execSQL("ALTER TABLE homework ADD COLUMN diaryLessonStartMinute INTEGER")
    }
}

val MIGRATION_13_14: Migration = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE lessons ADD COLUMN diaryActivityKind TEXT")
        db.execSQL("ALTER TABLE homework ADD COLUMN diaryActivityKind TEXT")
        db.execSQL("ALTER TABLE grades ADD COLUMN diaryActivityKind TEXT")
    }
}


val MIGRATION_14_15: Migration = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE lessons ADD COLUMN diaryTeacherRef TEXT")
        // Rebuild both sides of the homework FK. Dropping the parent with the old
        // child in place would apply ON DELETE SET NULL to existing attachments.
        db.execSQL("CREATE TEMP TABLE saved_study_materials AS SELECT * FROM study_materials")
        db.execSQL("DROP TABLE study_materials")
        db.execSQL("""
            CREATE TABLE homework_new (
                id TEXT NOT NULL PRIMARY KEY, subjectId TEXT NOT NULL, text TEXT NOT NULL, dueDay INTEGER NOT NULL,
                notes TEXT NOT NULL, done INTEGER NOT NULL, title TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'NOT_STARTED', archived INTEGER NOT NULL DEFAULT 0,
                attachmentsJson TEXT NOT NULL DEFAULT '[]', subtasksJson TEXT NOT NULL DEFAULT '[]',
                createdAt INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0, sourceHash TEXT,
                diaryAssignedAt TEXT, diaryModifiedAt TEXT, diaryLessonStartMinute INTEGER, diaryActivityKind TEXT,
                diaryDoneKnown INTEGER, FOREIGN KEY(subjectId) REFERENCES subjects(id) ON UPDATE NO ACTION ON DELETE CASCADE
            )
        """.trimIndent())
        val homeworkColumns = "id, subjectId, text, dueDay, notes, done, title, status, archived, attachmentsJson," +
            "subtasksJson, createdAt, updatedAt, sourceHash, diaryAssignedAt, diaryModifiedAt, diaryLessonStartMinute, diaryActivityKind"
        db.execSQL("INSERT INTO homework_new ($homeworkColumns) SELECT $homeworkColumns FROM homework")
        db.execSQL("DROP TABLE homework")
        db.execSQL("ALTER TABLE homework_new RENAME TO homework")
        db.execSQL("CREATE INDEX index_homework_subjectId ON homework(subjectId)")
        db.execSQL("CREATE INDEX index_homework_dueDay ON homework(dueDay)")
        db.execSQL("""
            CREATE TABLE study_materials (
                id TEXT NOT NULL PRIMARY KEY, accountId TEXT NOT NULL, ownerKey TEXT NOT NULL,
                externalId TEXT NOT NULL, subjectId TEXT, subjectName TEXT NOT NULL, homeworkId TEXT,
                title TEXT NOT NULL, materialType TEXT NOT NULL, url TEXT NOT NULL, status TEXT NOT NULL,
                dueEpochDay INTEGER, updatedAt INTEGER NOT NULL, lessonId TEXT,
                FOREIGN KEY(accountId) REFERENCES diary_accounts(id) ON UPDATE NO ACTION ON DELETE CASCADE,
                FOREIGN KEY(subjectId) REFERENCES subjects(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                FOREIGN KEY(lessonId) REFERENCES lessons(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                FOREIGN KEY(homeworkId) REFERENCES homework(id) ON UPDATE NO ACTION ON DELETE SET NULL
            )
        """.trimIndent())
        val materialColumns = "id, accountId, ownerKey, externalId, subjectId, subjectName, homeworkId, title, materialType, url, status, dueEpochDay, updatedAt"
        db.execSQL("INSERT INTO study_materials ($materialColumns) SELECT $materialColumns FROM saved_study_materials")
        db.execSQL("DROP TABLE saved_study_materials")
        db.execSQL("CREATE UNIQUE INDEX index_study_materials_accountId_externalId ON study_materials(accountId, externalId)")
        db.execSQL("CREATE INDEX index_study_materials_ownerKey_dueEpochDay ON study_materials(ownerKey, dueEpochDay)")
        db.execSQL("CREATE INDEX index_study_materials_subjectId ON study_materials(subjectId)")
        db.execSQL("CREATE INDEX index_study_materials_homeworkId ON study_materials(homeworkId)")
        db.execSQL("CREATE INDEX index_study_materials_lessonId ON study_materials(lessonId)")
    }
}

/**
 * Historical Room Migration 9 -> 10 retained so legacy v9 databases upgrade sequentially
 * through v16 and cleanly drop removed communication tables in [MIGRATION_16_17].
 */
val MIGRATION_9_10: Migration = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `social_conversations_cache` (" +
                "`id` TEXT NOT NULL, `ownerUserId` TEXT NOT NULL, `peerUserId` TEXT NOT NULL, " +
                "`peerUsername` TEXT NOT NULL, `peerDisplayName` TEXT NOT NULL, `peerAvatarMediaId` TEXT NOT NULL, " +
                "`pinned` INTEGER NOT NULL, `muted` INTEGER NOT NULL, `unreadCount` INTEGER NOT NULL, " +
                "`canSend` INTEGER NOT NULL, `blocked` INTEGER NOT NULL, `areFriends` INTEGER NOT NULL, " +
                "`lastMessagePreview` TEXT NOT NULL, `lastMessageType` TEXT NOT NULL, " +
                "`lastMessageAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_social_conversations_cache_ownerUserId_pinned_lastMessageAtMs` ON `social_conversations_cache` (`ownerUserId`, `pinned`, `lastMessageAtMs`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `social_messages_cache` (" +
                "`localId` TEXT NOT NULL, `ownerUserId` TEXT NOT NULL, `serverId` TEXT NOT NULL, " +
                "`conversationId` TEXT NOT NULL, `seq` INTEGER NOT NULL, `senderUserId` TEXT NOT NULL, " +
                "`clientMessageId` TEXT NOT NULL, `messageType` TEXT NOT NULL, `bodyText` TEXT NOT NULL, " +
                "`payloadJson` TEXT NOT NULL, `attachmentsJson` TEXT NOT NULL, `replyToMessageId` TEXT, " +
                "`replyPreviewJson` TEXT, `status` TEXT NOT NULL, `editedAtMs` INTEGER, " +
                "`deleted` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`localId`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_social_messages_cache_conversationId_seq` ON `social_messages_cache` (`conversationId`, `seq`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_social_messages_cache_conversationId_createdAtMs` ON `social_messages_cache` (`conversationId`, `createdAtMs`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_social_messages_cache_ownerUserId_conversationId_clientMessageId` ON `social_messages_cache` (`ownerUserId`, `conversationId`, `clientMessageId`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `social_friends_cache` (" +
                "`ownerUserId` TEXT NOT NULL, `userId` TEXT NOT NULL, `username` TEXT NOT NULL, " +
                "`displayName` TEXT NOT NULL, `bio` TEXT NOT NULL, `avatarMediaId` TEXT NOT NULL, " +
                "`conversationId` TEXT NOT NULL, `pinned` INTEGER NOT NULL, `muted` INTEGER NOT NULL, " +
                "`permissionsJson` TEXT NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`ownerUserId`, `userId`))"
        )

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `social_outbox` (" +
                "`clientMessageId` TEXT NOT NULL, `ownerUserId` TEXT NOT NULL, `conversationId` TEXT NOT NULL, " +
                "`messageType` TEXT NOT NULL, `bodyText` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, " +
                "`localFilePathsJson` TEXT NOT NULL, `attachmentMetaJson` TEXT NOT NULL, `replyToMessageId` TEXT, " +
                "`retryCount` INTEGER NOT NULL, `lastError` TEXT, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`clientMessageId`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_social_outbox_ownerUserId_createdAtMs` ON `social_outbox` (`ownerUserId`, `createdAtMs`)")
    }
}

/**
 * Version 17 removes all communication subsystem tables (`social_*`) introduced in 1.9 Beta / 2.x.
 * Strictly preserves all schedule, grades, homework, AI, sync, diary, and attendance tables.
 */
val MIGRATION_16_17: Migration = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS `social_conversations_cache`")
        db.execSQL("DROP TABLE IF EXISTS `social_messages_cache`")
        db.execSQL("DROP TABLE IF EXISTS `social_friends_cache`")
        db.execSQL("DROP TABLE IF EXISTS `social_outbox`")
        db.execSQL("DROP TABLE IF EXISTS `social_sync_state`")
    }
}

val MIGRATION_15_16: Migration = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE attendance_records ADD COLUMN lessonExternalId TEXT")
        db.execSQL("ALTER TABLE attendance_records ADD COLUMN isPlanned INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE attendance_records ADD COLUMN absenceReasonId TEXT")
        db.execSQL("ALTER TABLE attendance_records ADD COLUMN source TEXT NOT NULL DEFAULT ''")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `notification_ledger` (
                `ownerKey` TEXT NOT NULL,
                `kind` TEXT NOT NULL,
                `itemKey` TEXT NOT NULL,
                `notifiedAtMs` INTEGER NOT NULL,
                PRIMARY KEY(`ownerKey`, `kind`, `itemKey`)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_notification_ledger_ownerKey_kind_notifiedAtMs` ON `notification_ledger` (`ownerKey`, `kind`, `notifiedAtMs`)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `social_sync_state` (
                `userId` TEXT NOT NULL,
                `lastSeq` INTEGER NOT NULL DEFAULT 0,
                `baselineSeeded` INTEGER NOT NULL DEFAULT 0,
                `updatedAtMs` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`userId`)
            )
            """.trimIndent()
        )
    }
}
