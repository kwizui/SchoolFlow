package app.schoolflow.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.webkit.MimeTypeMap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.styledSubject
import app.schoolflow.workbook.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun WorkbookSubjectsScreen(
    state: WorkbookSubjectsUiState,
    onSelectSubject: (WorkbookSubject) -> Unit,
    onRetry: () -> Unit,
    onOpenSchoolAccounts: (() -> Unit)? = null,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current

    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        JournalTopBar("Электронные тетради", back)

        FlowPage(topPadding = 6.dp, itemSpacing = 8.dp) {
            if (!state.canLoad && !state.loading) {
                item("no-mesh") {
                    MeshCard {
                        Text("Подключите школьный аккаунт МЭШ", color = JournalText, style = MaterialTheme.typography.titleMedium)
                        Caption("Список предметов и работ формируется из вашего аккаунта МЭШ.", color = JournalMuted)
                        if (onOpenSchoolAccounts != null) {
                            TextButton(onClick = onOpenSchoolAccounts, contentPadding = PaddingValues(0.dp)) {
                                Text("Открыть школьные аккаунты", color = c.accent)
                            }
                        }
                    }
                }
                return@FlowPage
            }

            if (state.offlineFallback) {
                item("offline") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Caption("Показан сохранённый список предметов.", Modifier.weight(1f), color = c.amber)
                        TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("Повторить", color = c.accent)
                        }
                    }
                }
            }

            if (state.loading && state.subjects.isEmpty()) {
                item("loading") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp, color = c.accent)
                    }
                }
                return@FlowPage
            }

            if (state.subjects.isEmpty() && !state.errorMessage.isNullOrBlank()) {
                item("error") {
                    MeshCard {
                        Text(state.errorMessage, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) {
                                Text("Повторить", color = c.accent)
                            }
                            if (state.errorKind == WorkbookErrorKind.SESSION_EXPIRED && onOpenSchoolAccounts != null) {
                                TextButton(onClick = onOpenSchoolAccounts, contentPadding = PaddingValues(0.dp)) {
                                    Text("Войти заново", color = c.accent)
                                }
                            }
                        }
                    }
                }
                return@FlowPage
            }

            if (state.subjects.isEmpty()) {
                item("empty") {
                    JournalMessage("Предметы с электронными тетрадями пока не найдены.")
                }
                return@FlowPage
            }

            item("subjects-card") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(FlowShape.card)
                        .background(c.surface)
                        .padding(horizontal = FlowSpace.gutter, vertical = 4.dp)
                ) {
                    state.subjects.forEachIndexed { idx, subj ->
                        if (idx > 0) FlowDivider()
                        val visualSubject = remember(subj.name) {
                            SubjectCatalog.existing(emptyList(), subj.name) ?: styledSubject(subj.name)
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 58.dp)
                                .springClickable(pressedScale = 0.985f, role = Role.Button) {
                                    haptics.openElement()
                                    onSelectSubject(subj)
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            JournalSubjectMark(visualSubject, size = 30.dp)
                            Text(
                                subj.name,
                                Modifier.weight(1f),
                                color = JournalText,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            FlowIcon(Glyph.NEXT, JournalMuted, Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WorkbookSubjectWorksScreen(
    state: WorkbookSubjectWorksUiState,
    onSelectPeriod: (String) -> Unit,
    onOpenWork: (WorkbookWorkSummary) -> Unit,
    onRetry: () -> Unit,
    onOpenSchoolAccounts: (() -> Unit)? = null,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current

    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        JournalTopBar(state.subjectName.ifBlank { "Электронная тетрадь" }, back)

        FlowPage(topPadding = 6.dp, itemSpacing = 10.dp) {
            if (state.offlineFallback) {
                item("offline") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Caption("Показаны сохранённые работы.", Modifier.weight(1f), color = c.amber)
                        TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("Повторить", color = c.accent)
                        }
                    }
                }
            }

            if (state.loading && state.works.isEmpty()) {
                item("loading") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp, color = c.accent)
                    }
                }
                return@FlowPage
            }

            if (state.works.isEmpty() && !state.errorMessage.isNullOrBlank()) {
                item("error") {
                    MeshCard {
                        Text(state.errorMessage, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) {
                                Text("Повторить", color = c.accent)
                            }
                            if (state.errorKind == WorkbookErrorKind.SESSION_EXPIRED && onOpenSchoolAccounts != null) {
                                TextButton(onClick = onOpenSchoolAccounts, contentPadding = PaddingValues(0.dp)) {
                                    Text("Войти заново", color = c.accent)
                                }
                            }
                        }
                    }
                }
                return@FlowPage
            }

            if (state.works.isEmpty()) {
                item("empty") {
                    JournalMessage("За выбранный период электронных работ нет.")
                }
                return@FlowPage
            }

            val grouped = state.works.groupBy { it.lessonDate.take(10) }
            grouped.forEach { (dateIso, worksOnDay) ->
                item("date-header-$dateIso") {
                    Caption(
                        formatWorkbookDate(dateIso),
                        color = JournalMuted,
                        modifier = Modifier.padding(start = 2.dp, top = 4.dp)
                    )
                }
                items(worksOnDay, key = { "${it.lessonScheduleItemId}_${it.studentWorkId}_${it.workType.apiValue}" }) { summary ->
                    val detail = state.detailsByLessonId[summary.lessonScheduleItemId]
                    val previewPaths = state.previewFilesByLessonId[summary.lessonScheduleItemId].orEmpty()
                    WorkbookWorkCard(
                        summary = summary,
                        detail = detail,
                        previewPaths = previewPaths,
                        onOpen = {
                            haptics.openElement()
                            onOpenWork(summary)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkbookWorkCard(
    summary: WorkbookWorkSummary,
    detail: WorkbookWorkDetail?,
    previewPaths: List<String>,
    onOpen: () -> Unit
) {
    val c = LocalFlow.current
    val marks = detail?.marks?.takeIf { it.isNotEmpty() } ?: summary.marks
    val markValues = marks.flatMap { m -> m.values.map { it to m.weight } }.filter { it.first.gradeOrigin.isNotBlank() }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(FlowSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    summary.workType.displayTitle,
                    color = JournalText,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                val topic = detail?.lessonTopic ?: summary.lessonTopic
                if (!topic.isNullOrBlank()) {
                    Text(topic, color = JournalMuted, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Caption(formatWorkbookDate(summary.lessonDate), color = c.tertiary)
                if (markValues.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        markValues.forEach { (mv, weight) ->
                            Box {
                                GradeBadge(
                                    displayText = mv.gradeOrigin,
                                    numericValue = mv.gradeOrigin.toIntOrNull(),
                                    visualSize = 32.dp,
                                    fontSizeSp = 15,
                                    cornerRadius = 9.dp
                                )
                                if (weight != null && weight > 0.0 && weight != 1.0) {
                                    Text(
                                        formatWorkbookWeightShort(weight),
                                        color = c.secondary,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .offset(x = 6.dp, y = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Stacked real page preview fan (ONLY when real downloaded image attachments exist).
            if (previewPaths.isNotEmpty()) {
                StackedNotebookPreview(paths = previewPaths)
            }
        }

        val pageCount = detail?.workFiles?.size ?: 0
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (pageCount > 0) {
                Caption("Страниц: $pageCount", Modifier.weight(1f), color = JournalMuted)
            } else {
                Spacer(Modifier.weight(1f))
            }
            Button(
                onClick = onOpen,
                shape = FlowShape.control,
                elevation = null,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = Color.White)
            ) {
                Text("Открыть", fontWeight = FontWeight.Medium)
            }
        }
    }
}

/**
 * Slightly fanned overlapping stack of REAL notebook page thumbnails.
 * Renders nothing if [paths] is empty (never uses decorative fake pages).
 */
@Composable
private fun StackedNotebookPreview(paths: List<String>) {
    val shown = paths.take(3)
    if (shown.isEmpty()) return
    val c = LocalFlow.current
    Box(
        modifier = Modifier.size(width = 88.dp, height = 96.dp),
        contentAlignment = Alignment.Center
    ) {
        shown.asReversed().forEachIndexed { revIdx, path ->
            val index = shown.lastIndex - revIdx
            val rotation = when (index) {
                0 -> -4f
                1 -> 5f
                else -> 11f
            }
            val offsetX = when (index) {
                0 -> (-6).dp
                1 -> 6.dp
                else -> 14.dp
            }
            val offsetY = when (index) {
                0 -> 0.dp
                1 -> 4.dp
                else -> 8.dp
            }
            val bmp by produceState<Bitmap?>(null, path) {
                value = withContext(Dispatchers.IO) { decodeWorkbookBitmap(path, 320) }
            }
            Box(
                modifier = Modifier
                    .offset(x = offsetX, y = offsetY)
                    .size(width = 62.dp, height = 84.dp)
                    .graphicsLayer { rotationZ = rotation }
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.raised)
                    .border(1.dp, c.fieldOutline, RoundedCornerShape(8.dp))
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp!!.asImageBitmap(),
                        contentDescription = "Страница тетради ${index + 1}",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
internal fun WorkbookWorkViewerScreen(
    state: WorkbookWorkViewerUiState,
    ownerKey: String,
    account: DiaryAccountEntity?,
    onDownloadFile: suspend (WorkbookFile) -> Result<File>,
    onRetry: () -> Unit,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val detail = state.detail

    val allFiles = remember(detail) {
        if (detail == null) emptyList()
        else detail.workFiles.map { it to "Работа" } + detail.taskFiles.map { it to "Задание" }
    }
    val imagePages = remember(allFiles) { allFiles.filter { it.first.isImage && it.first.fileLink.isNotBlank() } }
    val otherFiles = remember(allFiles) { allFiles.filterNot { it.first.isImage } }

    var activeZoom by remember { mutableFloatStateOf(1f) }
    var fileError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().background(c.background).navigationBarsPadding()) {
        JournalTopBar(detail?.workType?.displayTitle ?: state.workType.displayTitle, back)

        when {
            state.loading && detail == null -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp, color = c.accent)
                }
            }
            detail == null -> {
                val isEmpty = state.phase == WorkbookLoadPhase.EMPTY
                Box(Modifier.fillMaxSize().padding(FlowSpace.gutter), contentAlignment = Alignment.Center) {
                    MeshCard {
                        Text(
                            if (isEmpty) "Работа не найдена в МЭШ. Если она уже должна быть там, повторите загрузку."
                            else state.errorMessage ?: "Не удалось открыть работу.",
                            color = JournalText,
                            style = MaterialTheme.typography.bodyLarge
                        )
                        TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) {
                            Text("Повторить", color = c.accent)
                        }
                    }
                }
            }
            else -> {
                // Header info: topic, date, grade + weight, teacher comment.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = FlowSpace.gutter, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (!detail.lessonTopic.isNullOrBlank()) {
                                Text(detail.lessonTopic, color = JournalText, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            val meta = listOfNotNull(
                                detail.lessonDate.takeIf { it.isNotBlank() }?.let(::formatWorkbookDate),
                                detail.statusLabel?.takeIf { it.isNotBlank() }
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) Caption(meta, color = JournalMuted)
                        }
                        val markPairs = detail.marks.flatMap { m -> m.values.map { it to m.weight } }.filter { it.first.gradeOrigin.isNotBlank() }
                        markPairs.forEach { (mv, w) ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                GradeBadge(
                                    displayText = mv.gradeOrigin,
                                    numericValue = mv.gradeOrigin.toIntOrNull(),
                                    visualSize = 34.dp,
                                    fontSizeSp = 15,
                                    cornerRadius = 9.dp
                                )
                                if (w != null && w > 0.0 && w != 1.0) {
                                    Caption(formatWorkbookWeightShort(w), color = JournalMuted)
                                }
                            }
                        }
                    }

                    if (!detail.teacherComment.isNullOrBlank()) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.control)
                                .background(c.surface)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Caption("Комментарий учителя", color = JournalMuted)
                            Text(detail.teacherComment, color = JournalText, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                if (state.stale) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = FlowSpace.gutter),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Caption("Показаны сохранённые данные: МЭШ сейчас недоступен", Modifier.weight(1f), color = c.amber)
                        TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("Повторить", color = c.accent)
                        }
                    }
                }

                if (imagePages.isNotEmpty()) {
                    val pagerState = rememberPagerState(pageCount = { imagePages.size })
                    LaunchedEffect(pagerState.settledPage) { activeZoom = 1f }

                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = FlowSpace.gutter, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Caption(imagePages[pagerState.currentPage].second, color = c.accent)
                        Caption("${pagerState.currentPage + 1} / ${imagePages.size}", color = JournalMuted)
                    }

                    HorizontalPager(
                        state = pagerState,
                        userScrollEnabled = activeZoom <= 1.05f,
                        modifier = Modifier.fillMaxWidth().weight(1f)
                    ) { pageIdx ->
                        val (file, _) = imagePages[pageIdx]
                        ZoomableRemoteWorkbookPage(
                            ownerKey = ownerKey,
                            account = account,
                            file = file,
                            onDownloadFile = onDownloadFile,
                            onZoomChanged = { if (pageIdx == pagerState.currentPage) activeZoom = it }
                        )
                    }
                } else {
                    Box(Modifier.fillMaxWidth().weight(1f).padding(FlowSpace.gutter), contentAlignment = Alignment.Center) {
                        JournalMessage(
                            if (detail.isArchived) "Файлы работы перенесены в архив МЭШ."
                            else "Изображения страниц для этой работы не прикреплены."
                        )
                    }
                }

                if (otherFiles.isNotEmpty()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = FlowSpace.gutter, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Caption("Документы", color = JournalMuted)
                        otherFiles.forEach { (file, label) ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(FlowShape.control)
                                    .background(c.surface)
                                    .clickable(role = Role.Button) {
                                        scope.launch {
                                            val res = onDownloadFile(file)
                                            res.onSuccess { local ->
                                                openExternalWorkbookFile(context, local, file.extension) { err -> fileError = err }
                                            }.onFailure { err ->
                                                fileError = err.message ?: "Не удалось скачать документ."
                                            }
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                FlowIcon(Glyph.BOOK, c.accent, Modifier.size(18.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(file.fileName.ifBlank { "Документ" }, color = JournalText, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Caption(label, color = JournalMuted)
                                }
                                FlowIcon(Glyph.DOWNLOAD, JournalMuted, Modifier.size(18.dp))
                            }
                        }
                        fileError?.let { Caption(it, color = c.red) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomableRemoteWorkbookPage(
    ownerKey: String,
    account: DiaryAccountEntity?,
    file: WorkbookFile,
    onDownloadFile: suspend (WorkbookFile) -> Result<File>,
    onZoomChanged: (Float) -> Unit
) {
    val c = LocalFlow.current
    var retryTick by remember { mutableIntStateOf(0) }
    var bitmap by remember(ownerKey, account?.id, file.fileUuid, retryTick) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(ownerKey, account?.id, file.fileUuid, retryTick) { mutableStateOf(true) }
    var errorMsg by remember(ownerKey, account?.id, file.fileUuid, retryTick) { mutableStateOf<String?>(null) }

    var scale by remember(file.fileUuid) { mutableFloatStateOf(1f) }
    var offset by remember(file.fileUuid) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(scale) { onZoomChanged(scale) }

    LaunchedEffect(ownerKey, account?.id, file.fileUuid, file.fileLink, retryTick) {
        if (account == null) {
            loading = false
            errorMsg = "Аккаунт МЭШ недоступен."
            return@LaunchedEffect
        }
        loading = true
        errorMsg = null
        val res = onDownloadFile(file)
        res.onSuccess { local ->
            val decoded = withContext(Dispatchers.IO) { decodeWorkbookBitmap(local.absolutePath, 2400) }
            if (decoded != null) {
                bitmap = decoded
            } else {
                // A file that cannot be decoded is corrupt: delete it so "Повторить" downloads it again
                // instead of showing the same broken file forever.
                withContext(Dispatchers.IO) { runCatching { local.delete() } }
                errorMsg = "Страница повреждена. Нажмите «Повторить»."
            }
        }.onFailure { err ->
            errorMsg = err.message ?: "Не удалось загрузить страницу."
        }
        loading = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .pointerInput(file.fileUuid) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.2f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            }
            .pointerInput(file.fileUuid) {
                // Own transform detector: single-finger swipes at 1x zoom are NOT consumed,
                // so the parent HorizontalPager can flip pages (right -> next, left -> previous).
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val multiTouch = event.changes.count { it.pressed } > 1
                        if (multiTouch || scale > 1.01f) {
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val nextScale = (scale * zoom).coerceIn(1f, 4f)
                            if (nextScale <= 1.01f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                val maxX = (size.width * (nextScale - 1f)) / 2f
                                val maxY = (size.height * (nextScale - 1f)) / 2f
                                scale = nextScale
                                offset = Offset(
                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                            if (multiTouch || scale > 1.01f) {
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center
    ) {
        when {
            loading -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp, color = c.accent)
            bitmap != null -> {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = file.fileName.ifBlank { "Страница тетради" },
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                )
            }
            else -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Caption(errorMsg ?: "Не удалось загрузить изображение.", color = c.secondary)
                    TextButton(onClick = { retryTick++ }) {
                        Text("Повторить", color = c.accent)
                    }
                }
            }
        }
    }
}

private fun decodeWorkbookBitmap(path: String, maxDim: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
        sample *= 2
    }
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

private fun openExternalWorkbookFile(
    context: Context,
    file: File,
    extension: String,
    onError: (String) -> Unit
) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val ext = extension.lowercase(Locale.ROOT).ifBlank { file.extension.lowercase(Locale.ROOT) }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Открыть документ"))
    }.onFailure {
        onError("На устройстве нет приложения для открытия этого файла.")
    }
}

private fun formatWorkbookDate(raw: String): String {
    val parsed = runCatching { LocalDate.parse(raw.take(10)) }.getOrNull() ?: return raw
    return parsed.format(DateTimeFormatter.ofPattern("d MMMM yyyy", ru))
}

private fun formatWorkbookWeightShort(weight: Double): String {
    val isWhole = kotlin.math.abs(weight - weight.toLong()) < 0.01
    return if (isWhole) "×${weight.toLong()}" else String.format(Locale.forLanguageTag("ru-RU"), "×%.1f", weight)
}
