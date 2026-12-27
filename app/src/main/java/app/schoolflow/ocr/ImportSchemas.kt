package app.schoolflow.ocr

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.TaskStatus
import app.schoolflow.data.newId
import app.schoolflow.data.styledSubject
import app.schoolflow.domain.MAX_LESSONS
import app.schoolflow.domain.RoomFormat
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.parseMinute
import app.schoolflow.domain.replaceDay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.time.LocalDate

@Serializable
data class ImportedLesson(
    val position: Int,
    val subject: String? = null,
    val startTime: String? = null,
    val endTime: String? = null,
    val durationMinutes: Int? = null,
    val room: String? = null,
    val breakAfterMinutes: Int? = null,
    val needsFill: Boolean = false
)

@Serializable
data class ImportedScheduleDay(
    val weekday: Int,
    val lessons: List<ImportedLesson> = emptyList()
)

@Serializable
data class ImportedScheduleSchema(
    val days: List<ImportedScheduleDay> = emptyList(),
    val warnings: List<String> = emptyList()
)

@Serializable
data class ImportedHomeworkItem(
    val id: String = newId(),
    val subject: String? = null,
    val title: String = "",
    val description: String = "",
    val exercises: String? = null,
    val pages: String? = null,
    val dueDateIso: String? = null,
    val teacherNotes: String? = null,
    val needsFill: Boolean = false,
    val selected: Boolean = true,
    val duplicateOfId: String? = null
)

@Serializable
data class ImportedHomeworkSchema(
    val tasks: List<ImportedHomeworkItem> = emptyList(),
    val warnings: List<String> = emptyList()
)

object ImportParsers {
    val schemaJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }

    private val weekdayMatchers: List<Pair<Int, Regex>> = listOf(
        1 to Regex("""(?iu)(?:^|\s|[^\p{L}])(понедельник|пн\.?|mon(?:day)?)(?:$|\s|[^\p{L}])"""),
        2 to Regex("""(?iu)(?:^|\s|[^\p{L}])(вторник|вт\.?|tue(?:sday)?)(?:$|\s|[^\p{L}])"""),
        3 to Regex("""(?iu)(?:^|\s|[^\p{L}])(среда|среду|ср\.?|wed(?:nesday)?)(?:$|\s|[^\p{L}])"""),
        4 to Regex("""(?iu)(?:^|\s|[^\p{L}])(четверг|чт\.?|thu(?:rsday)?)(?:$|\s|[^\p{L}])"""),
        5 to Regex("""(?iu)(?:^|\s|[^\p{L}])(пятница|пятницу|пт\.?|fri(?:day)?)(?:$|\s|[^\p{L}])"""),
        6 to Regex("""(?iu)(?:^|\s|[^\p{L}])(суббота|субботу|сб\.?|sat(?:urday)?)(?:$|\s|[^\p{L}])"""),
        7 to Regex("""(?iu)(?:^|\s|[^\p{L}])(воскресенье|вс\.?|sun(?:day)?)(?:$|\s|[^\p{L}])""")
    )

    private val timeRangeRegex = Regex("""(\d{1,2})[:.](\d{2})\s*[-–—]\s*(\d{1,2})[:.](\d{2})""")
    private val singleTimeRegex = Regex("""(?<!\d)(\d{1,2})[:.](\d{2})(?!\d)""")
    private val roomRegex = Regex(
        """(?iu)(?<![А-Яа-яЁёA-Za-z])(?:(?:корп(?:ус)?\.?\s*[0-9А-Яа-яЁёA-Za-z-]+(?:\s*,\s*)?)?(?:каб(?:инет)?\.?|ауд(?:итория)?\.?|ком(?:ната)?\.?|к\.|room)\s*№?\s*([0-9А-Яа-яЁёA-Za-z][0-9А-Яа-яЁёA-Za-z/.\- ]{0,24}))"""
    )
    private val namedRoomRegex = Regex(
        """(?iu)(?<![А-Яа-яЁёA-Za-z])((?:корп(?:ус)?\.?\s*[0-9А-Яа-яЁёA-Za-z-]+(?:\s*,\s*(?:каб\.?\s*)?[0-9А-Яа-яЁёA-Za-z/-]+)?)|(?:спортивн[А-Яа-яЁё]*\s+зал|спорт\.?\s*зал|спортзал|актов[А-Яа-яЁё]*\s+зал|лаборатори[А-Яа-яЁё]*(?:\s+[А-Яа-яЁё-]+)?|лаб\.?\s*[А-Яа-яЁё0-9-]+|мастерск[А-Яа-яЁё]*|бассейн|библиотек[А-Яа-яЁё]*|стадион|дистант[А-Яа-яЁё]*))"""
    )
    private val lessonNumRegex = Regex("""^\s*(?:№\s*)?([1-9]|1[0-4])\s*[.):\-\s]\s*(.+)$""")
    private val exerciseRegex = Regex("""(?iu)(?:упр(?:ажнение|ажнения)?\.?|№|номер(?:а)?|задани[ея]|зад\.)\s*([0-9]+(?:\s*[-–—,]\s*[0-9а-яёa-z]+)*)""")
    private val pageRegex = Regex("""(?iu)(?:стр(?:аница|аницы)?\.?|с\.)\s*([0-9]+(?:\s*[-–—,]\s*[0-9]+)*)""")
    private val dateNumericRegex = Regex("""(?<!\d)(\d{1,2})[./](\d{1,2})(?:[./](\d{2,4}))?(?!\d)""")

    private val ruMonths = mapOf(
        "январ" to 1, "феврал" to 2, "март" to 3, "апрел" to 4, "ма" to 5, "июн" to 6,
        "июл" to 7, "август" to 8, "сентябр" to 9, "октябр" to 10, "ноябр" to 11, "декабр" to 12
    )
    private val dateTextRegex = Regex("""(?iu)(?<!\d)(\d{1,2})\s+(январ[яь]|феврал[яь]|март[а]?|апрел[яь]|ма[яй]|июн[яь]|июл[яь]|август[а]?|сентябр[яь]|октябр[яь]|ноябр[яь]|декабр[яь])(?:\s+(\d{4}))?""")

    private val knownSubjectKeywords: List<Pair<String, String>> = listOf(
        "алгебр" to "Алгебра",
        "геометр" to "Геометрия",
        "математик" to "Математика",
        "русск" to "Русский язык",
        "литератур" to "Литература",
        "английск" to "Английский язык",
        "немецк" to "Немецкий язык",
        "французск" to "Французский язык",
        "китайск" to "Китайский язык",
        "физик" to "Физика",
        "хими" to "Химия",
        "биолог" to "Биология",
        "географ" to "География",
        "истори" to "История",
        "обществозн" to "Обществознание",
        "информат" to "Информатика",
        "физкульт" to "Физкультура",
        "физическая культ" to "Физкультура",
        "обж" to "ОБЖ",
        "обзр" to "ОБЗР",
        "музык" to "Музыка",
        "изо" to "ИЗО",
        "технолог" to "Технология",
        "труд" to "Труд",
        "астроном" to "Астрономия",
        "экономик" to "Экономика",
        "прав" to "Право",
        "эколог" to "Экология",
        "вероятност" to "Вероятность и статистика",
        "разговоры о важн" to "Разговоры о важном",
        "классный час" to "Классный час",
        "родной язык" to "Родной язык",
        "проектная" to "Проектная деятельность"
    )

    fun redactPersonalData(raw: String): String {
        var text = raw
        text = text.replace(Regex("""\+?\d[\d\s\-()]{8,}\d"""), "[ТЕЛЕФОН СКРЫТ]")
        text = text.replace(Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"""), "[EMAIL СКРЫТ]")
        return text
    }

    fun matchKnownSubject(candidate: String, existingSubjects: List<String> = emptyList()): String? {
        val clean = candidate.trim()
        if (clean.isEmpty()) return null
        val low = clean.lowercase()
        existingSubjects.firstOrNull { it.lowercase() == low || low.contains(it.lowercase()) }?.let { return it }
        knownSubjectKeywords.firstOrNull { (stem, _) -> low.contains(stem) }?.let { return it.second }
        return null
    }

    fun parseScheduleFromOcrTexts(
        texts: List<String>,
        existingSubjects: List<String> = emptyList()
    ): ImportedScheduleSchema {
        val warnings = mutableListOf<String>()
        val perDay = linkedMapOf<Int, MutableList<ImportedLesson>>()

        texts.forEachIndexed { imgIdx, rawText ->
            val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) {
                warnings += "Изображение ${imgIdx + 1}: текст не распознан."
                return@forEachIndexed
            }
            var currentWeekday: Int? = null
            var autoPosition = 1
            var pendingStart: String? = null
            var pendingEnd: String? = null

            for (line in lines) {
                val detectedDay = weekdayMatchers.firstOrNull { (_, rx) -> rx.containsMatchIn(line) }?.first
                if (detectedDay != null && line.length < 36) {
                    currentWeekday = detectedDay
                    autoPosition = 1
                    pendingStart = null
                    pendingEnd = null
                    continue
                }

                // Pure time line preceding a lesson line (common in МЭШ mobile layout)
                val timeMatch = timeRangeRegex.find(line)
                val lineWithoutTime = if (timeMatch != null) line.removeRange(timeMatch.range).trim() else line
                if (timeMatch != null && lineWithoutTime.length < 3) {
                    pendingStart = normalizeTime(timeMatch.groupValues[1], timeMatch.groupValues[2])
                    pendingEnd = normalizeTime(timeMatch.groupValues[3], timeMatch.groupValues[4])
                    continue
                }

                var pos: Int? = null
                var body = lineWithoutTime
                val numMatch = lessonNumRegex.find(body)
                if (numMatch != null) {
                    pos = numMatch.groupValues[1].toIntOrNull()
                    body = numMatch.groupValues[2].trim()
                }

                val roomMatch = roomRegex.find(body)
                val namedMatch = if (roomMatch == null) namedRoomRegex.find(body) else null
                val rawRoom = when {
                    roomMatch != null -> {
                        val full = roomMatch.value
                        if (full.lowercase().contains("корп")) full else roomMatch.groupValues[1]
                    }
                    namedMatch != null -> namedMatch.groupValues[1]
                    else -> null
                }
                val room = RoomFormat.sanitizeRoom(rawRoom).ifBlank { null }
                val activeRoomRange = roomMatch?.range ?: namedMatch?.range
                if (activeRoomRange != null) {
                    body = body.removeRange(activeRoomRange).trim(' ', ',', ';', '-', '·')
                }

                val startStr = timeMatch?.let { normalizeTime(it.groupValues[1], it.groupValues[2]) } ?: pendingStart
                val endStr = timeMatch?.let { normalizeTime(it.groupValues[3], it.groupValues[4]) } ?: pendingEnd
                pendingStart = null
                pendingEnd = null

                val matchedSubject = matchKnownSubject(body, existingSubjects)
                val cleanedSubject = matchedSubject ?: body
                    .replace(Regex("""[|_•]+"""), " ")
                    .trim(' ', '.', ',', '-', '—', ':', ';')
                    .takeIf { it.length in 2..80 && it.any(Char::isLetter) }

                // Standalone room line right beneath a lesson (common in schedule tables & screenshots)
                if (room != null && pos == null && startStr == null && cleanedSubject == null) {
                    val prevDay = currentWeekday
                    val list = if (prevDay != null) perDay[prevDay] else null
                    if (!list.isNullOrEmpty() && list.last().room.isNullOrBlank()) {
                        val prev = list.removeAt(list.lastIndex)
                        list.add(prev.copy(room = room))
                    }
                    continue
                }

                val looksLikeLesson = pos != null || matchedSubject != null || (startStr != null && cleanedSubject != null)
                if (!looksLikeLesson) continue

                val day = currentWeekday ?: 1
                if (currentWeekday == null) {
                    warnings += "Изображение ${imgIdx + 1}: день недели не найден явно, временно отнесено к Понедельнику (проверьте)."
                    currentWeekday = 1
                }

                val startMin = startStr?.let(::parseMinute)
                val endMin = endStr?.let(::parseMinute)
                val duration = if (startMin != null && endMin != null && endMin > startMin) endMin - startMin else null
                val position = pos ?: autoPosition
                autoPosition = maxOf(autoPosition + 1, position + 1)

                val needsFill = cleanedSubject.isNullOrBlank() || startStr == null || endStr == null
                val item = ImportedLesson(
                    position = position.coerceIn(1, MAX_LESSONS),
                    subject = cleanedSubject,
                    startTime = startStr,
                    endTime = endStr,
                    durationMinutes = duration,
                    room = room?.ifBlank { null },
                    breakAfterMinutes = null,
                    needsFill = needsFill
                )
                perDay.getOrPut(day) { mutableListOf() }.add(item)
            }
        }

        val merged = mergeScheduleDays(perDay.map { (day, lessons) -> ImportedScheduleDay(day, lessons) })
        if (merged.isEmpty()) {
            warnings += "Не удалось уверенно выделить уроки. Попробуйте более чёткий скриншот или отредактируйте вручную."
        }
        return validateAndNormalizeSchedule(ImportedScheduleSchema(merged, warnings.distinct()))
    }

    fun mergeScheduleDays(days: List<ImportedScheduleDay>): List<ImportedScheduleDay> {
        val grouped = linkedMapOf<Int, MutableList<ImportedLesson>>()
        for (day in days) {
            if (day.weekday !in 1..7) continue
            val target = grouped.getOrPut(day.weekday) { mutableListOf() }
            for (rawLesson in day.lessons) {
                val lesson = rawLesson.copy(room = RoomFormat.sanitizeRoom(rawLesson.room).ifBlank { null })
                val dupIdx = target.indexOfFirst { existing ->
                    (existing.position == lesson.position &&
                        existing.subject.orEmpty().lowercase() == lesson.subject.orEmpty().lowercase()) ||
                        (existing.startTime != null && existing.startTime == lesson.startTime &&
                            existing.subject.orEmpty().lowercase() == lesson.subject.orEmpty().lowercase())
                }
                if (dupIdx >= 0) {
                    val prev = target[dupIdx]
                    target[dupIdx] = prev.copy(
                        subject = prev.subject ?: lesson.subject,
                        startTime = prev.startTime ?: lesson.startTime,
                        endTime = prev.endTime ?: lesson.endTime,
                        durationMinutes = prev.durationMinutes ?: lesson.durationMinutes,
                        room = prev.room?.takeIf { it.isNotBlank() } ?: lesson.room,
                        breakAfterMinutes = prev.breakAfterMinutes ?: lesson.breakAfterMinutes,
                        needsFill = (prev.subject ?: lesson.subject).isNullOrBlank() ||
                            (prev.startTime ?: lesson.startTime) == null ||
                            (prev.endTime ?: lesson.endTime) == null
                    )
                } else {
                    target.add(lesson)
                }
            }
        }
        return grouped.entries.sortedBy { it.key }.map { (weekday, rawLessons) ->
            val sorted = rawLessons.sortedWith(compareBy<ImportedLesson> { it.position }.thenBy { it.startTime.orEmpty() })
                .take(MAX_LESSONS)
            val withBreaks = sorted.mapIndexed { idx, l ->
                val s = l.startTime?.let(::parseMinute)
                val e = l.endTime?.let(::parseMinute)
                val dur = if (s != null && e != null && e > s) e - s else l.durationMinutes
                val nextStart = sorted.getOrNull(idx + 1)?.startTime?.let(::parseMinute)
                val brk = l.breakAfterMinutes ?: if (e != null && nextStart != null && nextStart >= e) nextStart - e else null
                l.copy(
                    position = idx + 1,
                    durationMinutes = dur,
                    breakAfterMinutes = if (idx == sorted.lastIndex) null else brk,
                    needsFill = l.subject.isNullOrBlank() || s == null || e == null || e <= s
                )
            }
            ImportedScheduleDay(weekday, withBreaks)
        }
    }

    fun validateAndNormalizeSchedule(schema: ImportedScheduleSchema): ImportedScheduleSchema {
        val merged = mergeScheduleDays(schema.days)
        val warnings = schema.warnings.toMutableList()
        merged.forEach { d ->
            val missing = d.lessons.count { it.needsFill }
            if (missing > 0) {
                warnings += "День ${d.weekday}: $missing ур. требуют заполнения недостающих полей."
            }
        }
        return ImportedScheduleSchema(days = merged, warnings = warnings.distinct())
    }

    fun decodeScheduleJson(rawJson: String): ImportedScheduleSchema {
        val cleaned = extractJsonObject(rawJson)
        val parsed = schemaJson.decodeFromString<ImportedScheduleSchema>(cleaned)
        return validateAndNormalizeSchedule(parsed)
    }

    fun applyScheduleToSchoolData(data: SchoolData, schema: ImportedScheduleSchema): SchoolData {
        val subjects = data.subjects.toMutableList()
        var result = data
        val importedWeekdays = mutableSetOf<Int>()
        for (day in schema.days.sortedBy { it.weekday }) {
            if (day.weekday !in 1..7 || day.lessons.isEmpty()) continue
            val parsedValid = day.lessons.mapNotNull { item ->
                val name = item.subject?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val startMin = item.startTime?.let(::parseMinute) ?: return@mapNotNull null
                val endMin = item.endTime?.let(::parseMinute) ?: return@mapNotNull null
                if (startMin >= endMin) return@mapNotNull null
                Triple(item, name, startMin to endMin)
            }
            if (parsedValid.isEmpty()) continue
            importedWeekdays += day.weekday
            val entities = parsedValid.mapIndexed { idx, (item, name, span) ->
                val (startMin, endMin) = span
                val subj = SubjectCatalog.existing(subjects, name) ?: styledSubject(name).also(subjects::add)
                val nextStart = parsedValid.getOrNull(idx + 1)?.third?.first
                val brkEnd = if (idx < parsedValid.lastIndex && nextStart != null && nextStart > endMin) nextStart else null
                LessonEntity(
                    subjectId = subj.id,
                    weekday = day.weekday,
                    position = idx + 1,
                    room = RoomFormat.sanitizeRoom(item.room),
                    startMinute = startMin,
                    endMinute = endMin,
                    breakStartMinute = endMin.takeIf { brkEnd != null },
                    breakEndMinute = brkEnd
                )
            }
            result = result.replaceDay(day.weekday, null, entities)
        }
        val mergedStudyDays = (data.config.studyDays + importedWeekdays).ifEmpty { setOf(1, 2, 3, 4, 5) }
        return result.copy(subjects = subjects, config = result.config.copy(studyDays = mergedStudyDays))
    }

    private fun isStandaloneHomeworkDate(line: String): Boolean {
        val label = line.trim().lowercase().removePrefix("на ").removePrefix("к ").trimEnd('.', ':')
        return label in setOf("сегодня", "завтра", "послезавтра") ||
            dateNumericRegex.matches(label) || dateTextRegex.matches(label)
    }

    fun parseHomeworkFromOcrTexts(
        texts: List<String>,
        today: LocalDate,
        existingSubjects: List<String>,
        existingHomework: List<HomeworkEntity>,
        subjectNameById: Map<String, String>
    ): ImportedHomeworkSchema {
        val warnings = mutableListOf<String>()
        val rawTasks = mutableListOf<ImportedHomeworkItem>()

        texts.forEachIndexed { idx, rawText ->
            val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) {
                warnings += "Изображение ${idx + 1}: текст не распознан."
                return@forEachIndexed
            }

            var detectedDate: LocalDate? = null
            var currentSubject: String? = null
            val currentLines = mutableListOf<String>()

            fun flush() {
                if (currentSubject == null && currentLines.isEmpty()) return
                val fullText = currentLines.joinToString("\n").trim()
                if (fullText.isEmpty()) return
                val exercises = exerciseRegex.findAll(fullText).map { it.groupValues[1].trim() }.distinct().joinToString(", ").ifBlank { null }
                val pages = pageRegex.findAll(fullText).map { it.groupValues[1].trim() }.distinct().joinToString(", ").ifBlank { null }
                val teacherNotes = currentLines.filter { l ->
                    val lo = l.lowercase()
                    "учител" in lo || "принести" in lo || "на оценку" in lo || "тетрад" in lo || "обязательно" in lo
                }.joinToString("; ").ifBlank { null }

                val title = buildString {
                    if (exercises != null) append("Упр. $exercises")
                    if (pages != null) {
                        if (isNotEmpty()) append(" · ")
                        append("стр. $pages")
                    }
                    if (isEmpty()) {
                        append(fullText.lineSequence().firstOrNull()?.take(90) ?: currentSubject ?: "Домашнее задание")
                    }
                }
                rawTasks += ImportedHomeworkItem(
                    subject = currentSubject,
                    title = title,
                    description = fullText.ifBlank { title },
                    exercises = exercises,
                    pages = pages,
                    dueDateIso = detectedDate?.toString(),
                    teacherNotes = teacherNotes,
                    needsFill = currentSubject.isNullOrBlank() || detectedDate == null
                )
                currentLines.clear()
            }

            for (line in lines) {
                val dateHeading = isStandaloneHomeworkDate(line)
                val dateHit = if (dateHeading || line.contains("срок", ignoreCase = true) ||
                    line.startsWith("к ", ignoreCase = true)
                ) parseDateHint(line, today) else null
                if (dateHit != null && dateHeading) {
                    flush()
                    detectedDate = dateHit
                    currentSubject = null
                    continue
                }
                val heading = line.substringBefore(':').trim()
                val subject = existingSubjects.firstOrNull { it.equals(heading, ignoreCase = true) }
                    ?: knownSubjectKeywords.firstOrNull { it.second.equals(heading, ignoreCase = true) }?.second
                if (subject != null) {
                    if (currentSubject != null || currentLines.isNotEmpty()) flush()
                    currentSubject = subject
                    val remainder = line.substringAfter(":", "").trim()
                    if (remainder.isNotEmpty() && !remainder.equals(subject, ignoreCase = true)) {
                        currentLines += remainder
                    }
                } else {
                    if (line.startsWith('•') && currentLines.isNotEmpty()) flush()
                    if (dateHit != null) detectedDate = dateHit
                    if (line.any(Char::isLetterOrDigit) && !line.equals("Домашнее задание", ignoreCase = true)) {
                        currentLines += line.trimStart('•').trim()
                    }
                }
            }
            flush()
        }

        if (rawTasks.isEmpty()) {
            warnings += "Не удалось выделить домашние задания. Попробуйте более чёткий скриншот."
        }
        val deduplicated = markHomeworkDuplicates(rawTasks, existingHomework, subjectNameById, today)
        return ImportedHomeworkSchema(tasks = deduplicated, warnings = warnings.distinct())
    }

    fun decodeHomeworkJson(
        rawJson: String,
        today: LocalDate,
        existingHomework: List<HomeworkEntity>,
        subjectNameById: Map<String, String>
    ): ImportedHomeworkSchema {
        val cleaned = extractJsonObject(rawJson)
        val parsed = schemaJson.decodeFromString<ImportedHomeworkSchema>(cleaned)
        val marked = markHomeworkDuplicates(parsed.tasks, existingHomework, subjectNameById, today)
        return parsed.copy(tasks = marked)
    }

    fun homeworkFingerprint(subjectName: String, text: String, dueEpochDay: Long): String {
        val norm = "${subjectName.trim().lowercase()}|${text.trim().lowercase().replace(Regex("\\s+"), " ")}|$dueEpochDay"
        val digest = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun markHomeworkDuplicates(
        items: List<ImportedHomeworkItem>,
        existingHomework: List<HomeworkEntity>,
        subjectNameById: Map<String, String>,
        today: LocalDate
    ): List<ImportedHomeworkItem> {
        val existingByHash = mutableMapOf<String, String>()
        existingHomework.forEach { hw ->
            hw.sourceHash?.let { existingByHash[it] = hw.id }
            val subjName = subjectNameById[hw.subjectId].orEmpty()
            existingByHash[homeworkFingerprint(subjName, hw.displayDescription.ifBlank { hw.displayTitle }, hw.dueDay)] = hw.id
            existingByHash[homeworkFingerprint(subjName, hw.displayTitle, hw.dueDay)] = hw.id
        }
        val seenInBatch = mutableSetOf<String>()
        return items.mapNotNull { item ->
            val due = item.dueDateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val hash = homeworkFingerprint(item.subject.orEmpty(), item.description.ifBlank { item.title }, due?.toEpochDay() ?: Long.MIN_VALUE)
            if (!seenInBatch.add(hash)) return@mapNotNull null
            val dupId = existingByHash[hash]
            item.copy(
                dueDateIso = due?.toString(),
                duplicateOfId = dupId,
                selected = dupId == null,
                needsFill = item.subject.isNullOrBlank() || due == null || (item.title.isBlank() && item.description.isBlank())
            )
        }
    }

    fun buildHomeworkEntities(
        items: List<ImportedHomeworkItem>,
        data: SchoolData,
        today: LocalDate
    ): Pair<SchoolData, Int> {
        val subjects = data.subjects.toMutableList()
        val added = mutableListOf<HomeworkEntity>()
        val now = System.currentTimeMillis()
        for (item in items.filter { it.selected }) {
            val subjName = item.subject?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val due = item.dueDateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: continue
            if (item.title.isBlank() && item.description.isBlank()) continue
            val subject = SubjectCatalog.existing(subjects, subjName) ?: styledSubject(subjName).also(subjects::add)
            val fullDesc = buildString {
                if (item.description.isNotBlank()) append(item.description.trim())
                if (!item.exercises.isNullOrBlank() && item.exercises !in item.description) {
                    if (isNotEmpty()) append("\n")
                    append("Упражнения: ${item.exercises}")
                }
                if (!item.pages.isNullOrBlank() && item.pages !in item.description) {
                    if (isNotEmpty()) append("\n")
                    append("Страницы: ${item.pages}")
                }
            }.ifBlank { item.title.trim() }
            val title = item.title.trim().ifBlank { fullDesc.take(80) }
            val hash = homeworkFingerprint(subject.name, fullDesc, due.toEpochDay())
            added += HomeworkEntity(
                id = newId(),
                subjectId = subject.id,
                text = fullDesc,
                dueDay = due.toEpochDay(),
                notes = item.teacherNotes.orEmpty().trim(),
                done = false,
                title = title,
                status = TaskStatus.NOT_STARTED,
                archived = false,
                createdAt = now,
                updatedAt = now,
                sourceHash = hash
            )
        }
        return data.copy(subjects = subjects, homework = data.homework + added) to added.size
    }

    private fun normalizeTime(h: String, m: String): String? {
        val hh = h.toIntOrNull() ?: return null
        val mm = m.toIntOrNull() ?: return null
        if (hh !in 0..23 || mm !in 0..59) return null
        return minuteText(hh * 60 + mm)
    }

    private fun parseDateHint(line: String, today: LocalDate): LocalDate? {
        val low = line.lowercase()
        if ("послезавтра" in low) return today.plusDays(2)
        if ("завтра" in low) return today.plusDays(1)
        if ("сегодня" in low) return today
        dateNumericRegex.find(line)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val yRaw = m.groupValues[3].toIntOrNull()
            val y = when {
                yRaw == null -> today.year
                yRaw < 100 -> 2000 + yRaw
                else -> yRaw
            }
            return runCatching { LocalDate.of(y, mo, d) }.getOrNull()
        }
        dateTextRegex.find(line)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return@let
            val mWord = m.groupValues[2].lowercase()
            val mo = ruMonths.entries.firstOrNull { (stem, _) -> mWord.startsWith(stem) }?.value ?: return@let
            val year = m.groupValues[3].toIntOrNull() ?: today.year
            return runCatching { LocalDate.of(year, mo, d) }.getOrNull()
        }
        return null
    }

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        return if (start >= 0 && end > start) trimmed.substring(start, end + 1) else trimmed
    }
}
