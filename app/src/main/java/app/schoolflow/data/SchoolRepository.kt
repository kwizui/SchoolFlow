package app.schoolflow.data

import android.content.ContentResolver
import android.net.Uri
import androidx.room.withTransaction
import app.schoolflow.ai.AiPreferences
import app.schoolflow.domain.BackupBundle
import app.schoolflow.domain.BackupFormat
import app.schoolflow.domain.DateSpan
import app.schoolflow.domain.InvalidData
import app.schoolflow.domain.Issue
import app.schoolflow.domain.MeshReadOnly
import app.schoolflow.domain.MeshProtection
import app.schoolflow.domain.presentationData
import app.schoolflow.domain.removeSubject
import app.schoolflow.domain.isMandatoryNonAttestedName
import app.schoolflow.domain.isActiveMesh
import app.schoolflow.domain.preserveMeshData
import app.schoolflow.domain.requireMeshReadOnly
import app.schoolflow.domain.validate
import app.schoolflow.widget.WidgetLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SchoolRepository @Inject constructor(private val db: SchoolDatabase, private val aiPreferences: AiPreferences? = null) {
    private val dao = db.school()
    val data = db.invalidationTracker.createFlow(
        "subjects", "overrides", "lessons", "grade_types",
        "grades", "academic_years", "academic_periods", "holidays", "homework", "app_config", "external_entity_links", "diary_accounts", "period_final_grades"
    ).map {
        displaySnapshot()
    }.retryWhen { cause, attempt ->
        if (cause is CancellationException) {
            false
        } else {
            runCatching {
                android.util.Log.w("SchoolRepository", "Display flow error (attempt ${attempt + 1}): ${cause.javaClass.simpleName}")
            }
            delay((500L * (attempt + 1)).coerceAtMost(5_000L))
            attempt < 3
        }
    }.catch { cause ->
        runCatching {
            android.util.Log.w("SchoolRepository", "Display flow isolated failure: ${cause.javaClass.simpleName}")
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun snapshot(): SchoolData = db.withTransaction { read() }

    internal suspend fun displaySnapshot(): SchoolData = db.withTransaction {
        read().copy(
            journalLinks = db.diary().journalLinks(),
            journalFinalGrades = db.diary().journalFinalGrades(),
            managedSubjectIds = db.diary().managedSubjectIds().toSet(),
            meshScheduleClock = activeMeshAccounts().isNotEmpty()
        ).presentationData()
    }

    suspend fun config(): AppConfig = db.withTransaction { readConfig() }

    internal suspend fun widgetSnapshot(schedule: Boolean, week: DateSpan?, latest: Boolean, tasks: Boolean): SchoolData = db.withTransaction {
        val managedIds = db.diary().managedSubjectIds().toSet()
        val supportingLessons = if (schedule || managedIds.isNotEmpty()) dao.lessons() else emptyList()
        val supportingSubjects = if (schedule || managedIds.isNotEmpty()) dao.subjects() else emptyList()
        val attested = if (supportingSubjects.any { isMandatoryNonAttestedName(it.name) }) {
            dao.gradedSubjectIds().toSet()
        } else emptySet()
        val visibility = SchoolData(subjects = supportingSubjects, lessons = supportingLessons, managedSubjectIds = managedIds)
            .presentationData(attested)
        val hasHiddenGrades = visibility.hiddenDiarySubjectIds.isNotEmpty() || visibility.lessons.size != supportingLessons.size
        val recent = if (!latest) emptyList() else if (!hasHiddenGrades) dao.latestWidgetGrades() else {
            visibility.copy(lessons = supportingLessons, grades = dao.grades()).presentationData(attested).grades.take(5)
        }
        val recentIds = recent.mapTo(mutableSetOf()) { it.id }
        SchoolData(
            subjects = supportingSubjects,
            overrides = if (schedule) dao.overrides() else emptyList(),
            lessons = supportingLessons,
            grades = recent + week?.let { span ->
                    dao.gradesInRange(span.start.toEpochDay(), span.end.toEpochDay()).filterNot { it.id in recentIds }
                }.orEmpty(),
            years = if (schedule) dao.years() else emptyList(),
            holidays = if (schedule) dao.holidays() else emptyList(),
            homework = if (tasks) dao.homework() else emptyList(),
            config = readConfig(),
            managedSubjectIds = managedIds,
            meshScheduleClock = activeMeshAccounts().isNotEmpty()
        ).presentationData(attested).let { if (schedule) it else it.copy(lessons = emptyList()) }
    }

    @Volatile internal var onDataChanged: (suspend (SchoolData, SchoolData) -> Unit)? = null

    suspend fun edit(transform: (SchoolData) -> SchoolData) = applyEdit(fromDiary = false, transform = transform)

    internal suspend fun setHomeworkDone(homeworkId: String, done: Boolean) {
        val (old, next) = db.withTransaction {
            val current = dao.homework().firstOrNull { it.id == homeworkId } ?: return@withTransaction null to null
            val owner = aiPreferences?.snapshot()?.currentOwnerKey ?: "local"
            val isDiaryLinked = db.diary().isEntityLinkedForOwner(owner, "homework", homeworkId)
            val nextStatus = if (done) TaskStatus.DONE else TaskStatus.NOT_STARTED
            val nextSourceHash = if (isDiaryLinked) {
                if (done) LOCAL_HOMEWORK_DONE else LOCAL_HOMEWORK_UNDONE
            } else current.sourceHash
            if (current.done == done && current.status == nextStatus && current.sourceHash == nextSourceHash) {
                return@withTransaction null to null
            }
            val prev = if (onDataChanged != null) read() else null
            val updated = current.copy(
                done = done,
                status = nextStatus,
                sourceHash = nextSourceHash,
                updatedAt = maxOf(current.updatedAt, System.currentTimeMillis())
            )
            dao.putHomework(listOf(updated))
            if (prev != null) {
                prev to prev.copy(homework = prev.homework.map { if (it.id == homeworkId) updated else it })
            } else null to null
        }
        if (old != null && next != null) dispatchDataChanged(old, next)
    }

    internal suspend fun editHomework(transform: (SchoolData) -> SchoolData) {
        val (old, next) = db.withTransaction {
            if (activeMeshProtection() != null) throw MeshReadOnly()
            val prev = read()
            val updated = transform(prev).validate()
            write(prev, updated)
            prev to updated
        }
        dispatchDataChanged(old, next)
    }

    internal suspend fun editFromDiary(transform: (SchoolData) -> SchoolData) = applyEdit(fromDiary = true, transform = transform)

    internal suspend fun deleteLocalSubject(subjectId: String) =
        applyEdit(fromDiary = false, localSubjectId = subjectId) { it.removeSubject(subjectId) }

    private suspend fun dispatchDataChanged(old: SchoolData, next: SchoolData) {
        try {
            onDataChanged?.invoke(old, next)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A cloud queue failure must not discard the committed local edit.
        }
    }

    private suspend fun applyEdit(fromDiary: Boolean, localSubjectId: String? = null, transform: (SchoolData) -> SchoolData) {
        val (old, next) = db.withTransaction {
            val prev = read()
            val updated = transform(prev).validate()
            if (localSubjectId != null) {
                if (localSubjectId in db.diary().managedSubjectIds()) throw MeshReadOnly()
            } else if (!fromDiary) {
                activeMeshProtection()?.let { updated.requireMeshReadOnly(prev, it) }
            }
            write(prev, updated)
            prev to updated
        }
        dispatchDataChanged(old, next)
    }

    suspend fun erase() = db.withTransaction {
        if (activeMeshProtection() != null) throw MeshReadOnly()
        replace(SchoolData())
    }

    suspend fun export(resolver: ContentResolver, uri: Uri) = export(resolver, uri, null)

    internal suspend fun export(resolver: ContentResolver, uri: Uri, widgets: WidgetLibrary?) = withContext(Dispatchers.IO) {
        val content = BackupFormat.encode(snapshot(), widgets)
        resolver.openOutputStream(uri, "wt")?.bufferedWriter(Charsets.UTF_8)?.use { it.write(content) }
            ?: throw IOException("Cannot open destination")
    }

    suspend fun readBackup(resolver: ContentResolver, uri: Uri): SchoolData = readBackupBundle(resolver, uri).data

    internal suspend fun readBackupBundle(resolver: ContentResolver, uri: Uri): BackupBundle = withContext(Dispatchers.IO) {
        BackupFormat.decodeBundle(readStream(resolver, uri))
    }

    private fun readStream(resolver: ContentResolver, uri: Uri): String = resolver.openInputStream(uri)?.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var size = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            if (size > BackupFormat.MAX_BYTES) throw InvalidData(Issue.SIZE)
            output.write(buffer, 0, count)
        }
        output.toString(Charsets.UTF_8.name())
    } ?: throw IOException("Cannot open source")

    suspend fun restore(data: SchoolData) = db.withTransaction {
        val next = data.validate()
        val protection = activeMeshProtection()
        if (protection == null) replace(next) else {
            val old = read()
            next.requireMeshReadOnly(old, protection)
            write(old, next)
        }
    }

    internal suspend fun restoreFromCloud(data: SchoolData) = db.withTransaction {
        val protection = activeMeshProtection()
        val old = read()
        if (protection == null) {
            // Use diff-based write() so surviving homework/lesson rows are never DELETEd
            // (which would cascade ON DELETE SET NULL onto study_materials links).
            write(old, data.validate())
        } else {
            val next = data.preserveMeshData(old, protection)
            write(old, next.validate())
        }
    }

    private suspend fun activeMeshAccounts(): List<DiaryAccountEntity> {
        val owner = aiPreferences?.snapshot()?.currentOwnerKey ?: "local"
        return db.diary().accountsForOwner(owner).filter { it.isActiveMesh(owner) }
    }

    private suspend fun activeMeshProtection(): MeshProtection? {
        val diary = db.diary()
        val accounts = activeMeshAccounts()
        if (accounts.isEmpty()) return null
        val homework = accounts.flatMap { diary.linksForAccountAndType(it.id, "homework") }
        val subjects = accounts.flatMap { diary.linksForAccountAndType(it.id, "subject") }
        return MeshProtection(homework.mapTo(hashSetOf()) { it.localEntityId }, subjects.mapTo(hashSetOf()) { it.localEntityId })
    }

    private suspend fun read() = with(dao) {
        val cfg = readConfig()
        SchoolData(
            subjects = subjects(),
            overrides = overrides(),
            lessons = lessons(),
            gradeTypes = gradeTypes().ifEmpty { standardTypes },
            grades = grades(),
            years = years(),
            periods = periods(),
            holidays = holidays(),
            homework = homework(),
            config = cfg,
            scheduleSource = cfg.scheduleSource
        )
    }

    private suspend fun readConfig() =
        dao.config()?.let {
            runCatching { BackupFormat.tolerant.decodeFromString<AppConfig>(it.json) }.getOrNull()
        } ?: AppConfig()

    private suspend fun write(old: SchoolData, new: SchoolData) {
        fun <T, K> changed(previous: List<T>, next: List<T>, key: (T) -> K): List<T> {
            val byKey = previous.associateBy(key)
            return next.filter { byKey[key(it)] != it }
        }

        fun <T, K> deleted(previous: List<T>, next: List<T>, key: (T) -> K): List<T> {
            val finalKeys = next.mapTo(mutableSetOf(), key)
            return previous.filter { key(it) !in finalKeys }
        }

        // Insert referenced rows before rows that may point to a new parent.
        changed(old.subjects, new.subjects) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putSubjects(it) }
        val changedOverrides = changed(old.overrides, new.overrides) { it.id }
        val deletedOverrides = deleted(old.overrides, new.overrides) { it.id }
        val changedOverrideDays = changedOverrides.mapTo(mutableSetOf()) { it.epochDay }
        val conflictingOverrides = deletedOverrides.filter { it.epochDay in changedOverrideDays }
        val preDeletedLessonIds = if (conflictingOverrides.isNotEmpty()) {
            // Room @Upsert catches UNIQUE(epochDay) collisions and runs UPDATE WHERE id = newId (0 rows),
            // leaving the new override ID absent when putLessons runs (FK constraint 787).
            // Detach surviving lessons first so removing the old override never cascades ON DELETE CASCADE
            // onto them and nulls out grades.lessonId / study_materials.lessonId; putLessons re-attaches them below.
            val conflictIds = conflictingOverrides.mapTo(mutableSetOf()) { it.id }
            val deletedLessonIds = deleted(old.lessons, new.lessons) { it.id }.mapTo(mutableSetOf()) { it.id }
            val survivingConflictLessons = old.lessons.filter { it.overrideId in conflictIds && it.id !in deletedLessonIds }
            if (survivingConflictLessons.isNotEmpty()) {
                survivingConflictLessons.map { it.id }.chunked(400).forEach { chunk ->
                    val placeholders = chunk.joinToString(",") { "?" }
                    db.openHelper.writableDatabase.execSQL(
                        "UPDATE lessons SET overrideId = NULL WHERE id IN ($placeholders)",
                        chunk.toTypedArray()
                    )
                }
            }
            val conflictLessons = deleted(old.lessons, new.lessons) { it.id }
                .filter { it.overrideId in conflictIds }
            if (conflictLessons.isNotEmpty()) dao.removeLessons(conflictLessons)
            dao.removeOverrides(conflictingOverrides)
            conflictLessons.mapTo(mutableSetOf()) { it.id }
        } else emptySet()
        changedOverrides.takeIf { it.isNotEmpty() }?.let { dao.putOverrides(it) }
        val storedGradeTypes = dao.gradeTypes()
        if (storedGradeTypes.isEmpty() || storedGradeTypes != new.gradeTypes) {
            changed(storedGradeTypes, new.gradeTypes) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putGradeTypes(it) }
        }
        changed(old.years, new.years) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putYears(it) }

        // Move dependent records before deleting their old parents.
        changed(old.lessons, new.lessons) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putLessons(it) }
        changed(old.grades, new.grades) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putGrades(it) }
        changed(old.periods, new.periods) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putPeriods(it) }
        changed(old.holidays, new.holidays) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putHolidays(it) }
        changed(old.homework, new.homework) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.putHomework(it) }

        deleted(old.grades, new.grades) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removeGrades(it) }
        deleted(old.homework, new.homework) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removeHomework(it) }
        deleted(old.lessons, new.lessons) { it.id }.filterNot { it.id in preDeletedLessonIds }.takeIf { it.isNotEmpty() }?.let { dao.removeLessons(it) }
        deletedOverrides.filterNot { it.epochDay in changedOverrideDays }.takeIf { it.isNotEmpty() }?.let { dao.removeOverrides(it) }
        deleted(old.periods, new.periods) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removePeriods(it) }
        deleted(old.holidays, new.holidays) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removeHolidays(it) }
        deleted(old.years, new.years) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removeYears(it) }
        deleted(old.subjects, new.subjects) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removeSubjects(it) }
        deleted(old.gradeTypes, new.gradeTypes) { it.id }.takeIf { it.isNotEmpty() }?.let { dao.removeGradeTypes(it) }
        val nextConfig = if (new.config.scheduleSource != new.scheduleSource) {
            new.config.copy(scheduleSource = new.scheduleSource)
        } else new.config
        if (old.config != nextConfig) dao.putConfig(ConfigEntity(json = BackupFormat.json.encodeToString(nextConfig)))
    }

    private suspend fun replace(new: SchoolData) {
        // Clear in dependency order inside the same Room transaction. A restore can
        // change a unique date-to-ID association or reuse IDs with different parents.
        db.openHelper.writableDatabase.execSQL("DELETE FROM grades")
        db.openHelper.writableDatabase.execSQL("DELETE FROM homework")
        db.openHelper.writableDatabase.execSQL("DELETE FROM lessons")
        db.openHelper.writableDatabase.execSQL("DELETE FROM overrides")
        db.openHelper.writableDatabase.execSQL("DELETE FROM academic_periods")
        db.openHelper.writableDatabase.execSQL("DELETE FROM holidays")
        db.openHelper.writableDatabase.execSQL("DELETE FROM academic_years")
        // Preserve subject rows that are reused so Room keeps their diary finals and attendance.
        val existingSubjects = dao.subjects()
        db.openHelper.writableDatabase.execSQL("DELETE FROM grade_types")
        db.openHelper.writableDatabase.execSQL("DELETE FROM app_config")
        write(SchoolData(subjects = existingSubjects, gradeTypes = emptyList()), new)
    }
}
