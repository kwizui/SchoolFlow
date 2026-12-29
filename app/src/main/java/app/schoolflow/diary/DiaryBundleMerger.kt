package app.schoolflow.diary

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.ExternalEntityLinkEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HolidayEntity
import app.schoolflow.data.HolidayKind
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.ScheduleOverrideEntity
import app.schoolflow.data.ScheduleSource
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.TaskStatus
import app.schoolflow.data.newId
import app.schoolflow.data.standardTypes
import app.schoolflow.data.styledSubject
import app.schoolflow.domain.isKnownDiarySubjectName
import app.schoolflow.domain.extractPeriodOrdinal
import app.schoolflow.domain.meshScheduleZone
import app.schoolflow.domain.MAX_LESSONS
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale

internal data class DiaryMergeResult(
    val nextData: SchoolData,
    val links: List<ExternalEntityLinkEntity>,
    val attendance: List<AttendanceRecordEntity>,
    val periodFinalGrades: List<PeriodFinalGradeEntity>,
    val studyMaterials: List<StudyMaterialEntity>,
    val outcome: DiarySyncOutcome,
    val removedLinks: List<ExternalEntityLinkEntity> = emptyList(),
    val removedAttendanceIds: List<String> = emptyList()
)

/**
 * Pure, deterministic merger converting a normalized [DiarySyncBundle] into validated
 * [SchoolData] plus Room diary entities and deduplicated [ExternalEntityLinkEntity] rows.
 *
 * Guarantees invariants required by both `SchoolData.validate()` and Room unique/FK indices:
 * - Canonical [SubjectCatalog] deduplication (prevents e.g. «Физическая культура» + «Физкультура»
 *   or «Английский язык» + «Иностранный язык» from creating duplicate subject names).
 * - Unique `(accountId, entityType, externalId)` link rows.
 * - Unique `(accountId, externalId)` attendance, period-final, and study-material rows matched
 *   by `accountId` (never `ownerKey`) so account adoption never causes secondary-index collisions.
 * - Validated `subjectId` and `homeworkId` foreign keys, finite weights, clamped dates, and
 *   non-overlapping lesson intervals with coerced breaks.
 */
internal object DiaryBundleMerger {
    private val minEpochDay = LocalDate.of(1900, 1, 1).toEpochDay()
    private val maxEpochDay = LocalDate.of(2200, 12, 31).toEpochDay()

    fun merge(
        account: DiaryAccountEntity,
        bundle: DiarySyncBundle,
        current: SchoolData,
        initialLinks: List<ExternalEntityLinkEntity>,
        existingAttendanceRows: List<AttendanceRecordEntity>,
        existingFinalRows: List<PeriodFinalGradeEntity>,
        existingMaterialRows: List<StudyMaterialEntity>,
        now: Long = System.currentTimeMillis()
    ): DiaryMergeResult {
        val owner = account.ownerKey
        val existingLinks = initialLinks
            .associateBy { "${it.entityType}:${it.externalId}" }
            .toMutableMap()
        val updatedLinks = linkedMapOf<String, ExternalEntityLinkEntity>()

        var subjectsImported = 0
        var lessonsImported = 0
        var gradesAdded = 0
        var gradesUpdated = 0
        var homeworkAdded = 0
        var homeworkUpdated = 0
        var unchangedSkipped = 0
        val newGradesPreview = mutableListOf<String>()
        val newHomeworkPreview = mutableListOf<String>()
        val newGradeEntries = mutableListOf<Pair<String, String>>()
        val newHomeworkEntries = mutableListOf<Pair<String, String>>()

        val subjectExtToLocal = mutableMapOf<String, String>()
        val recoveredSubjectIds = mutableMapOf<String, String>()
        val homeworkExtToLocal = mutableMapOf<String, String>()

        val subjectsMap = current.subjects.associateBy { it.id }.toMutableMap()
        val subjectsByLowerName = current.subjects.associateBy { it.name.trim().lowercase(Locale.ROOT) }.toMutableMap()

        fun resolveOrAddSubject(extId: String, name: String): String {
            val supplied = name.trim().take(200).takeIf(::isKnownDiarySubjectName)
            val safeExtId = extId.trim().ifBlank { "name:${supplied.orEmpty().lowercase(Locale.ROOT)}" }.take(120)
            val cleanName = supplied ?: "Предмет · $safeExtId"
            val linkKey = "subject:$safeExtId"
            val existingLink = existingLinks[linkKey]
            val previous = existingLink?.localEntityId?.let(subjectsMap::get)
            val candidate = styledSubject(cleanName)
            val target = candidate.name.trim().take(200).ifBlank { cleanName }
            val namedMatch = if (supplied == null) subjectsByLowerName[target.lowercase(Locale.ROOT)]
                else SubjectCatalog.existing(subjectsMap.values, cleanName)
                    ?: subjectsByLowerName[cleanName.lowercase(Locale.ROOT)]
                    ?: subjectsByLowerName[target.lowercase(Locale.ROOT)]
            val localId = when {
                previous != null && isKnownDiarySubjectName(previous.name) -> previous.id
                previous != null && supplied == null -> previous.id
                namedMatch != null -> {
                    if (previous != null && previous.id != namedMatch.id &&
                        initialLinks.count { it.entityType == "subject" && it.localEntityId == previous.id } == 1) {
                        recoveredSubjectIds[previous.id] = namedMatch.id
                    }
                    namedMatch.id
                }
                previous != null -> {
                    val canRename = subjectsMap.values.none {
                        it.id != previous.id && it.name.trim().equals(target, ignoreCase = true)
                    }
                    if (canRename) {
                        val oldKey = previous.name.trim().lowercase(Locale.ROOT)
                        if (subjectsByLowerName[oldKey]?.id == previous.id) {
                            subjectsByLowerName.remove(oldKey)
                        }
                        val renamed = previous.copy(name = target, catalogId = candidate.catalogId, color = candidate.color, icon = candidate.icon)
                        subjectsMap[previous.id] = renamed
                        subjectsByLowerName[target.lowercase(Locale.ROOT)] = renamed
                    }
                    previous.id
                }
                else -> {
                    val created = candidate.copy(name = target)
                    subjectsMap[created.id] = created
                    subjectsByLowerName[target.lowercase(Locale.ROOT)] = created
                    subjectsImported++
                    created.id
                }
            }
            subjectsByLowerName.putIfAbsent(cleanName.lowercase(Locale.ROOT), subjectsMap.getValue(localId))
            if (existingLink == null || existingLink.localEntityId != localId) {
                val hash = sha256("subject|$safeExtId|$cleanName")
                val link = ExternalEntityLinkEntity(
                    id = existingLink?.id ?: newId(), accountId = account.id, ownerKey = owner, providerId = account.providerId,
                    entityType = "subject", externalId = safeExtId, localEntityId = localId, contentHash = hash, updatedAt = now
                )
                existingLinks[linkKey] = link
                updatedLinks[linkKey] = link
            }
            subjectExtToLocal[extId] = localId
            subjectExtToLocal[safeExtId] = localId
            return localId
        }

        // 1. Subjects
        bundle.subjects.sortedByDescending { it.listed }.forEach { subject ->
            val localId = resolveOrAddSubject(subject.externalId, subject.name)
            if (subject.listed) {
                val listedName = subject.name.trim().take(200)
                val saved = subjectsMap.getValue(localId)
                if (isKnownDiarySubjectName(listedName) && listedName.length > saved.name.length &&
                    subjectsMap.values.none { it.id != localId && it.name.trim().equals(listedName, ignoreCase = true) } &&
                    subjectsByLowerName[listedName.lowercase(Locale.ROOT)]?.id.let { it == null || it == localId }) {
                    val oldKey = saved.name.trim().lowercase(Locale.ROOT)
                    if (subjectsByLowerName[oldKey]?.id == localId) {
                        subjectsByLowerName.remove(oldKey)
                    }
                    val official = saved.copy(name = listedName)
                    subjectsMap[localId] = official
                    subjectsByLowerName[listedName.lowercase(Locale.ROOT)] = official
                }
                val externalId = subject.externalId.take(120)
                val key = "$curriculumSubjectLink:$externalId"
                val previous = existingLinks[key]
                if (previous?.localEntityId != localId) {
                    val link = ExternalEntityLinkEntity(
                        id = previous?.id ?: newId(), accountId = account.id, ownerKey = owner, providerId = account.providerId,
                        entityType = curriculumSubjectLink, externalId = externalId, localEntityId = localId,
                        contentHash = sha256("curriculum|$externalId"), updatedAt = now
                    )
                    existingLinks[key] = link
                    updatedLinks[key] = link
                }
            }
        }

        // 1.5 Academic system, years, and periods (quarters / trimesters / halves from server)
        val yearsMap = current.years.associateBy { it.id }.toMutableMap()
        val periodsMap = current.periods.associateBy { it.id }.toMutableMap()
        val periodExtToLocal = mutableMapOf<String, String>()
        var resolvedAcademicSystem: PeriodKind? = bundle.academicSystem?.let(::toPeriodKind)
            ?: current.config.academicSystem

        data class ParsedPeriod(
            val raw: ExternalAcademicPeriod,
            val kind: PeriodKind,
            val startDay: Long,
            val endDay: Long
        )
        val parsedPeriods = bundle.academicPeriods.mapNotNull { p ->
            val kind = toPeriodKind(p.kind) ?: return@mapNotNull null
            val start = runCatching { LocalDate.parse(p.startDateIso).toEpochDay() }.getOrNull()
                ?.takeIf { it in minEpochDay..maxEpochDay } ?: return@mapNotNull null
            val end = runCatching { LocalDate.parse(p.endDateIso).toEpochDay() }.getOrNull()
                ?.takeIf { it in start..maxEpochDay } ?: return@mapNotNull null
            ParsedPeriod(p, kind, start, end)
        }.distinctBy { it.raw.externalId.take(120) }

        if (parsedPeriods.isNotEmpty()) {
            if (bundle.academicSystem == null) {
                resolvedAcademicSystem = parsedPeriods
                    .groupingBy { it.kind }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key
                    ?: resolvedAcademicSystem
            }
            // A response can contain periods from several academic years. Group the observed spans
            // by academic session before creating years, keeping the actual server boundaries.
            parsedPeriods.groupBy {
                val start = LocalDate.ofEpochDay(it.startDay)
                if (start.monthValue >= 8) start.year else start.year - 1
            }.values.forEach { session ->
                val start = session.minOf { it.startDay }
                val end = session.maxOf { it.endDay }
                if (yearsMap.values.none { it.startDay <= end && it.endDay >= start }) {
                    val created = AcademicYearEntity(id = newId(), startDay = start, endDay = end)
                    yearsMap[created.id] = created
                }
            }

            val sortedPeriods = parsedPeriods.sortedWith(
                compareBy<ParsedPeriod>({ it.kind.ordinal }, { it.startDay }, { it.raw.orderIndex })
            )
            val todayEpoch = if (bundle.providerId == DiaryProviderId.MESH) LocalDate.now(meshScheduleZone).toEpochDay() else LocalDate.now().toEpochDay()
            val serverHasCoveringToday = sortedPeriods.any { todayEpoch in it.startDay..it.endDay }
            val preLinkedPeriodIds = existingLinks.values
                .filter { it.entityType == "academic_period" }
                .mapTo(mutableSetOf()) { it.localEntityId }
            val usedTargetIds = mutableSetOf<String>()

            // Sort periods chronologically by kind so non-overlap checks are deterministic
            data class PlannedPeriod(
                val fallbackIdx: Int,
                val pp: ParsedPeriod,
                val periodYear: AcademicYearEntity,
                val clampedStart: Long,
                val clampedEnd: Long,
                val safeExtId: String,
                val linkKey: String,
                val existingLink: ExternalEntityLinkEntity?,
                val targetId: String,
                val ordinal: Int?
            )
            val plannedPeriods = mutableListOf<PlannedPeriod>()
            sortedPeriods.forEachIndexed { fallbackIdx, pp ->
                // Match each period to its own covering/overlapping academic year so periods outside
                // the primary year are never silently clamped and dropped.
                val matchingYears = yearsMap.values.filter {
                    it.startDay <= pp.endDay && it.endDay >= pp.startDay
                }
                val periodYear: AcademicYearEntity = if (matchingYears.isNotEmpty()) {
                    val chosen = matchingYears.maxByOrNull { y ->
                        val ovStart = maxOf(y.startDay, pp.startDay)
                        val ovEnd = minOf(y.endDay, pp.endDay)
                        (ovEnd - ovStart + 1L).coerceAtLeast(0L)
                    } ?: matchingYears.first()
                    val desiredStart = minOf(chosen.startDay, pp.startDay)
                    val desiredEnd = maxOf(chosen.endDay, pp.endDay)
                    val canExpand = yearsMap.values.none { other ->
                        other.id != chosen.id && other.startDay <= desiredEnd && other.endDay >= desiredStart
                    }
                    if (canExpand && (desiredStart != chosen.startDay || desiredEnd != chosen.endDay)) {
                        chosen.copy(startDay = desiredStart, endDay = desiredEnd).also { yearsMap[it.id] = it }
                    } else chosen
                } else {
                    AcademicYearEntity(id = newId(), startDay = pp.startDay, endDay = pp.endDay)
                        .also { yearsMap[it.id] = it }
                }
                // Never emit a period outside its owning AcademicYearEntity bounds (SchoolData.validate()
                // would reject the entire sync transaction with Issue.DATE and drop all incoming grades).
                val clampedStart = maxOf(pp.startDay, periodYear.startDay)
                val clampedEnd = minOf(pp.endDay, periodYear.endDay)
                if (clampedStart > clampedEnd) return@forEachIndexed
                val rawExtId = pp.raw.externalId.trim().take(120)
                    .ifBlank { "${pp.kind.name.lowercase(Locale.ROOT)}:$clampedStart:$clampedEnd" }
                val priorPeriod = existingLinks["academic_period:$rawExtId"]?.localEntityId?.let(periodsMap::get)
                val safeExtId = if (priorPeriod != null && priorPeriod.yearId != periodYear.id) {
                    "${rawExtId.take(95)}:${periodYear.id.takeLast(24)}"
                } else rawExtId
                val linkKey = "academic_period:$safeExtId"
                val existingLink = existingLinks[linkKey]
                val linkedExisting = existingLink?.localEntityId?.let { periodsMap[it] }
                val ordinal = pp.raw.orderIndex.takeIf { it > 0 } ?: extractPeriodOrdinal(pp.raw.name)
                val equivalent = periodsMap.values.filter { existing ->
                    val existingOrd = existing.orderIndex.takeIf { it > 0 } ?: extractPeriodOrdinal(existing.name)
                    existing.id !in usedTargetIds && existing.yearId == periodYear.id && existing.kind == pp.kind &&
                        ((existing.startDay == clampedStart && existing.endDay == clampedEnd) ||
                            (existing.startDay < clampedEnd && existing.endDay > clampedStart &&
                                (existing.id !in preLinkedPeriodIds ||
                                    ordinal != null && ordinal == existingOrd)))
                }.singleOrNull()
                val targetId = linkedExisting?.id ?: equivalent?.id ?: newId()
                usedTargetIds += targetId
                plannedPeriods += PlannedPeriod(
                    fallbackIdx, pp, periodYear, clampedStart, clampedEnd,
                    safeExtId, linkKey, existingLink, targetId, ordinal
                )
            }
            // When an entire (yearId, kind) group's incoming spans plus untouched siblings are strictly
            // non-overlapping, ignore stale pre-update spans of siblings being updated in this same batch.
            val replaceableByGroup = plannedPeriods.groupBy { it.periodYear.id to it.pp.kind }
                .mapValues { (group, plans) ->
                    val targetIds = plans.mapTo(mutableSetOf()) { it.targetId }
                    val untouched = periodsMap.values.filter {
                        it.yearId == group.first && it.kind == group.second && it.id !in targetIds
                    }
                    val allFinalClean = (plans.map { it.clampedStart to it.clampedEnd } + untouched.map { it.startDay to it.endDay })
                        .sortedBy { it.first }
                        .zipWithNext()
                        .all { (a, b) -> a.second < b.first }
                    if (allFinalClean) targetIds else emptySet()
                }
            val committedTargetIds = mutableSetOf<String>()
            val groupsCoveringToday = mutableSetOf<Pair<String, PeriodKind>>()
            plannedPeriods.forEach { plan ->
                val pp = plan.pp
                val periodYear = plan.periodYear
                val targetId = plan.targetId
                val safeExtId = plan.safeExtId
                val linkKey = plan.linkKey
                val existingLink = plan.existingLink
                val ordinal = plan.ordinal
                val groupKey = periodYear.id to pp.kind
                val pendingReplaceIds = replaceableByGroup[groupKey].orEmpty() - committedTargetIds
                var adjustedStart = plan.clampedStart
                var adjustedEnd = plan.clampedEnd
                val sameGroupOthers = periodsMap.values.filter {
                    it.id != targetId && it.id !in pendingReplaceIds && it.yearId == periodYear.id && it.kind == pp.kind
                }
                // Resolve inclusive-endpoint overlaps cleanly without violating SchoolData.validate()
                val overlappingOther = sameGroupOthers.firstOrNull {
                    it.startDay <= adjustedEnd && it.endDay >= adjustedStart
                }
                if (overlappingOther != null) {
                    val exactSameSpan = overlappingOther.startDay == adjustedStart && overlappingOther.endDay == adjustedEnd
                    val boundaryTouchOnly = overlappingOther.endDay == adjustedStart || overlappingOther.startDay == adjustedEnd
                    val shiftedStart = overlappingOther.endDay + 1L
                    val shiftedEnd = overlappingOther.startDay - 1L
                    when {
                        !exactSameSpan && boundaryTouchOnly && shiftedStart <= adjustedEnd && sameGroupOthers.none { it.startDay <= adjustedEnd && it.endDay >= shiftedStart } -> {
                            adjustedStart = shiftedStart
                        }
                        !exactSameSpan && boundaryTouchOnly && adjustedStart <= shiftedEnd && sameGroupOthers.none { it.startDay <= shiftedEnd && it.endDay >= adjustedStart } -> {
                            adjustedEnd = shiftedEnd
                        }
                        else -> {
                            // An ambiguous overlap does not establish that the two periods are equivalent.
                            if (exactSameSpan) periodExtToLocal[pp.raw.externalId] = overlappingOther.id
                            return@forEach
                        }
                    }
                }
                val safeName = pp.raw.name.trim().take(80).ifBlank {
                    val ord = if (pp.raw.orderIndex > 0) pp.raw.orderIndex else (plan.fallbackIdx + 1)
                    when (pp.kind) {
                        PeriodKind.QUARTER -> "$ord четверть"
                        PeriodKind.TRIMESTER -> "$ord триместр"
                        PeriodKind.HALF -> "$ord полугодие"
                    }
                }
                val orderIdx = ordinal ?: 0
                val resolvedCurrent = if (serverHasCoveringToday) {
                    todayEpoch in adjustedStart..adjustedEnd
                } else {
                    pp.raw.isCurrent
                }
                if (resolvedCurrent && todayEpoch in adjustedStart..adjustedEnd) {
                    groupsCoveringToday += groupKey
                }
                val entity = AcademicPeriodEntity(
                    id = targetId,
                    yearId = periodYear.id,
                    kind = pp.kind,
                    name = safeName,
                    startDay = adjustedStart,
                    endDay = adjustedEnd,
                    externalId = safeExtId,
                    isCurrent = resolvedCurrent,
                    orderIndex = orderIdx
                )
                periodsMap[targetId] = entity
                committedTargetIds += targetId
                periodExtToLocal[pp.raw.externalId] = targetId
                periodExtToLocal[safeExtId] = targetId
                val hash = sha256("period|$safeExtId|${entity.kind}|${entity.name}|${entity.startDay}|${entity.endDay}|${entity.isCurrent}|${entity.orderIndex}")
                val link = (existingLink ?: ExternalEntityLinkEntity(
                    accountId = account.id,
                    ownerKey = owner,
                    providerId = account.providerId,
                    entityType = "academic_period",
                    externalId = safeExtId,
                    localEntityId = targetId,
                    contentHash = hash,
                    updatedAt = now
                )).copy(
                    ownerKey = owner,
                    localEntityId = targetId,
                    contentHash = hash,
                    updatedAt = now
                )
                existingLinks[linkKey] = link
                updatedLinks[linkKey] = link
            }
            if (groupsCoveringToday.isNotEmpty()) {
                periodsMap.entries.toList().forEach { (id, period) ->
                    if ((period.yearId to period.kind) in groupsCoveringToday && period.isCurrent && todayEpoch !in period.startDay..period.endDay) {
                        periodsMap[id] = period.copy(isCurrent = false)
                    }
                }
            }
        }

        // 1.6 Real school calendar holidays & vacations from МЭШ / provider API
        val holidaysMap = current.holidays.associateBy { it.id }.toMutableMap()
        bundle.holidays.distinctBy { it.externalId.take(120) }.forEach { h ->
            val startDay = runCatching { LocalDate.parse(h.startDateIso).toEpochDay() }.getOrNull()
                ?.takeIf { it in minEpochDay..maxEpochDay } ?: return@forEach
            val endDay = runCatching { LocalDate.parse(h.endDateIso).toEpochDay() }.getOrNull()
                ?.takeIf { it in startDay..maxEpochDay } ?: return@forEach
            val kind = h.kind
            val name = h.name.trim().take(120).ifBlank { if (kind == HolidayKind.VACATION) "Каникулы" else "Праздник" }
            val safeExtId = h.externalId.trim().take(120).ifBlank { "hol:${kind.name}:$startDay:$endDay" }
            val linkKey = "holiday:$safeExtId"
            val existingLink = existingLinks[linkKey]
            val linkedId = existingLink?.localEntityId?.takeIf { it in holidaysMap }
            val duplicateId = if (linkedId == null) {
                holidaysMap.values.firstOrNull {
                    it.startDay == startDay && it.endDay == endDay && it.kind == kind
                }?.id
            } else null
            val localId = linkedId ?: duplicateId ?: newId()
            val entity = HolidayEntity(
                id = localId,
                name = name,
                startDay = startDay,
                endDay = endDay,
                kind = kind
            )
            holidaysMap[localId] = entity
            val hash = sha256("holiday|$safeExtId|$name|$startDay|$endDay|$kind")
            val link = (existingLink ?: ExternalEntityLinkEntity(
                accountId = account.id,
                ownerKey = owner,
                providerId = account.providerId,
                entityType = "holiday",
                externalId = safeExtId,
                localEntityId = localId,
                contentHash = hash,
                updatedAt = now
            )).copy(
                ownerKey = owner,
                localEntityId = localId,
                contentHash = hash,
                updatedAt = now
            )
            existingLinks[linkKey] = link
            updatedLinks[linkKey] = link
        }

        // 2. Weekly schedule lessons + start/end times + breaks + rooms + full teachers + date overrides/substitutions
        val lessonsById = current.lessons.associate { lesson ->
            lesson.id to (recoveredSubjectIds[lesson.subjectId]?.let { lesson.copy(subjectId = it) } ?: lesson)
        }.toMutableMap()
        val overridesById = current.overrides.associateBy { it.id }.toMutableMap()
        val importedWeekdays = mutableSetOf<Int>()
        val validWeekLessons = bundle.lessons.filter { it.weekday in 1..7 }
        if (validWeekLessons.isNotEmpty()) {
            val datedTopics = bundle.providerId == DiaryProviderId.MESH
            val strictTeachers = datedTopics && (bundle.liveGradeFeed || bundle.scheduleWindow != null ||
                validWeekLessons.any { it.teacherRef != null })

            fun linkTopicSource(source: ExternalLesson, lessonLink: ExternalEntityLinkEntity, dateIso: String? = null) {
                val itemId = source.scheduleItemId?.takeIf { it.isNotBlank() && it != source.externalId } ?: return
                if (!datedTopics) return
                val externalId = dateIso?.let { "ovr:$it:$itemId" } ?: itemId
                val key = "$lessonTopicSourceLink:$externalId"
                val previous = existingLinks[key]
                val link = lessonLink.copy(
                    id = previous?.id ?: newId(), entityType = lessonTopicSourceLink,
                    externalId = externalId, contentHash = sha256(externalId)
                )
                existingLinks[key] = link
                updatedLinks[key] = link
            }
            fun normalizeDayLessons(raw: List<ExternalLesson>): List<ExternalLesson> {
                val ordered = raw.distinctBy { it.externalId }.sortedBy { it.startMinute }
                val accepted = mutableListOf<ExternalLesson>()
                // Optional events can overlap ordinary lessons in the feed. Keep ordinary slots
                // intact while honoring Room's non-overlapping schedule representation.
                (ordered.filterNot { it.activityKind == "extra" } + ordered.filter { it.activityKind == "extra" })
                    .forEach { lesson ->
                        if (accepted.size >= MAX_LESSONS) return@forEach
                        val start = lesson.startMinute.coerceIn(0, 1438)
                        val end = lesson.endMinute.coerceIn(start + 1, 1440)
                        if (accepted.none { start < it.endMinute && end > it.startMinute }) {
                            accepted += lesson.copy(startMinute = start, endMinute = end)
                        }
                    }
                return accepted.sortedBy { it.startMinute }
            }

            fun lessonSignature(l: ExternalLesson, sid: String): String =
                "$sid|${l.startMinute}|${l.endMinute}|${l.room.trim()}|${l.teacher.trim()}|${l.activityKind}|${l.teacherRef}"

            val originalLessonsById = current.lessons.associateBy { it.id }
            val oldAccountLessonIds = existingLinks.values
                .filter { it.entityType == "lesson" }
                .mapTo(mutableSetOf()) { it.localEntityId }
            val oldAccountOverrideIds = existingLinks.values
                .filter { it.entityType == "override" }
                .mapTo(mutableSetOf()) { it.localEntityId }

            // Prefer a complete clean template so a partial response does not erase classroom metadata.
            val byWeekday = validWeekLessons.groupBy { it.weekday }
            val datesOnly = bundle.scheduleWindow != null

            // Logical separation of LOCAL vs MESH schedules: on a full MЭШ schedule payload (scheduleWindow == null),
            // atomically replace ALL old weekly lessons and stale LOCAL overrides so the two schedules NEVER mix.
            val isFullMeshReplacement = bundle.providerId == DiaryProviderId.MESH &&
                !datesOnly &&
                validWeekLessons.isNotEmpty()
            val switchingFromLocalToMesh = isFullMeshReplacement &&
                current.scheduleSource != ScheduleSource.MESH
            if (isFullMeshReplacement) {
                lessonsById.entries.removeAll { it.value.overrideId == null }
                if (switchingFromLocalToMesh) {
                    val localOvrIds = overridesById.keys.filter { it !in oldAccountOverrideIds }.toSet()
                    if (localOvrIds.isNotEmpty()) {
                        overridesById.entries.removeAll { it.key in localOvrIds }
                        lessonsById.entries.removeAll { it.value.overrideId != null && it.value.overrideId in localOvrIds }
                    }
                }
            }

            byWeekday.forEach { (weekday, weekdayLessons) ->
                val byDate = weekdayLessons.groupBy { it.dateIso }
                val cleanDates = byDate.filterValues { dayList ->
                    dayList.none { it.cancelled || it.replaced || it.replacementNote.isNotBlank() }
                }
                val days = byDate.mapValues { (_, rows) -> normalizeDayLessons(rows.filterNot { it.cancelled }) }
                val templateDateIso = cleanDates.keys.maxWithOrNull(
                    compareBy<String> { date ->
                        days.getValue(date).let { slots ->
                            slots.isNotEmpty() && slots.all { it.teacher.isNotBlank() && it.room.isNotBlank() }
                        }
                    }.thenBy { it }
                ) ?: byDate.keys.maxOrNull() ?: return@forEach
                val donors = days.keys.sortedDescending().filter { it != templateDateIso }.map(days::getValue)
                val nonOverlapping = days.getValue(templateDateIso).mapIndexed { index, lesson ->
                    if ((lesson.teacher.isNotBlank() && lesson.room.isNotBlank()) || lesson.replaced ||
                        lesson.replacementNote.isNotBlank()
                    ) lesson else {
                        val sameSlot = donors.mapNotNull { it.getOrNull(index) }.filter {
                            it.subjectExternalId == lesson.subjectExternalId && !it.replaced && it.replacementNote.isBlank()
                        }
                        lesson.copy(
                            teacher = if (strictTeachers) lesson.teacher else lesson.teacher.ifBlank {
                                sameSlot.firstOrNull { it.teacher.isNotBlank() }?.teacher.orEmpty()
                            },
                            room = lesson.room.ifBlank { sameSlot.firstOrNull { it.room.isNotBlank() }?.room.orEmpty() }
                        )
                    }
                }
                if (!datesOnly && nonOverlapping.isNotEmpty()) importedWeekdays += weekday
                if (!isFullMeshReplacement) {
                    val nonAccountOnDay = lessonsById.values.filter {
                        it.overrideId == null && it.weekday == weekday && it.id !in oldAccountLessonIds
                    }
                    if (!datesOnly && nonAccountOnDay.isEmpty()) {
                        lessonsById.entries.removeAll { it.value.overrideId == null && it.value.weekday == weekday }
                    } else if (!datesOnly) {
                        lessonsById.entries.removeAll { it.key in oldAccountLessonIds && it.value.overrideId == null && it.value.weekday == weekday }
                    }
                }
                val templateSigs = mutableListOf<String>()
                val occupiedCount = lessonsById.values.count { it.overrideId == null && it.weekday == weekday }
                if (!datesOnly && occupiedCount == 0) {
                    nonOverlapping.forEachIndexed { idx, l ->
                        val sid = resolveOrAddSubject(l.subjectExternalId, l.subjectName)
                        templateSigs += lessonSignature(l, sid)
                        val next = nonOverlapping.getOrNull(idx + 1)
                        val bStart = if (next != null && next.startMinute > l.endMinute) l.endMinute else null
                        val bEnd = if (bStart != null) next?.startMinute else null
                        val safeExtId = l.externalId.take(120)
                        val linkKey = "lesson:$safeExtId"
                        val existingLink = existingLinks[linkKey]
                        val reusableId = existingLink?.localEntityId?.takeIf { id ->
                            val existingRow = lessonsById[id]
                            existingRow == null || (existingRow.overrideId == null && existingRow.weekday == weekday)
                        }
                        val localId = reusableId ?: newId()
                        val entity = LessonEntity(
                            id = localId,
                            subjectId = sid,
                            weekday = weekday,
                            position = idx + 1,
                            room = l.room.trim().take(64),
                            teacher = keepCachedMeshTeacher(l.teacher, l.teacherRef, l.replaced, originalLessonsById[localId]).trim().take(240),
                            notes = if (datedTopics) "" else l.topic.trim(),
                            startMinute = l.startMinute,
                            endMinute = l.endMinute,
                            breakStartMinute = bStart,
                            breakEndMinute = bEnd,
                            overrideId = null,
                            replaced = l.replaced,
                            replacementNote = l.replacementNote.trim().take(160),
                            diaryActivityKind = l.activityKind ?: originalLessonsById[localId]?.diaryActivityKind,
                            diaryTeacherRef = mergeCachedTeacherRef(
                                incoming = l.teacherRef,
                                cached = originalLessonsById[localId]?.diaryTeacherRef,
                                incomingReplaced = l.replaced,
                                cachedReplaced = originalLessonsById[localId]?.replaced
                            )
                        )
                        lessonsById[localId] = entity
                        val hash = sha256(
                            "lesson|${entity.subjectId}|${entity.weekday}|${entity.position}|" +
                                "${entity.startMinute}|${entity.endMinute}|${entity.room}|" +
                                "${entity.teacher}|${entity.notes}|${entity.replaced}|${entity.replacementNote}|${entity.diaryActivityKind}"
                        )
                        val link = (existingLink ?: ExternalEntityLinkEntity(
                            accountId = account.id,
                            ownerKey = owner,
                            providerId = account.providerId,
                            entityType = "lesson",
                            externalId = safeExtId,
                            localEntityId = localId,
                            contentHash = hash,
                            updatedAt = now
                        )).copy(
                            ownerKey = owner,
                            localEntityId = localId,
                            contentHash = hash,
                            updatedAt = now
                        )
                        existingLinks[linkKey] = link
                        updatedLinks[linkKey] = link
                        linkTopicSource(l, link)
                        lessonsImported++
                    }
                } else {
                    nonOverlapping.forEach { l ->
                        val sid = resolveOrAddSubject(l.subjectExternalId, l.subjectName)
                        templateSigs += lessonSignature(l, sid)
                    }
                }

                // Persist date-specific schedule changes, teacher/room replacements, or cancellations
                // as ScheduleOverrideEntity rows so substitutions on a specific date are visible.
                byDate.forEach { (dateIso, dayAll) ->
                    val epochDay = runCatching { LocalDate.parse(dateIso).toEpochDay() }.getOrNull()
                        ?.takeIf { it in minEpochDay..maxEpochDay } ?: return@forEach
                    val cachedDay = overridesById.values.firstOrNull { it.epochDay == epochDay }?.id
                    val activeOnDate = days.getValue(dateIso).mapIndexed { index, lesson ->
                        // A topic fetched for this exact dated event survives later partial calendar payloads.
                        val cachedTopic = if (datedTopics && lesson.topic.isBlank()) {
                            val datedId = "ovr:$dateIso:${lesson.externalId}".take(120)
                            existingLinks["lesson:$datedId"]?.localEntityId?.let(originalLessonsById::get)?.notes.orEmpty()
                        } else lesson.topic
                        val exactId = "ovr:$dateIso:${lesson.externalId}".take(120)
                        val exactCached = existingLinks["lesson:$exactId"]?.localEntityId?.let(originalLessonsById::get)
                            ?: lesson.scheduleItemId?.takeIf { it.isNotBlank() }?.let { itemId ->
                                existingLinks["$lessonTopicSourceLink:ovr:$dateIso:$itemId"]?.localEntityId?.let(originalLessonsById::get)
                            }
                        val teacher = if (datedTopics) keepCachedMeshTeacher(lesson.teacher, lesson.teacherRef, lesson.replaced, exactCached)
                            else lesson.teacher
                        val mergedRef = mergeCachedTeacherRef(
                            incoming = lesson.teacherRef,
                            cached = exactCached?.diaryTeacherRef,
                            incomingReplaced = lesson.replaced,
                            cachedReplaced = exactCached?.replaced
                        )
                        if (lesson.replaced || lesson.replacementNote.isNotBlank()) return@mapIndexed lesson.copy(
                            topic = cachedTopic,
                            teacher = teacher,
                            teacherRef = mergedRef
                        )
                        val template = nonOverlapping.getOrNull(index)?.takeIf {
                            it.subjectExternalId == lesson.subjectExternalId && it.startMinute == lesson.startMinute
                        }
                        val cached = if (datesOnly && (lesson.teacher.isBlank() || lesson.room.isBlank() || lesson.topic.isBlank() || lesson.activityKind == null)) {
                            val sid = resolveOrAddSubject(lesson.subjectExternalId, lesson.subjectName)
                            lessonsById.values.asSequence().filter {
                                it.id in oldAccountLessonIds && it.subjectId == sid &&
                                    it.weekday == weekday && it.startMinute == lesson.startMinute &&
                                    (it.overrideId == null || it.overrideId == cachedDay) &&
                                    !it.replaced && it.replacementNote.isBlank()
                            }.sortedByDescending { it.overrideId != null }.firstOrNull()
                        } else null
                        lesson.copy(
                            teacher = if (strictTeachers) teacher else teacher.ifBlank { template?.teacher.orEmpty().ifBlank { cached?.teacher.orEmpty() } },
                            room = lesson.room.ifBlank { template?.room.orEmpty().ifBlank { cached?.room.orEmpty() } },
                            topic = cachedTopic.ifBlank { if (datedTopics) "" else cached?.takeIf { it.overrideId != null }?.notes.orEmpty() },
                            activityKind = lesson.activityKind ?: cached?.diaryActivityKind,
                            teacherRef = mergedRef
                        )
                    }
                    val dateSigs = activeOnDate.map { l ->
                        val sid = resolveOrAddSubject(l.subjectExternalId, l.subjectName)
                        lessonSignature(l, sid)
                    }
                    val hasChanges = datesOnly || datedTopics && bundle.liveGradeFeed || dayAll.any { it.cancelled || it.replaced || it.replacementNote.isNotBlank() } ||
                        datedTopics && activeOnDate.any { it.topic.isNotBlank() || it.teacher.isBlank() && it.teacherRef != null } ||
                        (dateIso != templateDateIso && dateSigs != templateSigs)
                    val ovrLinkKey = "override:$dateIso"
                    val existingOvrLink = existingLinks[ovrLinkKey]
                    val existingOvrOnDay = overridesById.values.firstOrNull { it.epochDay == epochDay }
                    val isForeignManualOverride = existingOvrOnDay != null &&
                        existingOvrOnDay.id !in oldAccountOverrideIds &&
                        existingOvrLink?.localEntityId != existingOvrOnDay.id

                    if (isForeignManualOverride) return@forEach

                    if (!hasChanges) {
                        // If a previous account override existed for this date and is now reverted, remove it
                        val staleId = existingOvrLink?.localEntityId ?: existingOvrOnDay?.id
                        if (staleId != null && staleId in oldAccountOverrideIds) {
                            overridesById.remove(staleId)
                            lessonsById.entries.removeAll { it.value.overrideId == staleId }
                        }
                        return@forEach
                    }

                    val ovrId = existingOvrOnDay?.id ?: existingOvrLink?.localEntityId ?: newId()
                    val ovrEntity = ScheduleOverrideEntity(
                        id = ovrId,
                        epochDay = epochDay,
                        dayOff = activeOnDate.isEmpty()
                    )
                    overridesById[ovrId] = ovrEntity
                    lessonsById.entries.removeAll { it.value.overrideId == ovrId }

                    activeOnDate.forEachIndexed { idx, l ->
                        val sid = resolveOrAddSubject(l.subjectExternalId, l.subjectName)
                        val next = activeOnDate.getOrNull(idx + 1)
                        val bStart = if (next != null && next.startMinute > l.endMinute) l.endMinute else null
                        val bEnd = if (bStart != null) next?.startMinute else null
                        val safeExtId = "ovr:$dateIso:${l.externalId}".take(120)
                        val linkKey = "lesson:$safeExtId"
                        val existingLink = existingLinks[linkKey]
                        val localId = existingLink?.localEntityId?.takeIf { it !in lessonsById } ?: newId()
                        val entity = LessonEntity(
                            id = localId,
                            subjectId = sid,
                            weekday = weekday,
                            position = idx + 1,
                            room = l.room.trim().take(64),
                            teacher = keepCachedMeshTeacher(l.teacher, l.teacherRef, l.replaced, originalLessonsById[localId]).trim().take(240),
                            notes = l.topic.trim(),
                            startMinute = l.startMinute,
                            endMinute = l.endMinute,
                            breakStartMinute = bStart,
                            breakEndMinute = bEnd,
                            overrideId = ovrId,
                            replaced = l.replaced,
                            replacementNote = l.replacementNote.trim().take(160),
                            diaryActivityKind = l.activityKind ?: originalLessonsById[localId]?.diaryActivityKind,
                            diaryTeacherRef = mergeCachedTeacherRef(
                                incoming = l.teacherRef,
                                cached = originalLessonsById[localId]?.diaryTeacherRef,
                                incomingReplaced = l.replaced,
                                cachedReplaced = originalLessonsById[localId]?.replaced
                            )
                        )
                        lessonsById[localId] = entity
                        val hash = sha256(
                            "ovrlesson|$dateIso|${entity.subjectId}|${entity.position}|" +
                                "${entity.startMinute}|${entity.endMinute}|${entity.room}|" +
                                "${entity.teacher}|${entity.notes}|${entity.replaced}|${entity.replacementNote}|${entity.diaryActivityKind}"
                        )
                        val link = (existingLink ?: ExternalEntityLinkEntity(
                            accountId = account.id,
                            ownerKey = owner,
                            providerId = account.providerId,
                            entityType = "lesson",
                            externalId = safeExtId,
                            localEntityId = localId,
                            contentHash = hash,
                            updatedAt = now
                        )).copy(
                            ownerKey = owner,
                            localEntityId = localId,
                            contentHash = hash,
                            updatedAt = now
                        )
                        existingLinks[linkKey] = link
                        updatedLinks[linkKey] = link
                        linkTopicSource(l, link, dateIso)
                    }

                    val ovrHash = sha256("override|$dateIso|${ovrEntity.dayOff}|${dateSigs.joinToString(";")}")
                    val ovrLink = (existingOvrLink ?: ExternalEntityLinkEntity(
                        accountId = account.id,
                        ownerKey = owner,
                        providerId = account.providerId,
                        entityType = "override",
                        externalId = dateIso,
                        localEntityId = ovrId,
                        contentHash = ovrHash,
                        updatedAt = now
                    )).copy(
                        ownerKey = owner,
                        localEntityId = ovrId,
                        contentHash = ovrHash,
                        updatedAt = now
                    )
                    existingLinks[ovrLinkKey] = ovrLink
                    updatedLinks[ovrLinkKey] = ovrLink
                }
            }
        }

        // 3. Grades & weights (incremental deduplicated upsert, bound strictly to academic period)
        val gradesMap = current.grades.associate { grade ->
            grade.id to (recoveredSubjectIds[grade.subjectId]?.let { grade.copy(subjectId = it) } ?: grade)
        }.toMutableMap()
        val gradeTypes = current.gradeTypes.ifEmpty { standardTypes }
        val validTypes = gradeTypes.map { it.id }.toSet()
        val allPeriods = periodsMap.values.toList()
        val todayDay = if (bundle.providerId == DiaryProviderId.MESH) LocalDate.now(meshScheduleZone).toEpochDay() else LocalDate.now().toEpochDay()
        val preferredSystem = resolvedAcademicSystem
            ?: allPeriods.firstOrNull { todayDay in it.startDay..it.endDay }?.kind
            ?: allPeriods.firstOrNull { it.isCurrent }?.kind
            ?: allPeriods.groupingBy { it.kind }.eachCount().maxByOrNull { it.value }?.key
        val activeKindPeriods = preferredSystem?.let { kind ->
            allPeriods.filter { it.kind == kind }
        }.orEmpty().ifEmpty { allPeriods }

        fun periodByDate(day: Long): AcademicPeriodEntity? =
            activeKindPeriods.firstOrNull { day in it.startDay..it.endDay }
                ?: if (activeKindPeriods.isNotEmpty() && preferredSystem != null) null
                else allPeriods.firstOrNull { day in it.startDay..it.endDay }

        val live = bundle.liveGradeFeed
        fun resolveExternalPeriod(g: ExternalGrade): AcademicPeriodEntity? {
            g.periodExternalId?.takeIf { it.isNotBlank() }?.let { ext ->
                periodExtToLocal[ext]?.let { id -> periodsMap[id]?.let { return it } }
                periodExtToLocal[ext.take(120)]?.let { id -> periodsMap[id]?.let { return it } }
                activeKindPeriods.firstOrNull { it.externalId == ext || it.externalId == ext.take(120) }?.let { return it }
                allPeriods.firstOrNull { it.externalId == ext || it.externalId == ext.take(120) }?.let { return it }
            }
            g.periodName?.trim()?.takeIf { it.isNotBlank() }?.let { pName ->
                activeKindPeriods.singleOrNull { it.name.equals(pName, ignoreCase = true) }?.let { return it }
                allPeriods.singleOrNull { it.name.equals(pName, ignoreCase = true) }?.let { return it }
            }
            return null
        }
        fun resolveGradePeriodId(g: ExternalGrade, epochDay: Long): String? {
            val datedPeriod = periodByDate(epochDay)
            if (live && datedPeriod != null) return datedPeriod.id
            resolveExternalPeriod(g)?.let { resolved ->
                if (!live || preferredSystem == null || resolved.kind == preferredSystem) return resolved.id
            }
            return datedPeriod?.id
        }

        var anyWeighted = current.config.weighted
        if (live && activeKindPeriods.isNotEmpty()) {
            for (link in initialLinks) {
                if (link.entityType != "grade" || link.accountId != account.id) continue
                val grade = gradesMap[link.localEntityId] ?: continue
                val period = periodByDate(grade.epochDay) ?: continue
                if (grade.periodId != period.id) gradesMap[grade.id] = grade.copy(periodId = period.id)
            }
        }
        bundle.grades.distinctBy { meshGradeLinkKey(it.externalId) }.forEach { g ->
            val textValue = g.textValue?.trim()?.take(40)?.takeIf { it.isNotBlank() }
            if (g.value !in 1..5 && textValue == null) return@forEach
            val sid = resolveOrAddSubject(g.subjectExternalId, g.subjectName)
            val safeExtId = meshGradeLinkKey(g.externalId)
            val linkKey = "grade:$safeExtId"
            val existingLink = existingLinks[linkKey]
            val localId = existingLink?.localEntityId ?: newId()
            val prevGrade = gradesMap[localId]
            val epochDay = runCatching { LocalDate.parse(g.dateIso).toEpochDay() }.getOrNull()
                ?.takeIf { it in minEpochDay..maxEpochDay }
                ?: prevGrade?.epochDay ?: app.schoolflow.data.UNKNOWN_GRADE_EPOCH_DAY
            val typeId = g.typeName.takeIf { it in validTypes } ?: "answer"
            val safeWeight = g.weight.takeIf { it.isFinite() && it > 0 } ?: 1.0
            if (safeWeight != 1.0) anyWeighted = true
            val resolvedPeriodId = resolveGradePeriodId(g, epochDay)
            val createdAt = prevGrade?.createdAt ?: now
            val sameSubjectAndDate = prevGrade != null && prevGrade.subjectId == sid && prevGrade.epochDay == epochDay
            val resolvedLessonId = g.lessonExternalId?.takeIf { it.isNotBlank() }?.let { ext ->
                val datedKey = "lesson:${"ovr:${g.dateIso}:$ext".take(120)}"
                val plainKey = "lesson:${ext.take(120)}"
                (existingLinks[datedKey] ?: existingLinks[plainKey])?.localEntityId
                    ?.takeIf { id -> lessonsById[id]?.subjectId == sid }
            } ?: prevGrade?.lessonId?.takeIf { id -> lessonsById[id]?.subjectId == sid }
            val linkedLessonTeacher = resolvedLessonId?.let(lessonsById::get)?.teacher
                ?.trim()?.takeIf { it.isNotBlank() }
            val entity = GradeEntity(
                id = localId,
                subjectId = sid,
                value = if (textValue != null) 0 else g.value,
                textValue = textValue,
                workLabel = g.workLabel?.take(160)?.takeIf { it.isNotBlank() } ?: prevGrade?.workLabel.takeIf { !live },
                teacherName = g.teacherName?.take(160)?.takeIf { it.isNotBlank() }
                    ?: prevGrade?.teacherName?.take(160)?.takeIf { (!live || sameSubjectAndDate) && it.isNotBlank() }
                    ?: linkedLessonTeacher?.take(160),
                lessonTopic = g.lessonTopic?.take(400)?.takeIf { it.isNotBlank() } ?: prevGrade?.lessonTopic.takeIf { !live || sameSubjectAndDate },
                weight = safeWeight,
                typeId = typeId,
                epochDay = epochDay,
                comment = g.comment.take(4000).ifBlank {
                    if (live && bundle.completeGradeFeed != null) "" else prevGrade?.comment?.takeIf { !live || sameSubjectAndDate }.orEmpty()
                },
                lessonId = resolvedLessonId,
                periodId = resolvedPeriodId ?: prevGrade?.periodId?.takeIf { it in periodsMap },
                createdAt = createdAt,
                updatedAt = maxOf(createdAt, now),
                diaryActivityKind = g.activityKind ?: prevGrade?.diaryActivityKind?.takeIf { sameSubjectAndDate }
            )
            val hash = sha256(listOf("grade", sid, entity.displayValue, safeWeight, epochDay, typeId,
                entity.comment, entity.periodId, entity.workLabel, entity.teacherName, entity.lessonTopic).joinToString("|") +
                entity.diaryActivityKind?.let { "|$it" }.orEmpty() +
                entity.lessonId?.let { "|L:$it" }.orEmpty())
            if (existingLink?.contentHash == hash && prevGrade != null && prevGrade.periodId == entity.periodId) {
                unchangedSkipped++
                return@forEach
            }
            gradesMap[localId] = entity
            if (prevGrade == null) {
                gradesAdded++
                val wLabel = if (safeWeight != 1.0) " (×${if (safeWeight % 1.0 == 0.0) safeWeight.toInt() else safeWeight})" else ""
                val preview = "${g.subjectName.trim().take(80)}: ${entity.displayValue}$wLabel"
                newGradesPreview += preview
                newGradeEntries += ("diary_grade:${account.id}:$safeExtId" to preview)
            } else {
                gradesUpdated++
            }
            val link = (existingLink ?: ExternalEntityLinkEntity(
                accountId = account.id,
                ownerKey = owner,
                providerId = account.providerId,
                entityType = "grade",
                externalId = safeExtId,
                localEntityId = localId,
                contentHash = hash,
                updatedAt = now
            )).copy(
                ownerKey = owner,
                localEntityId = localId,
                contentHash = hash,
                updatedAt = now
            )
            existingLinks[linkKey] = link
            updatedLinks[linkKey] = link
        }

        // 3.5 Cache reconciliation. Runs ONLY against a server-proven complete marks feed of this very student:
        // partial / failed / paginated-unfinished / imported data never deletes anything.
        val removedLinks = mutableListOf<ExternalEntityLinkEntity>()
        var gradesRemoved = 0
        val proof = bundle.completeGradeFeed
        val reconcilable = bundle.liveGradeFeed && proof != null && !bundle.isSyntheticDemo &&
            account.providerId in setOf("mesh", "my_school") &&
            proof.studentId == bundle.student.externalStudentId
        if (reconcilable) {
            val confirmedKeys = proof.markIds.mapTo(hashSetOf()) { meshGradeLinkKey(it) }
            val accountGradeLinks = existingLinks.values.filter {
                it.entityType == "grade" && it.accountId == account.id
            }
            val keptLocalIds = accountGradeLinks.filter { it.externalId in confirmedKeys }
                .mapTo(hashSetOf()) { it.localEntityId }
            for (link in accountGradeLinks) {
                if (link.externalId in confirmedKeys) continue
                val local = gradesMap[link.localEntityId]
                val inScope = local == null || isLegacySyntheticMarkId(link.externalId) ||
                    local.epochDay == app.schoolflow.data.UNKNOWN_GRADE_EPOCH_DAY ||
                    local.epochDay in proof.fromDay..proof.toDay
                if (!inScope) continue
                if (local != null && link.localEntityId !in keptLocalIds) {
                    gradesMap.remove(link.localEntityId)
                    gradesRemoved++
                }
                removedLinks += link
                val key = "grade:${link.externalId}"
                existingLinks.remove(key)
                updatedLinks.remove(key)
            }
        }
        // 3.5.1 Prune stale wrong-kind academic period rows owned exclusively by this account (e.g. legacy 5-module
        // QUARTER rows replaced by TRIMESTER attestation periods) once zero grades reference them.
        if (bundle.providerId == DiaryProviderId.MESH && live && bundle.academicPeriods.isNotEmpty() && preferredSystem != null) {
            val referencedPeriodIds = gradesMap.values.mapNotNullTo(hashSetOf()) { it.periodId }
            val activePeriodLinks = existingLinks.values.filter {
                it.entityType == "academic_period" && it.accountId == account.id
            }
            for (link in activePeriodLinks) {
                val p = periodsMap[link.localEntityId] ?: continue
                if (p.kind == preferredSystem || p.id in referencedPeriodIds) continue
                periodsMap.remove(p.id)
                removedLinks += link
                val key = "academic_period:${link.externalId}"
                existingLinks.remove(key)
                updatedLinks.remove(key)
            }
        }
        // 4. Homework + ЦДЗ (incremental deduplicated upsert)
        val hwMap = current.homework.associate { homework ->
            homework.id to (recoveredSubjectIds[homework.subjectId]?.let { homework.copy(subjectId = it) } ?: homework)
        }.toMutableMap()
        bundle.homework.distinctBy { it.externalId.take(120) }.forEach { hw ->
            val sid = resolveOrAddSubject(hw.subjectExternalId, hw.subjectName)
            val dueDay = runCatching { LocalDate.parse(hw.dueDateIso).toEpochDay() }
                .getOrDefault(LocalDate.now().plusDays(1).toEpochDay())
                .coerceIn(minEpochDay, maxEpochDay)
            val baseTitle = hw.title.trim().ifBlank { hw.description.trim() }.ifBlank { "Задание" }
            val titleText = if (hw.isDigitalCdz && !baseTitle.contains("ЦДЗ", ignoreCase = true)) {
                "ЦДЗ: $baseTitle"
            } else baseTitle
            val officialMesh = account.providerId == DiaryProviderId.MESH.wireId
            val noteText = buildString {
                if (hw.description.isNotBlank()) append(hw.description.trim())
                if (!officialMesh && hw.materials.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("Материалы: ")
                    append(hw.materials.joinToString(", ") { it.title })
                }
            }
            val body = hw.body.trim().ifBlank { if (officialMesh) hw.description.trim() else titleText }
            val safeExtId = hw.externalId.take(120)
            val linkKey = "homework:$safeExtId"
            val existingLink = existingLinks[linkKey]
            val prevHw = existingLink?.localEntityId?.let(hwMap::get)
            val known = hw.doneKnown ?: prevHw?.diaryDoneKnown
            val localDoneOverride = when (prevHw?.sourceHash) {
                app.schoolflow.data.LOCAL_HOMEWORK_DONE -> true
                app.schoolflow.data.LOCAL_HOMEWORK_UNDONE -> false
                else -> null
            }
            val done = localDoneOverride ?: if (hw.doneKnown == true) hw.isDone else hw.isDone || prevHw?.done == true
            val status = if (done) TaskStatus.DONE else TaskStatus.NOT_STARTED
            val assignedAt = hw.assignedAt ?: prevHw?.diaryAssignedAt
            val modifiedAt = hw.modifiedAt ?: prevHw?.diaryModifiedAt
            val lessonMinute = hw.lessonStartMinute ?: prevHw?.takeIf { it.dueDay == dueDay }?.diaryLessonStartMinute
            val kind = hw.activityKind ?: prevHw?.diaryActivityKind ?: if (hw.isDigitalCdz) "digital_homework" else null
            val hash = sha256("hw|$sid|$titleText|$body|$noteText|$dueDay|$done|${hw.isDigitalCdz}|$assignedAt|$modifiedAt|$lessonMinute|$kind|$known")
            if (existingLink != null && existingLink.contentHash == hash && existingLink.localEntityId in hwMap) {
                homeworkExtToLocal[hw.externalId] = existingLink.localEntityId
                unchangedSkipped++
                return@forEach
            }
            val localId = existingLink?.localEntityId ?: newId()
            val createdAt = prevHw?.createdAt ?: now
            hwMap[localId] = HomeworkEntity(
                id = localId,
                subjectId = sid,
                text = body,
                dueDay = dueDay,
                notes = noteText,
                done = done,
                title = titleText.take(200),
                status = status,
                archived = false,
                createdAt = createdAt,
                updatedAt = maxOf(createdAt, now),
                sourceHash = prevHw?.sourceHash,
                diaryAssignedAt = assignedAt,
                diaryModifiedAt = modifiedAt,
                diaryLessonStartMinute = lessonMinute,
                diaryActivityKind = kind,
                diaryDoneKnown = known
            )
            homeworkExtToLocal[hw.externalId] = localId
            if (prevHw == null) {
                homeworkAdded++
                val preview = "${hw.subjectName.trim().take(80)}: ${titleText.take(60)}"
                newHomeworkPreview += preview
                newHomeworkEntries += ("diary_hw:${account.id}:$safeExtId" to preview)
            } else {
                homeworkUpdated++
            }
            val link = (existingLink ?: ExternalEntityLinkEntity(
                accountId = account.id,
                ownerKey = owner,
                providerId = account.providerId,
                entityType = "homework",
                externalId = safeExtId,
                localEntityId = localId,
                contentHash = hash,
                updatedAt = now
            )).copy(
                ownerKey = owner,
                localEntityId = localId,
                contentHash = hash,
                updatedAt = now
            )
            existingLinks[linkKey] = link
            updatedLinks[linkKey] = link
        }

        val validSubjectIds = subjectsMap.keys
        val validHomeworkIds = hwMap.keys

        val existingAttendance = existingAttendanceRows.associateBy { it.externalId }
        val incomingAttendanceIds = mutableSetOf<String>()
        val attendanceEntities = bundle.attendance.distinctBy { it.externalId }.map { a ->
            incomingAttendanceIds += a.externalId
            val prev = existingAttendance[a.externalId]
            val day = runCatching { LocalDate.parse(a.dateIso).toEpochDay() }
                .getOrDefault(LocalDate.now().toEpochDay())
                .coerceIn(minEpochDay, maxEpochDay)
            AttendanceRecordEntity(
                id = prev?.id ?: newId(),
                accountId = account.id,
                ownerKey = owner,
                externalId = a.externalId,
                epochDay = day,
                subjectId = a.subjectExternalId?.let { subjectExtToLocal[it] }?.takeIf { it in validSubjectIds },
                subjectName = a.subjectName,
                lessonNumber = a.lessonNumber,
                status = a.status.name,
                arrivalTime = a.arrivalTime,
                departureTime = a.departureTime,
                reason = a.reason,
                updatedAt = now,
                lessonExternalId = a.lessonExternalId,
                isPlanned = a.isPlanned || a.status == AttendanceStatus.PLANNED,
                absenceReasonId = a.absenceReasonId,
                source = a.source
            )
        }
        // Reconcile retracted/canceled absences strictly within the fetched schedule/attendance window
        // so stale phantom "Н" markers never persist after a teacher or parent cancels them.
        val removedAttendanceIds = existingAttendanceRows.filter { prev ->
            if (prev.externalId in incomingAttendanceIds) return@filter false
            val schedWin = bundle.scheduleWindow
            val attWin = bundle.attendanceWindow
            val retractedMissed = schedWin != null &&
                (prev.source == "event_missed" || prev.externalId.startsWith("ev-abs-")) &&
                prev.epochDay in schedWin.from.toEpochDay()..schedWin.to.toEpochDay()
            val retractedPlanned = attWin != null &&
                (prev.source == "planned_absence" || prev.source == "attendance_api" || prev.externalId.startsWith("plan-") || prev.externalId.startsWith("abs-")) &&
                prev.epochDay in attWin.from.toEpochDay()..attWin.to.toEpochDay()
            retractedMissed || retractedPlanned
        }.map { it.id }

        val existingFinals = existingFinalRows.associateBy { it.externalId }
        val finalsById = LinkedHashMap<String, PeriodFinalGradeEntity>()
        bundle.periodFinalGrades.distinctBy { it.externalId }.forEach { pg ->
            val localSubjId = subjectExtToLocal[pg.subjectExternalId]?.takeIf { it in validSubjectIds }
                ?: return@forEach
            val start = pg.startDateIso?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() }
            val end = pg.endDateIso?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() }
            val prev = existingFinals[pg.externalId] ?: existingFinalRows.firstOrNull {
                it.subjectId == localSubjId && it.periodKind == pg.periodKind.name &&
                    ((pg.periodExternalId != null && it.periodExternalId == pg.periodExternalId) ||
                        (start != null && end != null && it.startEpochDay == start && it.endEpochDay == end))
            } ?: if (pg.periodKind != PeriodGradeKind.YEAR && pg.periodKind != PeriodGradeKind.FINAL) {
                existingFinalRows.singleOrNull {
                    it.subjectId == localSubjId &&
                        it.periodKind != PeriodGradeKind.YEAR.name &&
                        it.periodKind != PeriodGradeKind.FINAL.name &&
                        it.periodName.trim().equals(pg.periodName.trim(), ignoreCase = true)
                }
            } else null
            val id = prev?.id ?: newId()
            val accumulated = finalsById[id] ?: prev
            finalsById[id] = PeriodFinalGradeEntity(
                id = id,
                accountId = account.id,
                ownerKey = owner,
                externalId = pg.externalId,
                subjectId = localSubjId,
                subjectName = pg.subjectName,
                periodName = pg.periodName,
                periodKind = pg.periodKind.name,
                gradeValue = pg.gradeValue ?: accumulated?.gradeValue?.takeIf { pg.textValue == null },
                textValue = pg.textValue ?: accumulated?.textValue?.takeIf { pg.gradeValue == null },
                periodExternalId = pg.periodExternalId ?: accumulated?.periodExternalId,
                weightedAverage = pg.weightedAverage?.takeIf { it.isFinite() && it in 1.0..5.0 } ?: accumulated?.weightedAverage,
                startEpochDay = start ?: accumulated?.startEpochDay,
                endEpochDay = end ?: accumulated?.endEpochDay,
                updatedAt = now
            )
        }
        val finalEntities = finalsById.values.toList()

        val existingMaterials = existingMaterialRows.associateBy { it.externalId }
        val allMaterials = (bundle.materials + bundle.homework.flatMap { it.materials }).distinctBy { it.externalId }
        val materialEntities = allMaterials.map { mat ->
            val prev = existingMaterials[mat.externalId]
            StudyMaterialEntity(
                id = prev?.id ?: newId(),
                accountId = account.id,
                ownerKey = owner,
                externalId = mat.externalId,
                subjectId = subjectExtToLocal[mat.subjectExternalId]?.takeIf { it in validSubjectIds },
                subjectName = mat.subjectName,
                homeworkId = mat.homeworkExternalId?.let { homeworkExtToLocal[it] }?.takeIf { it in validHomeworkIds },
                title = mat.title,
                materialType = mat.materialType.name,
                url = mat.url.ifBlank { prev?.url.orEmpty() },
                status = mat.status,
                dueEpochDay = mat.dueDateIso?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() },
                updatedAt = now,
                lessonId = mat.lessonExternalId?.let { event ->
                    val dated = "ovr:${mat.dueDateIso}:$event".take(120)
                    (existingLinks["lesson:$dated"] ?: existingLinks["lesson:${event.take(120)}"])
                        ?.localEntityId?.takeIf { it in lessonsById }
                } ?: prev?.lessonId?.takeIf { it in lessonsById }
            )
        }

        val validLessonIds = lessonsById.keys
        val sanitizedGrades = gradesMap.values.map { g ->
            val validLesson = g.lessonId?.takeIf { id -> lessonsById[id]?.subjectId == g.subjectId }
            val validPeriod = g.periodId?.takeIf { it in periodsMap }
            if (validLesson != g.lessonId || validPeriod != g.periodId) {
                g.copy(lessonId = validLesson, periodId = validPeriod)
            } else g
        }

        val fullMeshScheduleLoaded = bundle.providerId == DiaryProviderId.MESH &&
            bundle.scheduleWindow == null &&
            validWeekLessons.isNotEmpty()
        val nextScheduleSource = if (fullMeshScheduleLoaded || current.scheduleSource == ScheduleSource.MESH) {
            ScheduleSource.MESH
        } else {
            ScheduleSource.LOCAL
        }
        val nextStudyDays = if (fullMeshScheduleLoaded && importedWeekdays.isNotEmpty()) {
            importedWeekdays.toSet()
        } else {
            (current.config.studyDays + importedWeekdays).ifEmpty { setOf(1, 2, 3, 4, 5) }
        }

        val preBackfillData = current.copy(
            subjects = subjectsMap.values.toList(),
            overrides = overridesById.values.toList(),
            lessons = lessonsById.values.toList(),
            gradeTypes = gradeTypes,
            grades = sanitizedGrades,
            years = yearsMap.values.toList(),
            periods = periodsMap.values.toList(),
            holidays = holidaysMap.values.toList(),
            homework = hwMap.values.toList(),
            config = current.config.copy(
                studyDays = nextStudyDays,
                weighted = anyWeighted,
                academicSystem = resolvedAcademicSystem,
                scheduleSource = nextScheduleSource
            ),
            scheduleSource = nextScheduleSource
        )
        // Update previously saved grades whose teacherName was missing once their exact lesson teacher is available.
        val diaryReadOnly = bundle.providerId == DiaryProviderId.MESH || bundle.providerId == DiaryProviderId.MY_SCHOOL
        val (nextData, backfilledTeachers) = app.schoolflow.domain.backfillMissingGradeTeachers(preBackfillData, readOnly = diaryReadOnly)
        if (backfilledTeachers > 0) {
            val updatedById = nextData.grades.associateBy { it.id }
            existingLinks.entries.toList().forEach { (k, link) ->
                if (link.entityType != "grade") return@forEach
                val g = updatedById[link.localEntityId] ?: return@forEach
                val prevTeacher = sanitizedGrades.firstOrNull { it.id == g.id }?.teacherName
                if (prevTeacher != g.teacherName) {
                    val newHash = sha256(listOf("grade", g.subjectId, g.displayValue, g.weight, g.epochDay, g.typeId,
                        g.comment, g.periodId, g.workLabel, g.teacherName, g.lessonTopic).joinToString("|") +
                        g.diaryActivityKind?.let { "|$it" }.orEmpty() +
                        g.lessonId?.let { "|L:$it" }.orEmpty())
                    val refreshed = link.copy(contentHash = newHash, updatedAt = now)
                    existingLinks[k] = refreshed
                    updatedLinks[k] = refreshed
                    gradesUpdated++
                }
            }
        }
        val outcome = DiarySyncOutcome(
            accountId = account.id,
            providerId = bundle.providerId,
            subjectsImported = subjectsImported,
            lessonsImported = lessonsImported,
            gradesAdded = gradesAdded,
            gradesUpdated = gradesUpdated,
            gradesRemoved = gradesRemoved,
            homeworkAdded = homeworkAdded,
            homeworkUpdated = homeworkUpdated,
            materialsSynced = materialEntities.size,
            attendanceSynced = attendanceEntities.size,
            periodGradesSynced = finalEntities.size,
            unchangedSkipped = unchangedSkipped,
            newGradesPreview = newGradesPreview,
            newHomeworkPreview = newHomeworkPreview,
            newGradeEntries = newGradeEntries,
            newHomeworkEntries = newHomeworkEntries,
            syncedAtEpochMs = now
        )
        return DiaryMergeResult(
            nextData = nextData,
            links = updatedLinks.values.toList(),
            attendance = attendanceEntities,
            periodFinalGrades = finalEntities,
            studyMaterials = materialEntities,
            outcome = outcome,
            removedLinks = removedLinks,
            removedAttendanceIds = removedAttendanceIds
        )
    }

    private fun toPeriodKind(kind: PeriodGradeKind): PeriodKind? = when (kind) {
        PeriodGradeKind.QUARTER -> PeriodKind.QUARTER
        PeriodGradeKind.TRIMESTER -> PeriodKind.TRIMESTER
        PeriodGradeKind.SEMESTER -> PeriodKind.HALF
        PeriodGradeKind.YEAR, PeriodGradeKind.FINAL -> null
    }

    private fun sha256(raw: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
