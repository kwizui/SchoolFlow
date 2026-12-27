package app.schoolflow.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.domain.day
import app.schoolflow.domain.resolveGradeTeacher
import app.schoolflow.workbook.WorkbookFile
import app.schoolflow.workbook.WorkbookWorkDetail
import java.io.File
import java.math.BigDecimal

/**
 * Unified compact rounded-rectangle grade badge used across the entire app:
 * by date, by subject, subject detail grid, schedule, final grades, and grade detail.
 *
 * Palette:
 * - 1–2: muted red container + contrasting red text
 * - 3: muted yellow container + contrasting yellow text
 * - 4–5: muted green container + contrasting green text
 * - letter/text marks: neutral muted container + readable neutral text
 *
 * Optional [weight] is rendered inside a dedicated corner slot so rows and grids stay aligned.
 */
@Composable
fun GradeBadge(
    displayText: String,
    numericValue: Int?,
    modifier: Modifier = Modifier,
    weight: Double? = null,
    visualSize: Dp = 40.dp,
    fontSizeSp: Int = 18,
    cornerRadius: Dp = 10.dp,
    muted: Boolean = false,
    fillMaxParent: Boolean = false,
    badgeDotColor: Color? = null,
    contentDescriptionText: String? = null,
    onClick: (() -> Unit)? = null
) {
    val c = LocalFlow.current
    val shape = RoundedCornerShape(cornerRadius)
    val effectiveNumeric = numericValue?.takeIf { it in 1..5 }
    val fg = if (effectiveNumeric != null) c.grade(effectiveNumeric) else c.text
    val bg = if (effectiveNumeric != null) c.gradeContainer(effectiveNumeric) else c.neutralGradeContainer()
    val cleanLabel = displayText.trim().ifBlank { "—" }
    val weightLabel = weight?.takeIf { it.isFinite() && it > 0.0 }?.let(::formatWeightShort)
    val resolvedFontSize = when {
        cleanLabel.length >= 4 -> (fontSizeSp - 6).coerceAtLeast(10)
        cleanLabel.length >= 2 -> (fontSizeSp - 3).coerceAtLeast(12)
        else -> fontSizeSp
    }

    val badgeContent: @Composable (Modifier) -> Unit = { boxMod ->
        Box(
            modifier = boxMod
                .then(if (fillMaxParent) Modifier else Modifier.sizeIn(minWidth = visualSize, minHeight = visualSize))
                .alpha(if (muted) 0.42f else 1f)
                .clip(shape)
                .background(bg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = cleanLabel,
                modifier = Modifier.padding(
                    horizontal = if (cleanLabel.length >= 2) 6.dp else 2.dp,
                    vertical = if (weightLabel != null) 4.dp else 2.dp
                ).padding(bottom = if (weightLabel != null && visualSize >= 36.dp) 5.dp else 0.dp),
                color = fg,
                style = TextStyle(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = resolvedFontSize.sp,
                    lineHeight = (resolvedFontSize + 2).sp,
                    fontFeatureSettings = "tnum"
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false,
                textAlign = TextAlign.Center
            )
            if (weightLabel != null && visualSize >= 34.dp) {
                Text(
                    text = "×$weightLabel",
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 4.dp, bottom = 2.dp),
                    color = fg.copy(alpha = 0.72f),
                    style = TextStyle(
                        fontWeight = FontWeight.Medium,
                        fontSize = if (visualSize >= 46.dp) 9.sp else 8.sp,
                        lineHeight = 9.sp,
                        fontFeatureSettings = "tnum"
                    ),
                    maxLines = 1,
                    softWrap = false
                )
            }
            if (badgeDotColor != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(6.dp)
                        .background(badgeDotColor, CircleShape)
                )
            }
        }
    }

    if (onClick != null) {
        val haptics = LocalHaptics.current
        val desc = contentDescriptionText ?: buildString {
            append("${copyText(R.string.copy_otsenka)} $cleanLabel")
            if (weightLabel != null) append(", вес $weightLabel")
        }
        Box(
            modifier = modifier
                .sizeIn(minWidth = FlowSpace.touch, minHeight = FlowSpace.touch)
                .clip(RoundedCornerShape(cornerRadius + 2.dp))
                .clickable(role = Role.Button) {
                    haptics.openElement()
                    onClick()
                }
                .semantics { contentDescription = desc },
            contentAlignment = Alignment.Center
        ) {
            badgeContent(if (fillMaxParent) Modifier.fillMaxSize() else Modifier)
        }
    } else {
        badgeContent(modifier)
    }
}

@Composable
fun GradeBadge(
    grade: GradeEntity,
    modifier: Modifier = Modifier,
    visualSize: Dp = 44.dp,
    fontSizeSp: Int = 19,
    cornerRadius: Dp = 11.dp,
    showWeight: Boolean = true,
    fillMaxParent: Boolean = false,
    onClick: (() -> Unit)? = null
) = GradeBadge(
    displayText = grade.displayValue,
    numericValue = grade.numericValue,
    modifier = modifier,
    weight = if (showWeight) grade.weight else null,
    visualSize = visualSize,
    fontSizeSp = fontSizeSp,
    cornerRadius = cornerRadius,
    fillMaxParent = fillMaxParent,
    onClick = onClick
)

@Composable
fun FinalGradeBadge(
    final: PeriodFinalGradeEntity,
    modifier: Modifier = Modifier,
    visualSize: Dp = 38.dp
) = GradeBadge(
    displayText = final.displayValue.orEmpty(),
    numericValue = final.gradeValue,
    modifier = modifier,
    weight = null,
    visualSize = visualSize,
    fontSizeSp = 17,
    cornerRadius = 10.dp
)

/**
 * Shared square grade badge container delegating to [GradeBadge] so all numeric & letter marks
 * share one consistent AMOLED visual language.
 */
@Composable
fun GradeSquareBadge(
    value: Int,
    modifier: Modifier = Modifier,
    visualSize: Dp = 36.dp,
    fontSizeSp: Int = 17,
    cornerRadius: Dp = 10.dp,
    muted: Boolean = false,
    badgeDotColor: Color? = null,
    contentDescriptionText: String? = null,
    onClick: (() -> Unit)? = null
) = GradeBadge(
    displayText = value.toString(),
    numericValue = value,
    modifier = modifier,
    visualSize = visualSize,
    fontSizeSp = fontSizeSp,
    cornerRadius = cornerRadius,
    muted = muted,
    badgeDotColor = badgeDotColor,
    contentDescriptionText = contentDescriptionText,
    onClick = onClick
)

/**
 * Oval capsule badge displaying the subject average score with 2 decimal places
 * (visually distinct from the rounded-rectangle individual grade badges).
 */
@Composable
fun AverageScoreBadge(
    average: Double?,
    modifier: Modifier = Modifier
) {
    val c = LocalFlow.current
    val text = if (average != null) score(average, 2) else "—"
    val fg = if (average != null) c.averageTone(average) else c.tertiary
    val bg = if (average != null) c.averageContainer(average) else c.raised

    Box(
        modifier = modifier
            .widthIn(min = 52.dp)
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            style = TextStyle(
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontFeatureSettings = "tnum"
            ),
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
internal fun GradeDetailScreen(
    data: SchoolData,
    grade: GradeEntity?,
    readOnly: Boolean,
    commentLoading: Boolean = false,
    commentLoadError: String? = null,
    linkedWork: WorkbookWorkDetail? = null,
    onDownloadWorkFile: (suspend (WorkbookFile) -> Result<File>)? = null,
    onOpenWorkLesson: (() -> Unit)? = null,
    back: () -> Unit
) {
    val c = LocalFlow.current
    Column(Modifier.fillMaxSize().background(JournalBackground).navigationBarsPadding()) {
        JournalTopBar("Оценка", back)
        FlowPage(topPadding = 8.dp, itemSpacing = FlowSpace.compact) {
            if (grade == null) {
                item("unavailable") { JournalMessage("Оценка недоступна") }
            } else {
                val subject = data.subject(grade.subjectId)
                val date = grade.knownDate()
                val teacher = resolveGradeTeacher(data, grade, readOnly)
                val dayLessons = date?.let { data.day(it) }.orEmpty().filter { it.lesson.subjectId == grade.subjectId }
                val lesson = dayLessons.firstOrNull { it.lesson.id == grade.lessonId }
                    ?: dayLessons.singleOrNull { it.lesson.overrideId != null }.takeIf { grade.lessonId == null && dayLessons.size == 1 }
                val topic = grade.lessonTopic?.takeIf { it.isNotBlank() }
                    ?: lesson?.lesson?.takeIf { it.overrideId != null || !readOnly }?.notes?.takeIf { it.isNotBlank() }
                item("grade") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(FlowShape.card)
                            .background(c.surface)
                            .padding(vertical = 24.dp, horizontal = FlowSpace.gutter),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        GradeBadge(
                            displayText = grade.displayValue,
                            numericValue = grade.numericValue,
                            weight = null,
                            visualSize = 84.dp,
                            fontSizeSp = if (grade.numericValue != null) 42 else 26,
                            cornerRadius = 20.dp
                        )
                        if (grade.weight.isFinite() && grade.weight > 0) {
                            Caption("Вес оценки · ×${formatWeightShort(grade.weight)}", color = JournalMuted)
                        }
                        subject?.let {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                JournalSubjectMark(it, 24.dp)
                                Text(it.name, color = JournalText, style = MaterialTheme.typography.titleLarge)
                            }
                        }
                        date?.let { Caption(dateFull(it, includeYear = true), color = JournalMuted) }
                    }
                }
                val workType = grade.workLabel?.takeIf { it.isNotBlank() }
                    ?: journalWorkLabel(grade, data).takeUnless { readOnly && grade.typeId == "answer" }
                val fields = listOfNotNull(
                    teacher?.let { "Преподаватель" to it },
                    workType?.takeIf { it.isNotBlank() }?.let { "Тип работы" to it },
                    grade.journalPeriod(data)?.name?.let { "Учебный период" to it },
                    topic?.let { "Тема урока" to it }
                )
                if (fields.isNotEmpty()) {
                    item("details") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.card)
                                .background(c.surface)
                                .padding(horizontal = FlowSpace.gutter, vertical = 4.dp)
                        ) {
                            fields.forEachIndexed { index, (label, value) ->
                                if (index > 0) FlowDivider()
                                Column(
                                    Modifier.fillMaxWidth().padding(vertical = 13.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Caption(label, color = JournalMuted)
                                    Text(value, color = JournalText, style = MaterialTheme.typography.bodyLarge)
                                }
                            }
                        }
                    }
                }
                if (linkedWork != null && linkedWork.hasDisplayableContent) {
                    item("workbook-work") {
                        GradeWorkbookSection(
                            work = linkedWork,
                            onDownloadFile = { file ->
                                onDownloadWorkFile?.invoke(file)
                                    ?: Result.failure(IllegalStateException("Не удалось открыть файл."))
                            },
                            onOpenLesson = onOpenWorkLesson
                        )
                    }
                }
                item("teacher-comment") {
                    val trimmedComment = grade.comment.trim()
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(FlowShape.card)
                            .background(c.surface)
                            .padding(horizontal = FlowSpace.gutter, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Caption("Комментарий преподавателя", color = JournalMuted)
                        when {
                            trimmedComment.isNotBlank() -> Text(
                                text = trimmedComment,
                                color = JournalText,
                                style = MaterialTheme.typography.bodyLarge
                            )
                            commentLoading -> Text(
                                text = "Загружаем комментарий…",
                                color = JournalMuted,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            !commentLoadError.isNullOrBlank() -> Text(
                                text = "Не удалось загрузить комментарий",
                                color = JournalMuted,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            else -> Text(
                                text = "Комментарий отсутствует",
                                color = JournalMuted,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun formatWeightShort(weight: Double): String =
    runCatching { BigDecimal.valueOf(weight).stripTrailingZeros().toPlainString().replace('.', ',') }
        .getOrElse { weight.toString() }
