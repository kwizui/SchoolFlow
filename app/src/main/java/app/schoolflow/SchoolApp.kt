package app.schoolflow

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import app.schoolflow.ai.CloudBackendClient
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.auth.CloudSessionManager
import app.schoolflow.data.AttachmentStore
import app.schoolflow.data.SchoolRepository
import app.schoolflow.diary.DiarySyncCoordinator
import app.schoolflow.sync.CloudSyncEngine
import app.schoolflow.widget.BackgroundUpdates
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.WidgetConfigurationEngine
import dagger.Lazy
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class SchoolApp : Application() {
    @Inject lateinit var background: Lazy<BackgroundUpdates>
    @Inject internal lateinit var styledWidgetRenderer: Lazy<StyledWidgetRenderer>
    @Inject lateinit var repository: SchoolRepository
    @Inject lateinit var widgetEngine: WidgetConfigurationEngine
    @Inject lateinit var sessionManager: CloudSessionManager
    @Inject lateinit var cloudBackendClient: CloudBackendClient
    @Inject lateinit var syncEngine: CloudSyncEngine
    @Inject lateinit var diaryCoordinator: DiarySyncCoordinator
    @Inject lateinit var mealsRepository: Lazy<app.schoolflow.meals.MealsRepository>
    @Inject lateinit var olympiadsRepository: Lazy<app.schoolflow.olympiads.OlympiadsRepository>
    @Inject lateinit var workbookRepository: Lazy<app.schoolflow.workbook.WorkbookRepository>
    @Inject lateinit var classRatingRepository: Lazy<app.schoolflow.rating.ClassRatingRepository>
    @Inject lateinit var meshAuthorizedHttp: Lazy<app.schoolflow.diary.MeshAuthorizedHttp>
    @Inject lateinit var digitalAssignmentRepository: Lazy<app.schoolflow.digital.DigitalAssignmentRepository>
    @Inject lateinit var meshCdzSessionManager: Lazy<app.schoolflow.digital.MeshCdzSessionManager>
    @Inject lateinit var digitalAssignmentAiAssistant: Lazy<app.schoolflow.digital.DigitalAssignmentAiAssistant>

    private val appScopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        runCatching {
            android.util.Log.w("SchoolApp", "Isolated background failure: ${throwable.javaClass.simpleName}")
        }
    }
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appScopeExceptionHandler)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        SchoolCopy.resources = resources
        appScope.launch { runCatching { background.get().refresh(widgetsOnly = true, force = false) } }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        ) {
            val aggressive = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            if (::styledWidgetRenderer.isInitialized) styledWidgetRenderer.get().trimCaches(aggressive)
            if (::background.isInitialized) background.get().clearRendererCaches()
            AttachmentStore.trimThumbnailCache(aggressive)
            if (aggressive && ::diaryCoordinator.isInitialized) diaryCoordinator.trimCaches()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::styledWidgetRenderer.isInitialized) styledWidgetRenderer.get().clearCaches()
        if (::background.isInitialized) background.get().clearRendererCaches()
        AttachmentStore.clearThumbnailCache()
        if (::diaryCoordinator.isInitialized) diaryCoordinator.trimCaches()
    }

    override fun onCreate() {
        super.onCreate()
        app.schoolflow.diary.session.SessionDiagnostics.logcatEnabled = BuildConfig.DEBUG
        SchoolCopy.resources = resources
        repository.onDataChanged = { old, new -> syncEngine.enqueueSchoolDataDiff(old, new) }
        widgetEngine.onLibraryChanged = { old, new -> syncEngine.enqueueWidgetLibraryDiff(old, new) }
        cloudBackendClient.sessionTokenProvider = {
            (sessionManager.validAccessToken() as? CloudApiResult.Success)?.data
        }
        cloudBackendClient.forceRefreshTokenProvider = { rejected ->
            (sessionManager.validAccessToken(forceRefresh = true, rejectedToken = rejected) as? CloudApiResult.Success)?.data
        }
        diaryCoordinator.onAccountPersonalDataDeleted = { ownerKey, accountId ->
            runCatching { mealsRepository.get().clearForAccount(ownerKey, accountId) }
            runCatching { olympiadsRepository.get().clearForAccount(ownerKey, accountId) }
            runCatching { workbookRepository.get().clearForAccount(ownerKey, accountId) }
            runCatching { classRatingRepository.get().clearForAccount(ownerKey, accountId) }
            runCatching { meshAuthorizedHttp.get().clearAccountCache(accountId) }
            runCatching { meshCdzSessionManager.get().invalidate(ownerKey) }
            runCatching { digitalAssignmentRepository.get().clearOwner(ownerKey) }
            runCatching { digitalAssignmentAiAssistant.get().clearCacheForOwner(ownerKey) }
        }
        diaryCoordinator.onDiarySynced = {
            appScope.launch {
                runCatching {
                    if (sessionManager.currentTokens()?.hasTokens == true &&
                        syncEngine.status.value.phase != app.schoolflow.sync.SyncPhase.SYNCING
                    ) {
                        syncEngine.syncNow(manual = false)
                    }
                }
            }
        }
        appScope.launch {
            delay(4_000L)
            runCatching { AttachmentStore.cleanupStaleCameraCaptures(this@SchoolApp) }
            // Safely reclaim storage from any previously downloaded local LLM files removed in 2.2.0.
            runCatching {
                val legacyModelsDir = java.io.File(filesDir, "local_models")
                if (legacyModelsDir.exists()) legacyModelsDir.deleteRecursively()
            }
        }
        // Local-first startup: show cached Room data immediately, restore cloud session BEFORE diary
        // restore so currentOwnerKey never races during cold launch.
        appScope.launch {
            runCatching {
                syncEngine.refreshStatusFromLocal()
                sessionManager.restoreSessionOnLaunch()
                if (sessionManager.currentTokens()?.hasTokens == true) {
                    diaryCoordinator.adoptLocalAccountsForCurrentOwner()
                    syncEngine.syncNow(manual = false)
                }
            }
            runCatching {
                diaryCoordinator.restoreDiarySessionsOnLaunch(
                    minIntervalMs = app.schoolflow.sync.CacheFreshnessPolicy.PERIODIC_DIARY_TTL_MS,
                    notifyNew = true
                )
            }
        }
    }
}
