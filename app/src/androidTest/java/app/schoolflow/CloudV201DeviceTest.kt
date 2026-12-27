package app.schoolflow

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.auth.CloudApiResult
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.styledSubject
import app.schoolflow.sync.MigrationPromptMode
import app.schoolflow.sync.MigrationResolutionChoice
import app.schoolflow.sync.SyncPhase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class CloudV201DeviceTest {
    @Test
    fun firstSignInWithLiveServer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val role = args.getString("syncRole")
        val url = args.getString("syncServer")
        val username = args.getString("syncUsername")
        val password = args.getString("syncPassword")
        assumeTrue(BuildConfig.IS_DEVELOPER_EDITION && role != null && url != null && username != null && password != null)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SchoolApp
        val engine = app.syncEngine

        when (role) {
            "stage" -> {
                engine.withSyncPausedForAccountChange { app.sessionManager.changeServerSession(checkNotNull(url)) }
                assertTrue(app.repository.snapshot().subjects.isEmpty())
                val math = styledSubject("Алгебра").copy(id = "sync201-algebra")
                app.repository.edit { data ->
                    data.copy(
                        subjects = listOf(math),
                        lessons = listOf(
                            LessonEntity("sync201-lesson", math.id, 1, 1, "314",
                                startMinute = 480, endMinute = 525, breakStartMinute = 525, breakEndMinute = 535),
                            LessonEntity("sync201-next", math.id, 1, 2, "314", startMinute = 535, endMinute = 580)
                        ),
                        grades = listOf(GradeEntity("sync201-grade", math.id, 5, 1.0, "answer", LocalDate.of(2026, 12, 14).toEpochDay(),
                            lessonId = "sync201-lesson"))
                    )
                }
                checkSuccess(app.sessionManager.registerSkullFlowAccount(
                    checkNotNull(username), checkNotNull(password), password, "Тест синхронизации"
                ))
                checkSuccess(engine.syncNow())
                assertEquals(MigrationPromptMode.UPLOAD_LOCAL_TO_EMPTY_CLOUD, engine.status.value.migrationPrompt?.mode)
                assertEquals(0L, engine.status.value.lastSyncedAtMs)
                assertEquals("empty_cloud", (engine.resolveMigration(MigrationResolutionChoice.USE_CLOUD) as CloudApiResult.Error).code)
                assertEquals("sync201-grade", app.repository.snapshot().grades.single().id)
                val interrupted = engine.resolveMigration(MigrationResolutionChoice.UPLOAD_LOCAL)
                assertTrue(interrupted is CloudApiResult.Error)
                assertEquals(SyncPhase.OFFLINE, engine.status.value.phase)
                assertTrue(engine.status.value.pendingCount >= 3)
                assertEquals(0L, engine.status.value.lastSyncedAtMs)
            }
            "crash" -> {
                engine.syncNow()
                error("This step must be interrupted while the server is withholding the acknowledgement")
            }
            "resume" -> {
                withTimeout(35_000) { engine.status.first { status -> status.phase == SyncPhase.SYNCED } }
                assertEquals(0, engine.status.value.pendingCount)
                checkSuccess(engine.syncNow(manual = true))
                assertEquals(2, checkSuccess(engine.cloudCounts())["lessons"])
                assertEquals(1, checkSuccess(engine.cloudCounts())["grades"])
                verifyData(app)
            }
            "restore" -> {
                engine.withSyncPausedForAccountChange { app.sessionManager.changeServerSession(checkNotNull(url)) }
                assertTrue(app.repository.snapshot().subjects.isEmpty())
                val login = checkSuccess(app.sessionManager.signInWithSkullFlowPassword(checkNotNull(username), checkNotNull(password)))
                assertFalse(login.isNewAccount)
                assertTrue(login.hasCloudData)
                checkSuccess(engine.syncNow())
                assertNull(engine.status.value.migrationPrompt)
                assertEquals(SyncPhase.SYNCED, engine.status.value.phase)
                verifyData(app)
                checkSuccess(engine.syncNow(manual = true))
                verifyData(app)
            }
            else -> error("Unknown test role")
        }
    }

    private suspend fun verifyData(app: SchoolApp) {
        val data = app.repository.snapshot()
        assertEquals("sync201-algebra", data.subjects.single().id)
        assertEquals(setOf("sync201-lesson", "sync201-next"), data.lessons.map { it.id }.toSet())
        assertEquals(535, data.lessons.first { it.id == "sync201-lesson" }.breakEndMinute)
        assertEquals("sync201-grade", data.grades.single().id)
        assertEquals("sync201-lesson", data.grades.single().lessonId)
        assertEquals(5, data.grades.single().value)
    }

    private fun <T> checkSuccess(result: CloudApiResult<T>): T {
        assertTrue((result as? CloudApiResult.Error)?.message, result is CloudApiResult.Success)
        return (result as CloudApiResult.Success).data
    }
}
