package app.schoolflow.diary

import kotlinx.serialization.json.*
import app.schoolflow.domain.isKnownDiarySubjectName
import app.schoolflow.domain.diaryActivityKind
import app.schoolflow.domain.meshScheduleZone
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Normalized parser & mapper for МЭШ / «Моя школа» REST payloads and user-exported JSON/CSV files.
 *
 * REST schema field knowledge references the MIT-licensed OctoDiary API documentation
 * (Copyright (c) 2023 Andrey Lyalkov, https://github.com/OctoDiary/OctoDiary-kt).
 * All parsing and mapping code is written cleanly for School Flow using kotlinx.serialization.
 */
object OctoDiaryCompatibleParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Parses either:
     * 1. Canonical School Flow [DiarySyncBundle] JSON
     * 2. Combined МЭШ / «Моя школа» exported JSON (`profile`, `events`/`response`, `marks`, `subject_marks`, `homeworks`, `visits`)
     * 3. UTF-8 CSV schedule/grades/homework table (delimited by `;` or `,`).
     */
    fun parseImportedText(
        rawText: String,
        sourceName: String = "Импорт файла",
        providerId: DiaryProviderId = DiaryProviderId.FILE_IMPORT
    ): Result<DiarySyncBundle> {
        val trimmed = rawText.trim().removePrefix("\uFEFF")
        if (trimmed.isBlank()) return Result.failure(IllegalArgumentException("Файл пуст."))
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return parseJsonPayload(trimmed, sourceName, providerId)
        }
        return parseCsvPayload(trimmed, sourceName, providerId)
    }

    private fun parseJsonPayload(
        rawJson: String,
        sourceName: String,
        providerId: DiaryProviderId
    ): Result<DiarySyncBundle> = runCatching {
        // 1. Direct canonical DiarySyncBundle JSON
        val direct = runCatching { json.decodeFromString<DiarySyncBundle>(rawJson) }.getOrNull()
        if (direct != null && direct.student.externalStudentId.isNotBlank()) {
            return@runCatching direct.copy(
                providerId = providerId,
                fetchedAtEpochMs = System.currentTimeMillis()
            )
        }

        val rootEl = json.parseToJsonElement(rawJson)
        val root = if (rootEl is JsonObject) rootEl else buildJsonObject { put("response", rootEl) }

        val student = parseProfileObject(root["profile"]?.jsonObject ?: root["student"]?.jsonObject, sourceName)
        val eventsArray = root["events"]?.jsonArray
            ?: root["eventCalendar"]?.jsonArray
            ?: root["response"]?.jsonArray
            ?: JsonArray(emptyList())
        fun extractNestedArray(el: JsonElement?, vararg keys: String): JsonArray = when (el) {
            is JsonArray -> el
            is JsonObject -> keys.firstNotNullOfOrNull { key -> el[key] as? JsonArray }
                ?: listOf("payload", "response", "data", "schedules", "items")
                    .firstNotNullOfOrNull { key -> (el[key] as? JsonObject)?.let { extractNestedArray(it, *keys) } }
                ?: if (keys.contains("periods") && listOf("begin_date", "start_iso", "start_date", "begin", "start").any { it in el }) {
                    JsonArray(listOf(el))
                } else JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        val marksArray = extractNestedArray(root["marks"], "payload", "marks", "items", "response", "data")
        val subjectMarksArray = extractNestedArray(root["subject_marks"], "payload", "subjects", "items", "response", "data")
        val homeworksArray = root["homeworks"]?.let { el ->
            when (el) {
                is JsonArray -> el
                is JsonObject -> el["payload"]?.jsonArray ?: JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
        } ?: JsonArray(emptyList())
        val visitsArray = root["visits"]?.let { el ->
            when (el) {
                is JsonArray -> el
                is JsonObject -> el["payload"]?.jsonArray ?: JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
        } ?: JsonArray(emptyList())
        val periodsSchedulesArray = extractNestedArray(
            root["periods_schedules"] ?: root["academic_periods"] ?: root["periods"],
            "payload", "periods", "attestation_periods", "academic_periods", "terms", "schedules", "items", "response", "data"
        )
        val holidaysArray = (root["holidays"] ?: root["vacations"])?.let { el ->
            when (el) {
                is JsonArray -> el
                is JsonObject -> el["payload"]?.jsonArray ?: JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
        } ?: JsonArray(emptyList())
        val scheduleItemsArray = (root["schedule"] ?: root["lesson_schedule_items"])?.let { el ->
            when (el) {
                is JsonArray -> el
                is JsonObject -> {
                    val rootDate = el.str("date").ifBlank { (el["payload"] as? JsonObject)?.str("date").orEmpty() }
                    val rawList = el["activities"]?.jsonArray
                        ?: (el["payload"] as? JsonObject)?.get("activities")?.let { it as? JsonArray }
                        ?: el["payload"]?.let { it as? JsonArray }
                        ?: JsonArray(emptyList())
                    if (rootDate.isBlank()) rawList
                    else JsonArray(rawList.map { item -> stampDateOnScheduleItem(item, rootDate) })
                }
                else -> JsonArray(emptyList())
            }
        } ?: JsonArray(emptyList())

        assembleFromMesRestArrays(
            providerId = providerId,
            student = student,
            eventsArray = eventsArray,
            curriculumArray = root["subjects"]?.let { meshSubjectPage(it)?.rows } ?: JsonArray(emptyList()),
            marksArray = marksArray,
            subjectMarksArray = subjectMarksArray,
            homeworksArray = homeworksArray,
            visitsArray = visitsArray,
            periodsSchedulesArray = periodsSchedulesArray,
            holidaysArray = holidaysArray,
            scheduleItemsArray = scheduleItemsArray
        )
    }

    /**
     * Assembles a normalized [DiarySyncBundle] from standard МЭШ / «Моя школа» mobile REST JSON arrays.
     * Shared across [MeshProvider], [MySchoolProvider], and [FileImportProvider].
     */
    fun assembleFromMesRestArrays(
        providerId: DiaryProviderId,
        student: DiaryStudentProfile,
        eventsArray: JsonArray = JsonArray(emptyList()),
        marksArray: JsonArray = JsonArray(emptyList()),
        subjectMarksArray: JsonArray = JsonArray(emptyList()),
        homeworksArray: JsonArray = JsonArray(emptyList()),
        visitsArray: JsonArray = JsonArray(emptyList()),
        periodsSchedulesArray: JsonArray = JsonArray(emptyList()),
        holidaysArray: JsonArray = JsonArray(emptyList()),
        scheduleItemsArray: JsonArray = JsonArray(emptyList()),
        curriculumArray: JsonArray = JsonArray(emptyList()),
        attendanceArray: JsonArray = JsonArray(emptyList())
    ): DiarySyncBundle {
        val subjectsByKey = linkedMapOf<String, ExternalSubject>()
        fun registerSubject(extId: String?, name: String, listed: Boolean = false): String {
            val cleanName = name.trim().takeIf(::isKnownDiarySubjectName)
            val key = extId?.takeIf { it.isNotBlank() && it !in invalidNameTokens }
                ?: cleanName?.let { "name:${it.lowercase()}" }.orEmpty()
            if (key.isNotBlank() && cleanName != null) {
                val previous = subjectsByKey[key]
                if (previous == null || listed && !previous.listed) {
                    subjectsByKey[key] = ExternalSubject(key, cleanName, listed)
                }
            }
            return key
        }

        curriculumArray.filterIsInstance<JsonObject>().forEach { subject ->
            if (subject.meshStudentMatches(student.externalStudentId)) {
                subject.meshSubjectId()?.let { registerSubject(it, subject.str("subject_name"), listed = true) }
            }
        }

        // 0. Parse academic periods & calendar holidays/vacations from periods_schedules & holidays arrays
        val periodsByKey = linkedMapOf<String, ExternalAcademicPeriod>()
        val calendarPeriodKeys = hashSetOf<String>()
        val holidaysByKey = linkedMapOf<String, ExternalHoliday>()

        fun registerHoliday(
            extId: String?,
            name: String,
            startIso: String?,
            endIso: String?,
            kind: app.schoolflow.data.HolidayKind
        ) {
            val s = startIso ?: return
            val e = endIso ?: s
            val startDate = runCatching { LocalDate.parse(s) }.getOrNull() ?: return
            val endDate = runCatching { LocalDate.parse(e) }.getOrNull() ?: startDate
            val safeStart = if (startDate <= endDate) startDate else endDate
            val safeEnd = if (startDate <= endDate) endDate else startDate
            val cleanName = name.trim().ifBlank {
                when (kind) {
                    app.schoolflow.data.HolidayKind.VACATION -> "Каникулы"
                    app.schoolflow.data.HolidayKind.PUBLIC -> "Праздничный день"
                    app.schoolflow.data.HolidayKind.DAY_OFF -> "Выходной"
                }
            }
            val key = extId?.takeIf { it.isNotBlank() } ?: "hol:${kind.name.lowercase()}:$safeStart:$safeEnd"
            if (key !in holidaysByKey) {
                holidaysByKey[key] = ExternalHoliday(
                    externalId = key,
                    name = cleanName,
                    startDateIso = safeStart.toString(),
                    endDateIso = safeEnd.toString(),
                    kind = kind
                )
            }
        }

        fun registerAcademicPeriod(
            extId: String?,
            name: String,
            kind: PeriodGradeKind,
            startIso: String?,
            endIso: String?,
            isCurrent: Boolean = false,
            orderIndex: Int = 0,
            explicitKind: Boolean = true,
            fromCalendar: Boolean = false
        ): String? {
            if (kind == PeriodGradeKind.YEAR || kind == PeriodGradeKind.FINAL) return null
            val cleanExtId = extId?.takeIf { it.isNotBlank() && it != "0" }
            val ordinal = serverPeriodOrdinal(name, orderIndex)
            if (startIso != null && endIso != null && startIso > endIso) return null
            val compatible = periodsByKey.entries.filter { (_, period) ->
                (startIso == null || startIso <= period.endDateIso) &&
                    (endIso == null || endIso >= period.startDateIso)
            }
            val existingEntry = compatible.singleOrNull { (_, period) ->
                cleanExtId != null && period.externalId == cleanExtId &&
                    (ordinal == null || period.orderIndex <= 0 || ordinal == period.orderIndex)
            } ?: compatible.singleOrNull { (_, period) ->
                period.startDateIso == startIso && period.endDateIso == endIso &&
                    (!fromCalendar || period.kind == kind)
            } ?: compatible.singleOrNull { (key, period) ->
                !fromCalendar && key in calendarPeriodKeys && ordinal != null && period.orderIndex == ordinal &&
                    (!explicitKind || period.kind == kind)
            }
            // Subject summaries can supply marks and finals for a calendar period, even with endpoint-specific IDs.
            if (!fromCalendar && existingEntry != null && existingEntry.key in calendarPeriodKeys) return existingEntry.value.externalId
            val s = startIso ?: existingEntry?.value?.startDateIso ?: return null
            val e = endIso ?: existingEntry?.value?.endDateIso ?: return null
            val canonicalKey = existingEntry?.key ?: "per:${kind.name.lowercase()}:$s:$e"
            val existing = existingEntry?.value
            val preferredId = existing?.externalId
                ?: cleanExtId?.takeUnless { id -> periodsByKey.values.any { it.externalId == id } }
                ?: canonicalKey
            val resolvedKind = if (existing != null && !explicitKind) existing.kind else kind
            val merged = ExternalAcademicPeriod(
                externalId = preferredId,
                name = existing?.name?.takeIf { it.isNotBlank() && !it.startsWith("Период ") }
                    ?: name.trim().ifBlank { existing?.name.orEmpty() }.ifBlank { "Период" },
                kind = resolvedKind,
                startDateIso = s,
                endDateIso = e,
                isCurrent = (existing?.isCurrent == true) || isCurrent,
                orderIndex = ordinal ?: existing?.orderIndex ?: 0
            )
            periodsByKey[canonicalKey] = merged
            if (fromCalendar) calendarPeriodKeys += canonicalKey
            return merged.externalId
        }

        fun parseHolidayKind(rawType: String, rawName: String): app.schoolflow.data.HolidayKind {
            val combined = "$rawType $rawName".lowercase()
            return when {
                combined.contains("каникул") || combined.contains("vacation") -> app.schoolflow.data.HolidayKind.VACATION
                combined.contains("праздн") || combined.contains("public") || combined.contains("holiday") -> app.schoolflow.data.HolidayKind.PUBLIC
                else -> app.schoolflow.data.HolidayKind.DAY_OFF
            }
        }

        fun ingestCalendarContainer(obj: JsonObject, indexHint: Int, flatNonVacCountHint: Int = 0) {
            // Nested periods list (supports periods / attestation_periods / academic_periods / terms)
            val periodContainers = listOf("periods", "attestation_periods", "academic_periods", "terms")
            var foundNested = false
            periodContainers.forEach { containerKey ->
                val list = obj[containerKey] as? JsonArray ?: return@forEach
                foundNested = true
                val nonVacCount = list.count { pEl ->
                    val p = pEl as? JsonObject ?: return@count false
                    val t = p.str("name").ifBlank { p.str("title") }.lowercase()
                    val rt = p.str("type").ifBlank { p.str("period_type") }.lowercase()
                    !(p.bool("is_vacation") || p.bool("is_holiday") || t.contains("каникул") ||
                        rt.contains("vacation") || rt.contains("year") || rt.contains("final") ||
                        (t.contains("год") && !t.contains("полугод")) || t.contains("итог"))
                }
                list.forEachIndexed { pIdx, pEl ->
                    val p = pEl as? JsonObject ?: return@forEachIndexed
                    val title = p.str("name").ifBlank { p.str("title") }.ifBlank { "Период ${pIdx + 1}" }
                    val startIso = parseIsoDate(
                        p.str("begin_date").ifBlank { p.str("start_iso") }
                            .ifBlank { p.str("start_date") }.ifBlank { p.str("begin") }.ifBlank { p.str("start") }
                    )
                    val endIso = parseIsoDate(
                        p.str("end_date").ifBlank { p.str("end_iso") }.ifBlank { p.str("end") }
                    )
                    val rawType = p.str("type").ifBlank { p.str("period_type") }
                    val explicitKind = hasExplicitPeriodKind(rawType, title)
                    val kind = inferPeriodKind(rawType, title, nonVacCount)
                    val isHolidayPeriod = p.bool("is_vacation") || p.bool("is_holiday") ||
                        title.contains("каникул", ignoreCase = true) ||
                        rawType.contains("vacation", ignoreCase = true)
                    if (isHolidayPeriod) {
                        registerHoliday(p.str("id").ifBlank { null }, title, startIso, endIso, parseHolidayKind(rawType, title))
                    } else {
                        registerAcademicPeriod(
                            extId = p.str("id").takeIf { it.isNotBlank() && it != "0" }
                                ?: p.str("period_id").takeIf { it.isNotBlank() && it != "0" },
                            name = p.str("name").ifBlank { p.str("title") },
                            kind = kind,
                            startIso = startIso,
                            endIso = endIso,
                            isCurrent = p.bool("is_current") || p.bool("current"),
                            orderIndex = p.int("number") ?: p.int("order") ?: 0,
                            explicitKind = explicitKind,
                            fromCalendar = true
                        )
                    }
                }
            }
            listOf("vacations", "holidays", "days_off", "calendar_holidays").forEach { key ->
                (obj[key] as? JsonArray)?.forEach { hEl ->
                    val h = hEl as? JsonObject ?: return@forEach
                    val title = h.str("name").ifBlank { h.str("title") }
                    val startIso = parseIsoDate(h.str("begin_date").ifBlank { h.str("start_date") }.ifBlank { h.str("start_iso") }.ifBlank { h.str("date") })
                    val endIso = parseIsoDate(h.str("end_date").ifBlank { h.str("end_iso") }.ifBlank { h.str("date") })
                    val defaultKind = if (key == "vacations") app.schoolflow.data.HolidayKind.VACATION else parseHolidayKind(h.str("type"), title)
                    registerHoliday(h.str("id").ifBlank { null }, title, startIso, endIso, defaultKind)
                }
            }
            // Also handle flat period objects directly inside periodsSchedulesArray
            if (!foundNested && (obj["begin_date"] != null || obj["start_iso"] != null || obj["start_date"] != null || obj["begin"] != null || obj["start"] != null)) {
                val title = obj.str("name").ifBlank { obj.str("title") }.ifBlank { "Период ${indexHint + 1}" }
                val startIso = parseIsoDate(
                    obj.str("begin_date").ifBlank { obj.str("start_iso") }
                        .ifBlank { obj.str("start_date") }.ifBlank { obj.str("begin") }.ifBlank { obj.str("start") }
                )
                val endIso = parseIsoDate(obj.str("end_date").ifBlank { obj.str("end_iso") }.ifBlank { obj.str("end") })
                val rawType = obj.str("type").ifBlank { obj.str("period_type") }
                val isVac = obj.bool("is_vacation") || obj.bool("is_holiday") || title.contains("каникул", ignoreCase = true)
                if (isVac) {
                    registerHoliday(obj.str("id").ifBlank { null }, title, startIso, endIso, parseHolidayKind(rawType, title))
                } else {
                    registerAcademicPeriod(
                        extId = obj.str("id").takeIf { it.isNotBlank() && it != "0" }
                            ?: obj.str("period_id").takeIf { it.isNotBlank() && it != "0" },
                        name = obj.str("name").ifBlank { obj.str("title") },
                        kind = inferPeriodKind(rawType, title, flatNonVacCountHint),
                        startIso = startIso,
                        endIso = endIso,
                        isCurrent = obj.bool("is_current") || obj.bool("current"),
                        orderIndex = obj.int("number") ?: obj.int("order") ?: 0,
                        explicitKind = hasExplicitPeriodKind(rawType, title),
                        fromCalendar = true
                    )
                }
            }
        }

        val flatNonVacCount = periodsSchedulesArray.count { el ->
            val obj = el as? JsonObject ?: return@count false
            val hasNested = listOf("periods", "attestation_periods", "academic_periods", "terms").any { obj[it] is JsonArray }
            if (hasNested) return@count false
            val hasStart = obj["begin_date"] != null || obj["start_iso"] != null || obj["start_date"] != null || obj["begin"] != null || obj["start"] != null
            if (!hasStart) return@count false
            val t = obj.str("name").ifBlank { obj.str("title") }.lowercase()
            val rt = obj.str("type").ifBlank { obj.str("period_type") }.lowercase()
            !(obj.bool("is_vacation") || obj.bool("is_holiday") || t.contains("каникул") ||
                rt.contains("vacation") || rt.contains("year") || rt.contains("final") ||
                (t.contains("год") && !t.contains("полугод")) || t.contains("итог"))
        }

        periodsSchedulesArray.forEachIndexed { idx, el ->
            (el as? JsonObject)?.let { obj ->
                ingestCalendarContainer(obj, idx, flatNonVacCount)
            }
        }
        holidaysArray.forEach { el ->
            val h = el as? JsonObject ?: return@forEach
            val title = h.str("name").ifBlank { h.str("title") }
            val startIso = parseIsoDate(h.str("begin_date").ifBlank { h.str("start_date") }.ifBlank { h.str("start_iso") }.ifBlank { h.str("date") })
            val endIso = parseIsoDate(h.str("end_date").ifBlank { h.str("end_iso") }.ifBlank { h.str("date") })
            registerHoliday(h.str("id").ifBlank { null }, title, startIso, endIso, parseHolidayKind(h.str("type"), title))
        }

        val scheduleMetaById = mutableMapOf<String, ScheduleEnrichment>()
        val scheduleMetaBySlot = mutableMapOf<String, MutableList<ScheduleEnrichment>>()
        val scheduleMetaByDateAndSubject = mutableMapOf<Pair<String, String>, MutableList<ScheduleEnrichment>>()
        val teacherDirectory = mutableMapOf<String, String>()
        fun rememberTeacher(teacher: MeshTeacherSelection) {
            val name = teacher.names.singleOrNull() ?: return
            val id = teacher.ids.singleOrNull() ?: return
            if (name.length > teacherDirectory[id].orEmpty().length) teacherDirectory[id] = name
        }
        fun mergeEnrichment(previous: ScheduleEnrichment, fresh: ScheduleEnrichment): ScheduleEnrichment =
            fresh.copy(
                teacher = chooseMeshTeacher(previous.teacher, fresh.teacher),
                room = fresh.room.ifBlank { previous.room },
                replaced = previous.replaced || fresh.replaced,
                replacementNote = fresh.replacementNote.ifBlank { previous.replacementNote },
                activityKind = fresh.activityKind ?: previous.activityKind,
                homework = fresh.homework.ifEmpty { previous.homework },
                subjectId = fresh.subjectId ?: previous.subjectId,
                group = fresh.group ?: previous.group,
                id = fresh.id.ifBlank { previous.id },
                subjectName = fresh.subjectName.ifBlank { previous.subjectName }
            )

        eventsArray.filterIsInstance<JsonObject>().forEach {
            collectTeacherDirectoryEntries(it, teacherDirectory)
            rememberTeacher(meshTeacherSelection(it))
        }
        marksArray.filterIsInstance<JsonObject>().forEach {
            collectTeacherDirectoryEntries(it, teacherDirectory)
            rememberTeacher(meshMarkAuthorSelection(it))
        }
        // Only register explicit id -> name entries into the directory; never assign a subject teacher directly to marks.
        subjectMarksArray.filterIsInstance<JsonObject>().forEach { sm ->
            collectTeacherDirectoryEntries(sm, teacherDirectory)
            (sm["marks"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { mk ->
                collectTeacherDirectoryEntries(mk, teacherDirectory)
                rememberTeacher(meshMarkAuthorSelection(mk))
            }
            (sm["periods"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { p ->
                (p["marks"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { mk ->
                    collectTeacherDirectoryEntries(mk, teacherDirectory)
                    rememberTeacher(meshMarkAuthorSelection(mk))
                }
            }
        }

        scheduleItemsArray.forEach { el ->
            val item = el as? JsonObject ?: return@forEach
            val lessonObj = (item["lesson"] as? JsonObject) ?: item
            val infoObj = (item["info"] as? JsonObject)
            if (!item.meshStudentMatches(student.externalStudentId) || !lessonObj.meshStudentMatches(student.externalStudentId)) return@forEach
            collectTeacherDirectoryEntries(item, teacherDirectory)
            collectTeacherDirectoryEntries(lessonObj, teacherDirectory)
            infoObj?.let { collectTeacherDirectoryEntries(it, teacherDirectory) }
            val subjectId = lessonObj.meshSubjectId() ?: item.meshSubjectId()
            val subjectName = lessonObj.str("subject_name").ifBlank { item.str("subject_name") }
            if (subjectId != null) registerSubject(subjectId, subjectName)
            val group = lessonObj.str("group_id").ifBlank { item.str("group_id") }.ifBlank { null }
            val begin = item.str("begin_utc").ifBlank { lessonObj.str("begin_utc") }
                .ifBlank { item.str("start_at") }.ifBlank { lessonObj.str("start_at") }
            val start = lessonDateTime(begin, providerId)
            val dateIso = start?.toLocalDate()?.toString() ?: parseIsoDate(item.str("date").ifBlank { lessonObj.str("date") })
            val startMin = start?.let { it.hour * 60 + it.minute } ?: parseMinute(item.str("begin_time").ifBlank { lessonObj.str("begin_time") })
            val teacher = chooseMeshTeacher(
                chooseMeshTeacher(meshTeacherSelection(lessonObj), meshTeacherSelection(item)),
                infoObj?.let(::meshTeacherSelection)
            )
            rememberTeacher(teacher)
            val room = extractRoomLabel(lessonObj).ifBlank { extractRoomLabel(item) }.ifBlank { infoObj?.let(::extractRoomLabel).orEmpty() }
            val replaced = lessonObj.bool("replaced") || lessonObj.bool("is_replaced") || item.bool("replaced") || teacher.hasReplacement
            val extId = lessonObj.str("schedule_item_id")
                .ifBlank { item.str("schedule_item_id") }
                .ifBlank { lessonObj.str("id") }
                .ifBlank { item.str("id") }
            val enrich = ScheduleEnrichment(
                teacher, room, replaced, extractReplacementNote(lessonObj, item, replaced), activityKind(lessonObj) ?: activityKind(item),
                (lessonObj["lesson_homeworks"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>(),
                subjectId, group, extId, subjectName
            )
            if (extId.isNotBlank() && extId != "0") {
                scheduleMetaById.merge(extId, enrich, ::mergeEnrichment)
            }
            if (dateIso != null && startMin != null) scheduleMetaBySlot.getOrPut("$dateIso|$startMin") { mutableListOf() } += enrich
            val cancelledItem = lessonObj.bool("is_cancelled") || lessonObj.bool("cancelled") || item.bool("is_cancelled") || item.bool("cancelled")
            if (!cancelledItem && dateIso != null && !subjectId.isNullOrBlank()) {
                scheduleMetaByDateAndSubject.getOrPut(dateIso to subjectId) { mutableListOf() } += enrich
            }
        }

        // 1. Lessons + breaks + embedded event attendance/marks/materials/holidays from eventcalendar/v1/api/events
        val rawLessons = mutableListOf<ExternalLesson>()
        val gradesById = linkedMapOf<String, ExternalGrade>()
        val homeworkById = linkedMapOf<String, ExternalHomework>()
        val materialsById = linkedMapOf<String, ExternalStudyMaterial>()
        val attendanceById = linkedMapOf<String, ExternalAttendance>()
        val periodGradesById = linkedMapOf<String, ExternalPeriodGrade>()

        val primaryMarks = hashSetOf<String>()
        val primaryWeights = hashSetOf<String>()
        val lessonBySourceId = mutableMapOf<String, ExternalLesson>()
        var activeLessonsByDateAndSubject: Map<Pair<String, String>, List<ExternalLesson>> = emptyMap()

        fun collectMark(
            mark: JsonObject,
            inheritedSubjectId: String? = null,
            inheritedSubjectName: String = "",
            inheritedPeriodId: String? = null,
            lesson: ExternalLesson? = null,
            primary: Boolean = false,
            authoritativePeriod: Boolean = false
        ) {
            val id = mark.meshMarkId() ?: return
            if (!mark.meshStudentMatches(student.externalStudentId)) return
            val value = (mark["value"] as? JsonPrimitive).meshMarkValue() ?: return
            val old = gradesById[id]
            val directSubject = mark.meshSubjectId()
            val candidateName = mark.str("subject_name").ifBlank { inheritedSubjectName }
            val namedFallbackSubject = if (directSubject == null && inheritedSubjectId == null && old?.subjectExternalId.isNullOrBlank() && candidateName.isNotBlank()) {
                subjectsByKey.entries.firstOrNull { (_, s) -> s.name.trim().equals(candidateName.trim(), ignoreCase = true) }?.key
                    ?: registerSubject(null, candidateName).takeIf { it.isNotBlank() }
            } else null
            val candidateSubject = directSubject ?: inheritedSubjectId ?: old?.subjectExternalId?.takeIf { it.isNotBlank() } ?: namedFallbackSubject.orEmpty()
            val subjectId = if (!primary && id in primaryMarks) {
                old?.subjectExternalId?.takeIf { it.isNotBlank() } ?: candidateSubject
            } else candidateSubject
            val subjectName = if (old?.subjectExternalId == subjectId && (!primary || candidateName.isBlank())) {
                old.subjectName.ifBlank { candidateName }
            } else candidateName
            if (subjectId.isNotBlank() && subjectName.isNotBlank()) registerSubject(subjectId, subjectName)
            val sameSubject = old == null || old.subjectExternalId.isBlank() || old.subjectExternalId == subjectId
            val supplementMatches = candidateSubject.isBlank() || candidateSubject == subjectId
            val keepValue = !primary && old != null && id in primaryMarks
            if (keepValue && !supplementMatches) return
            val period = mark.str("period_id").takeIf { it.isNotBlank() && it != "0" }
                ?: mark.str("attestation_period_id").takeIf { it.isNotBlank() && it != "0" }
                ?: (mark["period"] as? JsonObject)?.str("id")?.takeIf { it.isNotBlank() && it != "0" }
                ?: inheritedPeriodId?.takeIf { it.isNotBlank() && it != "0" }
            val weight = mark.double("weight")?.takeIf { it.isFinite() && it > 0 }
            val date = mark.meshMarkDay()?.let(LocalDate::ofEpochDay)?.toString() ?: lesson?.dateIso
            val refLessonId = listOf("lesson_id", "schedule_item_id", "lesson_schedule_item_id", "schedule_lesson_id", "event_id")
                .firstNotNullOfOrNull { key -> mark.str(key).takeIf { it.isNotBlank() && it != "0" } }
            val matchedByRef = refLessonId?.let(lessonBySourceId::get)?.takeIf {
                subjectId.isBlank() || it.subjectExternalId == subjectId
            }
            val matchedEnrichByRef = refLessonId?.let(scheduleMetaById::get)?.takeIf {
                subjectId.isBlank() || it.subjectId.isNullOrBlank() || it.subjectId == subjectId
            }
            val effectiveDate = date ?: old?.dateIso?.takeIf { it.isNotBlank() }
            val daySubjectLessons = if (effectiveDate != null && subjectId.isNotBlank()) {
                activeLessonsByDateAndSubject[effectiveDate to subjectId].orEmpty()
            } else emptyList()
            val resolvedLesson = lesson ?: matchedByRef ?: daySubjectLessons.singleOrNull()
            val unambiguousDayTeacher = daySubjectLessons
                .map { sanitizeTeacherName(it.teacher) }
                .filter { it.isNotBlank() && it.any(Char::isLetter) }
                .distinct()
                .singleOrNull()
            val unambiguousScheduleTeacher = if (effectiveDate != null && subjectId.isNotBlank() && daySubjectLessons.isEmpty()) {
                val entries = scheduleMetaByDateAndSubject[effectiveDate to subjectId].orEmpty()
                val resolvedNames = entries.map { sanitizeTeacherName(it.teacher.resolve(teacherDirectory).name) }
                val knownNames = resolvedNames.filter { it.isNotBlank() && it.any(Char::isLetter) }.distinct()
                if (entries.isNotEmpty() && resolvedNames.all { it.isNotBlank() && it.any(Char::isLetter) } && knownNames.size == 1) {
                    knownNames.single()
                } else null
            } else null
            val refEnrichTeacher = matchedEnrichByRef?.teacher?.resolve(teacherDirectory)?.name
                ?.let(::sanitizeTeacherName)?.takeIf { it.isNotBlank() && it.any(Char::isLetter) }
            val markAuthorSel = meshMarkAuthorSelection(mark).resolve(teacherDirectory)
            val markTeacher = sanitizeTeacherName(markAuthorSel.name)
                .takeIf { it.isNotBlank() && it.any(Char::isLetter) }
            // Never attribute a mark to a lesson teacher when the mark explicitly carries a DIFFERENT author/teacher ID.
            fun lessonTeacherIds(ref: String?): Set<String> =
                ref?.substringAfter('|', "")?.substringAfter('|', "")
                    ?.split(',')?.map(String::trim)?.filter(String::isNotBlank)?.toSet().orEmpty()
            fun compatibleWithMarkAuthor(ref: String?): Boolean {
                if (markAuthorSel.ids.isEmpty()) return true
                val lIds = lessonTeacherIds(ref)
                return lIds.isEmpty() || lIds.intersect(markAuthorSel.ids).isNotEmpty()
            }
            val lessonTeacher = resolvedLesson
                ?.takeIf { compatibleWithMarkAuthor(it.teacherRef) }
                ?.teacher?.let(::sanitizeTeacherName)?.takeIf { it.isNotBlank() && it.any(Char::isLetter) }
            val safeRefEnrichTeacher = refEnrichTeacher?.takeIf {
                matchedEnrichByRef == null || compatibleWithMarkAuthor(matchedEnrichByRef.teacher.reference(matchedEnrichByRef.group))
            }
            val resolvedTeacher = markTeacher
                ?: lessonTeacher
                ?: safeRefEnrichTeacher
                ?: unambiguousDayTeacher?.takeIf { markAuthorSel.ids.isEmpty() }
                ?: unambiguousScheduleTeacher?.takeIf { markAuthorSel.ids.isEmpty() }
                ?: old?.teacherName?.takeIf { sameSubject && it.isNotBlank() && (markAuthorSel.ids.isEmpty() || markTeacher != null) }.orEmpty()
            val form = mark.str("control_form_name")
            gradesById[id] = ExternalGrade(
                externalId = id,
                subjectExternalId = subjectId,
                subjectName = subjectName,
                value = if (keepValue) old.value else value.numeric ?: 0,
                textValue = if (keepValue) old.textValue else value.text,
                weight = when {
                    keepValue && weight != null && old.weight == 1.0 && supplementMatches && id !in primaryWeights -> weight
                    keepValue -> old.weight
                    else -> weight ?: old?.weight?.takeIf { sameSubject } ?: 1.0
                },
                dateIso = if (primary || supplementMatches) {
                    if (keepValue) old.dateIso.ifBlank { date.orEmpty() } else date ?: old?.dateIso?.takeIf { sameSubject }.orEmpty()
                } else old?.dateIso.orEmpty(),
                workLabel = if (keepValue) old.workLabel?.ifBlank { null } ?: form else form.ifBlank { old?.workLabel.orEmpty() },
                teacherName = resolvedTeacher,
                lessonTopic = mark.str("lesson_topic").ifBlank { mark.str("topic") }
                    .ifBlank { resolvedLesson?.topic.orEmpty() }.ifBlank { old?.lessonTopic?.takeIf { sameSubject }.orEmpty() },
                typeName = mapControlFormToType(form.ifBlank { old?.workLabel.orEmpty() }),
                comment = mark.str("comment").ifBlank { old?.comment.orEmpty() },
                lessonExternalId = resolvedLesson?.externalId ?: old?.lessonExternalId?.takeIf { sameSubject },
                periodExternalId = when {
                    authoritativePeriod && period != null && supplementMatches -> period
                    primary -> period ?: old?.periodExternalId?.takeIf { sameSubject }
                    else -> old?.periodExternalId ?: period?.takeIf { supplementMatches }
                },
                activityKind = activityKind(mark) ?: resolvedLesson?.activityKind?.takeIf { supplementMatches }
                    ?: old?.activityKind?.takeIf { sameSubject }
            )
            if (primary) {
                primaryMarks += id
                if (weight != null) primaryWeights += id
            }
        }

        val homeworkAliases = mutableMapOf<String, String>()
        val homeworkSummaryIds = mutableSetOf<String>()
        fun storeHomework(row: JsonObject, target: ExternalLesson?, embeddedDefault: Boolean, fallbackId: String) {
            if (providerId == DiaryProviderId.MESH && !row.meshStudentMatches(student.externalStudentId)) return
            val studentIds = (row["student_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (providerId == DiaryProviderId.MESH && student.externalStudentId.isNotBlank() &&
                studentIds.isNotEmpty() && student.externalStudentId !in studentIds) return
            val ids = homeworkIds(row)
            val id = ids.firstNotNullOfOrNull(homeworkAliases::get) ?: ids.firstOrNull() ?: fallbackId
            val embedded = homeworkById[id]
            val rawSubject = row["subject"] as? JsonObject
            val sourceSubjectId = row.str("subject_id").ifBlank { rawSubject?.str("id").orEmpty() }
            val subjectName = row.str("subject_name").ifBlank { rawSubject?.str("name").orEmpty() }
                .ifBlank { target?.subjectName ?: embedded?.subjectName.orEmpty() }
            val subjectId = target?.subjectExternalId ?: embedded?.subjectExternalId
                ?: sourceSubjectId.takeIf { it.isNotBlank() }?.let {
                    registerSubject(it, subjectName.ifBlank { subjectsByKey[it]?.name ?: "Предмет" })
                } ?: subjectName.takeIf { it.isNotBlank() }?.let { registerSubject(null, it) } ?: return
            val scheduledFor = lessonDateTime(row.str("lesson_date_time"), providerId)
            val due = listOf("date_prepared_for", "due_date", "date_to").firstNotNullOfOrNull { parseIsoDate(row.str(it)) }
                ?: scheduledFor?.toLocalDate()?.toString() ?: target?.dateIso ?: embedded?.dueDateIso
                ?: parseIsoDate(row.str("date")) ?: return
            val body = meshHomeworkPlainText(homeworkText(row)).ifBlank { embedded?.body.orEmpty() }
            val matchedSummaryKey = if (ids.isNotEmpty() && !embeddedDefault) {
                homeworkSummaryIds.firstOrNull { key ->
                    homeworkById[key]?.let { it.subjectExternalId == subjectId && it.dueDateIso == due && it.body == body } == true
                }
            } else null
            val replacedSummary = matchedSummaryKey?.let { key ->
                homeworkSummaryIds.remove(key)
                homeworkById.remove(key)
            }
            val assignmentMaterials = homeworkResources(row, id, subjectId, subjectName, due)
            val reboundSummaryMaterials = replacedSummary?.materials.orEmpty().map { mat ->
                if (mat.homeworkExternalId == replacedSummary?.externalId) mat.copy(homeworkExternalId = id) else mat
            }
            val materials = (assignmentMaterials + embedded?.materials.orEmpty() + reboundSummaryMaterials)
                .groupBy { it.externalId }.values
                .map { variants -> variants.firstOrNull { it.url.isNotBlank() } ?: variants.first() }
            val type = row.str("type")
            val workType = row.str("work_type").ifBlank { row.str("homework_type") }
            val indicators = listOf(
                row["materials_amount"], row["materials_count"],
                row["additional_materials_count"], row["tests_count"],
                row["test_spec_binding"], row["tests"]
            ).joinToString(" ") { it?.toString().orEmpty() }
            val hasNonEmptyTestsArray = !(row["tests"] as? JsonArray).isNullOrEmpty()
            val hasNonEmptyTestSpec = row["test_spec_binding"]?.toString()?.trim()?.lowercase()
                ?.let { it !in setOf("{}", "[]", "null", "0", "false", "\"\"", "") } == true
            val hasStructuredDigitalFlag = row.bool("is_digital") || row.bool("is_digital_homework") ||
                row.bool("has_digital_homework") || row.bool("has_test") ||
                row.bool("is_cdz") || row.bool("digital_homework") ||
                hasNonEmptyTestsArray || hasNonEmptyTestSpec
            val hasExplicitCdzPrefix = body.trimStart().startsWith("ЦДЗ:", ignoreCase = true)
            val hasDigitalMaterial = materials.any {
                it.externalId.startsWith("assigned:") ||
                    ((it.materialType == StudyMaterialType.CDZ || it.materialType == StudyMaterialType.TEST) &&
                        it.url.isNotBlank())
            }
            val digital = hasStructuredDigitalFlag ||
                type.contains("TEST", true) || type.contains("DIGITAL", true) || type.contains("CDZ", true) ||
                type.contains("EXAM", true) || type.contains("QUIZ", true) ||
                workType.contains("TEST", true) || workType.contains("DIGITAL", true) || workType.contains("CDZ", true) ||
                indicators.contains("test_spec_binding", true) || indicators.contains("cdz", true) ||
                indicators.contains("digital", true) ||
                hasDigitalMaterial ||
                hasExplicitCdzPrefix ||
                embedded?.isDigitalCdz == true ||
                replacedSummary?.isDigitalCdz == true
            val description = meshHomeworkPlainText(row.str("description"))
                .takeUnless { it == body }.orEmpty()
                .ifBlank { embedded?.description.orEmpty() }
                .ifBlank { replacedSummary?.description.orEmpty() }
            if (body.isBlank() && description.isBlank() &&
                materials.none { it.materialType == StudyMaterialType.ATTACHMENT } &&
                !hasDigitalMaterial &&
                !(digital && ids.isNotEmpty())) return
            ids.forEach { homeworkAliases[it] = id }
            val reportedDone = (row["is_done"] as? JsonPrimitive)?.booleanOrNull
            homeworkById[id] = ExternalHomework(
                externalId = id,
                subjectExternalId = subjectId,
                subjectName = subjectName.ifBlank { subjectsByKey[subjectId]?.name.orEmpty() },
                title = body.lineSequence().firstOrNull().orEmpty().take(120),
                description = description,
                body = body,
                dueDateIso = due,
                isDone = reportedDone ?: (embedded?.isDone == true || replacedSummary?.isDone == true),
                isDigitalCdz = digital,
                materials = materials,
                assignedAt = homeworkTimestamp(row.str("date_assigned_on").ifBlank { row.str("date_assigned") }
                    .ifBlank { row.str("homework_created_at") }.ifBlank { row.str("created_at") }
                    .ifBlank { row.str("date").takeIf { parseIsoDate(it) != due }.orEmpty() })
                    ?: embedded?.assignedAt ?: replacedSummary?.assignedAt,
                modifiedAt = homeworkTimestamp(row.str("homework_updated_at").ifBlank { row.str("updated_at") })
                    ?: embedded?.modifiedAt ?: replacedSummary?.modifiedAt,
                lessonStartMinute = target?.takeIf { it.dateIso == due }?.startMinute
                    ?: scheduledFor?.takeIf { it.toLocalDate().toString() == due }?.let { it.hour * 60 + it.minute }
                    ?: embedded?.takeIf { it.dueDateIso == due }?.lessonStartMinute
                    ?: replacedSummary?.takeIf { it.dueDateIso == due }?.lessonStartMinute,
                activityKind = activityKind(row) ?: target?.activityKind ?: embedded?.activityKind ?: replacedSummary?.activityKind,
                doneKnown = if (reportedDone != null) true else embedded?.doneKnown ?: replacedSummary?.doneKnown
            )
            if (ids.isEmpty() && embeddedDefault) homeworkSummaryIds += id
            materials.forEach { materialsById[it.externalId] = it }
        }
        eventsArray.forEachIndexed { idx, el ->
            val obj = el as? JsonObject ?: return@forEachIndexed
            val eventSource = obj.str("source").uppercase()
            val eventType = obj.str("type").uppercase()
            val rawTitle = obj.str("title")
            val rawSubjectName = obj.str("subject_name")

            // Detect real school calendar holidays / vacations in eventcalendar stream (never treat as a lesson!)
            val isHolidayEvent = obj.bool("is_holiday") ||
                obj.bool("is_vacation") ||
                eventSource in setOf("HOLIDAY", "VACATION", "DAY_OFF") ||
                eventType in setOf("HOLIDAY", "VACATION", "DAY_OFF") ||
                (rawSubjectName.isBlank() && obj.str("subject_id").isBlank() && (
                    rawTitle.contains("каникул", ignoreCase = true) ||
                        rawTitle.contains("празднич", ignoreCase = true) ||
                        rawTitle.equals("выходной", ignoreCase = true)
                    ))
            if (isHolidayEvent) {
                val sIso = parseIsoDate(obj.str("start_at").ifBlank { obj.str("begin_date") }.ifBlank { obj.str("date") })
                val eIso = parseIsoDate(obj.str("finish_at").ifBlank { obj.str("end_date") }.ifBlank { obj.str("date") }) ?: sIso
                registerHoliday(
                    extId = obj.str("id").ifBlank { null },
                    name = rawTitle.ifBlank { rawSubjectName },
                    startIso = sIso,
                    endIso = eIso,
                    kind = parseHolidayKind("$eventSource $eventType", rawTitle)
                )
                return@forEachIndexed
            }

            val knownId = obj.meshSubjectId()
            val subjectName = knownId?.let { subjectsByKey[it]?.name }
                ?: rawSubjectName.takeIf(::isKnownDiarySubjectName)
                ?: rawTitle.takeIf { knownId != null && isKnownDiarySubjectName(it) }.orEmpty()
            val subjectExtId = registerSubject(knownId, subjectName).ifBlank { return@forEachIndexed }
            val startAt = obj.str("start_at")
            val finishAt = obj.str("finish_at")
            val startDt = lessonDateTime(startAt, providerId) ?: return@forEachIndexed
            val endDt = lessonDateTime(finishAt, providerId) ?: startDt.plusMinutes(45)
            val startMin = startDt.hour * 60 + startDt.minute
            val endMin = (endDt.hour * 60 + endDt.minute).coerceAtLeast(startMin + 1)
            val dateIso = startDt.toLocalDate().toString()
            val eventId = obj.str("id").ifBlank { "ev-$dateIso-$idx" }
            val scheduleItemId = listOf("schedule_item_id", "lesson_id", "source_id")
                .firstNotNullOfOrNull { key -> obj.str(key).takeIf { it.isNotBlank() && it != "0" } }
                .orEmpty()
            val group = obj.str("group_id").ifBlank { null }
            fun matches(candidate: ScheduleEnrichment): Boolean =
                (knownId == null || candidate.subjectId == null || knownId == candidate.subjectId) &&
                    (group == null || candidate.group == null || group == candidate.group)
            val enrichById = (scheduleMetaById[scheduleItemId] ?: scheduleMetaById[eventId])?.takeIf(::matches)
            val slotCandidates = scheduleMetaBySlot["$dateIso|$startMin"].orEmpty().filter {
                matches(it) && (scheduleItemId.isBlank() || it.id.isBlank() || scheduleItemId == it.id) &&
                    ((knownId != null && it.subjectId == knownId) ||
                        (subjectName.isNotBlank() && it.subjectName.equals(subjectName, ignoreCase = true)))
            }
            val enrichBySlot = if (slotCandidates.isEmpty()) null else {
                val distinctIds = slotCandidates.map { it.id }.filter { it.isNotBlank() && it != "0" }.distinct()
                val distinctGroups = slotCandidates.mapNotNull { it.group?.takeIf(String::isNotBlank) }.distinct()
                if (distinctIds.size <= 1 && distinctGroups.size <= 1) {
                    slotCandidates.reduce(::mergeEnrichment)
                } else null
            }
            val enrich = when {
                enrichById != null && enrichBySlot != null -> mergeEnrichment(enrichById, enrichBySlot)
                else -> enrichById ?: enrichBySlot
            }

            val room = extractRoomLabel(obj).ifBlank { enrich?.room.orEmpty() }
            var teacher = chooseMeshTeacher(meshTeacherSelection(obj), enrich?.teacher).resolve(teacherDirectory)
            // If an event has embedded marks given on THIS exact lesson with a teacher_name and the lesson itself
            // has no teacher name (and is not replaced / has no conflicting teacher ID), use that exact lesson's mark teacher.
            if (teacher.name.isBlank() && !teacher.hasReplacement && teacher.ids.isEmpty()) {
                val markTeacher = (obj["marks"] as? JsonArray).orEmpty()
                    .filterIsInstance<JsonObject>()
                    .firstNotNullOfOrNull { mk ->
                        sanitizeTeacherName(meshMarkAuthorSelection(mk).resolve(teacherDirectory).name)
                            .takeIf { it.isNotBlank() && it.any(Char::isLetter) }
                    }
                if (markTeacher != null) {
                    teacher = teacher.copy(names = listOf(markTeacher))
                }
            }
            val cancelled = obj.bool("cancelled") || obj.bool("is_cancelled")
            val replaced = obj.bool("replaced") || obj.bool("is_replaced") || obj["replacement"] is JsonObject || teacher.hasReplacement || (enrich?.replaced == true)
            val replacementNote = extractReplacementNote(obj, null, replaced).ifBlank { enrich?.replacementNote.orEmpty() }
            val topic = obj.str("lesson_theme").ifBlank {
                obj.str("lesson_name").takeUnless { it.trim().equals(subjectName.trim(), ignoreCase = true) }.orEmpty()
            }

            rawLessons += ExternalLesson(
                externalId = eventId,
                subjectExternalId = subjectExtId,
                subjectName = subjectName,
                dateIso = dateIso,
                weekday = startDt.dayOfWeek.value,
                position = 0, // assigned per-day below
                startMinute = startMin,
                endMinute = endMin,
                room = room,
                teacher = teacher.name,
                topic = topic,
                cancelled = cancelled,
                replaced = replaced,
                replacementNote = replacementNote,
                activityKind = activityKind(obj) ?: enrich?.activityKind,
                scheduleItemId = scheduleItemId.ifBlank { enrich?.id.orEmpty() }.ifBlank { null },
                teacherRef = teacher.reference(group ?: enrich?.group)
            )

            listOf(eventId, scheduleItemId).filter { it.isNotBlank() }.forEach { lessonBySourceId[it] = rawLessons.last() }

            // Missed or planned absence lesson -> attendance record
            val rawAbsenceReasonId = obj.str("absence_reason_id").takeIf { it.isNotBlank() && it != "0" }
            val isEventPlanned = obj.bool("is_planned_absence") || obj.bool("planned_absence")
            if (obj.bool("is_missed_lesson") || isEventPlanned) {
                val stableLessonRef = scheduleItemId.ifBlank { obj.str("id") }.ifBlank {
                    "slot-$dateIso-$startMin-$subjectExtId"
                }
                val attId = if (isEventPlanned && !obj.bool("is_missed_lesson")) {
                    "ev-plan-$stableLessonRef"
                } else {
                    "ev-abs-$stableLessonRef"
                }
                attendanceById[attId] = ExternalAttendance(
                    externalId = attId,
                    dateIso = startDt.toLocalDate().toString(),
                    subjectExternalId = subjectExtId,
                    subjectName = subjectName,
                    status = if (isEventPlanned && !obj.bool("is_missed_lesson")) AttendanceStatus.PLANNED else AttendanceStatus.ABSENT,
                    reason = when {
                        isEventPlanned && !obj.bool("is_missed_lesson") -> "Запланированное отсутствие"
                        rawAbsenceReasonId != null -> "Отсутствие на уроке (причина №$rawAbsenceReasonId)"
                        else -> "Отсутствие на уроке"
                    },
                    lessonExternalId = scheduleItemId.ifBlank { eventId },
                    isPlanned = isEventPlanned && !obj.bool("is_missed_lesson"),
                    absenceReasonId = rawAbsenceReasonId,
                    source = if (isEventPlanned && !obj.bool("is_missed_lesson")) "planned_absence" else "event_missed"
                )
            }

            // The event can enrich a mark already identified by its server ID.
            (obj["marks"] as? JsonArray)?.forEach { el ->
                (el as? JsonObject)?.let { collectMark(it, subjectExtId, subjectName, lesson = rawLessons.last()) }
            }

            // The calendar may embed either homework rows or a summary with authoritative entries.
            val embedded = listOf("homeworks", "homework").flatMap { key ->
                when (val value = obj[key]) {
                    is JsonArray -> value.filterIsInstance<JsonObject>()
                    is JsonObject -> (value["entries"] as? JsonArray)?.filterIsInstance<JsonObject>()?.takeIf { it.isNotEmpty() }
                        ?: meshListPayload(value)?.filterIsInstance<JsonObject>()?.takeIf { it.isNotEmpty() }
                        ?: if (homeworkText(value).isNotBlank() || value["attachments"] is JsonArray || value["attachment_ids"] is JsonArray) listOf(value)
                        else if ((value.int("total_count") ?: 0) > 0) (value["descriptions"] as? JsonArray).orEmpty()
                            .filterIsInstance<JsonPrimitive>().map { JsonObject(mapOf("description" to it)) }
                        else emptyList()
                    else -> emptyList()
                }
            }
            val lessonForHomework = rawLessons.last()
            val identified = enrich?.homework.orEmpty()
            val detailed = embedded.filterNot { item ->
                homeworkIds(item).isEmpty() && identified.any { meshHomeworkPlainText(homeworkText(it)) == meshHomeworkPlainText(homeworkText(item)) }
            }
            (detailed + identified).forEach { row ->
                storeHomework(row, lessonForHomework, embeddedDefault = true, fallbackId = stableHomeworkFallbackId(row, lessonForHomework.subjectExternalId, lessonForHomework.dateIso))
            }

            val details = obj["details"] as? JsonObject
            val lessonMaterials = listOfNotNull(obj["materials"], details?.get("materials"), details?.get("additional_materials"))
                .flatMap { (it as? JsonArray).orEmpty().filterIsInstance<JsonObject>() }
            lessonMaterials.forEachIndexed { index, group ->
                val entries = (group["items"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: listOf(group)
                entries.forEachIndexed materials@{ child, material ->
                    val targets = material["learningTargets"] as? JsonObject
                    val forHome = material.bool("for_home") || targets?.bool("forHome") == true
                    val forLesson = material.bool("for_lesson") || targets?.bool("forLesson") == true
                    if (forHome && !forLesson || material.bool("is_hidden_from_students") || material.bool("isHiddenFromStudents")) return@materials
                    val kind = material.str("type").ifBlank { material.str("material_type") }.ifBlank { group.str("type") }
                    val url = extractFirstUrl(material).ifBlank { material.str("link") }.ifBlank { extractFirstUrl(group) }
                    val type = if (kind.lowercase() in setOf("attachment", "attachments", "file")) StudyMaterialType.ATTACHMENT
                        else inferMaterialType(kind, material.str("type_name").ifBlank { group.str("type_name") }, material.str("selected_mode"), url, material.str("action_name"))
                    val title = material.str("title").ifBlank { material.str("name") }.ifBlank { material.str("file_name") }
                        .ifBlank { material.str("type_name") }.ifBlank { group.str("type_name") }
                        .ifBlank { if (type == StudyMaterialType.CDZ || type == StudyMaterialType.TEST) "Цифровое задание" else "" }
                    if (title.isBlank() && url.isBlank()) return@materials
                    val key = material.str("uuid").ifBlank { material.str("file_id") }.ifBlank { material.str("id") }
                        .ifBlank { url.substringBefore('?').ifBlank { "$index-$child" } }
                    val id = "lesson:$eventId:$key"
                    materialsById[id] = ExternalStudyMaterial(
                        externalId = id,
                        subjectExternalId = subjectExtId,
                        subjectName = subjectName,
                        title = title.ifBlank { url.substringBefore('?').substringAfterLast('/').ifBlank { url } },
                        materialType = type,
                        url = url,
                        status = material.str("action_name"),
                        dueDateIso = dateIso,
                        lessonExternalId = eventId
                    )
                }
            }
        }

        // Sort lessons per date, assign 1-based positions, and compute break durations automatically!
        // Keep cancelled lessons flagged if needed by overrides, while computing positions on active lessons.
        val lessonsWithBreaks = rawLessons
            .groupBy { it.dateIso }
            .values
            .flatMap { dayList ->
                val active = dayList.filterNot { it.cancelled }.sortedBy { it.startMinute }
                val cancelled = dayList.filter { it.cancelled }
                val positionedActive = active.mapIndexed { idx, lesson ->
                    val next = active.getOrNull(idx + 1)
                    val gapStart = if (next != null && next.startMinute > lesson.endMinute) lesson.endMinute else null
                    val gapEnd = if (gapStart != null && next != null) next.startMinute else null
                    lesson.copy(
                        position = idx + 1,
                        breakStartMinute = gapStart,
                        breakEndMinute = gapEnd
                    )
                }
                positionedActive + cancelled
            }

        activeLessonsByDateAndSubject = lessonsWithBreaks
            .filterNot { it.cancelled }
            .groupBy { it.dateIso to it.subjectExternalId }

        marksArray.forEach { el ->
            (el as? JsonObject)?.let { collectMark(it, primary = true) }
        }

        // 3. Subject marks -> periods, weighted averages, quarter/trimester & year marks (family/mobile/v1/subject_marks)
        // First collect attestation period observations across all subjects so modular calendars (e.g. 5 study modules
        // in periods_schedules vs 3 attestation trimesters in subject_marks) are never collapsed into wrong module spans.
        data class AttestationBucket(
            val key: String,
            var serverId: String?,
            var title: String,
            var rawType: String,
            var orderIndex: Int,
            var isCurrent: Boolean,
            var explicitStartIso: String?,
            var explicitEndIso: String?,
            val explicitKind: Boolean,
            val markDays: MutableList<LocalDate> = mutableListOf()
        )
        fun isNonAttestationPeriod(title: String, rawType: String, obj: JsonObject): Boolean {
            val tl = title.lowercase()
            val rt = rawType.lowercase()
            val isYearWord = tl.contains("год") && !tl.contains("полугод")
            return obj.bool("is_vacation") || obj.bool("is_holiday") || tl.contains("каникул") ||
                rt.contains("vacation") || rt.contains("year") || rt.contains("final") ||
                isYearWord || tl.contains("итог")
        }
        val attestationBuckets = linkedMapOf<String, AttestationBucket>()
        fun findMatchingCalendarPeriod(b: AttestationBucket): ExternalAcademicPeriod? {
            val calPeriods = calendarPeriodKeys.mapNotNull(periodsByKey::get)
            if (calPeriods.isEmpty()) return null
            val bOrd = b.orderIndex.takeIf { it > 0 } ?: serverPeriodOrdinal(b.title, 0)
            val compatible = calPeriods.filter { cp ->
                (b.explicitStartIso == null || b.explicitStartIso!! <= cp.endDateIso) &&
                    (b.explicitEndIso == null || b.explicitEndIso!! >= cp.startDateIso)
            }
            return compatible.singleOrNull { cp ->
                b.serverId != null && cp.externalId == b.serverId &&
                    (bOrd == null || cp.orderIndex <= 0 || bOrd == cp.orderIndex)
            } ?: compatible.singleOrNull { cp ->
                b.explicitStartIso != null && b.explicitEndIso != null &&
                    cp.startDateIso == b.explicitStartIso && cp.endDateIso == b.explicitEndIso
            } ?: compatible.singleOrNull { cp ->
                bOrd != null && cp.orderIndex == bOrd &&
                    (!b.explicitKind || cp.kind == inferPeriodKind(b.rawType, b.title, 0))
            }
        }
        fun mergeIntoBucket(
            serverPeriodId: String?,
            title: String,
            rawType: String,
            startIso: String?,
            endIso: String?,
            orderIndex: Int,
            isCurrent: Boolean,
            marks: JsonArray?
        ): String {
            val ord = serverPeriodOrdinal(title, orderIndex) ?: 0
            val normTitle = title.trim().lowercase()
            val existing = attestationBuckets.values.firstOrNull { b ->
                (serverPeriodId != null && b.serverId == serverPeriodId) ||
                    (startIso != null && endIso != null && b.explicitStartIso == startIso && b.explicitEndIso == endIso) ||
                    ((serverPeriodId == null || b.serverId == null) && normTitle.isNotEmpty() && b.title.trim().lowercase() == normTitle) ||
                    (serverPeriodId == null && b.serverId == null && startIso == null && endIso == null && ord > 0 && b.orderIndex == ord)
            }
            val key = existing?.key ?: (serverPeriodId?.let { "id:$it" }
                ?: if (startIso != null && endIso != null) "span:$startIso:$endIso"
                else if (normTitle.isNotEmpty()) "title:$normTitle"
                else "ord:$ord")
            val bucket = existing ?: AttestationBucket(
                key = key,
                serverId = serverPeriodId,
                title = title.trim(),
                rawType = rawType,
                orderIndex = ord,
                isCurrent = isCurrent,
                explicitStartIso = startIso,
                explicitEndIso = endIso,
                explicitKind = hasExplicitPeriodKind(rawType, title)
            ).also { attestationBuckets[key] = it }
            if (bucket.serverId == null && serverPeriodId != null) bucket.serverId = serverPeriodId
            if ((bucket.title.isBlank() || bucket.title.startsWith("Период ")) && title.isNotBlank() && !title.startsWith("Период ")) {
                bucket.title = title.trim()
            }
            if (bucket.rawType.isBlank() && rawType.isNotBlank()) bucket.rawType = rawType
            if (bucket.orderIndex <= 0 && ord > 0) bucket.orderIndex = ord
            if (isCurrent) bucket.isCurrent = true
            if (startIso != null && (bucket.explicitStartIso == null || startIso < bucket.explicitStartIso!!)) {
                bucket.explicitStartIso = startIso
            }
            if (endIso != null && (bucket.explicitEndIso == null || endIso > bucket.explicitEndIso!!)) {
                bucket.explicitEndIso = endIso
            }
            marks?.forEach { mEl ->
                val m = mEl as? JsonObject ?: return@forEach
                if (!m.meshStudentMatches(student.externalStudentId)) return@forEach
                if ((m["value"] as? JsonPrimitive).meshMarkValue() == null) return@forEach
                m.meshMarkDay()?.let { bucket.markDays += LocalDate.ofEpochDay(it) }
            }
            return key
        }
        subjectMarksArray.forEach { el ->
            val sm = el as? JsonObject ?: return@forEach
            if (!sm.meshStudentMatches(student.externalStudentId)) return@forEach
            (sm["periods"] as? JsonArray)?.forEachIndexed { pIdx, pEl ->
                val p = pEl as? JsonObject ?: return@forEachIndexed
                val pTitle = p.str("title").ifBlank { p.str("name") }.ifBlank { "Период ${pIdx + 1}" }
                val rawType = p.str("type").ifBlank { p.str("period_type") }
                if (isNonAttestationPeriod(pTitle, rawType, p)) return@forEachIndexed
                val startIso = parseIsoDate(p.str("start_iso").ifBlank { p.str("begin_date") }.ifBlank { p.str("start_date") }.ifBlank { p.str("begin") }.ifBlank { p.str("start") })
                val endIso = parseIsoDate(p.str("end_iso").ifBlank { p.str("end_date") }.ifBlank { p.str("end") })
                val serverPeriodId = p.str("id").takeIf { it.isNotBlank() && it != "0" }
                    ?: p.str("period_id").takeIf { it.isNotBlank() && it != "0" }
                    ?: p.str("attestation_period_id").takeIf { it.isNotBlank() && it != "0" }
                mergeIntoBucket(
                    serverPeriodId = serverPeriodId,
                    title = pTitle,
                    rawType = rawType,
                    startIso = startIso,
                    endIso = endIso,
                    orderIndex = p.int("number") ?: p.int("order") ?: 0,
                    isCurrent = p.bool("is_current") || p.bool("current"),
                    marks = p["marks"] as? JsonArray
                )
            }
        }
        val calendarPeriodsSnapshot = calendarPeriodKeys.mapNotNull(periodsByKey::get)
        val calendarIsModularOrGeneric = calendarPeriodsSnapshot.size >= 5 ||
            calendarPeriodsSnapshot.none { cp ->
                hasExplicitPeriodKind("", cp.name) || cp.name.contains("аттестац", ignoreCase = true)
            }
        val attestationOverridesCalendar = calendarPeriodsSnapshot.isNotEmpty() && attestationBuckets.values.any { b ->
            val matched = findMatchingCalendarPeriod(b)
            val bLooksAttestation = b.title.contains("аттестац", ignoreCase = true) ||
                b.rawType.contains("attestation", ignoreCase = true)
            if (matched == null) {
                (calendarIsModularOrGeneric || bLooksAttestation) &&
                    ((b.explicitStartIso != null && b.explicitEndIso != null) || b.markDays.isNotEmpty())
            } else {
                val mStart = runCatching { LocalDate.parse(matched.startDateIso) }.getOrNull()
                val mEnd = runCatching { LocalDate.parse(matched.endDateIso) }.getOrNull()
                val startDiff = if (b.explicitStartIso != null && mStart != null) {
                    kotlin.math.abs(LocalDate.parse(b.explicitStartIso).toEpochDay() - mStart.toEpochDay())
                } else 0L
                val endDiff = if (b.explicitEndIso != null && mEnd != null) {
                    kotlin.math.abs(LocalDate.parse(b.explicitEndIso).toEpochDay() - mEnd.toEpochDay())
                } else 0L
                val markInOtherCalendar = b.markDays.any { day ->
                    val iso = day.toString()
                    (iso < matched.startDateIso || iso > matched.endDateIso) &&
                        calendarPeriodsSnapshot.any { other ->
                            other.externalId != matched.externalId && iso in other.startDateIso..other.endDateIso
                        }
                }
                if (calendarIsModularOrGeneric) {
                    startDiff > 1L || endDiff > 1L || markInOtherCalendar
                } else {
                    bLooksAttestation && (startDiff > 7L || endDiff > 7L || markInOtherCalendar)
                }
            }
        }
        val todayLocal = if (providerId == DiaryProviderId.MESH) LocalDate.now(meshScheduleZone) else LocalDate.now()
        val attestationBucketToExtId = linkedMapOf<String, String>()
        if (attestationOverridesCalendar) {
            val moduleIds = calendarPeriodsSnapshot.mapTo(hashSetOf()) { it.externalId }
            val calMinStart = calendarPeriodsSnapshot.mapNotNull { runCatching { LocalDate.parse(it.startDateIso) }.getOrNull() }.minOrNull()
            val calMaxEnd = calendarPeriodsSnapshot.mapNotNull { runCatching { LocalDate.parse(it.endDateIso) }.getOrNull() }.maxOrNull()
            val orderedBuckets = attestationBuckets.values.sortedWith(
                compareBy<AttestationBucket> { if (it.orderIndex > 0) it.orderIndex else Int.MAX_VALUE }
                    .thenBy { it.explicitStartIso ?: it.markDays.minOrNull()?.toString() ?: "9999-12-31" }
                    .thenBy { it.title }
            )
            data class ResolvedSpan(val bucket: AttestationBucket, val start: LocalDate, val end: LocalDate)
            val spans = mutableListOf<ResolvedSpan>()
            orderedBuckets.forEachIndexed { idx, b ->
                val expStart = b.explicitStartIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                val expEnd = b.explicitEndIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                val minMark = b.markDays.minOrNull()
                val maxMark = b.markDays.maxOrNull()
                var s = expStart ?: minMark ?: return@forEachIndexed
                var e = expEnd ?: maxMark ?: return@forEachIndexed
                if (expStart == null && idx == 0 && calMinStart != null && calMinStart <= s && s.toEpochDay() - calMinStart.toEpochDay() <= 60L) {
                    s = calMinStart
                }
                if (expEnd == null && idx == orderedBuckets.lastIndex && todayLocal >= e &&
                    (calMaxEnd == null || todayLocal <= calMaxEnd)
                ) {
                    e = todayLocal
                }
                if (s <= e) spans += ResolvedSpan(b, s, e)
            }
            val strictlyNonOverlapping = spans.zipWithNext().all { (a, b) -> a.end < b.start }
            if (spans.isNotEmpty() && strictlyNonOverlapping) {
                val nonYearAttCount = spans.size
                val firstSpanDays = spans.first().let { it.end.toEpochDay() - it.start.toEpochDay() + 1L }
                val inferredAttKind = spans.firstNotNullOfOrNull { rs ->
                    if (rs.bucket.explicitKind) inferPeriodKind(rs.bucket.rawType, rs.bucket.title, nonYearAttCount) else null
                } ?: when {
                    nonYearAttCount == 3 -> PeriodGradeKind.TRIMESTER
                    nonYearAttCount == 4 -> PeriodGradeKind.QUARTER
                    nonYearAttCount == 2 && (calendarPeriodsSnapshot.size >= 5 || firstSpanDays in 66L..105L) -> PeriodGradeKind.TRIMESTER
                    nonYearAttCount == 2 && firstSpanDays in 1L..65L -> PeriodGradeKind.QUARTER
                    nonYearAttCount == 2 -> PeriodGradeKind.SEMESTER
                    else -> PeriodGradeKind.QUARTER
                }
                // Drop conflicting teaching-module calendar periods from periodsByKey (holidays/vacations remain intact).
                calendarPeriodKeys.forEach { periodsByKey.remove(it) }
                calendarPeriodKeys.clear()
                spans.forEachIndexed { idx, rs ->
                    val b = rs.bucket
                    val ord = b.orderIndex.takeIf { it > 0 } ?: (idx + 1)
                    val extId = when {
                        b.serverId != null && b.serverId !in moduleIds -> b.serverId!!
                        b.serverId != null -> "att:${b.serverId}"
                        else -> "att:${inferredAttKind.name.lowercase()}:$ord"
                    }
                    val cur = b.isCurrent || todayLocal in rs.start..rs.end
                    val key = "att:${b.key}"
                    periodsByKey[key] = ExternalAcademicPeriod(
                        externalId = extId,
                        name = b.title.ifBlank { "Период $ord" },
                        kind = inferredAttKind,
                        startDateIso = rs.start.toString(),
                        endDateIso = rs.end.toString(),
                        isCurrent = cur,
                        orderIndex = ord
                    )
                    attestationBucketToExtId[b.key] = extId
                }
            }
        }

        subjectMarksArray.forEach { el ->
            val sm = el as? JsonObject ?: return@forEach
            if (!sm.meshStudentMatches(student.externalStudentId)) return@forEach
            val sid = sm.meshSubjectId() ?: return@forEach
            val subjectName = sm.str("subject_name").ifBlank { subjectsByKey[sid]?.name.orEmpty() }
            val subjectExtId = registerSubject(sid, subjectName)
            val yearMarkVal = parseMark(sm.str("year_mark"))
            val overallAvg = listOf("average_by_all", "average", "weighted_average", "avg_mark")
                .firstNotNullOfOrNull { sm.double(it) }
            if (yearMarkVal != null || overallAvg != null) {
                val yid = "year-$subjectExtId"
                val prevYear = periodGradesById[yid]
                periodGradesById[yid] = ExternalPeriodGrade(
                    externalId = yid,
                    subjectExternalId = subjectExtId,
                    subjectName = subjectName,
                    periodName = "Годовая",
                    periodKind = PeriodGradeKind.YEAR,
                    gradeValue = yearMarkVal?.first?.takeIf { it != 0 } ?: prevYear?.gradeValue?.takeIf { yearMarkVal == null },
                    textValue = yearMarkVal?.second ?: prevYear?.textValue?.takeIf { yearMarkVal == null },
                    weightedAverage = overallAvg ?: prevYear?.weightedAverage
                )
            }
            val periodsArr = sm["periods"] as? JsonArray
            val nonYearPeriodsCount = periodsArr?.count { pEl ->
                val pObj = pEl as? JsonObject ?: return@count false
                val t = pObj.str("title").ifBlank { pObj.str("name") }
                val rt = pObj.str("type").ifBlank { pObj.str("period_type") }
                !isNonAttestationPeriod(t, rt, pObj)
            } ?: 0
            periodsArr?.forEachIndexed { pIdx, pEl ->
                val p = pEl as? JsonObject ?: return@forEachIndexed
                val pTitle = p.str("title").ifBlank { p.str("name") }.ifBlank { "Период ${pIdx + 1}" }
                val fixed = parseMark(p.str("fixed_value"))
                val avg = listOf("value", "weighted_average", "average_mark", "avg_mark")
                    .firstNotNullOfOrNull { p.double(it) }
                val startIso = parseIsoDate(p.str("start_iso").ifBlank { p.str("begin_date") }.ifBlank { p.str("start_date") }.ifBlank { p.str("begin") }.ifBlank { p.str("start") })
                val endIso = parseIsoDate(p.str("end_iso").ifBlank { p.str("end_date") }.ifBlank { p.str("end") })
                val rawType = p.str("type").ifBlank { p.str("period_type") }
                val kind = inferPeriodKind(rawType, pTitle, nonYearPeriodsCount)
                val serverPeriodId = p.str("id").takeIf { it.isNotBlank() && it != "0" }
                    ?: p.str("period_id").takeIf { it.isNotBlank() && it != "0" }
                    ?: p.str("attestation_period_id").takeIf { it.isNotBlank() && it != "0" }
                val attExtId = if (attestationBucketToExtId.isNotEmpty() && !isNonAttestationPeriod(pTitle, rawType, p)) {
                    val ord = serverPeriodOrdinal(pTitle, p.int("number") ?: p.int("order") ?: 0) ?: 0
                    val normTitle = pTitle.trim().lowercase()
                    val bKey = attestationBuckets.values.firstOrNull { b ->
                        (serverPeriodId != null && b.serverId == serverPeriodId) ||
                            (startIso != null && endIso != null && b.explicitStartIso == startIso && b.explicitEndIso == endIso) ||
                            ((serverPeriodId == null || b.serverId == null) && normTitle.isNotEmpty() && b.title.trim().lowercase() == normTitle) ||
                            (serverPeriodId == null && b.serverId == null && startIso == null && endIso == null && ord > 0 && b.orderIndex == ord)
                    }?.key
                    bKey?.let(attestationBucketToExtId::get)
                } else null
                val canonicalPeriodExtId = attExtId ?: registerAcademicPeriod(
                    extId = serverPeriodId,
                    name = p.str("title").ifBlank { p.str("name") },
                    kind = kind,
                    startIso = startIso,
                    endIso = endIso,
                    isCurrent = p.bool("is_current") || p.bool("current"),
                    orderIndex = p.int("number") ?: p.int("order") ?: 0,
                    explicitKind = hasExplicitPeriodKind(rawType, pTitle)
                )
                val canonical = periodsByKey.values.firstOrNull { it.externalId == canonicalPeriodExtId }
                val resolvedPeriodKind = canonical?.kind ?: kind
                val pid = if (resolvedPeriodKind == PeriodGradeKind.YEAR && "year-$subjectExtId" in periodGradesById) {
                    "year-$subjectExtId"
                } else {
                    "period-$subjectExtId-${canonicalPeriodExtId ?: serverPeriodId ?: startIso ?: pIdx}"
                }
                val previous = periodGradesById[pid]
                periodGradesById[pid] = ExternalPeriodGrade(
                    externalId = pid,
                    subjectExternalId = subjectExtId,
                    subjectName = subjectName,
                    periodName = pTitle,
                    periodKind = resolvedPeriodKind,
                    gradeValue = fixed?.first?.takeIf { it != 0 } ?: previous?.gradeValue?.takeIf { fixed == null },
                    textValue = fixed?.second ?: previous?.textValue?.takeIf { fixed == null },
                    weightedAverage = avg ?: previous?.weightedAverage,
                    startDateIso = canonical?.startDateIso ?: startIso ?: previous?.startDateIso,
                    endDateIso = canonical?.endDateIso ?: endIso ?: previous?.endDateIso,
                    periodExternalId = canonicalPeriodExtId ?: previous?.periodExternalId
                )
                val periodId = canonicalPeriodExtId ?: serverPeriodId
                (p["marks"] as? JsonArray)?.forEach { mark ->
                    (mark as? JsonObject)?.let {
                        collectMark(
                            it,
                            subjectExtId,
                            subjectName,
                            inheritedPeriodId = periodId,
                            authoritativePeriod = attExtId != null
                        )
                    }
                }
            }
            (sm["marks"] as? JsonArray)?.forEach { mark ->
                (mark as? JsonObject)?.let { collectMark(it, subjectExtId, subjectName) }
            }
        }

        // Bind any remaining period-less grades to matching imported academic periods by date range
        val parsedPeriods = periodsByKey.values.sortedWith(
            compareBy<ExternalAcademicPeriod> { if (it.orderIndex > 0) it.orderIndex else Int.MAX_VALUE }
                .thenBy { it.startDateIso }
        )
        val calendarPeriods = calendarPeriodKeys.mapNotNull(periodsByKey::get)
        val systemPeriods = calendarPeriods.ifEmpty { parsedPeriods }
        val todayIso = LocalDate.now().toString()
        val currentKind = systemPeriods.filter { todayIso in it.startDateIso..it.endDateIso }
            .map { it.kind }.distinct().singleOrNull()
        val systemCounts = systemPeriods.groupingBy { it.kind }.eachCount()
        val detectedSystem: PeriodGradeKind? = currentKind ?: systemCounts.entries
            .sortedWith(compareByDescending<Map.Entry<PeriodGradeKind, Int>> { it.value }.thenBy {
                when (it.key) {
                    PeriodGradeKind.TRIMESTER -> 0
                    PeriodGradeKind.QUARTER -> 1
                    PeriodGradeKind.SEMESTER -> 2
                    else -> 3
                }
            }).firstOrNull()?.key
        if (parsedPeriods.isNotEmpty()) {
            val primaryPeriods = if (detectedSystem != null) {
                parsedPeriods.filter { it.kind == detectedSystem }.ifEmpty { parsedPeriods }
            } else parsedPeriods
            val periodSpans = primaryPeriods.mapNotNull { per ->
                val s = runCatching { LocalDate.parse(per.startDateIso) }.getOrNull() ?: return@mapNotNull null
                val e = runCatching { LocalDate.parse(per.endDateIso) }.getOrNull() ?: return@mapNotNull null
                Triple(per, s, e)
            }
            gradesById.entries.forEach { (id, g) ->
                if (g.periodExternalId.isNullOrBlank()) {
                    val d = runCatching { LocalDate.parse(g.dateIso) }.getOrNull()
                    val matched = if (d != null) periodSpans.firstOrNull { (_, s, e) -> !d.isBefore(s) && !d.isAfter(e) }?.first else null
                    if (matched != null) {
                        gradesById[id] = g.copy(periodExternalId = matched.externalId, periodName = matched.name)
                    }
                }
            }
        }

        // Standalone rows enrich calendar homework and provide assignments outside returned events.
        homeworksArray.forEach { item ->
            val row = item as? JsonObject ?: return@forEach
            val target = listOf("lesson_id", "schedule_item_id", "event_id", "lesson")
                .firstNotNullOfOrNull { key -> lessonBySourceId[row.str(key)] }
                ?: (row["lesson"] as? JsonObject)?.str("id")?.let(lessonBySourceId::get)
            storeHomework(row, target, embeddedDefault = false, fallbackId = stableHomeworkFallbackId(row, target?.subjectExternalId.orEmpty(), target?.dateIso.orEmpty()))
        }

        // 5. Attendance / school visits from family/mobile/v1/visits
        visitsArray.forEachIndexed { dIdx, el ->
            val dayObj = el as? JsonObject ?: return@forEachIndexed
            val dateIso = parseIsoDate(dayObj.str("date")) ?: return@forEachIndexed
            val visits = dayObj["visits"]?.let { it as? JsonArray }
            if (visits != null && visits.isNotEmpty()) {
                visits.forEachIndexed { vIdx, vEl ->
                    val v = vEl as? JsonObject ?: return@forEachIndexed
                    val inTime = v.str("in")
                    val outTime = v.str("out")
                    val vid = "visit-$dateIso-$vIdx"
                    attendanceById[vid] = ExternalAttendance(
                        externalId = vid,
                        dateIso = dateIso,
                        status = AttendanceStatus.PRESENT,
                        arrivalTime = inTime,
                        departureTime = outTime,
                        reason = if (inTime.isNotBlank()) "Проход в школу: $inTime" + (if (outTime.isNotBlank()) "–$outTime" else "") else "Посещение зафиксировано"
                    )
                }
            } else {
                val statusStr = dayObj.str("status").uppercase()
                if (statusStr.isNotBlank()) {
                    val status = when (statusStr) {
                        "PRESENT", "ATTENDED", "VISITED" -> AttendanceStatus.PRESENT
                        "LATE" -> AttendanceStatus.LATE
                        "EXCUSED" -> AttendanceStatus.EXCUSED
                        "PLANNED" -> AttendanceStatus.PLANNED
                        "ABSENT", "MISSED", "SICK", "Н", "Б", "НВ" -> AttendanceStatus.ABSENT
                        else -> null
                    }
                    if (status != null) {
                        val vid = "visit-$dateIso-$dIdx"
                        attendanceById[vid] = ExternalAttendance(
                            externalId = vid,
                            dateIso = dateIso,
                            status = status,
                            reason = dayObj.str("reason"),
                            isPlanned = status == AttendanceStatus.PLANNED,
                            source = "visit"
                        )
                    }
                }
            }
        }

        // 6. Planned & notified absences from family/web/v1/attendance
        attendanceArray.forEachIndexed { dIdx, el ->
            val dayObj = el as? JsonObject ?: return@forEachIndexed
            val dateIso = parseIsoDate(dayObj.str("date")) ?: return@forEachIndexed
            val dayNotified = dayObj.bool("notified")
            val dayReasonId = dayObj.str("reason_id").takeIf { it.isNotBlank() && it != "0" }
            val dayDesc = dayObj.str("description").ifBlank { dayObj.str("summary") }
            val lessons = (dayObj["lessons"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
            val todayIso = LocalDate.now(meshScheduleZone).toString()
            if (lessons.isNotEmpty()) {
                lessons.forEachIndexed { lIdx, lObj ->
                    val notified = lObj.bool("notified") || dayNotified
                    val reasonId = lObj.str("reason_id").takeIf { it.isNotBlank() && it != "0" } ?: dayReasonId
                    val schedId = lObj.str("schedule_item_id").takeIf { it.isNotBlank() && it != "0" }
                    val subjId = lObj.str("subject_id").takeIf { it.isNotBlank() && it != "0" }
                    val subjName = lObj.str("subject_name").ifBlank { subjectsByKey[subjId]?.name.orEmpty() }
                    val desc = lObj.str("description").ifBlank { dayDesc }
                    val isPlanned = notified && dateIso >= todayIso
                    val attKey = if (schedId != null) {
                        if (isPlanned) "plan-$dateIso-$schedId" else "abs-$dateIso-$schedId"
                    } else {
                        val subjTag = subjId ?: subjName.lowercase().ifBlank { "$lIdx" }
                        if (isPlanned) "plan-$dateIso-$subjTag" else "abs-$dateIso-$subjTag"
                    }
                    // Preserve teacher-confirmed missed event if both exist for the same lesson.
                    val existingConfirmed = schedId != null && attendanceById.containsKey("ev-abs-$schedId")
                    if (!existingConfirmed || !isPlanned) {
                        attendanceById[attKey] = ExternalAttendance(
                            externalId = attKey,
                            dateIso = dateIso,
                            subjectExternalId = subjId?.let { registerSubject(it, subjName) },
                            subjectName = subjName,
                            status = if (isPlanned) AttendanceStatus.PLANNED else AttendanceStatus.ABSENT,
                            reason = desc.ifBlank {
                                if (isPlanned) "Запланированное отсутствие" else "Отсутствие на уроке"
                            },
                            lessonExternalId = schedId,
                            isPlanned = isPlanned,
                            absenceReasonId = reasonId,
                            source = if (isPlanned) "planned_absence" else "attendance_api"
                        )
                    }
                }
            } else if (dayNotified) {
                val isPlanned = dateIso >= todayIso
                val attKey = if (isPlanned) "plan-day-$dateIso-$dIdx" else "abs-day-$dateIso-$dIdx"
                attendanceById[attKey] = ExternalAttendance(
                    externalId = attKey,
                    dateIso = dateIso,
                    status = if (isPlanned) AttendanceStatus.PLANNED else AttendanceStatus.ABSENT,
                    reason = dayDesc.ifBlank {
                        if (isPlanned) "Запланированное отсутствие на день" else "Отсутствие на учебный день"
                    },
                    isPlanned = isPlanned,
                    absenceReasonId = dayReasonId,
                    source = if (isPlanned) "planned_absence" else "attendance_api"
                )
            }
        }

        return DiarySyncBundle(
            providerId = providerId,
            fetchedAtEpochMs = System.currentTimeMillis(),
            student = student,
            subjects = subjectsByKey.values.toList(),
            lessons = lessonsWithBreaks,
            grades = gradesById.values.filter { it.subjectExternalId.isNotBlank() }.map { grade ->
                grade.copy(subjectName = subjectsByKey[grade.subjectExternalId]?.name ?: grade.subjectName.takeIf(::isKnownDiarySubjectName).orEmpty())
            },
            homework = homeworkById.values.toList(),
            materials = materialsById.values.toList(),
            attendance = attendanceById.values.toList(),
            periodFinalGrades = periodGradesById.values.toList(),
            academicPeriods = parsedPeriods,
            holidays = holidaysByKey.values.toList(),
            academicSystem = detectedSystem
        )
    }

    internal fun meshLessonDetailBundle(
        payload: JsonObject,
        student: DiaryStudentProfile,
        eventId: String,
        externalSubjectId: String,
        subjectName: String,
        date: LocalDate,
        start: Int,
        end: Int
    ): DiarySyncBundle {
        val lesson = (payload["lesson"] as? JsonObject) ?: payload
        val clock = date.atStartOfDay()
        val fields = (payload + lesson).filterKeys { it in setOf("details", "materials", "lesson_education_type", "course_lesson_type") }
        val entry = JsonObject(fields + mapOf(
            "id" to JsonPrimitive(eventId),
            "subject_id" to JsonPrimitive(externalSubjectId),
            "subject_name" to JsonPrimitive(subjectName),
            "start_at" to JsonPrimitive(clock.plusMinutes(start.toLong()).toString()),
            "finish_at" to JsonPrimitive(clock.plusMinutes(end.toLong()).toString()),
            "homeworks" to (lesson["lesson_homeworks"] ?: payload["lesson_homeworks"] ?: JsonArray(emptyList()))
        ))
        return assembleFromMesRestArrays(DiaryProviderId.MESH, student, eventsArray = JsonArray(listOf(entry)))
            .copy(lessons = emptyList(), grades = emptyList())
    }

    private data class ScheduleEnrichment(
        val teacher: MeshTeacherSelection,
        val room: String,
        val replaced: Boolean,
        val replacementNote: String,
        val activityKind: String?,
        val homework: List<JsonObject>,
        val subjectId: String?,
        val group: String?,
        val id: String,
        val subjectName: String
    )

    private val invalidNameTokens = setOf("null", "undefined", "none", "n/a", "-", "—", "–", "нет", "не указан")

    internal fun sanitizeTeacherName(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val clean = raw.replace('\u00A0', ' ').replace(Regex("""\s+"""), " ").trim()
        if (clean.isEmpty() || clean.lowercase() in invalidNameTokens) return ""
        return clean.take(240)
    }

    internal fun stampDateOnScheduleItem(el: JsonElement, dateIso: String): JsonElement {
        if (dateIso.isBlank() || el !is JsonObject) return el
        val needsRootDate = el.str("date").isBlank()
        val lessonObj = el["lesson"] as? JsonObject
        val needsLessonDate = lessonObj != null && lessonObj.str("date").isBlank()
        if (!needsRootDate && !needsLessonDate) return el
        val map = LinkedHashMap<String, JsonElement>(el)
        if (needsRootDate) map["date"] = JsonPrimitive(dateIso)
        if (needsLessonDate) {
            val lessonMap = LinkedHashMap<String, JsonElement>(lessonObj)
            lessonMap["date"] = JsonPrimitive(dateIso)
            map["lesson"] = JsonObject(lessonMap)
        }
        return JsonObject(map)
    }

    internal fun extractTeacherFullName(obj: JsonObject): String = meshTeacherSelection(obj).name
    internal fun extractMarkTeacherFullName(obj: JsonObject): String = meshMarkAuthorSelection(obj).name

    internal fun extractRoomLabel(obj: JsonObject): String {
        val repRoom = (obj["replacement"] as? JsonObject)?.let { rep ->
            rep.str("room_number").ifBlank { rep.str("room_name") }.ifBlank { rep.str("room") }
        }.orEmpty()
        val roomObj = obj["room"] as? JsonObject
        val rawRoom = repRoom
            .ifBlank { obj.str("room_number") }
            .ifBlank { obj.str("cabinet_number") }
            .ifBlank { obj.str("room_name") }
            .ifBlank { roomObj?.str("number").orEmpty().ifBlank { roomObj?.str("name").orEmpty() } }
            .ifBlank { obj.str("room") }
            .ifBlank { obj.str("place") }
        val building = obj.str("building_name").ifBlank { obj.str("building") }
        val combined = when {
            building.isNotBlank() && rawRoom.isNotBlank() && !rawRoom.contains(building, ignoreCase = true) -> "$building, $rawRoom"
            rawRoom.isNotBlank() -> rawRoom
            else -> building
        }
        return app.schoolflow.domain.RoomFormat.sanitizeRoom(combined)
    }

    private fun extractReplacementNote(primary: JsonObject, secondary: JsonObject?, replaced: Boolean): String {
        if (!replaced) return ""
        val repObj = (primary["replacement"] as? JsonObject) ?: (secondary?.get("replacement") as? JsonObject)
        val hasRepTeacher = repObj?.get("teacher") != null || !repObj?.str("teacher_name").isNullOrBlank() ||
            primary["replacement_teacher"] != null || primary.bool("is_teacher_replaced")
        val hasRepRoom = !repObj?.str("room_number").isNullOrBlank() || !repObj?.str("room_name").isNullOrBlank() ||
            primary.bool("is_room_replaced")
        val explicitReason = primary.str("replacement_reason").ifBlank { repObj?.str("reason").orEmpty() }
        return when {
            explicitReason.isNotBlank() -> explicitReason.take(80)
            hasRepTeacher && hasRepRoom -> "Замена учителя и кабинета"
            hasRepTeacher -> "Замена учителя"
            hasRepRoom -> "Замена кабинета"
            else -> "Замена"
        }
    }

    private val ruQuarterRegex = Regex("""четверт(?:ь|и|ью|ей|ям|ями|ях|н[а-яё]*)""")

    private fun hasExplicitPeriodKind(rawType: String, title: String): Boolean {
        val combined = "$rawType $title".lowercase()
        val isYear = combined.contains("год") && !combined.contains("полугод")
        return combined.contains("триместр") || combined.contains("trimester") ||
            combined.contains("полугод") || combined.contains("семестр") ||
            combined.contains("semester") || combined.contains("half") ||
            ruQuarterRegex.containsMatchIn(combined) || combined.contains("quarter") ||
            isYear || combined.contains("year") ||
            combined.contains("итог") || combined.contains("final")
    }

    private fun serverPeriodOrdinal(name: String, number: Int): Int? =
        number.takeIf { it > 0 } ?: app.schoolflow.domain.extractPeriodOrdinal(name)

    private fun inferPeriodKind(rawType: String, title: String, nonYearCountHint: Int = 0): PeriodGradeKind {
        val combined = "$rawType $title".lowercase()
        val isYear = combined.contains("год") && !combined.contains("полугод")
        return when {
            combined.contains("триместр") || combined.contains("trimester") -> PeriodGradeKind.TRIMESTER
            combined.contains("полугод") || combined.contains("семестр") || combined.contains("semester") || combined.contains("half") -> PeriodGradeKind.SEMESTER
            isYear || combined.contains("year") -> PeriodGradeKind.YEAR
            combined.contains("итог") || combined.contains("final") -> PeriodGradeKind.FINAL
            ruQuarterRegex.containsMatchIn(combined) || combined.contains("quarter") -> PeriodGradeKind.QUARTER
            nonYearCountHint == 3 -> PeriodGradeKind.TRIMESTER
            nonYearCountHint == 2 -> PeriodGradeKind.SEMESTER
            else -> PeriodGradeKind.QUARTER
        }
    }

    private fun stableHomeworkFallbackId(row: JsonObject, subjectExtId: String, dateIso: String): String {
        val due = listOf("date_prepared_for", "due_date", "date_to", "date")
            .firstNotNullOfOrNull { parseIsoDate(row.str(it)) } ?: dateIso
        val subj = subjectExtId.ifBlank { row.str("subject_id") }.ifBlank { row.str("subject_name").lowercase() }
        val text = meshHomeworkPlainText(homeworkText(row)).ifBlank { meshHomeworkPlainText(row.str("description")) }
            .trim().lowercase().replace(Regex("""\s+"""), " ")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$subj|$due|$text".toByteArray(Charsets.UTF_8))
        return "hw-h-" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * Parses structured CSV exports (supports headers for schedule, grades, or homework):
     * Example schedule row: `lesson;Алгебра;2026-12-14;08:30;09:15;204;Иванова А.П.`
     * Example grade row:    `grade;Алгебра;5;2.0;2026-12-14;Контрольная`
     * Example homework row: `homework;Физика;Параграф 14;2026-12-15;cdz`
     */
    private fun parseCsvPayload(
        rawCsv: String,
        sourceName: String,
        providerId: DiaryProviderId
    ): Result<DiarySyncBundle> = runCatching {
        val lines = rawCsv.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }
        require(lines.isNotEmpty()) { "CSV-файл не содержит данных." }
        val sep = if (lines.first().count { it == ';' } >= lines.first().count { it == ',' }) ';' else ','
        val subjects = linkedMapOf<String, ExternalSubject>()
        val lessons = mutableListOf<ExternalLesson>()
        val grades = mutableListOf<ExternalGrade>()
        val homeworks = mutableListOf<ExternalHomework>()
        val attendance = mutableListOf<ExternalAttendance>()
        val periodGrades = mutableListOf<ExternalPeriodGrade>()

        fun regSubj(name: String): String {
            val clean = name.trim().ifBlank { "Предмет" }
            val key = "csv:${clean.lowercase()}"
            subjects.putIfAbsent(key, ExternalSubject(key, clean))
            return key
        }

        lines.forEachIndexed { idx, line ->
            val cols = line.split(sep).map { it.trim().trim('"') }
            if (cols.size < 3) return@forEachIndexed
            val kind = cols[0].lowercase()
            if (kind == "type" || kind == "тип") return@forEachIndexed
            when (kind) {
                "lesson", "урок" -> {
                    val subj = cols[1]
                    val date = parseIsoDate(cols[2]) ?: LocalDate.now().toString()
                    val ld = LocalDate.parse(date)
                    val startMin = parseMinute(cols.getOrNull(3)) ?: (8 * 60 + 30)
                    val endMin = parseMinute(cols.getOrNull(4)) ?: (startMin + 45)
                    lessons += ExternalLesson(
                        externalId = "csv-lesson-$idx",
                        subjectExternalId = regSubj(subj),
                        subjectName = subj,
                        dateIso = date,
                        weekday = ld.dayOfWeek.value,
                        position = lessons.count { it.dateIso == date } + 1,
                        startMinute = startMin,
                        endMinute = endMin.coerceAtLeast(startMin + 1),
                        room = cols.getOrNull(5).orEmpty(),
                        teacher = cols.getOrNull(6).orEmpty()
                    )
                }
                "grade", "оценка" -> {
                    val subj = cols[1]
                    val v = cols[2].toIntOrNull()?.takeIf { it in 1..5 } ?: return@forEachIndexed
                    val w = cols.getOrNull(3)?.replace(',', '.')?.toDoubleOrNull()?.coerceIn(0.5, 5.0) ?: 1.0
                    val date = parseIsoDate(cols.getOrNull(4).orEmpty()) ?: LocalDate.now().toString()
                    grades += ExternalGrade(
                        externalId = "csv-grade-$idx",
                        subjectExternalId = regSubj(subj),
                        subjectName = subj,
                        value = v,
                        weight = w,
                        dateIso = date,
                        comment = cols.getOrNull(5).orEmpty()
                    )
                }
                "homework", "дз", "задание" -> {
                    val subj = cols[1]
                    val text = cols[2]
                    val due = parseIsoDate(cols.getOrNull(3).orEmpty()) ?: LocalDate.now().plusDays(1).toString()
                    val isCdz = cols.getOrNull(4)?.contains("cdz", true) == true || cols.getOrNull(4)?.contains("цдз", true) == true
                    homeworks += ExternalHomework(
                        externalId = "csv-hw-$idx",
                        subjectExternalId = regSubj(subj),
                        subjectName = subj,
                        title = text,
                        dueDateIso = due,
                        isDigitalCdz = isCdz
                    )
                }
                "attendance", "посещаемость" -> {
                    val date = parseIsoDate(cols[1]) ?: LocalDate.now().toString()
                    val status = runCatching { AttendanceStatus.valueOf(cols[2].uppercase()) }.getOrDefault(AttendanceStatus.PRESENT)
                    attendance += ExternalAttendance(
                        externalId = "csv-att-$idx",
                        dateIso = date,
                        status = status,
                        reason = cols.getOrNull(3).orEmpty()
                    )
                }
                "final", "итог", "четверть" -> {
                    val subj = cols[1]
                    val periodName = cols[2]
                    val value = cols.getOrNull(3)?.toIntOrNull()?.takeIf { it in 1..5 }
                    val avg = cols.getOrNull(4)?.replace(',', '.')?.toDoubleOrNull()
                    periodGrades += ExternalPeriodGrade(
                        externalId = "csv-fin-$idx",
                        subjectExternalId = regSubj(subj),
                        subjectName = subj,
                        periodName = periodName,
                        periodKind = if (periodName.contains("год", true)) PeriodGradeKind.YEAR else PeriodGradeKind.QUARTER,
                        gradeValue = value,
                        weightedAverage = avg
                    )
                }
            }
        }
        require(lessons.isNotEmpty() || grades.isNotEmpty() || homeworks.isNotEmpty() || periodGrades.isNotEmpty()) {
            "Не удалось распознать строки CSV (ожидаются префиксы: lesson, grade, homework, attendance, final)."
        }
        // Compute break intervals between adjacent CSV lessons
        val lessonsWithBreaks = lessons.groupBy { it.dateIso }.values.flatMap { dayList ->
            val sorted = dayList.sortedBy { it.startMinute }
            sorted.mapIndexed { idx, l ->
                val next = sorted.getOrNull(idx + 1)
                val bs = if (next != null && next.startMinute > l.endMinute) l.endMinute else null
                val be = if (bs != null && next != null) next.startMinute else null
                l.copy(position = idx + 1, breakStartMinute = bs, breakEndMinute = be)
            }
        }
        DiarySyncBundle(
            providerId = providerId,
            student = DiaryStudentProfile(
                externalStudentId = "file-${sourceName.hashCode()}",
                displayName = sourceName
            ),
            subjects = subjects.values.toList(),
            lessons = lessonsWithBreaks,
            grades = grades,
            homework = homeworks,
            attendance = attendance,
            periodFinalGrades = periodGrades
        )
    }

    private fun parseProfileObject(obj: JsonObject?, fallbackName: String): DiaryStudentProfile {
        if (obj == null) {
            return DiaryStudentProfile(externalStudentId = "import-default", displayName = fallbackName)
        }
        val child = obj["children"]?.let { it as? JsonArray }?.firstOrNull()?.let { it as? JsonObject }
        val profileObj = obj["profile"]?.let { it as? JsonObject } ?: obj
        val id = child?.str("id").orEmpty().ifBlank { profileObj.str("id") }.ifBlank { "import-default" }
        val fullName = listOf(
            child?.str("last_name") ?: profileObj.str("last_name"),
            child?.str("first_name") ?: profileObj.str("first_name")
        ).filter { it.isNotBlank() }.joinToString(" ").ifBlank {
            profileObj.str("displayName").ifBlank { fallbackName }
        }
        return DiaryStudentProfile(
            externalStudentId = id,
            displayName = fullName,
            className = child?.str("class_name").orEmpty().ifBlank { profileObj.str("class_name") },
            schoolName = child?.get("school")?.let { it as? JsonObject }?.str("short_name").orEmpty()
                .ifBlank { profileObj.str("school_name") }
        )
    }

    private fun parseIsoDateTime(raw: String): LocalDateTime? {
        if (raw.isBlank()) return null
        return runCatching { OffsetDateTime.parse(raw).toLocalDateTime() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(raw) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(raw, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(raw, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) }.getOrNull()
    }

    private fun parseIsoDate(raw: String): String? {
        val clean = raw.trim()
        if (clean.isBlank()) return null
        clean.toLongOrNull()?.takeIf { it in 946684800L..7258118400000L }?.let { ts ->
            val inst = if (ts >= 100_000_000_000L) Instant.ofEpochMilli(ts) else Instant.ofEpochSecond(ts)
            return inst.atZone(meshScheduleZone).toLocalDate().toString()
        }
        runCatching { OffsetDateTime.parse(clean).atZoneSameInstant(meshScheduleZone).toLocalDate().toString() }.getOrNull()?.let { return it }
        runCatching { Instant.parse(clean).atZone(meshScheduleZone).toLocalDate().toString() }.getOrNull()?.let { return it }
        val head = clean.take(10)
        return runCatching { LocalDate.parse(head).toString() }.getOrNull()
            ?: runCatching { LocalDate.parse(head, DateTimeFormatter.ofPattern("dd.MM.yyyy")).toString() }.getOrNull()
    }

    internal fun meshScheduleDate(raw: String, provider: DiaryProviderId): String? =
        lessonDateTime(raw, provider)?.toLocalDate()?.toString()

    private fun lessonDateTime(raw: String, provider: DiaryProviderId): LocalDateTime? {
        if (provider != DiaryProviderId.MESH) return parseIsoDateTime(raw)
        return runCatching { OffsetDateTime.parse(raw).atZoneSameInstant(meshScheduleZone).toLocalDateTime() }.getOrNull()
            ?: raw.toLongOrNull()?.takeIf { it in 946684800..7258118400000L }?.let {
                val instant = if (it >= 100000000000L) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it)
                instant.atZone(meshScheduleZone).toLocalDateTime()
            } ?: parseIsoDateTime(raw)
    }

    internal fun activityKind(row: JsonObject): String? = diaryActivityKind(
        row.str("source"), row.str("type"), row.str("lesson_type"), row.str("course_lesson_type"),
        row.str("lesson_education_type"), row.str("external_activities_type"),
        *(row["types"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toTypedArray()
    )

    private fun homeworkResources(
        row: JsonObject, homeworkId: String, subjectId: String, subjectName: String, due: String
    ): List<ExternalStudyMaterial> {
        fun linked(id: String, title: String, type: StudyMaterialType, url: String, status: String = "") =
            ExternalStudyMaterial(id, subjectId, subjectName, homeworkId, title, type, url, status, due)
        return buildList {
            val fileIds = hashSetOf<String>()
            (row["attachments"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEachIndexed { index, file ->
                val key = file.str("file_id").ifBlank { file.str("id") }.ifBlank { index.toString() }
                val name = file.str("name").ifBlank { file.str("file_name") }.ifBlank { "Вложение" }
                val url = extractFirstUrl(file).ifBlank { file.str("link") }
                fileIds += key
                file.str("id").takeIf { it.isNotBlank() }?.let(fileIds::add)
                add(linked("attachment:$homeworkId:$key", name, StudyMaterialType.ATTACHMENT, url))
            }
            (row["attachment_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .filter { it.isNotBlank() && fileIds.add(it) }.forEach { id ->
                    add(linked("attachment:$homeworkId:$id", "Вложение", StudyMaterialType.ATTACHMENT, ""))
                }
            listOf("materials", "additional_materials").forEach { sectionKey ->
                val isPrimaryMaterials = sectionKey == "materials"
                (row[sectionKey] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEachIndexed { index, entry ->
                    val items = (entry["items"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: listOf(entry)
                    items.forEachIndexed materials@{ childIndex, resource ->
                        val targets = resource["learningTargets"] as? JsonObject
                        val entryTargets = entry["learningTargets"] as? JsonObject
                        val forHome = resource.bool("for_home") || targets?.bool("forHome") == true ||
                            entry.bool("for_home") || entryTargets?.bool("forHome") == true
                        val lessonOnly = !forHome && (resource.bool("for_lesson") || targets?.bool("forLesson") == true ||
                            entry.bool("for_lesson") || entryTargets?.bool("forLesson") == true)
                        if (resource.bool("is_hidden_from_students") || entry.bool("is_hidden_from_students")) return@materials

                        val rawType = listOf(
                            resource.str("type"), resource.str("material_type"),
                            resource.str("kind"), resource.str("category"),
                            entry.str("type"), entry.str("material_type")
                        ).firstOrNull { it.isNotBlank() }.orEmpty()
                        val url = extractFirstUrl(resource)
                            .ifBlank { resource.str("link") }
                            .ifBlank { extractFirstUrl(entry) }
                            .ifBlank { entry.str("link") }
                        val typeName = resource.str("type_name").ifBlank { entry.str("type_name") }
                        val mode = resource.str("selected_mode").ifBlank { entry.str("selected_mode") }
                        val actionName = resource.str("action_name").ifBlank { entry.str("action_name") }
                        val type = if (rawType.lowercase() in setOf("attachment", "attachments", "file")) {
                            StudyMaterialType.ATTACHMENT
                        } else {
                            inferMaterialType(rawType, typeName, mode, url, actionName)
                        }
                        val isDigital = type == StudyMaterialType.CDZ || type == StudyMaterialType.TEST
                        val hasLaunchOrIdentity = url.isNotBlank() ||
                            resource.str("uuid").isNotBlank() ||
                            resource.str("id").isNotBlank()
                        // Never drop an assigned digital task inside `materials` that has a launch URL or ID.
                        if (lessonOnly && !(isPrimaryMaterials && isDigital && hasLaunchOrIdentity)) return@materials

                        val name = resource.str("title")
                            .ifBlank { resource.str("name") }
                            .ifBlank { typeName }
                            .ifBlank { entry.str("title") }
                            .ifBlank { if (isDigital) "Цифровое задание" else "" }
                        if (name.isBlank() && url.isBlank()) return@materials
                        val key = resource.str("uuid").ifBlank { resource.str("id") }.ifBlank { "$sectionKey-$index-$childIndex" }
                        val id = when {
                            type == StudyMaterialType.ATTACHMENT -> "attachment:$homeworkId:$key"
                            isDigital && (forHome || isPrimaryMaterials || url.isNotBlank()) -> "assigned:$homeworkId:$key"
                            else -> "homework:$homeworkId:$key"
                        }
                        val status = listOf(actionName, resource.str("status"), entry.str("status"))
                            .firstOrNull { it.isNotBlank() }.orEmpty()
                        add(linked(id, name.ifBlank { "Материал" }, type, url, status))
                    }
                }
            }
            // Real МЭШ homeworks often expose digital tasks ONLY in `materials_amount` array (no URLs yet).
            val amountArr = row["materials_amount"] as? JsonArray
            amountArr?.filterIsInstance<JsonObject>()?.forEach { bucket ->
                val mode = bucket.str("selected_mode").ifBlank { bucket.str("mode") }
                val isExecute = mode.equals("execute", ignoreCase = true)
                val uuids = (bucket["uuids"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
                uuids.forEach { uuid ->
                    val alreadyListed = any { it.externalId.endsWith(":$uuid") }
                    if (alreadyListed) return@forEach
                    val id = if (isExecute) "assigned:$homeworkId:$uuid" else "homework:$homeworkId:$uuid"
                    val type = if (isExecute) StudyMaterialType.CDZ else StudyMaterialType.LINK
                    val title = if (isExecute) "Цифровое задание" else "Материал"
                    val status = if (mode.isNotBlank()) "mode:$mode" else ""
                    if (isExecute) {
                        add(linked(id, title, type, "", status))
                    }
                }
            }
        }.groupBy { item ->
            val tail = item.externalId.substringAfterLast(':', "")
            val isUuid = tail.length == 36 && tail.count { it == '-' } == 4
            if (isUuid && !item.externalId.startsWith("attachment:")) "uuid:${tail.lowercase()}" else "ext:${item.externalId}"
        }.values.map { dupes ->
            dupes.sortedWith(
                compareBy<ExternalStudyMaterial>(
                    { if (it.url.isNotBlank()) 0 else 1 },
                    { if (it.externalId.startsWith("assigned:")) 0 else 1 },
                    { if (it.url.contains("registration=", ignoreCase = true)) 0 else 1 }
                )
            ).first()
        }.distinctBy { it.externalId }
    }

    private fun homeworkIds(row: JsonObject): List<String> =
        listOf("homework_entry_student_id", "homework_entry_id", "homework_id", "id").map { row.str(it) }
            .filter { it.isNotBlank() }.distinct()

    private fun homeworkText(row: JsonObject): String =
        listOf("homework", "description", "text", "task")
            .firstNotNullOfOrNull { key ->
                (row[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            }.orEmpty()

    private fun homeworkTimestamp(raw: String): String? =
        parseIsoDateTime(raw)?.toString() ?: raw.trim().takeIf { it.length == 10 }?.let(::parseIsoDate)

    private fun parseMinute(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return if (h in 0..23 && m in 0..59) h * 60 + m else null
    }

    private fun inferMaterialType(
        type: String,
        typeName: String,
        mode: String,
        url: String = "",
        actionName: String = ""
    ): StudyMaterialType {
        val combined = "$type $typeName $mode $actionName".lowercase()
        val urlLower = url.lowercase()
        val isDigitalUrl = urlLower.contains("/exam/challenge/") ||
            urlLower.contains("/launcher/") ||
            urlLower.contains("/cms/materials/") ||
            urlLower.contains("/specification/") ||
            urlLower.contains("/task_by_binding/") ||
            urlLower.contains("/test_by_binding/") ||
            urlLower.contains("webtests/exam") ||
            urlLower.contains("fizikon") ||
            urlLower.contains("physicon") ||
            urlLower.contains("oblakoznanij")
        val isDigitalType = combined.contains("test_spec") ||
            combined.contains("homework_test") ||
            combined.contains("digital_homework") ||
            combined.contains("digital_task") ||
            combined.contains("interactive_test") ||
            combined.contains("game_app") ||
            combined.contains("atomic_object") ||
            combined.contains("test") ||
            combined.contains("тест") ||
            combined.contains("цдз") ||
            combined.contains("cdz") ||
            combined.contains("eom") ||
            combined.contains("quiz") ||
            combined.contains("exam") ||
            combined.contains("challenge") ||
            combined.contains("пройти") ||
            combined.contains("выполнить")
        return when {
            isDigitalUrl || isDigitalType -> StudyMaterialType.CDZ
            combined.contains("video") || combined.contains("видео") -> StudyMaterialType.VIDEO
            combined.contains("book") || combined.contains("учебник") || combined.contains("textbook") -> StudyMaterialType.TEXTBOOK
            combined.contains("link") || combined.contains("ссылк") -> StudyMaterialType.LINK
            else -> StudyMaterialType.DOCUMENT
        }
    }

    private fun extractFirstUrl(mat: JsonObject): String {
        for (key in listOf("launch_url", "challenge_running_url", "activity_url", "url", "link")) {
            val direct = mat.str(key)
            if (direct.isNotBlank()) return direct
        }
        val arr = mat["urls"] as? JsonArray ?: return ""
        val objects = arr.filterIsInstance<JsonObject>()
        val priority = listOf("launch", "player", "view", "download", "file_link")
        for (preferred in priority) {
            val match = objects.firstOrNull {
                it.str("type").equals(preferred, ignoreCase = true) &&
                    it.str("url").ifBlank { it.str("launch_url") }.isNotBlank()
            }
            if (match != null) return match.str("url").ifBlank { match.str("launch_url") }
        }
        return arr.firstNotNullOfOrNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                is JsonObject -> el.str("url").ifBlank { el.str("launch_url") }.takeIf(String::isNotBlank)
                else -> null
            }
        }.orEmpty()
    }

    private fun mapControlFormToType(controlForm: String): String {
        val low = controlForm.lowercase()
        return when {
            low.contains("контрольн") || low.contains("экзамен") -> "exam"
            low.contains("самостоят") -> "independent"
            low.contains("домашн") -> "homework"
            low.contains("лаборатор") -> "laboratory"
            low.contains("практич") -> "practical"
            low.contains("тест") -> "test"
            low.contains("проект") -> "project"
            else -> "answer"
        }
    }

    private fun parseMark(raw: String): Pair<Int, String?>? =
        JsonPrimitive(raw).meshMarkValue()?.let { (it.numeric ?: 0) to it.text }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let {
            it.doubleOrNull ?: it.contentOrNull?.trim()?.replace(',', '.')?.toDoubleOrNull()
        }

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
}
