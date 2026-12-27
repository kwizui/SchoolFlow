package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.diary.AttendanceStatus
import app.schoolflow.meals.MealsErrorKind
import app.schoolflow.meals.MealsUiState
import app.schoolflow.meals.SchoolVisitRecord
import app.schoolflow.rating.ClassRatingRow
import app.schoolflow.rating.ClassRatingUiState
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class SchoolAttendanceSummary(
    val dateLabel: String,
    val statusLabel: String?,
    val statusIsPositive: Boolean = false,
    val statusIsError: Boolean = false,
    val timeIn: String,
    val timeOut: String,
    val plannedAbsencesText: String,
    val canRetry: Boolean = false
)

internal fun buildSchoolAttendanceSummary(
    today: LocalDate,
    holidayEpochDays: Set<Long>,
    visits: List<SchoolVisitRecord>,
    isCurrentlyInSchool: Boolean?,
    attendanceRecords: List<AttendanceRecordEntity>,
    hasAttendanceSync: Boolean,
    loading: Boolean,
    errorKind: MealsErrorKind
): SchoolAttendanceSummary {
    val ruLocale = Locale.forLanguageTag("ru-RU")
    val dateLabel = today.format(DateTimeFormatter.ofPattern("d MMMM, EEE", ruLocale)).replace(".", "")
    val todayIso = today.toString()
    val todayEpoch = today.toEpochDay()
    val todayVisits = visits.filter { it.dateIso.startsWith(todayIso) }
    val isHoliday = todayEpoch in holidayEpochDays
    val isWeekend = today.dayOfWeek == DayOfWeek.SATURDAY || today.dayOfWeek == DayOfWeek.SUNDAY

    val earliestIn = todayVisits.map { it.timeIn.trim() }.filter { it.isNotBlank() && it != "-" }.minOrNull()
    val latestVisit = todayVisits.maxByOrNull { it.timeIn }
    val rawOut = latestVisit?.timeOut?.trim().orEmpty()
    val stillInside = isCurrentlyInSchool == true || rawOut.equals("В школе", ignoreCase = true)

    val displayIn = earliestIn ?: "—"
    val displayOut = when {
        stillInside && earliestIn != null -> "В школе"
        rawOut.isNotBlank() && rawOut != "-" && !rawOut.equals("В школе", ignoreCase = true) -> rawOut
        else -> "—"
    }

    val status = when {
        stillInside && earliestIn != null -> Triple("В школе", true, false)
        earliestIn != null -> Triple(null, false, false)
        errorKind != MealsErrorKind.NONE -> Triple(
            when (errorKind) {
                MealsErrorKind.SESSION_EXPIRED -> "Сессия истекла"
                MealsErrorKind.RATE_LIMITED -> "Подождите"
                else -> "Ошибка загрузки"
            },
            false,
            true
        )
        loading -> Triple("Загрузка…", false, false)
        isHoliday -> Triple("Каникулы", false, false)
        isWeekend -> Triple("Выходной", false, false)
        else -> Triple("Нет данных", false, false)
    }

    val plannedCount = if (hasAttendanceSync) {
        attendanceRecords.count { rec ->
            (rec.isPlanned || rec.status == AttendanceStatus.PLANNED.name) && rec.epochDay >= todayEpoch
        }
    } else null

    return SchoolAttendanceSummary(
        dateLabel = dateLabel,
        statusLabel = status.first,
        statusIsPositive = status.second,
        statusIsError = status.third,
        timeIn = displayIn,
        timeOut = displayOut,
        plannedAbsencesText = plannedCount?.toString() ?: "—",
        canRetry = errorKind != MealsErrorKind.NONE && earliestIn == null
    )
}

internal fun selectCompactRatingNeighbors(rows: List<ClassRatingRow>): List<ClassRatingRow> {
    if (rows.isEmpty()) return emptyList()
    val meIdx = rows.indexOfFirst { it.containsMe }
    if (meIdx < 0) return emptyList()
    val maxWindow = minOf(3, rows.size)
    val start = when {
        rows.size <= 3 -> 0
        meIdx == 0 -> 0
        meIdx == rows.lastIndex -> rows.size - maxWindow
        else -> meIdx - 1
    }
    return rows.subList(start, start + maxWindow)
}

/**
 * School services hub («Школа» tab).
 * Keeps strict AMOLED Minimal Dark (`#000000` background, `#0D0D10` surfaces, zero gradients/glows).
 * Does NOT include any meals/food summary, buffet, expenses, or balance cards.
 */
@Composable
internal fun SchoolHubScreen(
    hasMeshAccount: Boolean,
    today: LocalDate = LocalDate.now(),
    holidayEpochDays: Set<Long> = emptySet(),
    mealsState: MealsUiState? = null,
    attendanceRecords: List<AttendanceRecordEntity> = emptyList(),
    hasAttendanceSync: Boolean = false,
    ratingState: ClassRatingUiState? = null,
    onOpenOlympiads: () -> Unit,
    onOpenMeals: () -> Unit,
    onOpenNotebooks: () -> Unit,
    onOpenClassRating: () -> Unit = {},
    onOpenSchoolAccounts: () -> Unit,
    onRetryAttendance: () -> Unit = {},
    onRetryRating: () -> Unit = {}
) {
    val c = LocalFlow.current
    val trophyAccent = if (c.isLight) Color(0xFFB7791F) else Color(0xFFF5B942)
    val nutritionAccent = if (c.isLight) Color(0xFFC05621) else Color(0xFFFF9F0A)
    val notebookAccent = c.accent

    Column(
        Modifier
            .fillMaxSize()
            .background(c.background)
    ) {
        FlowPage(topPadding = FlowSpace.small, itemSpacing = 12.dp, bottomPadding = 96.dp) {
            item("school-header") {
                FlowTitle("Школа")
            }

            item("school-services-menu") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max)
                        .testTag("school_services_row"),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SchoolServiceTile(
                        title = "Олимпиады",
                        glyph = Glyph.TROPHY,
                        accent = trophyAccent,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag("school_service_olympiads"),
                        onClick = onOpenOlympiads
                    )
                    SchoolServiceTile(
                        title = "Питание",
                        glyph = Glyph.CUTLERY,
                        accent = nutritionAccent,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag("school_service_meals"),
                        onClick = onOpenMeals
                    )
                    SchoolServiceTile(
                        title = "Электронные тетради",
                        glyph = Glyph.NOTEBOOK,
                        accent = notebookAccent,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag("school_service_notebooks"),
                        onClick = onOpenNotebooks
                    )
                }
            }

            if (hasMeshAccount) {
                item("school-attendance-card") {
                    val summary = remember(
                        today,
                        holidayEpochDays,
                        mealsState?.snapshot?.visits,
                        mealsState?.snapshot?.isCurrentlyInSchool,
                        attendanceRecords,
                        hasAttendanceSync,
                        mealsState?.loading,
                        mealsState?.errorKind
                    ) {
                        buildSchoolAttendanceSummary(
                            today = today,
                            holidayEpochDays = holidayEpochDays,
                            visits = mealsState?.snapshot?.visits.orEmpty(),
                            isCurrentlyInSchool = mealsState?.snapshot?.isCurrentlyInSchool,
                            attendanceRecords = attendanceRecords,
                            hasAttendanceSync = hasAttendanceSync,
                            loading = mealsState?.loading == true && mealsState.snapshot == null,
                            errorKind = mealsState?.errorKind ?: MealsErrorKind.NONE
                        )
                    }
                    SchoolAttendanceCard(summary = summary, onRetry = onRetryAttendance)
                }

                item("school-compact-rating-card") {
                    val sourceRows = remember(ratingState?.namedRows, ratingState?.displayRows) {
                        ratingState?.namedRows?.takeIf { it.isNotEmpty() } ?: ratingState?.displayRows.orEmpty()
                    }
                    val neighbors = remember(sourceRows) { selectCompactRatingNeighbors(sourceRows) }
                    CompactClassRatingCard(
                        rows = neighbors,
                        loading = ratingState?.loading == true && sourceRows.isEmpty(),
                        errorMessage = ratingState?.errorMessage.takeIf { sourceRows.isEmpty() },
                        onOpenRating = onOpenClassRating,
                        onRetry = onRetryRating
                    )
                }
            } else {
                item("school-no-mesh") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(FlowShape.card)
                            .background(c.surface)
                            .padding(FlowSpace.gutter),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "Подключите МЭШ",
                            color = c.text,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Caption(
                            "Чтобы видеть посещаемость, рейтинг, питание, электронные тетради и олимпиады, подключите школьный аккаунт.",
                            color = c.secondary
                        )
                        MainButton("Открыть школьные аккаунты", onClick = onOpenSchoolAccounts)
                    }
                }
            }
        }
    }
}

@Composable
private fun SchoolAttendanceCard(
    summary: SchoolAttendanceSummary,
    onRetry: () -> Unit
) {
    val c = LocalFlow.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .padding(FlowSpace.gutter)
            .testTag("school_attendance_card"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Посещаемость",
                modifier = Modifier.weight(1f),
                color = c.text,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Caption(summary.dateLabel, color = c.secondary)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AttendanceTimeColumn(
                label = "Вход",
                value = summary.timeIn,
                valueColor = c.text,
                modifier = Modifier.weight(1f)
            )
            AttendanceTimeColumn(
                label = "Выход",
                value = summary.timeOut,
                valueColor = if (summary.statusIsPositive && summary.timeOut == "В школе") c.green else c.text,
                modifier = Modifier.weight(1f)
            )
        }

        FlowDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Плановые пропуски",
                modifier = Modifier.weight(1f),
                color = c.secondary,
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = summary.plannedAbsencesText,
                color = c.text,
                style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
            )
        }

        if (summary.statusLabel != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Caption(
                    text = summary.statusLabel,
                    color = when {
                        summary.statusIsError -> c.red
                        summary.statusIsPositive -> c.green
                        else -> c.secondary
                    }
                )
                if (summary.canRetry) {
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.heightIn(min = 28.dp)
                    ) {
                        Text("Повторить", color = c.accent, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun AttendanceTimeColumn(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    val c = LocalFlow.current
    Column(
        modifier = modifier
            .clip(FlowShape.control)
            .background(c.raised)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Caption(label, color = c.secondary)
        Text(
            text = value,
            color = valueColor,
            style = TextStyle(
                fontSize = if (value == "В школе") 16.sp else 20.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum"
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CompactClassRatingCard(
    rows: List<ClassRatingRow>,
    loading: Boolean,
    errorMessage: String?,
    onOpenRating: () -> Unit,
    onRetry: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(c.surface)
            .springClickable(pressedScale = 0.985f, role = Role.Button) {
                haptics.openElement()
                onOpenRating()
            }
            .padding(FlowSpace.gutter)
            .testTag("school_rating_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Рейтинг",
                modifier = Modifier.weight(1f),
                color = c.text,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            FlowIcon(Glyph.NEXT, c.secondary, Modifier.size(18.dp))
        }

        when {
            loading -> {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        color = c.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Caption("Загрузка рейтинга…", color = c.secondary)
                }
            }
            errorMessage != null && rows.isEmpty() -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Caption(errorMessage, Modifier.weight(1f), color = c.secondary)
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.heightIn(min = 28.dp)
                    ) {
                        Text("Повторить", color = c.accent, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            rows.isEmpty() -> {
                Caption("Данные рейтинга пока недоступны.", color = c.secondary)
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    rows.forEach { row ->
                        CompactRatingRowItem(row = row)
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactRatingRowItem(row: ClassRatingRow) {
    val c = LocalFlow.current
    val rowBg = if (row.containsMe) c.accent.copy(alpha = 0.14f) else Color.Transparent
    val rankText = if (row.rankPlace > 0) "${row.rankPlace}" else "—"
    val scoreText = if (row.averageMark > 0.0) {
        String.format(Locale.forLanguageTag("ru-RU"), "%.2f", row.averageMark)
    } else "—"
    val initials = remember(row.title, row.isHidden, row.isNamed, row.studentCount) {
        when {
            row.isHidden -> "?"
            row.isNamed -> row.title
                .replace("(Вы)", "")
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .take(2)
                .joinToString("") { it.first().uppercaseChar().toString() }
                .ifBlank { "•" }
            row.containsMe -> "Я"
            row.studentCount > 1 -> "${row.studentCount}"
            else -> "•"
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FlowShape.control)
            .background(rowBg)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = rankText,
            modifier = Modifier.width(24.dp),
            color = if (row.containsMe) c.accent else c.secondary,
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center
        )
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(if (row.containsMe) c.accent.copy(alpha = 0.22f) else c.raised),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = initials,
                color = if (row.containsMe) c.accent else c.text,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = row.title,
                color = c.text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (row.containsMe) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (row.studentCount > 1) {
                Caption("${row.studentCount} уч. на позиции", color = c.secondary)
            }
        }
        Text(
            text = scoreText,
            color = if (row.containsMe) c.accent else c.text,
            style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
        )
    }
}

@Composable
private fun SchoolServiceTile(
    title: String,
    glyph: Glyph,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val tintAlpha = if (c.isLight) SubjectIconRegistry.LIGHT_SURFACE_TINT_ALPHA else SubjectIconRegistry.DARK_SURFACE_TINT_ALPHA

    Column(
        modifier = modifier
            .heightIn(min = 122.dp)
            .clip(FlowShape.card)
            .background(c.surface)
            .springClickable(pressedScale = 0.96f, role = Role.Button) {
                haptics.openElement()
                onClick()
            }
            .padding(horizontal = 8.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Top)
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(accent.copy(alpha = tintAlpha)),
            contentAlignment = Alignment.Center
        ) {
            FlowIcon(glyph, accent, Modifier.size(24.dp))
        }
        Text(
            text = title,
            color = c.text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}
