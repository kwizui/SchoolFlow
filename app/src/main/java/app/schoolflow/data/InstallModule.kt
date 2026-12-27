package app.schoolflow.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import app.schoolflow.ai.BuildConfigGeminiKeySource
import app.schoolflow.ai.GeminiApiKeySource
import app.schoolflow.auth.SecureTokenStore
import app.schoolflow.dev.EditionRuntime
import app.schoolflow.auth.SessionTokenStorage
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.SecureDiaryTokenStore
import app.schoolflow.domain.ScheduleDraft
import app.schoolflow.widget.StyledWidgetRenderer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object InstallModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): SchoolDatabase =
        Room.databaseBuilder(context, SchoolDatabase::class.java, "schoolflow.db")
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()

    @Provides
    @Singleton
    fun geminiKeySource(impl: BuildConfigGeminiKeySource): GeminiApiKeySource = impl

    @Provides
    @Singleton
    fun sessionTokenStorage(impl: SecureTokenStore): SessionTokenStorage = impl

    @Provides
    @Singleton
    fun diaryTokenStorage(impl: SecureDiaryTokenStore): DiaryTokenStorage = impl

    /**
     * Single shared OkHttpClient (shared ConnectionPool + Dispatcher thread pool).
     * Callers customize per-endpoint timeouts via [OkHttpClient.newBuilder], which reuses
     * the underlying pools without spawning extra threads or sockets.
     */
    @Provides
    @Singleton
    fun sharedHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 3, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .apply { EditionRuntime.extraNetworkInterceptors().forEach { addInterceptor(it) } }
        .build()

    /**
     * Single application-scoped [StyledWidgetRenderer] shared across AppWidget background updates
     * and in-app previews so bitmap LRU caches are never duplicated per screen or Activity.
     */
    @Provides
    @Singleton
    fun styledWidgetRenderer(@ApplicationContext context: Context): StyledWidgetRenderer =
        StyledWidgetRenderer(context)
}

private val Context.sessionPreferences by preferencesDataStore(
    "interface_preferences", corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

@Singleton
class InterfacePreferences @Inject constructor(@ApplicationContext context: Context) {
    private val store = context.sessionPreferences
    private val welcome = booleanPreferencesKey("schedule_welcome_dismissed")
    private val legacyOnboarding = booleanPreferencesKey("onboarding_finished")
    private val draftKey = stringPreferencesKey("schedule_setup_draft_v1")

    internal suspend fun readSetup(): SetupSession = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map { preferences ->
        SetupSession(welcomeDismissed = preferences[welcome] ?: preferences[legacyOnboarding] ?: false,
            draft = preferences[draftKey]?.let { runCatching { Json.decodeFromString<ScheduleDraft>(it) }.getOrNull() })
    }.first()

    internal suspend fun writeSetup(state: SetupSession) {
        store.edit { preferences ->
            preferences[welcome] = state.welcomeDismissed
            val draft = state.draft
            if (draft == null) preferences.remove(draftKey)
            else preferences[draftKey] = Json.encodeToString(draft)
        }
    }
}

internal data class SetupSession(val welcomeDismissed: Boolean = false, val draft: ScheduleDraft? = null)

@Singleton
class ReminderDeliveryState @Inject constructor(@ApplicationContext context: Context) {
    private val store = context.sessionPreferences
    private val scheduled = androidx.datastore.preferences.core.longPreferencesKey("next_reminder_at")

    suspend fun scheduledAt(): Long? = store.data.first()[scheduled]

    suspend fun update(next: Long?) {
        store.edit { preferences ->
            if (next == null) preferences.remove(scheduled)
            else preferences[scheduled] = next
        }
    }
}
