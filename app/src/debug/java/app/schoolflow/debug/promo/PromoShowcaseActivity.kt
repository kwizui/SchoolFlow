package app.schoolflow.debug.promo

import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.schoolflow.data.*
import app.schoolflow.digital.*
import app.schoolflow.domain.*
import app.schoolflow.rating.*
import app.schoolflow.ui.*
import app.schoolflow.widget.*
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToInt

/**
 * Strictly debug-only isolated demo showcase used to record real 60 FPS SchoolFlow UI footage
 * with 100% fictional profiles and isolated DEMO_PRACTICE assignments (zero real МЭШ data or submissions).
 */
class PromoShowcaseActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val scene = intent.getStringExtra("scene") ?: "cdz_demo"
        val sub = intent.getStringExtra("sub") ?: "schedule"
        setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = true) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .statusBarsPadding()
                ) {
                    when (scene) {
                        "cdz_demo" -> CdzDemoShowcase()
                        "rating_demo" -> RatingDemoShowcase()
                        "app_tour" -> AppTourShowcase(initialSub = sub)
                        else -> CdzDemoShowcase()
                    }
                }
            }
        }
    }
}

@Composable
private fun CdzDemoShowcase() {
    val c = LocalFlow.current
    val questions = remember { demoCdzQuestions() }
    val allAnalyses = remember { demoCdzAnalyses() }
    val assignment = remember(questions) {
        DigitalAssignment(
            id = "demo-cdz-algebra-9",
            homeworkId = "demo-hw-1",
            materialExternalId = "demo-mat-1",
            subjectId = "demo-alg",
            subjectName = "Алгебра",
            title = "Квадратные уравнения и дискриминант",
            description = "Тренировочный тест · 5 вопросов (изолированное демо)",
            sourceKind = DigitalSourceKind.DEMO_PRACTICE,
            isGraded = false,
            declaredQuestionCount = questions.size,
            questions = questions
        )
    }
    val summary = remember(assignment) {
        DigitalAssignmentSummary(
            assignmentId = assignment.id,
            homeworkId = assignment.homeworkId,
            title = assignment.title,
            subjectName = assignment.subjectName,
            dueEpochDay = LocalDate.of(2026, 12, 28).toEpochDay(),
            sourceKind = DigitalSourceKind.DEMO_PRACTICE,
            officialUrl = "",
            totalQuestions = questions.size,
            answeredQuestions = 0,
            officialCompleted = false,
            officialResultPercent = null,
            localCompleted = false,
            availabilityState = DigitalAvailabilityState.CONFIRMED,
            validatedQuestionCount = questions.size
        )
    }

    // phase 0: task card, 1: mode sheet open, 2: AI solving live, 3: done result
    var step by remember { mutableIntStateOf(0) }
    var tapHighlight by remember { mutableStateOf(false) }
    var solvedCount by remember { mutableIntStateOf(0) }
    var stage by remember { mutableStateOf(DigitalAiStage.ANALYZING_STRUCTURE) }

    LaunchedEffect(Unit) {
        delay(950)
        tapHighlight = true
        delay(350)
        tapHighlight = false
        step = 1 // Open real DigitalAssignmentModeSheet
        delay(1200)
        tapHighlight = true
        delay(380)
        tapHighlight = false
        step = 2 // Jump into real DigitalAiAssistantScreen
        stage = DigitalAiStage.ANALYZING_STRUCTURE
        delay(450)
        stage = DigitalAiStage.FORMING_SOLUTIONS
        for (i in 1..questions.size) {
            delay(680)
            solvedCount = i
        }
        stage = DigitalAiStage.CHECKING_ANSWERS
        delay(550)
        stage = DigitalAiStage.REVIEW_AND_CONFIRM
        delay(1750)
        step = 3 // Final 100% result card
    }

    val currentAnalyses = remember(solvedCount) { allAnalyses.take(solvedCount) }
    val statusMap = remember(solvedCount, stage) {
        linkedMapOf<String, DigitalQuestionAiStatus>().apply {
            questions.forEachIndexed { idx, q ->
                this[q.id] = when {
                    idx < solvedCount -> DigitalQuestionAiStatus.COMPLETED
                    idx == solvedCount && stage == DigitalAiStage.FORMING_SOLUTIONS -> DigitalQuestionAiStatus.PROCESSING
                    else -> DigitalQuestionAiStatus.PENDING
                }
            }
        }
    }
    val runState = remember(solvedCount, stage, statusMap) {
        DigitalAiRunState(
            stage = stage,
            currentQuestionIndex = solvedCount.coerceAtMost(questions.lastIndex),
            processedCount = solvedCount,
            totalCount = questions.size,
            elapsedMs = (solvedCount * 680L),
            questionStatuses = statusMap
        )
    }
    val result = remember(currentAnalyses, solvedCount) {
        if (currentAnalyses.isEmpty()) null else DigitalAssignmentResult(
            assignmentId = assignment.id,
            analyses = currentAnalyses,
            totalElapsedMs = solvedCount * 680L,
            completedAtEpochMs = System.currentTimeMillis(),
            officialResultPercent = if (solvedCount == questions.size) 100 else null
        )
    }

    Crossfade(targetState = step, animationSpec = tween(220), label = "cdz_promo") { cur ->
        when (cur) {
            0, 1 -> {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text("Домашнее задание", style = MaterialTheme.typography.headlineMedium, color = c.text)
                        Caption("Алгебра · Понедельник, 28 декабря")
                        Panel {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                JournalSubjectMark(styledSubject("Алгебра"), 30.dp)
                                Column(Modifier.weight(1f)) {
                                    Text("Алгебра", style = MaterialTheme.typography.titleMedium, color = c.text)
                                    Caption("Смирнова Е. А. · каб. 304")
                                }
                                AverageScoreBadge(4.81)
                            }
                            FlowDivider()
                            Text(
                                "Пройти цифровой тест по теме «Квадратные уравнения и дискриминант».",
                                style = MaterialTheme.typography.bodyMedium,
                                color = c.text
                            )
                            Spacer(Modifier.height(4.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(FlowShape.card)
                                    .background(if (tapHighlight && cur == 0) c.accent.copy(alpha = 0.22f) else c.raised)
                                    .border(
                                        1.dp,
                                        if (tapHighlight && cur == 0) c.accent else c.line,
                                        FlowShape.card
                                    )
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(c.accent.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    FlowIcon(Glyph.BRAND_AUTO, c.accent, Modifier.size(20.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text("ЦДЗ · 5 вопросов", style = MaterialTheme.typography.titleSmall, color = c.text)
                                    Caption("Тест доступен · Практика", color = c.accent)
                                }
                                Text(
                                    "Открыть",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = c.onAccent,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(c.accent)
                                        .padding(horizontal = 12.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                    if (cur == 1) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.62f)),
                            contentAlignment = Alignment.BottomCenter
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                                    .background(c.surface)
                                    .border(0.75.dp, c.line, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                                    .padding(horizontal = 20.dp, vertical = 20.dp)
                                    .navigationBarsPadding(),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text("Как будем проходить?", style = MaterialTheme.typography.titleLarge, color = c.text)
                                Caption("${summary.title}\nАлгебра · 5 вопросов · Практика")
                                ModePromoRow("Самостоятельно", "Без подсказок и вмешательства ИИ", false)
                                ModePromoRow("С подсказками ИИ", "Контекстная помощь по текущему вопросу", false)
                                ModePromoRow(
                                    "Полный разбор ИИ",
                                    "Анализ, решения, перепроверка и объяснения",
                                    highlighted = true,
                                    pressed = tapHighlight
                                )
                            }
                        }
                    }
                }
            }
            2 -> {
                DigitalAiAssistantScreen(
                    assignment = assignment,
                    result = result,
                    runState = runState,
                    activeMode = DigitalExecutionMode.AI_FULL_REVIEW,
                    notice = null,
                    onDismissNotice = {},
                    onSwitchMode = {},
                    onStartOrRetryAll = {},
                    onStop = {},
                    onRetryQuestion = {},
                    onEditAnswer = { _, _, _ -> },
                    onApplyDrafts = {},
                    onReturnToSolo = {},
                    onOpenQuestion = {},
                    onConfirmSubmit = {},
                    onMinimize = null,
                    back = {}
                )
            }
            else -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text("Результат ЦДЗ", style = MaterialTheme.typography.headlineMedium, color = c.text)
                    Caption("Алгебра · Квадратные уравнения (Демо)")
                    Panel {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("100%", style = MaterialTheme.typography.displaySmall, color = c.green)
                                Text("5 из 5 вопросов верно", style = MaterialTheme.typography.titleMedium, color = c.text)
                                Caption("ИИ проверил каждый шаг · 3.4 сек")
                            }
                            Box(
                                Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(c.green.copy(alpha = 0.16f))
                                    .border(1.dp, c.green.copy(alpha = 0.35f), RoundedCornerShape(14.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("5", style = MaterialTheme.typography.headlineMedium, color = c.green)
                            }
                        }
                    }
                    allAnalyses.forEachIndexed { i, item ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(FlowShape.card)
                                .background(c.surface)
                                .border(0.75.dp, c.line, FlowShape.card)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                "${i + 1}",
                                style = MaterialTheme.typography.labelLarge,
                                color = c.green,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(c.green.copy(alpha = 0.14f))
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                            Column(Modifier.weight(1f)) {
                                Text(item.proposedAnswerText, style = MaterialTheme.typography.titleSmall, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Caption(item.recheckSummary)
                            }
                            Text("✓", color = c.green, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModePromoRow(title: String, subtitle: String, highlighted: Boolean, pressed: Boolean = false) {
    val c = LocalFlow.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(FlowShape.card)
            .background(
                when {
                    pressed -> c.accent.copy(alpha = 0.24f)
                    highlighted -> c.selectedSurface
                    else -> c.raised
                }
            )
            .border(
                if (highlighted || pressed) 1.dp else 0.75.dp,
                when {
                    pressed -> c.accent
                    highlighted -> c.accent.copy(alpha = 0.45f)
                    else -> c.line
                },
                FlowShape.card
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (highlighted) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                FlowIcon(Glyph.BRAND_AUTO, c.accent, Modifier.size(18.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (highlighted) c.accent else c.text)
            Caption(subtitle)
        }
        FlowIcon(Glyph.NEXT, if (highlighted) c.accent else c.secondary, Modifier.size(16.dp))
    }
}

@Composable
private fun RatingDemoShowcase() {
    var period by remember { mutableStateOf(RatingPeriodMode.YEAR) }
    var subjectId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        delay(2200)
        period = RatingPeriodMode.MONTH
        delay(2100)
        subjectId = 101L
    }

    val rows = remember(period, subjectId) {
        when {
            subjectId == 101L -> listOf(
                demoRow("me", 1, 4.95, true, RankTrend.UP, "Ты (Демо)"),
                demoRow("s1", 2, 4.91, false, RankTrend.STABLE, "Алина Соколова"),
                demoRow("s2", 3, 4.84, false, RankTrend.DOWN, "Артём Волков"),
                demoRow("s3", 4, 4.70, false, RankTrend.UP, "Максим Орлов"),
                demoRow("s4", 5, 4.62, false, RankTrend.STABLE, "София Морозова"),
                demoRow("s5", 6, 4.55, false, RankTrend.UP, "Даниил Белов"),
                demoRow("s6", 7, 4.41, false, RankTrend.DOWN, "Екатерина Ли"),
                demoRow("s7", 8, 4.30, false, RankTrend.STABLE, "Илья Громов")
            )
            period == RatingPeriodMode.MONTH -> listOf(
                demoRow("s1", 1, 4.93, false, RankTrend.STABLE, "Алина Соколова"),
                demoRow("me", 2, 4.90, true, RankTrend.UP, "Ты (Демо)"),
                demoRow("s2", 3, 4.86, false, RankTrend.DOWN, "Артём Волков"),
                demoRow("s3", 4, 4.74, false, RankTrend.UP, "Максим Орлов"),
                demoRow("s4", 5, 4.67, false, RankTrend.STABLE, "София Морозова"),
                demoRow("s5", 6, 4.60, false, RankTrend.UP, "Даниил Белов"),
                demoRow("s6", 7, 4.49, false, RankTrend.STABLE, "Екатерина Ли"),
                demoRow("s7", 8, 4.38, false, RankTrend.DOWN, "Илья Громов")
            )
            else -> listOf(
                demoRow("s1", 1, 4.94, false, RankTrend.STABLE, "Алина Соколова"),
                demoRow("s2", 2, 4.88, false, RankTrend.UP, "Артём Волков"),
                demoRow("me", 3, 4.81, true, RankTrend.UP, "Ты (Демо)"),
                demoRow("s3", 4, 4.72, false, RankTrend.STABLE, "Максим Орлов"),
                demoRow("s4", 5, 4.65, false, RankTrend.UP, "София Морозова"),
                demoRow("s5", 6, 4.58, false, RankTrend.DOWN, "Даниил Белов"),
                demoRow("s6", 7, 4.49, false, RankTrend.STABLE, "Екатерина Ли"),
                demoRow("s7", 8, 4.36, false, RankTrend.DOWN, "Илья Громов")
            )
        }
    }
    val me = rows.first { it.containsMe }
    val snapshot = ClassRatingSnapshot(
        ownerKey = "demo",
        accountId = "demo",
        classScopeHash = "demo-9a",
        subjectKey = subjectId?.toString() ?: "all",
        periodMode = period,
        myRankPlace = me.rankPlace,
        myAverageMark = me.averageMark,
        myTrend = me.trend,
        totalInClass = 26,
        sourceLabel = "Демо · 9А"
    )
    val uiState = ClassRatingUiState(
        activeAccountId = "demo",
        canFetchMesh = true,
        isSignedIntoSkullFlow = true,
        periodMode = period,
        selectedSubjectId = subjectId,
        subjects = listOf(
            ClassRatingSubjectOption(101L, "Алгебра"),
            ClassRatingSubjectOption(102L, "Информатика"),
            ClassRatingSubjectOption(103L, "Физика"),
            ClassRatingSubjectOption(104L, "История")
        ),
        snapshot = snapshot,
        displayRows = rows,
        isAnonymousGrouped = false,
        namedRows = rows,
        myProfileName = "Ты (Демо)"
    )

    ClassRatingScreen(
        state = uiState,
        onSelectPeriod = { period = it },
        onSelectSubject = { subjectId = it },
        onRefresh = {},
        onEnableOptIn = {},
        onDisableOptIn = {},
        onDismissOptInMessage = {},
        back = {}
    )
}

@Composable
private fun AppTourShowcase(initialSub: String) {
    val sub by remember(initialSub) { mutableStateOf(initialSub) }
    when (sub) {
        "schedule" -> DemoScheduleView()
        "grades" -> DemoGradesView()
        "ai" -> DemoAiChatView()
        "widgets" -> DemoWidgetsView()
        else -> DemoScheduleView()
    }
}

@Composable
private fun DemoScheduleView() {
    val c = LocalFlow.current
    val items = listOf(
        Triple("Алгебра", "1 урок · 08:30–09:15", "Кабинет 304") to ("Смирнова Е. А." to "№ 412, 415 — квадратные уравнения"),
        Triple("Физика", "2 урок · 09:30–10:15", "Кабинет 215") to ("Петров Д. В." to "Закон Ома для участка цепи, § 24"),
        Triple("Информатика", "3 урок · 10:35–11:20", "Кабинет 408") to ("Ковалёв А. С." to "Алгоритмы на графах · Практика"),
        Triple("История", "4 урок · 11:35–12:20", "Кабинет 201") to ("Волкова Н. И." to "Параграф 18, тезисы в тетрадь")
    )
    LazyColumn(
        Modifier.fillMaxSize().background(Color.Black).padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Расписание", style = MaterialTheme.typography.headlineLarge, color = c.text)
            Spacer(Modifier.height(6.dp))
            Caption("Понедельник, 28 декабря · Демо")
        }
        items.forEachIndexed { idx, (head, meta) ->
            item("lesson-$idx") {
                val active = idx == 0
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(FlowShape.card)
                        .background(if (active) c.raised else c.surface)
                        .border(0.75.dp, c.line, FlowShape.card)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Caption(head.second)
                        if (active) Caption("Идёт сейчас", color = c.green)
                        Spacer(Modifier.weight(1f))
                        Caption(head.third)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        JournalSubjectMark(styledSubject(head.first), 28.dp)
                        Text(head.first, style = MaterialTheme.typography.titleLarge, color = c.text)
                    }
                    Caption(meta.first)
                    FlowDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FlowIcon(Glyph.TASKS, c.secondary, Modifier.size(15.dp))
                        Text(meta.second, style = MaterialTheme.typography.bodyMedium, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun DemoGradesView() {
    val c = LocalFlow.current
    val rows = listOf(
        Triple("Информатика", 5.00, "+0,12"),
        Triple("Алгебра", 4.81, "+0,24"),
        Triple("Физика", 4.67, "+0,17"),
        Triple("Английский язык", 4.50, "+0,08"),
        Triple("История", 4.40, null)
    )
    LazyColumn(
        Modifier.fillMaxSize().background(Color.Black).padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Оценки", style = MaterialTheme.typography.headlineLarge, color = c.text)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JournalPill("2 четверть") {}
                Spacer(Modifier.weight(1f))
                JournalPill("Балл ↓") {}
            }
            Caption("30 нояб. – 20 февр.", Modifier.padding(top = 6.dp, start = 4.dp))
        }
        rows.forEach { (name, avg, delta) ->
            item(name) {
                JournalPanel {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        JournalSubjectMark(styledSubject(name), size = 28.dp)
                        Text(name, Modifier.weight(1f), color = c.text, style = MaterialTheme.typography.titleMedium)
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            AverageScoreBadge(avg)
                            if (delta != null) Caption("▲ $delta", color = c.green)
                        }
                    }
                    val frac = ((avg - 1.0) / 4.0).toFloat().coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().height(2.dp).clip(CircleShape).background(c.line)) {
                        Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(c.text))
                    }
                    Caption(if (avg >= 4.5) "Цель достигнута" else "До 5 нужна ещё 1 пятёрка")
                }
            }
        }
    }
}

@Composable
private fun DemoAiChatView() {
    val c = LocalFlow.current
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(c.selectedSurface).border(0.75.dp, c.fieldOutline, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                FlowIcon(Glyph.BRAND_AUTO, c.text, Modifier.size(18.dp))
            }
            Column {
                Text("SchoolFlow AI", style = MaterialTheme.typography.titleLarge, color = c.text)
                Caption("Учебный ассистент · мгновенный разбор")
            }
        }
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Text(
                "Объясни теорему Виета и реши x² − 7x + 10 = 0 за 5 секунд",
                color = c.text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.selectedSurface)
                    .border(0.75.dp, c.line, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            )
        }
        Panel {
            Text("Теорема Виета для x² + px + q = 0:", style = MaterialTheme.typography.titleSmall, color = c.accent)
            Text("• x₁ + x₂ = −p = 7\n• x₁ · x₂ = q = 10", style = MaterialTheme.typography.bodyMedium, color = c.text)
            FlowDivider()
            Text("Подбираем два числа с суммой 7 и произведением 10:", style = MaterialTheme.typography.bodySmall, color = c.secondary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Ответ: x₁ = 2, x₂ = 5",
                    style = MaterialTheme.typography.titleMedium,
                    color = c.green
                )
            }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Text(
                "Что задано на завтра по физике?",
                color = c.text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.selectedSurface)
                    .border(0.75.dp, c.line, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            )
        }
        Panel {
            Text("Физика · Вторник, 2 урок (каб. 215)", style = MaterialTheme.typography.titleSmall, color = c.text)
            Text("§ 24 «Закон Ома для участка цепи», решить задачи № 182–184.", style = MaterialTheme.typography.bodyMedium, color = c.secondary)
        }
    }
}

@Composable
private fun DemoWidgetsView() {
    val context = LocalContext.current
    val density = LocalDensity.current
    val c = LocalFlow.current
    val renderer = remember(context) { StyledWidgetRenderer(context) }
    val snap = remember {
        val today = LocalDate.of(2026, 12, 28)
        val alg = styledSubject("Алгебра")
        val phys = styledSubject("Физика")
        val info = styledSubject("Информатика")
        val hist = styledSubject("История")
        val eng = styledSubject("Английский язык")
        val lessons = listOf(
            LessonEntity(id = "l1", subjectId = alg.id, weekday = 1, position = 1, room = "304", startMinute = 510, endMinute = 555),
            LessonEntity(id = "l2", subjectId = phys.id, weekday = 1, position = 2, room = "215", startMinute = 570, endMinute = 615),
            LessonEntity(id = "l3", subjectId = info.id, weekday = 1, position = 3, room = "408", startMinute = 635, endMinute = 680),
            LessonEntity(id = "l4", subjectId = hist.id, weekday = 1, position = 4, room = "201", startMinute = 695, endMinute = 740),
            LessonEntity(id = "l5", subjectId = eng.id, weekday = 1, position = 5, room = "312", startMinute = 755, endMinute = 800)
        )
        val grades = listOf(
            GradeEntity(subjectId = alg.id, value = 5, weight = 1.0, typeId = "t1", epochDay = today.toEpochDay()),
            GradeEntity(subjectId = alg.id, value = 5, weight = 1.0, typeId = "t1", epochDay = today.toEpochDay()),
            GradeEntity(subjectId = alg.id, value = 4, weight = 1.0, typeId = "t1", epochDay = today.toEpochDay()),
            GradeEntity(subjectId = phys.id, value = 5, weight = 1.0, typeId = "t1", epochDay = today.toEpochDay()),
            GradeEntity(subjectId = info.id, value = 5, weight = 1.0, typeId = "t1", epochDay = today.toEpochDay())
        )
        val data = SchoolData(
            subjects = listOf(alg, phys, info, hist, eng),
            lessons = lessons,
            grades = grades,
            config = AppConfig(weighted = true)
        )
        val now = ZonedDateTime.of(today.atTime(8, 48), ZoneId.of("Europe/Moscow"))
        WidgetSnapshot(data, data.status(now))
    }

    val dayStyle = remember {
        WidgetStyle.forKind(WidgetKind.DAY).let { it.copy(fields = it.fields + WidgetField.SUBJECT_AVERAGE) }
    }
    val wideStyle = remember {
        WidgetStyle.forKind(WidgetKind.WIDE).let { it.copy(fields = it.fields + WidgetField.SUBJECT_AVERAGE) }
    }
    val gradesStyle = remember { WidgetStyle.forKind(WidgetKind.GRADES) }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Виджеты Quiet Quartz", style = MaterialTheme.typography.headlineSmall, color = c.text)
                Caption("Цветные материалы · 1dp окантовка · средний балл")
            }
        }
        LiveWidgetBox(renderer, snap, dayStyle, 286, 260)
        LiveWidgetBox(renderer, snap, wideStyle, 286, 118)
        LiveWidgetBox(renderer, snap, gradesStyle, 286, 56)
    }
}

@Composable
private fun LiveWidgetBox(
    renderer: StyledWidgetRenderer,
    snap: WidgetSnapshot,
    style: WidgetStyle,
    wDp: Int,
    hDp: Int
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val rv = remember(renderer, snap, style, wDp, hDp) {
        renderer.render(snap, style, wDp.toFloat(), hDp.toFloat(), preview = true, allowLive = true)
    }
    AndroidView(
        factory = { FrameLayout(context) },
        update = { host ->
            if (host.tag !== rv) {
                host.removeAllViews()
                val child = rv.apply(context, host)
                host.addView(
                    child,
                    FrameLayout.LayoutParams(
                        with(density) { wDp.dp.toPx().roundToInt() },
                        with(density) { hDp.dp.toPx().roundToInt() }
                    )
                )
                host.tag = rv
            }
        },
        modifier = Modifier.size(wDp.dp, hDp.dp)
    )
}

private fun demoRow(
    key: String,
    rank: Int,
    avg: Double,
    me: Boolean,
    trend: RankTrend,
    name: String
) = ClassRatingRow(
    key = key,
    rankPlace = rank,
    averageMark = avg,
    studentCount = 1,
    containsMe = me,
    trend = trend,
    barFraction = (avg / 5.0).toFloat(),
    title = name,
    isNamed = true,
    sourceBadge = if (me) "Вы" else null
)

private fun demoCdzQuestions(): List<DigitalQuestion> = listOf(
    DigitalQuestion(
        id = "dq1",
        index = 0,
        type = DigitalQuestionType.SINGLE_CHOICE,
        prompt = "Найдите корни уравнения x² − 7x + 10 = 0:",
        options = listOf(
            DigitalQuestionOption("a", "x₁ = 2, x₂ = 5"),
            DigitalQuestionOption("b", "x₁ = −2, x₂ = −5"),
            DigitalQuestionOption("c", "x₁ = 1, x₂ = 10")
        )
    ),
    DigitalQuestion(
        id = "dq2",
        index = 1,
        type = DigitalQuestionType.NUMERIC_INPUT,
        prompt = "Вычислите дискриминант уравнения 2x² − 5x + 2 = 0."
    ),
    DigitalQuestion(
        id = "dq3",
        index = 2,
        type = DigitalQuestionType.MULTI_CHOICE,
        prompt = "Выберите уравнения, имеющие ровно два различных корня:",
        options = listOf(
            DigitalQuestionOption("a", "x² − 9 = 0"),
            DigitalQuestionOption("b", "x² + 4 = 0"),
            DigitalQuestionOption("c", "2x² + 5x − 3 = 0")
        )
    ),
    DigitalQuestion(
        id = "dq4",
        index = 3,
        type = DigitalQuestionType.TEXT_INPUT,
        prompt = "Чему равна сумма корней уравнения x² − 11x + 28 = 0 по теореме Виета?"
    ),
    DigitalQuestion(
        id = "dq5",
        index = 4,
        type = DigitalQuestionType.SINGLE_CHOICE,
        prompt = "Сколько действительных корней имеет квадратное уравнение при D = 0?",
        options = listOf(
            DigitalQuestionOption("a", "Один корень"),
            DigitalQuestionOption("b", "Два корня"),
            DigitalQuestionOption("c", "Нет корней")
        )
    )
)

private fun demoCdzAnalyses(): List<DigitalQuestionAnalysis> = listOf(
    DigitalQuestionAnalysis(
        questionId = "dq1",
        questionIndex = 0,
        detectedType = DigitalQuestionType.SINGLE_CHOICE,
        proposedAnswerText = "x₁ = 2, x₂ = 5",
        proposedAnswer = DigitalAnswer.SingleChoice("a"),
        explanation = "D = 49 − 40 = 9, корни (7 ± 3) / 2 → 2 и 5.",
        recheckSummary = "Проверено подстановкой",
        formatValid = true,
        needsReview = false,
        status = DigitalQuestionAiStatus.COMPLETED
    ),
    DigitalQuestionAnalysis(
        questionId = "dq2",
        questionIndex = 1,
        detectedType = DigitalQuestionType.NUMERIC_INPUT,
        proposedAnswerText = "9",
        proposedAnswer = DigitalAnswer.Numeric("9"),
        explanation = "D = (−5)² − 4 · 2 · 2 = 25 − 16 = 9.",
        recheckSummary = "Формула D = b² − 4ac верна",
        formatValid = true,
        needsReview = false,
        status = DigitalQuestionAiStatus.COMPLETED
    ),
    DigitalQuestionAnalysis(
        questionId = "dq3",
        questionIndex = 2,
        detectedType = DigitalQuestionType.MULTI_CHOICE,
        proposedAnswerText = "x² − 9 = 0; 2x² + 5x − 3 = 0",
        proposedAnswer = DigitalAnswer.MultiChoice(setOf("a", "c")),
        explanation = "Оба уравнения имеют D > 0; у x² + 4 = 0 корней нет.",
        recheckSummary = "Два варианта подтверждены",
        formatValid = true,
        needsReview = false,
        status = DigitalQuestionAiStatus.COMPLETED
    ),
    DigitalQuestionAnalysis(
        questionId = "dq4",
        questionIndex = 3,
        detectedType = DigitalQuestionType.TEXT_INPUT,
        proposedAnswerText = "11",
        proposedAnswer = DigitalAnswer.Text("11"),
        explanation = "По теореме Виета x₁ + x₂ = −(−11) = 11.",
        recheckSummary = "Знак коэффициента проверен",
        formatValid = true,
        needsReview = false,
        status = DigitalQuestionAiStatus.COMPLETED
    ),
    DigitalQuestionAnalysis(
        questionId = "dq5",
        questionIndex = 4,
        detectedType = DigitalQuestionType.SINGLE_CHOICE,
        proposedAnswerText = "Один корень",
        proposedAnswer = DigitalAnswer.SingleChoice("a"),
        explanation = "При D = 0 формула даёт единственный корень x = −b / 2a.",
        recheckSummary = "Подтверждено",
        formatValid = true,
        needsReview = false,
        status = DigitalQuestionAiStatus.COMPLETED
    )
)
