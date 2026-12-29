package app.schoolflow.ui

import app.schoolflow.copyText
import app.schoolflow.dev.EditionRuntime
import app.schoolflow.sessionText

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.schoolflow.R
import app.schoolflow.SchoolViewModel
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.testTag
import app.schoolflow.ai.AiViewModel
import app.schoolflow.digital.DigitalAssignmentScreen
import app.schoolflow.digital.DigitalAssignmentViewModel
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.WidgetDestination
import app.schoolflow.WidgetRequest
import app.schoolflow.data.GradeEntity
import app.schoolflow.diary.DiaryAuthFlowState
import app.schoolflow.domain.BackupFormat
import app.schoolflow.domain.dateOrNull
import app.schoolflow.domain.day
import app.schoolflow.domain.isActiveMesh
import app.schoolflow.domain.meshScheduleFor
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

internal enum class Tab(val path: String, val label: Int, val shortLabel: Int, val iconRole: AppIconRegistry.Role) {
    SCHEDULE("schedule", R.string.nav_schedule, R.string.nav_schedule_short, AppIconRegistry.Role.NAV_SCHEDULE),
    GRADES("grades", R.string.nav_grades, R.string.nav_grades_short, AppIconRegistry.Role.NAV_GRADES),
    TASKS("tasks", R.string.nav_tasks, R.string.nav_tasks_short, AppIconRegistry.Role.NAV_TASKS),
    SCHOOL("school", R.string.nav_school, R.string.nav_school_short, AppIconRegistry.Role.NAV_SCHOOL),
    SETTINGS("settings", R.string.nav_settings, R.string.nav_settings_short, AppIconRegistry.Role.NAV_SETTINGS);

    val icon: Glyph get() = AppIconRegistry.glyphFor(iconRole)
}



private val homeworkFormSaver = Saver<HomeworkRequest?, String>(
    save = { form -> form?.let { BackupFormat.json.encodeToString(it) } },
    restore = { runCatching { BackupFormat.tolerant.decodeFromString<HomeworkRequest>(it) }.getOrNull() }
)

@Composable
internal fun SchoolRoot(
    vm: SchoolViewModel,
    aiVm: AiViewModel,
    request: WidgetRequest?,
    initialTheme: ThemeMode,
    digitalVm: DigitalAssignmentViewModel? = null,
    ratingVm: app.schoolflow.rating.ClassRatingViewModel? = null,
    workbookVm: app.schoolflow.workbook.WorkbookViewModel? = null,
    mealsVm: app.schoolflow.meals.MealsViewModel? = null,
    olympiadsVm: app.schoolflow.olympiads.OlympiadsViewModel? = null,
    consumeRequest: () -> Unit
) {
    val data by vm.data.collectAsStateWithLifecycle()
    val setup by vm.setup.collectAsStateWithLifecycle()
    val savingSetup by vm.savingSetup.collectAsStateWithLifecycle()
    val screens = rememberSaveableStateHolder()
    var homeAfterSetup by rememberSaveable { mutableStateOf(false) }
    var bypassWelcome by rememberSaveable { mutableStateOf(false) }
    var wizardAiImport by rememberSaveable { mutableStateOf(false) }
    val error by vm.formError.collectAsStateWithLifecycle()
    val aiSettingsState by aiVm.settings.collectAsStateWithLifecycle()
    val diaryRootState by aiVm.diaryState.collectAsStateWithLifecycle()
    val connectionNotice by aiVm.connectionNotice.collectAsStateWithLifecycle()
    val owner = aiSettingsState.currentOwnerKey
    val meshAccounts = remember(owner, diaryRootState.accounts) { diaryRootState.accounts.filter { it.isActiveMesh(owner) } }
    val meshReadOnly = meshAccounts.isNotEmpty()
    val context = LocalContext.current.applicationContext
    val storedTheme = data?.config?.theme
    LaunchedEffect(storedTheme) {
        if (storedTheme != null && storedTheme != readThemeMirror(context)) writeThemeMirror(context, storedTheme)
    }
    SchoolTheme(data?.config ?: AppConfig(theme = initialTheme)) {
        val c = LocalFlow.current
        Surface(color = c.background, modifier = Modifier.fillMaxSize()) {
            val value = data
            val session = setup
            if (value == null || session == null || diaryRootState.ownerKey != owner) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Surface
            }
            val draft = session.draft
            if (request?.destination == WidgetDestination.SETUP) {
                LaunchedEffect(request) {
                    if (!meshReadOnly) vm.openSetup(LocalDate.now())
                    consumeRequest()
                }
            }
            val pendingNavigation = request != null && request.destination != WidgetDestination.SETUP
            if (!meshReadOnly && draft?.open == true && !pendingNavigation) {
                if (wizardAiImport) {
                    ScheduleImportScreen(
                        data = value,
                        vm = vm,
                        aiVm = aiVm,
                        back = { wizardAiImport = false },
                        onSaved = {
                            wizardAiImport = false
                            vm.updateDraft { it.copy(open = false) }
                            homeAfterSetup = true
                        }
                    )
                } else {
                    ScheduleWizard(
                        data = value,
                        vm = vm,
                        draft = draft,
                        saving = savingSetup,
                        error = error,
                        update = vm::updateDraft,
                        openAiImport = { wizardAiImport = true }
                    ) {
                        vm.saveSetup { homeAfterSetup = true }
                    }
                }
                return@Surface
            }
            val authFlowInProgress = diaryRootState.authFlowState is DiaryAuthFlowState.Authorizing ||
                diaryRootState.authFlowState is DiaryAuthFlowState.ConnectingAccount ||
                diaryRootState.authFlowState is DiaryAuthFlowState.InitialSyncing
            var onboardingLockedForAuth by rememberSaveable { mutableStateOf(false) }
            val shouldShowInitialOnboarding = (!meshReadOnly || onboardingLockedForAuth) &&
                !session.welcomeDismissed && !bypassWelcome &&
                (value.lessons.isEmpty() || onboardingLockedForAuth) &&
                draft == null && !pendingNavigation
            LaunchedEffect(shouldShowInitialOnboarding, authFlowInProgress, meshReadOnly, diaryRootState.authFlowState) {
                if (shouldShowInitialOnboarding && authFlowInProgress) {
                    onboardingLockedForAuth = true
                } else if (!authFlowInProgress && onboardingLockedForAuth) {
                    if (meshReadOnly && diaryRootState.authFlowState !is DiaryAuthFlowState.Connected) {
                        onboardingLockedForAuth = false
                    } else if (!meshReadOnly) {
                        onboardingLockedForAuth = false
                    }
                }
            }
            if (shouldShowInitialOnboarding) {
                InitialOnboardingScreen(
                    aiVm = aiVm,
                    onStartManualSetup = {
                        onboardingLockedForAuth = false
                        vm.openSetup(LocalDate.now())
                    },
                    onCompleted = {
                        onboardingLockedForAuth = false
                        aiVm.resetDiaryAuthFlowState()
                        vm.dismissWelcome()
                        homeAfterSetup = true
                    },
                    onSkip = {
                        onboardingLockedForAuth = false
                        vm.dismissWelcome()
                    }
                )
                return@Surface
            }
            screens.SaveableStateProvider("school-content") {
                val nav = rememberNavController()
                val entry by nav.currentBackStackEntryAsState()
                val route = entry?.destination?.route
                var showExpiredReAuthMesh by rememberSaveable(owner) { mutableStateOf(false) }
                var pendingCdzLogin by rememberSaveable(owner) { mutableStateOf<String?>(null) }
                val selected = Tab.entries.firstOrNull { it.path == route }
                ApplySystemBars(c, dark = !c.isLight)
                val events = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()
                var homeworkForm by rememberSaveable(stateSaver = homeworkFormSaver) { mutableStateOf<HomeworkRequest?>(null) }
                var scheduleDate by rememberSaveable { mutableStateOf<Long?>(null) }
                var pendingAiHomeworkDraft by rememberSaveable { mutableStateOf("") }
                val cloudState by aiVm.syncStatus.collectAsStateWithLifecycle()
                val migrationOwner = aiSettingsState.account.userId
                var promptedOwner by rememberSaveable { mutableStateOf("") }
                var journalProfileId by rememberSaveable(migrationOwner) { mutableStateOf<String?>(null) }
                val meshProfile = meshAccounts.firstOrNull { it.id == journalProfileId }
                    ?: meshAccounts.minWithOrNull(compareBy({ it.createdAt }, { it.id }))
                val meshSchedule = remember(value, owner, meshProfile?.id) {
                    meshProfile?.let { value.meshScheduleFor(owner, it.id) } ?: value
                }
                val meshHomeworkLinks = remember(value.journalLinks, meshAccounts, owner) {
                    val ids = meshAccounts.mapTo(hashSetOf()) { it.id }
                    value.journalLinks.filter { it.ownerKey == owner && it.accountId in ids && it.entityType == "homework" }
                }
                val officialHomeworkIds = remember(meshHomeworkLinks) { meshHomeworkLinks.mapTo(hashSetOf()) { it.localEntityId } }
                val meshHomework = remember(value.homework, meshHomeworkLinks, meshProfile?.id) {
                    val ids = meshHomeworkLinks.filter { it.accountId == meshProfile?.id }.mapTo(hashSetOf()) { it.localEntityId }
                    value.homework.filter { it.id in ids }
                }
                val homeworkDays = remember(value.journalLinks, owner, meshProfile?.id) {
                    value.journalLinks.asSequence().filter {
                        it.entityType == "homework_day" && it.ownerKey == owner && it.accountId == meshProfile?.id
                    }.mapNotNull { it.localEntityId.toLongOrNull() }.toSet()
                }
                fun openGrade(id: String, profile: String? = journalProfileId) {
                    nav.navigate("grade/${Uri.encode(id)}?profile=${Uri.encode(profile.orEmpty())}") { launchSingleTop = true }
                }
                val meshMaterials = remember(diaryRootState.studyMaterials, meshProfile?.id) {
                    diaryRootState.studyMaterials.filter { it.accountId == meshProfile?.id }
                }
                val meshAttendance = remember(diaryRootState.attendance, meshProfile?.id) {
                    diaryRootState.attendance.filter { it.accountId == meshProfile?.id }
                }
                LaunchedEffect(meshReadOnly, officialHomeworkIds) {
                    if (meshReadOnly || homeworkForm?.editing?.id in officialHomeworkIds) homeworkForm = null
                }
                LaunchedEffect(cloudState.migrationPrompt, migrationOwner, entry?.destination?.route) {
                    val current = entry?.destination?.route
                    if (cloudState.migrationPrompt != null && migrationOwner.isNotBlank() &&
                        promptedOwner != migrationOwner && current != null && !current.startsWith("dev-")
                    ) {
                        promptedOwner = migrationOwner
                        if (current != "cloud-sync") nav.navigate("cloud-sync") { launchSingleTop = true }
                    }
                }
                // Centralized high-precision live schedule state & clock shared across Schedule card and Widgets.
                val liveScheduleInput = remember(value, meshReadOnly) { value.copy(meshScheduleClock = meshReadOnly) }
                val liveScheduleState = rememberLiveScheduleState(
                    data = liveScheduleInput,
                    onResyncRequired = { vm.refreshBackground() }
                )
                val today = liveScheduleState.date
                val go: (Tab) -> Unit = { tab ->
                    if (nav.currentDestination?.route != tab.path) {
                        nav.navigate(tab.path) {
                            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                }
                LaunchedEffect(request, entry) {
                    if (entry == null || request == null || !pendingNavigation) return@LaunchedEffect
                    bypassWelcome = true
                    if (draft?.open == true) vm.updateDraft { it.copy(open = false) }
                    homeworkForm = null
                    when (request.destination) {
                        WidgetDestination.SCHEDULE, WidgetDestination.LESSON -> {
                            val date = request.day?.dateOrNull() ?: today
                            scheduleDate = date.toEpochDay()
                            go(Tab.SCHEDULE)
                            val id = request.lessonId
                            if (id != null && value.day(date).any { it.lesson.id == id }) {
                                nav.navigate("lesson/${Uri.encode(id)}/${date.toEpochDay()}") { launchSingleTop = true }
                            }
                        }
                        WidgetDestination.GRADES -> go(Tab.GRADES)
                        WidgetDestination.HOME -> {
                            scheduleDate = today.toEpochDay()
                            go(Tab.SCHEDULE)
                        }
                        WidgetDestination.TASKS -> go(Tab.TASKS)
                        WidgetDestination.WIDGETS -> {
                            go(Tab.SETTINGS)
                            nav.navigate("widgets/${request.widgetId ?: 0}") { launchSingleTop = true }
                        }

                        WidgetDestination.SETUP -> Unit
                    }
                    consumeRequest()
                }
                LaunchedEffect(entry, homeAfterSetup) {
                    if (entry != null && homeAfterSetup) {
                        homeAfterSetup = false
                        nav.popBackStack(Tab.SCHEDULE.path, inclusive = false)
                        go(Tab.SCHEDULE)
                    }
                }
                val rootHaptics = LocalHaptics.current
                LaunchedEffect(vm, rootHaptics) {
                    vm.notices.collect { notice ->
                        if (notice.isError) rootHaptics.error()
                        else if (notice.undo != null) rootHaptics.delete()
                        else rootHaptics.success()
                        scope.launch {
                            events.currentSnackbarData?.dismiss()
                            if (events.showSnackbar(notice.message, notice.undo?.let { copyText(R.string.copy_otmenit) },
                                    duration = if (notice.undo == null) SnackbarDuration.Short else SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
                                rootHaptics.tap()
                                notice.undo?.invoke()
                            }
                        }
                    }
                }
                val animations = value.config.animations
                var dockHeight by remember { mutableStateOf(64.dp) }
                val dockSpace = if (selected == null) 0.dp else dockHeight
                var connectionBannerHeight by remember { mutableStateOf(0.dp) }
                val targetBannerSpace = if (connectionNotice == null) 0.dp else connectionBannerHeight
                val connectionBannerSpace by androidx.compose.animation.core.animateDpAsState(
                    targetValue = targetBannerSpace,
                    animationSpec = tween(durationMillis = if (animations) 260 else 0),
                    label = "vpn_banner_space"
                )
                val bannerDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalSheetError provides error,
                    LocalClearSheetError provides vm::clearError,
                    LocalScheduleState provides liveScheduleState
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(c.background)
                            .clipToBounds()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    ) {
                        NavHost(
                            nav,
                            startDestination = Tab.SCHEDULE.path,
                            modifier = Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = dockSpace + connectionBannerSpace),
                            enterTransition = {
                                if (!animations) EnterTransition.None
                                else fadeIn(tween(FlowMotion.controlMillis))
                            },
                            exitTransition = {
                                if (!animations) ExitTransition.None
                                else fadeOut(tween(FlowMotion.exitMillis))
                            },
                            popEnterTransition = {
                                if (!animations) EnterTransition.None
                                else fadeIn(tween(FlowMotion.controlMillis))
                            },
                            popExitTransition = {
                                if (!animations) ExitTransition.None
                                else fadeOut(tween(FlowMotion.exitMillis))
                            }
                        ) {
                            composable(Tab.SCHEDULE.path) {
                                val profile = meshProfile
                                if (meshReadOnly && profile != null) SchoolTheme(value.config, applySystemBars = false) {
                                    MeshScheduleScreen(meshSchedule, meshHomework, homeworkDays, profile.id,
                                        fetchWeek = if (profile.autoSyncEnabled) ({ monday, retry ->
                                            aiVm.loadMeshSchedule(profile.id, monday, retry)
                                        }) else null,
                                        today = today, requestedDate = scheduleDate, consumeDate = { scheduleDate = null },
                                        onToggleHomework = vm::toggleHomeworkDone,
                                        attendance = meshAttendance
                                    ) { id, day, task ->
                                        nav.navigate("lesson/${Uri.encode(id)}/${day.toEpochDay()}?task=${Uri.encode(task.orEmpty())}")
                                    }
                                } else ScheduleScreen(
                                    data = value,
                                    vm = vm,
                                    requestedDate = scheduleDate,
                                    consumeDate = { scheduleDate = null },
                                    openLesson = { id, day -> nav.navigate("lesson/$id/${day.toEpochDay()}") },
                                    offerSetup = value.lessons.isEmpty() || draft != null,
                                    resumeSetup = draft != null,
                                    openSetup = { vm.openSetup(today) },
                                    openGrades = { go(Tab.GRADES) },
                                    openTasks = { go(Tab.TASKS) },
                                    showAccountUpgradePrompt = !aiSettingsState.account.signedIn &&
                                        !aiSettingsState.accountUpgradeBannerDismissed &&
                                        value.lessons.isNotEmpty(),
                                    onOpenAccountUpgrade = { nav.navigate("ai-account") { launchSingleTop = true } },
                                    onDismissAccountUpgrade = { aiVm.dismissAccountUpgradeBanner() }
                                )
                            }
                            composable(Tab.GRADES.path) { source ->
                                JournalScope(value, aiVm, aiSettingsState.currentOwnerKey, journalProfileId) { journal, finals, profiles, profileId ->
                                    val profile = profiles.firstOrNull { it.id == profileId }
                                    LaunchedEffect(profile?.id) {
                                        if (profile != null && profile.autoSyncEnabled && !profile.isSyntheticDemo &&
                                            profile.providerId in setOf("mesh", "my_school") &&
                                            System.currentTimeMillis() - profile.lastSyncedAtMs > 15 * 60_000L
                                        ) aiVm.refreshDiaryOnJournalOpen(profile.id)
                                    }
                                    GradesScreen(
                                        data = journal,
                                        today = today,
                                        weighted = meshReadOnly || journal.config.weighted,
                                        periodFinalGrades = finals,
                                        openSubjectDetail = { subjectId, periodId ->
                                            if (nav.currentBackStackEntry == source && subjectId.isNotBlank()) {
                                                val sid = Uri.encode(subjectId)
                                                val pid = Uri.encode(periodId.orEmpty())
                                                nav.navigate("subject-grades/$sid?periodId=$pid") { launchSingleTop = true }
                                            }
                                        },
                                        openGrade = { id -> if (nav.currentBackStackEntry == source) openGrade(id, profileId) },
                                        openFinalGrades = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("final-grades") { launchSingleTop = true }
                                        },
                                        openClassRating = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("class-rating") { launchSingleTop = true }
                                        },
                                        showClassRating = ratingVm != null && profiles.any { !it.isSyntheticDemo && it.providerId == "mesh" },
                                        openWorkbooks = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("workbook-subjects") { launchSingleTop = true }
                                        },
                                        showWorkbooks = workbookVm != null && profiles.any { !it.isSyntheticDemo && it.providerId == "mesh" },
                                        openOlympiads = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("olympiads") { launchSingleTop = true }
                                        },
                                        showOlympiads = false,
                                        profiles = profiles,
                                        profileId = profileId,
                                        selectProfile = { journalProfileId = it },
                                        refresh = profileId?.let { id -> { aiVm.syncDiaryAccount(id) } }
                                    )
                                }
                            }
                            composable(
                                route = "subject-grades/{subjectId}?periodId={periodId}",
                                arguments = listOf(
                                    navArgument("subjectId") { type = NavType.StringType },
                                    navArgument("periodId") { defaultValue = "" }
                                )
                            ) { source ->
                                val subjectId = source.arguments?.getString("subjectId").orEmpty()
                                val periodId = source.arguments?.getString("periodId")?.takeIf { it.isNotBlank() }
                                JournalScope(value, aiVm, aiSettingsState.currentOwnerKey, journalProfileId) { journal, finals, _, profileId ->
                                    SubjectGradesDetailScreen(
                                        subjectId = subjectId,
                                        initialPeriodId = periodId,
                                        profileId = profileId,
                                        data = journal,
                                        periodFinalGrades = finals,
                                        today = today,
                                        weighted = meshReadOnly || journal.config.weighted,
                                        openGrade = { id -> if (nav.currentBackStackEntry == source) openGrade(id, profileId) },
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                            }
                            composable("grade/{id}?profile={profile}", arguments = listOf(navArgument("profile") { defaultValue = "" })) { source ->
                                val gradeId = source.arguments?.getString("id")
                                val profile = source.arguments?.getString("profile")?.takeIf { it.isNotBlank() } ?: journalProfileId
                                JournalScope(value, aiVm, owner, profile) { journal, _, profiles, activeProfileId ->
                                    val grade = journal.grades.firstOrNull { it.id == gradeId }
                                    val activeAcc = profiles.firstOrNull { it.id == activeProfileId && !it.isSyntheticDemo && it.providerId in setOf("mesh", "my_school") }
                                    val activeMesh = activeAcc?.takeIf { it.providerId == "mesh" }
                                    val missingTeacherDate = grade?.takeIf {
                                        meshReadOnly && activeAcc != null &&
                                            app.schoolflow.domain.resolveGradeTeacher(journal, it, true) == null
                                    }?.knownDate()
                                    LaunchedEffect(grade?.id, activeAcc?.id, missingTeacherDate) {
                                        val acc = activeAcc ?: return@LaunchedEffect
                                        val day = missingTeacherDate ?: return@LaunchedEffect
                                        aiVm.loadMeshSchedule(acc.id, day.minusDays((day.dayOfWeek.value - 1).toLong()), retry = false)
                                    }
                                    val gradeMarkId = remember(grade, journal.journalLinks) {
                                        grade?.let { app.schoolflow.workbook.WorkbookLimits.resolveMarkId(it, journal.journalLinks) }
                                    }
                                    val gradeLessonItemId = remember(grade, journal.journalLinks) {
                                        grade?.lessonId?.let { lid ->
                                            app.schoolflow.workbook.WorkbookLimits.resolveLessonScheduleItemId(lid, journal.journalLinks)
                                        }
                                    }
                                    LaunchedEffect(workbookVm, activeMesh?.id, grade?.id, gradeLessonItemId, gradeMarkId) {
                                        workbookVm?.loadWorkForGrade(activeMesh, gradeLessonItemId, gradeMarkId)
                                    }
                                    val linkedWork = workbookVm?.gradeWork?.collectAsStateWithLifecycle()?.value
                                    val openLinkedLesson: (() -> Unit)? = remember(linkedWork, grade, journal.journalLinks) {
                                        val w = linkedWork ?: return@remember null
                                        val localLessonId = journal.journalLinks.firstOrNull {
                                            it.entityType == "lesson" &&
                                                app.schoolflow.workbook.WorkbookLimits.parseNumericId(it.externalId) == w.lessonScheduleItemId
                                        }?.localEntityId ?: grade?.lessonId ?: return@remember null
                                        val lessonDate = grade?.knownDate()
                                            ?: runCatching { java.time.LocalDate.parse(w.lessonDate.take(10)) }.getOrNull()
                                            ?: return@remember null
                                        {
                                            if (nav.currentBackStackEntry == source) {
                                                nav.navigate("lesson/${Uri.encode(localLessonId)}/${lessonDate.toEpochDay()}") { launchSingleTop = true }
                                            }
                                        }
                                    }
                                    GradeDetailScreen(
                                        data = journal,
                                        grade = grade,
                                        readOnly = meshReadOnly,
                                        linkedWork = linkedWork,
                                        onDownloadWorkFile = if (workbookVm != null && activeMesh != null) {
                                            { file -> workbookVm.downloadFile(activeMesh, file) }
                                        } else null,
                                        onOpenWorkLesson = openLinkedLesson,
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                            }
                            composable("final-grades") { source ->
                                JournalScope(value, aiVm, aiSettingsState.currentOwnerKey, journalProfileId) { _, finals, _, _ ->
                                    JournalFinalGrades(finals) { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                }
                            }
                            if (ratingVm != null) {
                                composable("class-rating") { source ->
                                    JournalScope(value, aiVm, aiSettingsState.currentOwnerKey, journalProfileId) { _, _, profiles, profileId ->
                                        val activeMesh = profiles.firstOrNull { it.id == profileId && !it.isSyntheticDemo && it.providerId == "mesh" }
                                            ?: profiles.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                        LaunchedEffect(owner, activeMesh?.id) {
                                            ratingVm.bind(owner, activeMesh)
                                        }
                                        val ratingState by ratingVm.uiState.collectAsStateWithLifecycle()
                                        app.schoolflow.rating.ClassRatingScreen(
                                            state = ratingState,
                                            onSelectPeriod = ratingVm::selectPeriod,
                                            onSelectSubject = ratingVm::selectSubject,
                                            onRefresh = ratingVm::refresh,
                                            onEnableOptIn = ratingVm::enableOptIn,
                                            onDisableOptIn = ratingVm::disableOptIn,
                                            onDismissOptInMessage = ratingVm::clearOptInMessage,
                                            back = { if (nav.currentBackStackEntry == source) nav.popBackStack() },
                                            onBoardChanged = ratingVm::onBoardChanged,
                                            onRefreshNamed = ratingVm::refreshNamed,
                                            onToggleHiddenSelf = ratingVm::setHiddenSelf
                                        )
                                    }
                                }
                            }
                            composable(Tab.TASKS.path) {
                                val ownerMaterials = remember(diaryRootState.studyMaterials, owner) {
                                    diaryRootState.studyMaterials.filter { it.ownerKey == owner }
                                }
                                val digitalSessionsState = digitalVm?.sessions?.collectAsStateWithLifecycle()
                                val digitalSessions = digitalSessionsState?.value.orEmpty()
                                val digitalClassificationsState = digitalVm?.classifications?.collectAsStateWithLifecycle()
                                val digitalClassifications = digitalClassificationsState?.value.orEmpty()
                                val lastDelaySecondsState = digitalVm?.lastDelayDurationSeconds?.collectAsStateWithLifecycle()
                                val lastDelaySeconds = lastDelaySecondsState?.value ?: 0
                                LaunchedEffect(owner, digitalVm) {
                                    digitalVm?.ensureSessionsLoaded(owner)
                                }
                                val digitalSummaries = remember(value, ownerMaterials, digitalSessions, digitalClassifications, digitalVm) {
                                    digitalVm?.summarizeForHomeworkUiGrouped(value, ownerMaterials).orEmpty()
                                }
                                val minimizedDigitalSessions = remember(digitalSessions, owner) {
                                    digitalSessions.values.filter { s ->
                                        s.ownerKey == owner && s.sessionActive && s.isMinimized &&
                                            (s.cachedAssignment == null || s.cachedAssignment.hasSupportedInteractiveQuestions)
                                    }
                                }
                                HomeworkScreen(
                                    data = value,
                                    today = today,
                                    vm = vm,
                                    openImportHomework = { nav.navigate("import-homework") },
                                    studyMaterials = diaryRootState.studyMaterials.filter { it.homeworkId in officialHomeworkIds },
                                    loadedDiaryDays = homeworkDays.takeIf { meshReadOnly },
                                    loadAttachment = aiVm::loadHomeworkAttachment,
                                    readOnlyIds = officialHomeworkIds,
                                    meshReadOnly = meshReadOnly,
                                    digitalSummariesByTask = digitalSummaries,
                                    minimizedDigitalSessions = minimizedDigitalSessions,
                                    allDigitalSessions = digitalSessions.filterValues { it.ownerKey == owner },
                                    onClassifyMaterials = { list -> digitalVm?.classifyMaterials(owner, list, false) },
                                    lastDelayDurationSeconds = lastDelaySeconds,
                                    onResumeMinimizedSession = digitalVm?.let { dvm ->
                                        { session ->
                                            val hwId = session.cachedAssignment?.homeworkId.orEmpty()
                                            val hw = value.homework.firstOrNull { it.id == hwId }
                                                ?: value.homework.firstOrNull { task ->
                                                    digitalSummaries[task.id].orEmpty().any { it.assignmentId == session.assignmentId }
                                                }
                                            if (hw != null) {
                                                dvm.openAssignment(
                                                    ownerKey = owner,
                                                    task = hw,
                                                    data = value,
                                                    materials = ownerMaterials,
                                                    mode = session.progress.mode,
                                                    targetAssignmentId = session.assignmentId,
                                                    preserveExistingMode = true
                                                )
                                                nav.navigate("digital-assignment") { launchSingleTop = true }
                                            }
                                        }
                                    },
                                    onOpenDigitalAssignmentWithDelay = digitalVm?.let { dvm ->
                                        { hw, summary, mode, delaySec ->
                                            dvm.openAssignment(
                                                ownerKey = owner,
                                                task = hw,
                                                data = value,
                                                materials = ownerMaterials,
                                                mode = mode,
                                                targetAssignmentId = summary.assignmentId,
                                                delayedSubmitDurationSeconds = if (mode == app.schoolflow.digital.DigitalExecutionMode.AI_FULL_REVIEW) delaySec else null
                                            )
                                            nav.navigate("digital-assignment") { launchSingleTop = true }
                                        }
                                    },
                                    onOpenDigitalAssignment = digitalVm?.let { dvm ->
                                        { hw, summary, mode ->
                                            dvm.openAssignment(owner, hw, value, ownerMaterials, mode, summary.assignmentId)
                                            nav.navigate("digital-assignment") { launchSingleTop = true }
                                        }
                                    },
                                    edit = { if (!meshReadOnly && it.editing?.id !in officialHomeworkIds) homeworkForm = it }
                                )
                            }
                            if (digitalVm != null) {
                                composable("digital-assignment") {
                                    DigitalAssignmentScreen(
                                        vm = digitalVm,
                                        onMeshLogin = {
                                            pendingCdzLogin = digitalVm.uiState.value.assignment?.id
                                            aiVm.resetDiaryAuthFlowState()
                                            showExpiredReAuthMesh = true
                                        },
                                        back = { nav.popBackStack() }
                                    )
                                }
                            }
                            composable(Tab.SETTINGS.path) {
                                SettingsScreen(
                                    data = value,
                                    today = today,
                                    vm = vm,
                                    aiVm = aiVm,
                                    openSubjects = { nav.navigate("subjects") },
                                    openWidgets = { nav.navigate("widgets/0") },
                                    openSetup = { vm.openSetup(today) },
                                    resumeSetup = draft != null,
                                    meshReadOnly = meshReadOnly,
                                    openAiSettings = { nav.navigate("ai-settings") },
                                    openAiChat = { nav.navigate("ai-chat") },
                                    openAccount = { nav.navigate("ai-account") { launchSingleTop = true } },
                                    openScheduleImport = { nav.navigate("import-schedule") },
                                    openCloudSync = { nav.navigate("cloud-sync") },
                                    openSubscriptions = { nav.navigate("subscriptions") },
                                    openSchoolAccounts = { nav.navigate("school-accounts") { launchSingleTop = true } },
                                    openMeals = { nav.navigate("meals") { launchSingleTop = true } },
                                    openOlympiads = { nav.navigate("olympiads") { launchSingleTop = true } },
                                    openDeveloperTools = { nav.navigate("dev-tools") },
                                    openDeveloperAccounts = { nav.navigate("dev-accounts") }
                                )
                            }
                            composable("school-accounts") {
                                SchoolAccountsScreen(
                                    aiVm = aiVm,
                                    openManualSetup = { vm.openSetup(today) },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable(Tab.SCHOOL.path) { source ->
                                val activeMesh = meshProfile ?: meshAccounts.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                val hasMesh = activeMesh != null
                                val holidayEpochDays = remember(value.holidays) {
                                    buildSet {
                                        value.holidays.forEach { h ->
                                            for (d in h.startDay..h.endDay) add(d)
                                        }
                                    }
                                }
                                LaunchedEffect(owner, activeMesh?.id, holidayEpochDays) {
                                    if (activeMesh != null) {
                                        mealsVm?.bind(owner, activeMesh, holidayEpochDays)
                                        ratingVm?.bind(owner, activeMesh)
                                    }
                                }
                                val mealsState = mealsVm?.uiState?.collectAsStateWithLifecycle()?.value
                                val ratingState = ratingVm?.uiState?.collectAsStateWithLifecycle()?.value
                                SchoolHubScreen(
                                    hasMeshAccount = hasMesh,
                                    today = today,
                                    holidayEpochDays = holidayEpochDays,
                                    mealsState = mealsState,
                                    attendanceRecords = meshAttendance,
                                    hasAttendanceSync = (activeMesh?.lastSyncedAtMs ?: 0L) > 0L,
                                    ratingState = ratingState,
                                    onOpenOlympiads = {
                                        if (nav.currentBackStackEntry == source) nav.navigate("olympiads") { launchSingleTop = true }
                                    },
                                    onOpenMeals = {
                                        if (nav.currentBackStackEntry == source) nav.navigate("meals") { launchSingleTop = true }
                                    },
                                    onOpenNotebooks = {
                                        if (nav.currentBackStackEntry == source) nav.navigate("workbook-subjects") { launchSingleTop = true }
                                    },
                                    onOpenClassRating = {
                                        if (nav.currentBackStackEntry == source) nav.navigate("class-rating") { launchSingleTop = true }
                                    },
                                    onOpenSchoolAccounts = {
                                        if (nav.currentBackStackEntry == source) nav.navigate("school-accounts") { launchSingleTop = true }
                                    },
                                    onRetryAttendance = { mealsVm?.refresh() },
                                    onRetryRating = { ratingVm?.refresh() }
                                )
                            }
                            if (mealsVm != null) {
                                composable("meals") { source ->
                                    val activeMesh = meshProfile ?: meshAccounts.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                    val holidayEpochDays = remember(value.holidays) {
                                        buildSet {
                                            value.holidays.forEach { h ->
                                                for (d in h.startDay..h.endDay) add(d)
                                            }
                                        }
                                    }
                                    LaunchedEffect(owner, activeMesh?.id, holidayEpochDays) {
                                        mealsVm.bind(owner, activeMesh, holidayEpochDays)
                                    }
                                    val mealsState by mealsVm.uiState.collectAsStateWithLifecycle()
                                    MealsScreen(
                                        state = mealsState,
                                        today = today,
                                        holidayEpochDays = holidayEpochDays,
                                        onSelectSection = mealsVm::selectSection,
                                        onSelectDate = mealsVm::selectDate,
                                        onSelectMenuKind = mealsVm::selectMenuKind,
                                        onRetry = mealsVm::refresh,
                                        onRetryMenu = mealsVm::retryMenu,
                                        onOpenSchoolAccounts = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("school-accounts") { launchSingleTop = true }
                                        },
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                            }
                            if (olympiadsVm != null) {
                                composable("olympiads") { source ->
                                    val activeMesh = meshProfile ?: meshAccounts.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                    LaunchedEffect(owner, activeMesh?.id) {
                                        olympiadsVm.bind(owner, activeMesh)
                                    }
                                    val olympiadsState by olympiadsVm.uiState.collectAsStateWithLifecycle()
                                    OlympiadsScreen(
                                        state = olympiadsState,
                                        onSelectFilter = olympiadsVm::selectFilter,
                                        onSelectItem = olympiadsVm::selectItem,
                                        onOpenItem = { item ->
                                            if (nav.currentBackStackEntry == source) {
                                                nav.navigate("olympiads/${item.id}") { launchSingleTop = true }
                                            }
                                        },
                                        onRetry = olympiadsVm::refresh,
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                                composable(
                                    route = "olympiads/{id}",
                                    arguments = listOf(navArgument("id") { type = NavType.LongType })
                                ) { source ->
                                    val olympiadId = source.arguments?.getLong("id") ?: 0L
                                    val olympiadsState by olympiadsVm.uiState.collectAsStateWithLifecycle()
                                    val item = olympiadsState.snapshot?.items?.firstOrNull { it.id == olympiadId }
                                    OlympiadDetailScreen(
                                        item = item,
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                            }
                            if (workbookVm != null) {
                                composable("workbook-subjects") { source ->
                                    val activeMesh = meshProfile ?: meshAccounts.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                    LaunchedEffect(owner, activeMesh?.id) {
                                        workbookVm.bindSubjects(owner, activeMesh)
                                    }
                                    val subjectsState by workbookVm.subjectsState.collectAsStateWithLifecycle()
                                    WorkbookSubjectsScreen(
                                        state = subjectsState,
                                        onSelectSubject = { subj ->
                                            if (nav.currentBackStackEntry == source) {
                                                nav.navigate("workbook-subject/${subj.id}?name=${Uri.encode(subj.name)}") {
                                                    launchSingleTop = true
                                                }
                                            }
                                        },
                                        onRetry = workbookVm::refreshSubjects,
                                        onOpenSchoolAccounts = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("school-accounts") { launchSingleTop = true }
                                        },
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                                composable(
                                    route = "workbook-subject/{subjectId}?name={name}",
                                    arguments = listOf(
                                        navArgument("subjectId") { type = NavType.LongType },
                                        navArgument("name") { defaultValue = "" }
                                    )
                                ) { source ->
                                    val subjectId = source.arguments?.getLong("subjectId") ?: 0L
                                    val subjectName = source.arguments?.getString("name").orEmpty()
                                    val activeMesh = meshProfile ?: meshAccounts.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                    LaunchedEffect(owner, activeMesh?.id, subjectId, subjectName) {
                                        workbookVm.bindSubjectWorks(owner, activeMesh, subjectId, subjectName)
                                    }
                                    val worksState by workbookVm.subjectWorksState.collectAsStateWithLifecycle()
                                    WorkbookSubjectWorksScreen(
                                        state = worksState,
                                        onSelectPeriod = workbookVm::selectSubjectPeriod,
                                        onOpenWork = { summary ->
                                            if (nav.currentBackStackEntry == source && summary.lessonScheduleItemId > 0L) {
                                                nav.navigate("workbook-work/${summary.lessonScheduleItemId}?workType=${summary.workType.apiValue}") {
                                                    launchSingleTop = true
                                                }
                                            }
                                        },
                                        onRetry = workbookVm::refreshSubjectWorks,
                                        onOpenSchoolAccounts = {
                                            if (nav.currentBackStackEntry == source) nav.navigate("school-accounts") { launchSingleTop = true }
                                        },
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                                composable(
                                    route = "workbook-work/{lessonItemId}?workType={workType}",
                                    arguments = listOf(
                                        navArgument("lessonItemId") { type = NavType.LongType },
                                        navArgument("workType") { defaultValue = "INDEPENDENT_WORK" }
                                    )
                                ) { source ->
                                    val lessonItemId = source.arguments?.getLong("lessonItemId") ?: 0L
                                    val workType = app.schoolflow.workbook.WorkbookWorkType.fromRaw(source.arguments?.getString("workType"))
                                    val activeMesh = meshProfile ?: meshAccounts.firstOrNull { !it.isSyntheticDemo && it.providerId == "mesh" }
                                    LaunchedEffect(owner, activeMesh?.id, lessonItemId, workType) {
                                        workbookVm.openWorkViewer(owner, activeMesh, lessonItemId, workType)
                                    }
                                    val viewerState by workbookVm.viewerState.collectAsStateWithLifecycle()
                                    WorkbookWorkViewerScreen(
                                        state = viewerState,
                                        ownerKey = owner,
                                        account = activeMesh,
                                        onDownloadFile = { file ->
                                            val acc = activeMesh ?: return@WorkbookWorkViewerScreen Result.failure(IllegalStateException("Аккаунт МЭШ недоступен."))
                                            workbookVm.downloadFile(owner, acc, file)
                                        },
                                        onRetry = {
                                            workbookVm.openWorkViewer(owner, activeMesh, lessonItemId, workType, forceRefresh = true)
                                        },
                                        back = { if (nav.currentBackStackEntry == source) nav.popBackStack() }
                                    )
                                }
                            }
                            composable("ai-settings") {
                                AiSettingsHubScreen(
                                    aiVm = aiVm,
                                    openAiChat = { nav.navigate("ai-chat") },
                                    openBetaAccess = { nav.navigate("subscriptions") },
                                    openModelCatalog = { nav.navigate("ai-catalog") },
                                    openAccount = { nav.navigate("ai-account") { launchSingleTop = true } },
                                    openPromo = { nav.navigate("ai-promo") },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("subscriptions") {
                                SubscriptionsScreen(aiVm, { nav.navigate("ai-promo") }, { nav.popBackStack() })
                            }
                            composable("cloud-sync") {
                                CloudSyncScreen(aiVm, { nav.navigate("ai-account") { launchSingleTop = true } }, { nav.popBackStack() })
                            }
                            composable("ai-extended-info") {
                                ExtendedAccessInfoScreen(
                                    aiVm = aiVm,
                                    openBetaAccess = { nav.navigate("subscriptions") },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("import-schedule") {
                                if (meshReadOnly) MeshEditingLocked { nav.popBackStack() }
                                else ScheduleImportScreen(value, vm, aiVm, back = { nav.popBackStack() }, onSaved = { nav.popBackStack() })
                            }
                            composable("import-homework") {
                                HomeworkImportScreen(value, today, vm, aiVm, back = { nav.popBackStack() })
                            }
                            composable("ai-chat") {
                                val chatOpenedAt = remember(today) { ZonedDateTime.now() }
                                AiChatScreen(
                                    data = value,
                                    now = chatOpenedAt,
                                    aiVm = aiVm,
                                    openHistory = { nav.navigate("ai-history") },
                                    openModelCatalog = { nav.navigate("ai-catalog") },
                                    openAccount = { nav.navigate("ai-account") { launchSingleTop = true } },
                                    openBetaAccess = { nav.navigate("subscriptions") },
                                    openExtendedInfo = { nav.navigate("ai-extended-info") },
                                    initialDraftPrompt = pendingAiHomeworkDraft,
                                    consumeInitialDraft = { pendingAiHomeworkDraft = "" },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("ai-history") {
                                AiChatHistoryScreen(
                                    aiVm = aiVm,
                                    openChat = { nav.popBackStack() },
                                    openExtendedInfo = { nav.navigate("ai-extended-info") },
                                    openBetaAccess = { nav.navigate("subscriptions") },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("ai-catalog") {
                                AiModelCatalogScreen(
                                    aiVm = aiVm,
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("ai-account") {
                                AccountScreen(
                                    aiVm = aiVm,
                                    openSchoolAccounts = { nav.navigate("school-accounts") { launchSingleTop = true } },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("ai-promo") {
                                PromoCodeScreen(
                                    aiVm = aiVm,
                                    openAccount = { nav.navigate("ai-account") { launchSingleTop = true } },
                                    back = { nav.popBackStack() }
                                )
                            }
                            if (EditionRuntime.isDeveloperEdition) {
                                composable("dev-tools") {
                                    EditionRuntime.DeveloperToolsRoute(
                                        value, aiVm, { nav.navigate("dev-accounts") }, { nav.popBackStack() }
                                    )
                                }
                                composable("dev-accounts") {
                                    EditionRuntime.DeveloperAccountManagerRoute(value, aiVm) { nav.popBackStack() }
                                }
                            }
                            composable("widgets/{id}", arguments = listOf(navArgument("id") { type = NavType.IntType })) { back ->
                                val widgetNow = schoolClock()
                                WidgetManagerScreen(
                                    data = value,
                                    now = widgetNow,
                                    vm = vm,
                                    initialId = back.arguments?.getInt("id") ?: 0,
                                    openAiCustomizer = { nav.navigate("widgets-ai") },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("widgets-ai") {
                                val designerOpenedAt = remember(today) { ZonedDateTime.now() }
                                AiWidgetCustomizerScreen(
                                    data = value,
                                    now = designerOpenedAt,
                                    vm = vm,
                                    aiVm = aiVm,
                                    openBetaAccess = { nav.navigate("subscriptions") },
                                    back = { nav.popBackStack() }
                                )
                            }
                            composable("subjects") {
                                val protectedSubjects = remember(meshReadOnly, value, officialHomeworkIds) {
                                    value.managedSubjectIds + if (meshReadOnly) (
                                        value.lessons.map { it.subjectId } + value.grades.map { it.subjectId } +
                                            value.homework.filter { it.id in officialHomeworkIds }.map { it.subjectId }
                                        ).toSet() else emptySet()
                                }
                                SubjectsScreen(value, vm, protectedSubjects) { nav.popBackStack() }
                            }
                            composable("lesson/{id}/{date}?task={task}", arguments = listOf(
                                navArgument("date") { type = NavType.LongType }, navArgument("task") { defaultValue = "" }
                            )) { back ->
                                val day = back.arguments?.getLong("date")?.dateOrNull() ?: today
                                val id = back.arguments?.getString("id").orEmpty()
                                val profile = meshProfile
                                if (meshReadOnly && profile != null) SchoolTheme(value.config, applySystemBars = false) {
                                    val profileId = profile.id
                                    val lessonClassifications = digitalVm?.classifications?.collectAsStateWithLifecycle()?.value.orEmpty()
                                    val lessonSessions = digitalVm?.sessions?.collectAsStateWithLifecycle()?.value.orEmpty()
                                    LaunchedEffect(owner, digitalVm) {
                                        digitalVm?.ensureSessionsLoaded(owner)
                                    }
                                    val lessonScheduleItemId = remember(id, meshSchedule.journalLinks, value.journalLinks) {
                                        app.schoolflow.workbook.WorkbookLimits.resolveLessonScheduleItemId(
                                            localLessonId = id,
                                            journalLinks = meshSchedule.journalLinks + value.journalLinks
                                        )
                                    }
                                    LaunchedEffect(workbookVm, owner, profile.id, id, lessonScheduleItemId) {
                                        workbookVm?.bindLesson(owner, profile, lessonScheduleItemId, localLessonId = id)
                                    }
                                    val wbState = workbookVm?.lessonState?.collectAsStateWithLifecycle()?.value
                                    val activeLessonItemId = wbState?.lessonScheduleItemId ?: lessonScheduleItemId
                                    key(owner, profileId) {
                                        MeshLessonScreen(
                                            data = meshSchedule,
                                            id = id,
                                            date = day,
                                            homework = meshHomework,
                                            materials = meshMaterials,
                                            initialTaskId = back.arguments?.getString("task")?.takeIf { it.isNotBlank() },
                                            homeworkLoaded = day.toEpochDay() in homeworkDays,
                                            attendance = meshAttendance,
                                            classifications = lessonClassifications,
                                            sessions = lessonSessions,
                                            onClassifyMaterials = { list, force -> digitalVm?.classifyMaterials(owner, list, force) },
                                            onOpenCdz = digitalVm?.let { dvm ->
                                                { task, mat, selectedMode, delaySec ->
                                                    val targetHw = task ?: meshHomework.firstOrNull { it.id == mat.homeworkId }
                                                    if (targetHw != null) {
                                                        val targetId = app.schoolflow.digital.DigitalAssignmentMapper.assignmentIdFor(targetHw.id, mat)
                                                        val existing = lessonSessions[targetId]
                                                        val hasUnfinished = existing?.hasUnfinishedSession(targetHw.isCompleted) == true
                                                        dvm.openAssignment(
                                                            ownerKey = owner,
                                                            task = targetHw,
                                                            data = value,
                                                            materials = meshMaterials,
                                                            mode = if (hasUnfinished) existing.progress.mode else selectedMode,
                                                            targetAssignmentId = targetId,
                                                            delayedSubmitDurationSeconds = if (!hasUnfinished && selectedMode == app.schoolflow.digital.DigitalExecutionMode.AI_FULL_REVIEW) delaySec else null,
                                                            preserveExistingMode = hasUnfinished
                                                        )
                                                        nav.navigate("digital-assignment") { launchSingleTop = true }
                                                    }
                                                }
                                            },
                                            fetchTopic = { retry -> aiVm.loadMeshLessonTopic(profileId, id, day, retry) },
                                            loadAttachment = aiVm::loadHomeworkAttachment,
                                            openGrade = { openGrade(it, profileId) },
                                            onToggleDone = { task, done -> vm.toggleHomeworkDone(task.id, done) },
                                            workbookState = wbState,
                                            workbookOwnerKey = owner,
                                            workbookAccount = profile,
                                            onWorkbookAddFiles = if (workbookVm != null && activeLessonItemId != null) {
                                                { uris -> workbookVm.addFiles(owner, profile, activeLessonItemId, uris) }
                                            } else null,
                                            onWorkbookRemoveFile = if (workbookVm != null && activeLessonItemId != null) {
                                                { localId -> workbookVm.removeDraftFile(owner, profile, activeLessonItemId, localId) }
                                            } else null,
                                            onWorkbookSetVariant = if (workbookVm != null && activeLessonItemId != null) {
                                                { v -> workbookVm.setVariant(owner, profile, activeLessonItemId, v) }
                                            } else null,
                                            onWorkbookSubmit = if (workbookVm != null && activeLessonItemId != null) {
                                                { workbookVm.submitDraft(owner, profile, activeLessonItemId) }
                                            } else null,
                                            onWorkbookDownloadFile = if (workbookVm != null) {
                                                { file -> workbookVm.downloadFile(profile, file) }
                                            } else null,
                                            onWorkbookClearMessage = workbookVm?.let { { it.clearMessage() } },
                                            onWorkbookRetryLoad = workbookVm?.let {
                                                { it.retryLesson(owner, profile, activeLessonItemId, localLessonId = id) }
                                            }
                                        ) { nav.popBackStack() }
                                    }
                                } else LessonDetail(value, id, day,
                                    back = { nav.popBackStack() }, task = { homeworkForm = it },
                                    openGrade = { openGrade(it) })
                            }
                        }
                        Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = dockSpace)) {
                            Box(Modifier.onSizeChanged { size -> connectionBannerHeight = with(bannerDensity) { size.height.toDp() } }) {
                                MeshConnectionBanner(connectionNotice, animations, aiVm::dismissConnectionNotice)
                            }
                        }
                        if (selected != null) {
                            if (selected != Tab.GRADES) {
                                UniformAiTriggerButton(
                                    modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding()
                                        .padding(end = FlowSpace.gutter, bottom = dockSpace + connectionBannerSpace + FlowSpace.compact),
                                    onClick = { nav.navigate("ai-chat") }
                                )
                            }
                            CompositionLocalProvider(LocalFlow provides c) {
                                BottomNavigation(
                                    tab = selected,
                                    go = go,
                                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
                                    onHeight = { dockHeight = it }
                                )
                            }
                        }
                        SnackbarHost(events, Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                            .padding(start = FlowSpace.gutter, end = FlowSpace.gutter, bottom = dockSpace + connectionBannerSpace + FlowSpace.small)) { notice ->
                            Snackbar(notice, shape = FlowShape.control, containerColor = c.raised,
                                contentColor = c.text, actionColor = c.accent)
                        }
                    }
                    homeworkForm?.takeUnless { meshReadOnly || it.editing?.id in officialHomeworkIds }?.let { request ->
                        HomeworkEditor(value, today, request, vm) { homeworkForm = null }
                    }
                    val expiredState = diaryRootState.authFlowState as? DiaryAuthFlowState.SessionExpired
                    if (expiredState != null && !showExpiredReAuthMesh && route != "school-accounts") {
                        DiarySessionExpiredSheet(
                            state = expiredState,
                            onReAuth = {
                                aiVm.resetDiaryAuthFlowState()
                                showExpiredReAuthMesh = true
                            },
                            onOpenAccounts = {
                                aiVm.resetDiaryAuthFlowState()
                                nav.navigate("school-accounts") { launchSingleTop = true }
                            },
                            dismiss = { aiVm.resetDiaryAuthFlowState() }
                        )
                    }
                    if (showExpiredReAuthMesh) {
                        MeshAuthSheet(
                            aiVm = aiVm,
                            autoStartBrowser = true,
                            onAuthenticated = {
                                val pending = pendingCdzLogin
                                pendingCdzLogin = null
                                showExpiredReAuthMesh = false
                                aiVm.resetDiaryAuthFlowState()
                                if (pending != null && route == "digital-assignment" && digitalVm != null) {
                                    val current = digitalVm.uiState.value
                                    if (current.ownerKey == owner && current.assignment?.id == pending && current.needsMeshLogin) {
                                        digitalVm.retryLiveMetadata()
                                    }
                                }
                            },
                            dismiss = {
                                pendingCdzLogin = null
                                showExpiredReAuthMesh = false
                                aiVm.resetDiaryAuthFlowState()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UniformAiTriggerButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val shape = FlowShape.card
    Box(
        modifier = modifier
            .size(FlowSpace.touch)
            .pressScale(interactionSource, pressedScale = 0.92f)
            .clip(shape)
            .background(c.selectedSurface)
            .border(0.75.dp, c.fieldOutline, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button
            ) {
                haptics.tap()
                onClick()
            }
            .testTag("uniform_ai_trigger")
            .semantics { contentDescription = "Открыть SchoolFlow AI 1.0" },
        contentAlignment = Alignment.Center
    ) {
        FlowIcon(Glyph.BRAND_AUTO, c.text, Modifier.size(20.dp))
    }
}

@Composable
private fun BottomNavigation(
    tab: Tab,
    go: (Tab) -> Unit,
    modifier: Modifier,
    onHeight: (Dp) -> Unit
) {
    val colors = LocalFlow.current
    val density = LocalDensity.current
    val animations = LocalSchoolConfig.current.animations
    val haptics = LocalHaptics.current
    Column(
        modifier.fillMaxWidth().background(colors.background)
            .onSizeChanged { size -> onHeight(with(density) { size.height.toDp() }) },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        FlowDivider()
        BoxWithConstraints(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
            val labels = Tab.entries.map { stringResource(it.label) }
            val compactLabels = Tab.entries.map { sessionText(it.shortLabel) }
            val style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp)
            val measurer = rememberTextMeasurer()
            val labelWidth = with(density) { (maxWidth / Tab.entries.size - 2.dp).roundToPx() }
            val (useCompact, showLabels) = remember(labels, compactLabels, style, labelWidth) {
                val compact = labels.any { measurer.measure(it, style, maxLines = 1).size.width > labelWidth }
                val shown = if (compact) compactLabels else labels
                val visible = shown.all { measurer.measure(it, style, maxLines = 1).size.width <= labelWidth }
                compact to visible
            }
            val shownLabels = if (useCompact) compactLabels else labels

            val cellWidth = maxWidth / Tab.entries.size
            val indicatorX by animateDpAsState(
                cellWidth * tab.ordinal,
                FlowMotion.control(animations),
                label = "navigation position"
            )
            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(indicatorX.roundToPx(), 0) }.width(cellWidth), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.width(24.dp).height(2.dp).background(colors.text, CircleShape))
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                Tab.entries.forEachIndexed { index, item ->
                    val tint by animateColorAsState(
                        if (item == tab) colors.text else colors.tertiary,
                        FlowMotion.control(animations), label = "navigation tint"
                    )
                    val needsLabel = useCompact || !showLabels
                    val accessibility = if (needsLabel) Modifier.semantics { contentDescription = labels[index] } else Modifier
                    val interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    Column(
                        Modifier.weight(1f).heightIn(min = FlowSpace.row)
                            .pressScale(interactionSource, pressedScale = 0.92f)
                            .selectable(
                                selected = item == tab,
                                interactionSource = interactionSource,
                                indication = null,
                                role = Role.Tab
                            ) {
                                if (item != tab) haptics.navTab() else haptics.select()
                                go(item)
                            }
                            .then(accessibility)
                            .testTag("nav_tab_${item.path}")
                            .padding(horizontal = 1.dp, vertical = FlowSpace.small),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)
                    ) {
                        Box(contentAlignment = Alignment.TopEnd) {
                            FlowIcon(item.icon, tint, Modifier.size(22.dp))
                        }
                        if (showLabels) Text(
                            shownLabels[index], if (needsLabel) Modifier.clearAndSetSemantics { } else Modifier,
                            style = style, color = tint, textAlign = TextAlign.Center,
                            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun schoolDay(): LocalDate {
    val appContext = LocalContext.current.applicationContext
    val life = LocalLifecycleOwner.current.lifecycle
    return produceState(LocalDate.now(), life) {
        life.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { value = LocalDate.now() }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }
            val registered = runCatching {
                ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                true
            }.getOrDefault(false)
            try {
                while (true) {
                    val now = ZonedDateTime.now()
                    value = now.toLocalDate()
                    val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
                    delay(java.time.Duration.between(now, nextMidnight).toMillis().coerceAtLeast(1_000L))
                }
            } finally {
                if (registered) runCatching { appContext.unregisterReceiver(receiver) }
            }
        }
    }.value
}

@Composable
fun schoolClock(seconds: Boolean = false): ZonedDateTime {
    val appContext = LocalContext.current.applicationContext
    val life = LocalLifecycleOwner.current.lifecycle
    return produceState(ZonedDateTime.now(), seconds, life) {
        life.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val clock = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { value = ZonedDateTime.now() }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }
            val registered = runCatching {
                ContextCompat.registerReceiver(appContext, clock, filter, ContextCompat.RECEIVER_EXPORTED)
                true
            }.getOrDefault(false)
            try {
                while (true) {
                    val now = ZonedDateTime.now()
                    value = now
                    val unit = if (seconds) ChronoUnit.SECONDS else ChronoUnit.MINUTES
                    delay(java.time.Duration.between(now, now.truncatedTo(unit).plus(1, unit)).toMillis().coerceAtLeast(10))
                }
            } finally {
                if (registered) runCatching { appContext.unregisterReceiver(clock) }
            }
        }
    }.value
}
