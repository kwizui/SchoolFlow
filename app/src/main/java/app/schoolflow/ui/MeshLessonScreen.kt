package app.schoolflow.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.CachedMeshAttachment
import app.schoolflow.diary.DiaryCustomTabsLauncher
import app.schoolflow.diary.LessonTopicResult
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.diary.isMeshHomeworkAttachment
import app.schoolflow.diary.isMeshHomeworkResource
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentModeSheet
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.digital.engine.CdzContentClassifier
import app.schoolflow.domain.*
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.workbook.WorkbookFile
import app.schoolflow.workbook.WorkbookLessonUiState
import java.io.File
import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
internal fun MeshLessonScreen(
    data: SchoolData,
    id: String,
    date: LocalDate,
    homework: List<HomeworkEntity>,
    materials: List<StudyMaterialEntity>,
    initialTaskId: String?,
    homeworkLoaded: Boolean,
    attendance: List<AttendanceRecordEntity> = emptyList(),
    classifications: Map<String, CdzContentClassification> = emptyMap(),
    sessions: Map<String, DigitalAssignmentSession> = emptyMap(),
    onClassifyMaterials: ((List<StudyMaterialEntity>, Boolean) -> Unit)? = null,
    onOpenCdz: ((HomeworkEntity?, StudyMaterialEntity, DigitalExecutionMode, Int) -> Unit)? = null,
    fetchTopic: (suspend (retry: Boolean) -> LessonTopicResult)?,
    loadAttachment: suspend (String) -> CachedMeshAttachment,
    openGrade: (String) -> Unit,
    onToggleDone: ((HomeworkEntity, Boolean) -> Unit)? = null,
    workbookState: WorkbookLessonUiState? = null,
    workbookOwnerKey: String = "local",
    workbookAccount: DiaryAccountEntity? = null,
    onWorkbookAddFiles: ((List<android.net.Uri>) -> Unit)? = null,
    onWorkbookRemoveFile: ((String) -> Unit)? = null,
    onWorkbookSetVariant: ((Int?) -> Unit)? = null,
    onWorkbookSubmit: (() -> Unit)? = null,
    onWorkbookDownloadFile: (suspend (WorkbookFile) -> Result<File>)? = null,
    onWorkbookClearMessage: (() -> Unit)? = null,
    onWorkbookRetryLoad: (() -> Unit)? = null,
    back: () -> Unit
) {
    val context = LocalContext.current
    val rows = remember(data, date) { data.day(date) }
    val row = rows.firstOrNull { it.lesson.id == id }
    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        if (row == null) {
            JournalTopBar("Урок", back)
            FlowPage { item { JournalMessage("Урок на выбранную дату недоступен") } }
        } else {
            val lesson = row.lesson
            val subject = data.subject(lesson.subjectId)
            val subjectName = subject?.name ?: "Урок"
            val marks = remember(data.grades, row, date, rows) { data.gradesForLesson(row, date, rows).sortedWith(journalGradeOrder) }
            val localTopic = remember(lesson, marks) {
                lesson.notes.trim().takeIf { it.isNotBlank() && lesson.overrideId != null }
                    ?: marks.mapNotNull { it.lessonTopic?.trim()?.takeIf(String::isNotEmpty) }.distinct().singleOrNull()
            }
            var topicResult by remember(id, date) { mutableStateOf<LessonTopicResult?>(null) }
            var retry by remember(id, date) { mutableIntStateOf(0) }
            LaunchedEffect(id, date, retry, fetchTopic != null) {
                if (fetchTopic != null) {
                    topicResult = null
                    topicResult = fetchTopic(retry > 0)
                }
            }

            val tasks = remember(homework, row, date, rows) { homework.meshHomeworkForLessonPage(row, date, rows) }
            val subjectMaterials = remember(materials, lesson, date, rows) {
                val unambiguous = rows.count { it.lesson.subjectId == lesson.subjectId } == 1
                materials.filter {
                    it.homeworkId == null && it.dueEpochDay == date.toEpochDay() &&
                        (it.lessonId == lesson.id || it.lessonId == null && unambiguous && it.subjectId == lesson.subjectId)
                }
            }
            val taskMaterials = remember(materials, tasks) {
                val taskIds = tasks.mapTo(hashSetOf()) { it.id }
                materials.filter { it.homeworkId in taskIds && it.isMeshHomeworkResource() }
                    .groupBy { it.homeworkId }
                    .mapValues { (_, list) ->
                        val seenKeys = hashSetOf<String>()
                        val seenTitles = hashSetOf<String>()
                        list.filter { m ->
                            if (m.isMeshHomeworkAttachment()) return@filter true
                            val key = CdzContentClassifier.canonicalKey(m)
                            if (!seenKeys.add(key)) return@filter false
                            val titleKey = m.title.trim().lowercase().replace(Regex("""\s+"""), " ")
                            if (titleKey.isNotBlank() && !seenTitles.add(titleKey)) return@filter false
                            true
                        }
                    }
            }
            val allLessonMaterials = remember(subjectMaterials, taskMaterials) {
                (subjectMaterials + taskMaterials.values.flatten()).distinctBy { CdzContentClassifier.canonicalKey(it) }
            }
            val classifyKey = remember(allLessonMaterials) {
                allLessonMaterials.map { CdzContentClassifier.fingerprint(it) }.sorted().joinToString(",")
            }
            // Trigger centralized content classification ONCE per unique material set (never per recomposition!).
            LaunchedEffect(id, date, classifyKey, onClassifyMaterials != null) {
                if (onClassifyMaterials != null && allLessonMaterials.isNotEmpty()) {
                    onClassifyMaterials(allLessonMaterials, false)
                }
            }

            fun resolveClassification(material: StudyMaterialEntity): CdzContentClassification {
                val canonical = CdzContentClassifier.canonicalKey(material)
                val session = sessions["cdz:${material.id}"]
                return CdzContentClassifier.classifyLocal(
                    material = material,
                    session = session,
                    cachedRemote = classifications[canonical]
                )
            }

            // Separate lesson-level materials strictly by centralized classifier result.
            val lessonClassified = remember(subjectMaterials, classifications, sessions) {
                subjectMaterials.map { it to resolveClassification(it) }
            }
            val lessonInteractive = lessonClassified.filter { (_, cls) ->
                cls is CdzContentClassification.Interactive ||
                    cls is CdzContentClassification.Mixed ||
                    (cls is CdzContentClassification.Unsupported && cls.rawType in setOf("challenge_ref", "test_spec_ref"))
            }
            val lessonViewOnly = lessonClassified.filter { (_, cls) ->
                cls is CdzContentClassification.ViewOnly ||
                    (cls is CdzContentClassification.Unsupported && cls.rawType !in setOf("challenge_ref", "test_spec_ref"))
            }
            val lessonLoading = lessonClassified.filter { (_, cls) -> cls is CdzContentClassification.Loading }
            val lessonErrors = lessonClassified.filter { (_, cls) -> cls is CdzContentClassification.Error }

            // Collect ALL view-only / lesson materials (both lesson-attached and homework-linked)
            // so removing them from Homework cards never loses user access!
            val allViewableLesson = remember(lessonClassified, taskMaterials, classifications, sessions) {
                val extraFromHw = taskMaterials.values.flatten().mapNotNull { m ->
                    val cls = resolveClassification(m)
                    if (cls is CdzContentClassification.ViewOnly ||
                        cls is CdzContentClassification.Mixed ||
                        (cls is CdzContentClassification.Unsupported && cls.rawType !in setOf("challenge_ref", "test_spec_ref"))
                    ) m to cls else null
                }
                val combined = lessonViewOnly + lessonInteractive.filter { it.second is CdzContentClassification.Mixed } + extraFromHw
                val seenKeys = hashSetOf<String>()
                val seenTitles = hashSetOf<String>()
                combined.filter { (m, _) ->
                    if (m.isMeshHomeworkAttachment()) return@filter true
                    val k = CdzContentClassifier.canonicalKey(m)
                    if (!seenKeys.add(k)) return@filter false
                    val tk = m.title.trim().lowercase().replace(Regex("""\s+"""), " ")
                    if (tk.isNotBlank() && !seenTitles.add(tk)) return@filter false
                    true
                }
            }

            var showLessonMaterialsSheet by rememberSaveable(id, date) { mutableStateOf(false) }
            var pendingLessonCdz by remember { mutableStateOf<Pair<HomeworkEntity?, Pair<StudyMaterialEntity, CdzContentClassification>>?>(null) }

            val launchLessonCdz: (HomeworkEntity?, StudyMaterialEntity, CdzContentClassification) -> Unit = { task, mat, cls ->
                if (onOpenCdz != null) {
                    val targetHw = task ?: tasks.firstOrNull { it.id == mat.homeworkId }
                    val assignId = if (targetHw != null) DigitalAssignmentMapper.assignmentIdFor(targetHw.id, mat) else "cdz:${mat.id}"
                    val existing = sessions[assignId]
                    if (existing?.hasUnfinishedSession(targetHw?.isCompleted == true) == true) {
                        onOpenCdz(targetHw, mat, existing.progress.mode, 0)
                    } else if (cls.canLaunchCdz) {
                        pendingLessonCdz = targetHw to (mat to cls)
                    } else {
                        onOpenCdz(targetHw, mat, DigitalExecutionMode.SOLO, 0)
                    }
                }
            }

            val listState = rememberLazyListState()
            val collapsed by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
            val confirmedTeacher = lesson.teacher.takeUnless {
                lesson.overrideId == null && date != data.scheduleTime().toLocalDate()
            }.orEmpty()
            val lessonAbsence = remember(attendance, data.journalLinks, row, date, rows) {
                findLessonAbsence(attendance, data.journalLinks, row, date, rows)
            }
            val showTeacherCard = confirmedTeacher.isNotBlank() || lesson.replaced || lesson.replacementNote.isNotBlank()
            val hasLessonCdzSection = lessonInteractive.isNotEmpty() || lessonLoading.isNotEmpty() || lessonErrors.isNotEmpty()
            val taskStartIndex = 1 +
                (if (lessonAbsence != null) 1 else 0) +
                (if (showTeacherCard) 1 else 0) +
                2 +
                (if (hasLessonCdzSection) 1 else 0) +
                (if (marks.isNotEmpty()) 1 else 0) +
                (if (workbookState != null) 1 else 0) + 1
            var openedTask by rememberSaveable(id, date, initialTaskId) { mutableStateOf(false) }
            val taskIndex = tasks.indexOfFirst { it.id == initialTaskId }
            LaunchedEffect(taskIndex, taskStartIndex) {
                if (!openedTask && taskIndex >= 0) {
                    listState.scrollToItem(taskStartIndex + taskIndex)
                    openedTask = true
                }
            }
            val time = "${minuteText(row.start)}–${minuteText(row.end)}"
            val room = RoomFormat.formatRoomFull(lesson.room)
            JournalTopBar(if (collapsed) subjectName else "Урок", back)
            FlowPage(listState = listState, topPadding = 6.dp, itemSpacing = 10.dp) {
                item("lesson-heading") {
                    val tint = subject?.let { subjectColor(it.color) } ?: JournalBlue
                    Column(
                        Modifier.fillMaxWidth().clip(FlowShape.card).background(tint.copy(alpha = .14f)).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (subject != null) JournalSubjectMark(subject, 32.dp)
                            else FlowIcon(Glyph.BOOK, tint, Modifier.size(32.dp))
                            Text(
                                subjectName, Modifier.weight(1f), color = JournalText,
                                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium
                            )
                        }
                        Caption("${dateFull(date)} · ${lesson.position} урок", color = JournalMuted)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(time, color = JournalText, style = MaterialTheme.typography.titleMedium)
                            if (room.isNotBlank()) Caption(room)
                        }
                    }
                }
                if (lessonAbsence != null) item("lesson-absence") {
                    val planned = lessonAbsence.isPlanned || lessonAbsence.status == app.schoolflow.diary.AttendanceStatus.PLANNED.name
                    val accent = if (planned) LocalFlow.current.amber else LocalFlow.current.red
                    MeshCard {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Н",
                                color = accent,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(FlowShape.control)
                                    .background(accent.copy(alpha = 0.16f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (planned) "Запланированное отсутствие" else "Отсутствие на уроке",
                                    color = JournalText,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                lessonAbsence.reason.takeIf { it.isNotBlank() }?.let { Caption(it, color = JournalMuted) }
                            }
                        }
                    }
                }
                if (showTeacherCard) item("lesson-teacher") {
                    MeshCard {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            FlowIcon(Glyph.USER, JournalMuted, Modifier.size(24.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Caption("Учитель")
                                if (confirmedTeacher.isNotBlank()) {
                                    Text(confirmedTeacher, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                                }
                                if (lesson.replaced || lesson.replacementNote.isNotBlank()) {
                                    Caption(lesson.replacementNote.ifBlank { "Замена" })
                                }
                            }
                        }
                    }
                }
                item("lesson-topic") {
                    MeshCard {
                        Caption("Тема урока")
                        val topic = localTopic ?: (topicResult as? LessonTopicResult.Loaded)?.topic
                        when {
                            topic != null -> Text(topic, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                            topicResult is LessonTopicResult.NotPublished -> Quiet("Тема урока не опубликована")
                            topicResult is LessonTopicResult.Failed -> {
                                Quiet("Не удалось загрузить тему урока")
                                (topicResult as? LessonTopicResult.Failed)?.message?.let { Caption(it) }
                                MeshAction("Повторить", Glyph.REFRESH) { retry++ }
                            }
                            fetchTopic != null -> Quiet("Загружаем тему урока…")
                            else -> Quiet("Данные о теме урока ещё не получены")
                        }
                    }
                }
                // 1. View-only materials section (strictly separated from interactive CDZ!).
                item("lesson-materials") {
                    MeshCard {
                        Text("Материалы к уроку", color = JournalText, style = MaterialTheme.typography.titleMedium)
                        when {
                            allViewableLesson.isNotEmpty() -> {
                                val ctaLabel = if (allViewableLesson.size == 1) {
                                    "Посмотреть материал к уроку"
                                } else {
                                    "Посмотреть материалы к уроку"
                                }
                                val single = allViewableLesson.singleOrNull()
                                MeshAction(ctaLabel, Glyph.BOOK) {
                                    if (single != null && single.first.materialType != StudyMaterialType.ATTACHMENT.name) {
                                        val safeUrl = safeLessonUrl(single.first.url)
                                        if (safeUrl != null) {
                                            DiaryCustomTabsLauncher.openOfficialPage(context, safeUrl)
                                        } else {
                                            showLessonMaterialsSheet = true
                                        }
                                    } else {
                                        showLessonMaterialsSheet = true
                                    }
                                }
                                if (showLessonMaterialsSheet) {
                                    FlowDivider()
                                    allViewableLesson.forEach { (material, cls) ->
                                        key(material.id) {
                                            if (material.materialType == StudyMaterialType.ATTACHMENT.name) {
                                                MeshHomeworkAttachmentRow(material, loadAttachment)
                                            } else {
                                                MeshClassifiedMaterialRow(
                                                    material = material,
                                                    classification = cls,
                                                    forceViewOnly = true,
                                                    onRetry = { onClassifyMaterials?.invoke(listOf(material), true) },
                                                    onOpenCdz = null
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            topicResult is LessonTopicResult.Failed -> {
                                Caption("Не удалось обновить материалы")
                                if (localTopic != null) MeshAction("Повторить", Glyph.REFRESH) { retry++ }
                            }
                            (fetchTopic != null && topicResult == null) || lessonLoading.isNotEmpty() ->
                                Caption("Проверяем материалы к уроку…")
                            else -> Caption("Материалы к уроку недоступны")
                        }
                    }
                }
                // 2. Interactive digital tasks section (only confirmed Interactive/Mixed or Loading/Error).
                if (hasLessonCdzSection) item("lesson-cdz") {
                    MeshCard {
                        Text("Цифровые задания", color = JournalText, style = MaterialTheme.typography.titleMedium)
                        (lessonInteractive + lessonLoading + lessonErrors).forEach { (material, cls) ->
                            key(material.id) {
                                MeshClassifiedMaterialRow(
                                    material = material,
                                    classification = cls,
                                    forceViewOnly = false,
                                    onRetry = { onClassifyMaterials?.invoke(listOf(material), true) },
                                    onOpenCdz = if (onOpenCdz != null && cls.canLaunchCdz) {
                                        { launchLessonCdz(null, material, cls) }
                                    } else null
                                )
                            }
                        }
                    }
                }
                item("lesson-grades") {
                    if (marks.isNotEmpty()) MeshCard {
                        Text("Оценки на уроке", color = JournalText, style = MaterialTheme.typography.titleMedium)
                        marks.forEach { grade ->
                            Row(
                                Modifier.fillMaxWidth().journalClick { openGrade(grade.id) },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                JournalMark(grade)
                                Text(journalWorkLabel(grade, data).orEmpty(), Modifier.weight(1f), color = JournalText)
                                FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(16.dp))
                            }
                        }
                    }
                }
                if (workbookState != null) item("lesson-workbook") {
                    WorkbookLessonSection(
                        state = workbookState,
                        ownerKey = workbookOwnerKey,
                        account = workbookAccount,
                        onAddFiles = { uris -> onWorkbookAddFiles?.invoke(uris) },
                        onRemoveFile = { localId -> onWorkbookRemoveFile?.invoke(localId) },
                        onSetVariant = { variant -> onWorkbookSetVariant?.invoke(variant) },
                        onSubmit = { onWorkbookSubmit?.invoke() },
                        onDownloadFile = { file ->
                            onWorkbookDownloadFile?.invoke(file)
                                ?: Result.failure(IllegalStateException("Не удалось открыть файл."))
                        },
                        onClearMessage = { onWorkbookClearMessage?.invoke() },
                        onRetryLoad = onWorkbookRetryLoad
                    )
                }
                // 3. Ordinary homework section (each card separates view-only vs interactive materials).
                item("homework-heading") { Section("Домашнее задание") }
                if (tasks.isEmpty()) item("no-homework") {
                    MeshCard { Quiet(if (homeworkLoaded) "Домашнее задание не задано" else "Данные о домашнем задании ещё не получены") }
                }
                items(tasks, key = { it.id }) { task ->
                    val hwMats = taskMaterials[task.id].orEmpty()
                    val hwClassified = hwMats.map { it to resolveClassification(it) }
                    MeshHomeworkCard(
                        task = task,
                        date = date,
                        classifiedMaterials = hwClassified,
                        loadAttachment = loadAttachment,
                        onRetryClassify = { mat -> onClassifyMaterials?.invoke(listOf(mat), true) },
                        onOpenCdz = onOpenCdz?.let {
                            { mat ->
                                val cls = hwClassified.firstOrNull { it.first.id == mat.id }?.second
                                    ?: resolveClassification(mat)
                                launchLessonCdz(task, mat, cls)
                            }
                        },
                        onToggleDone = onToggleDone
                    )
                }
            }

            pendingLessonCdz?.let { (task, pair) ->
                val (mat, cls) = pair
                val qCount = when (cls) {
                    is CdzContentClassification.Interactive -> cls.questionCount
                    is CdzContentClassification.Mixed -> cls.questionCount
                    else -> null
                }
                val summary = DigitalAssignmentSummary(
                    assignmentId = if (task != null) DigitalAssignmentMapper.assignmentIdFor(task.id, mat) else "cdz:${mat.id}",
                    homeworkId = task?.id.orEmpty(),
                    title = mat.title.ifBlank { "Цифровое задание" },
                    subjectName = subjectName,
                    dueEpochDay = date.toEpochDay(),
                    sourceKind = app.schoolflow.digital.DigitalSourceKind.MESH_LIVE,
                    officialUrl = mat.url,
                    totalQuestions = qCount,
                    answeredQuestions = 0,
                    officialCompleted = false,
                    officialResultPercent = null,
                    localCompleted = false,
                    classification = cls
                )
                DigitalAssignmentModeSheet(
                    summary = summary,
                    dismiss = { pendingLessonCdz = null },
                    onSelectModeWithDelay = { mode, delaySec ->
                        pendingLessonCdz = null
                        onOpenCdz?.invoke(task, mat, mode, delaySec)
                    },
                    onSelectMode = { mode ->
                        pendingLessonCdz = null
                        onOpenCdz?.invoke(task, mat, mode, 0)
                    }
                )
            }
        }
    }
}

@Composable
private fun MeshAction(label: String, glyph: Glyph, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).journalClick(open),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FlowIcon(glyph, JournalBlue, Modifier.size(18.dp))
        Text(label, Modifier.weight(1f), color = JournalText, style = MaterialTheme.typography.labelLarge)
        FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(15.dp))
    }
}

@Composable
private fun MeshHomeworkCard(
    task: HomeworkEntity,
    date: LocalDate,
    classifiedMaterials: List<Pair<StudyMaterialEntity, CdzContentClassification>>,
    loadAttachment: suspend (String) -> CachedMeshAttachment,
    onRetryClassify: ((StudyMaterialEntity) -> Unit)? = null,
    onOpenCdz: ((StudyMaterialEntity) -> Unit)? = null,
    onToggleDone: ((HomeworkEntity, Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val body = remember(task.text, task.title, task.notes) { task.meshHomeworkBody() }
    val isDone = task.isCompleted
    val files = classifiedMaterials.filter { (m, _) -> m.isMeshHomeworkAttachment() }
    val interactiveItems = classifiedMaterials.filter { (m, cls) ->
        !m.isMeshHomeworkAttachment() && cls.canLaunchCdz
    }
    MeshCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (onToggleDone != null) {
                FlowCheckmarkToggle(
                    checked = isDone,
                    label = if (isDone) "Снять отметку о выполнении" else "Отметить выполненным",
                    onToggle = { onToggleDone(task, it) }
                )
            }
            Column(Modifier.weight(1f).padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    body,
                    color = if (isDone) JournalMuted else JournalText,
                    style = MaterialTheme.typography.bodyLarge,
                    textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None
                )
                when (task.meshLessonRelation(date)) {
                    LessonHomeworkRelation.ASSIGNED_HERE -> Caption("Выдано на этом уроке")
                    LessonHomeworkRelation.DUE_HERE -> Caption("Задано к этому уроку")
                    null -> Unit
                }
                task.diaryAssignedAt?.let(::meshTimestampLabel)?.let { Caption("Выдано · $it") }
                task.dueDay.dateOrNull()?.let { Caption("Срок · ${dateLabel(it)}") }
                task.diaryModifiedAt?.takeUnless { it == task.diaryAssignedAt }?.let(::meshTimestampLabel)?.let { Caption("Изменено · $it") }
            }
        }
        if (files.isNotEmpty() || interactiveItems.isNotEmpty()) {
            FlowDivider()
            if (files.isNotEmpty()) {
                Caption("Вложения · ${files.size}")
                files.forEach { (row, _) ->
                    key(row.id) { MeshHomeworkAttachmentRow(row, loadAttachment) }
                }
            }
            interactiveItems.forEach { (row, cls) ->
                key(row.id) {
                    MeshClassifiedMaterialRow(
                        material = row,
                        classification = cls,
                        forceViewOnly = false,
                        onRetry = { onRetryClassify?.invoke(row) },
                        onOpenCdz = if (onOpenCdz != null) { { onOpenCdz(row) } } else null
                    )
                }
            }
        }
        MeshAction("Поделиться", Glyph.SEND) {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, body)
            context.startActivity(Intent.createChooser(intent, "Поделиться заданием"))
        }
    }
}

@Composable
internal fun MeshClassifiedMaterialRow(
    material: StudyMaterialEntity,
    classification: CdzContentClassification,
    forceViewOnly: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onOpenCdz: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val url = remember(material.url) { safeLessonUrl(material.url) }
    val type = StudyMaterialType.entries.firstOrNull { it.name == material.materialType }
    val typeLabel = when {
        forceViewOnly || classification is CdzContentClassification.ViewOnly -> when {
            (classification as? CdzContentClassification.ViewOnly)?.hasVideo == true || type == StudyMaterialType.VIDEO -> "Видеоматериал"
            (classification as? CdzContentClassification.ViewOnly)?.hasPresentation == true -> "Презентация"
            (classification as? CdzContentClassification.ViewOnly)?.hasDocument == true || type == StudyMaterialType.DOCUMENT -> "Документ"
            type == StudyMaterialType.TEXTBOOK -> "Учебник"
            (classification as? CdzContentClassification.ViewOnly)?.hasImage == true -> "Изображение"
            else -> "Учебный материал"
        }
        classification is CdzContentClassification.Mixed -> "Теория + ЦДЗ · ${classification.questionCount} вопр."
        classification is CdzContentClassification.Interactive -> "Цифровое домашнее задание · ${classification.questionCount} вопр."
        classification is CdzContentClassification.Loading -> "Проверяем содержимое…"
        classification is CdzContentClassification.Error -> "Ошибка проверки"
        classification is CdzContentClassification.Unsupported -> when (classification.rawType) {
            "challenge_ref", "test_spec_ref" -> "Цифровое задание МЭШ"
            "fizikon" -> "Внешний модуль «Облако знаний»"
            else -> "Внешний материал"
        }
        else -> "Учебный материал"
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(material.title, color = JournalText, style = MaterialTheme.typography.bodyMedium)
        Caption(typeLabel)

        when {
            forceViewOnly || classification is CdzContentClassification.ViewOnly -> {
                if (url != null) {
                    MeshAction("Открыть материал", Glyph.BOOK) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
            }
            classification is CdzContentClassification.Mixed -> {
                if (onOpenCdz != null) {
                    MeshAction("Пройти ЦДЗ", Glyph.PLAY, onOpenCdz)
                } else if (url != null) {
                    MeshAction("Пройти ЦДЗ", Glyph.PLAY) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
                if (url != null) {
                    MeshAction("Открыть материал", Glyph.BOOK) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
            }
            classification is CdzContentClassification.Interactive -> {
                if (onOpenCdz != null) {
                    MeshAction("Пройти ЦДЗ", Glyph.PLAY, onOpenCdz)
                } else if (url != null) {
                    MeshAction("Пройти ЦДЗ", Glyph.PLAY) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
            }
            classification is CdzContentClassification.Loading -> {
                Caption(classification.stage)
                if (url != null) {
                    MeshAction("Открыть материал", Glyph.NEXT) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
            }
            classification is CdzContentClassification.Error -> {
                Caption(classification.message, color = LocalFlow.current.amber)
                if (onRetry != null) {
                    MeshAction("Повторить проверку", Glyph.REFRESH, onRetry)
                }
                if (url != null) {
                    MeshAction("Открыть материал", Glyph.NEXT) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
            }
            classification is CdzContentClassification.Unsupported -> {
                if (classification.rawType in setOf("challenge_ref", "test_spec_ref") && onOpenCdz != null) {
                    MeshAction("Открыть задание", Glyph.NEXT, onOpenCdz)
                } else if (url != null) {
                    MeshAction("Открыть материал", Glyph.NEXT) {
                        DiaryCustomTabsLauncher.openOfficialPage(context, url)
                    }
                }
            }
        }
        FlowDivider()
    }
}

@Composable
internal fun MeshMaterialRow(material: StudyMaterialEntity) {
    val cls = remember(material.id, material.url, material.status, material.materialType, material.title) {
        CdzContentClassifier.classifyLocal(material)
    }
    MeshClassifiedMaterialRow(material = material, classification = cls)
}

private fun safeLessonUrl(raw: String): String? =
    runCatching { URI(raw) }.getOrNull()?.takeIf {
        (it.scheme == "https" || it.scheme == "http") && !it.host.isNullOrBlank()
    }?.toString()

private fun meshTimestampLabel(value: String): String? {
    val timestamp = runCatching { LocalDateTime.parse(value) }.getOrNull()
    return timestamp?.format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", ru))
        ?: runCatching { LocalDate.parse(value) }.getOrNull()?.let(::dateLabel)
}
