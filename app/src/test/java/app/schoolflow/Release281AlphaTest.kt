package app.schoolflow

import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.diary.AttendanceStatus
import app.schoolflow.meals.MealsErrorKind
import app.schoolflow.meals.SchoolVisitRecord
import app.schoolflow.rating.ClassRatingRow
import app.schoolflow.rating.RankTrend
import app.schoolflow.ui.Tab
import app.schoolflow.ui.buildSchoolAttendanceSummary
import app.schoolflow.ui.selectCompactRatingNeighbors
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate

class Release281AlphaTest {

    private fun projectRoot(): File =
        if (File("app/src/main/AndroidManifest.xml").isFile) File(".") else File("..")

    @Test
    fun versionIs281AlphaBuild92() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun communicationPackagesDependenciesAndPermissionsAreRemoved() {
        val root = projectRoot()
        assertFalse(File(root, "app/src/main/java/app/schoolflow/calls").exists())
        assertFalse(File(root, "app/src/main/java/app/schoolflow/social").exists())
        assertFalse(File(root, "app/src/main/java/app/schoolflow/ui/ConnectScreen.kt").exists())
        assertFalse(File(root, "app/src/main/java/app/schoolflow/ui/ChatScreen.kt").exists())
        assertFalse(File(root, "app/src/main/java/app/schoolflow/ui/FriendAcademicScreens.kt").exists())

        val manifest = File(root, "app/src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        listOf(
            "RECORD_AUDIO",
            "MODIFY_AUDIO_SETTINGS",
            "FOREGROUND_SERVICE_MICROPHONE",
            "USE_FULL_SCREEN_INTENT",
            "BLUETOOTH_CONNECT",
            "CallActivity",
            "CallForegroundService",
            "CallPushService"
        ).forEach { token ->
            assertFalse("Manifest must not retain $token", manifest.contains(token))
        }

        val gradle = File(root, "app/build.gradle.kts").readText(Charsets.UTF_8)
        assertFalse(gradle.contains("libs.webrtc"))
        assertFalse(gradle.contains("libs.firebase.messaging"))
        assertFalse(gradle.contains("FCM_APP_ID"))

        assertEquals(
            listOf(Tab.SCHEDULE, Tab.GRADES, Tab.TASKS, Tab.SCHOOL, Tab.SETTINGS),
            Tab.entries
        )
    }

    @Test
    fun attendanceSummaryHandlesSchoolDayStillInsideWeekendHolidayErrorAndPlannedAbsences() {
        val wed = LocalDate.of(2026, 12, 23)
        val sun = LocalDate.of(2026, 12, 27)
        val visits = listOf(
            SchoolVisitRecord(dateIso = wed.toString(), timeIn = "08:15", timeOut = "14:40"),
            SchoolVisitRecord(dateIso = wed.toString(), timeIn = "08:05", timeOut = "12:00")
        )
        val planned = listOf(
            AttendanceRecordEntity(
                accountId = "a1", externalId = "p1", epochDay = wed.toEpochDay(),
                status = AttendanceStatus.PLANNED.name, isPlanned = true
            ),
            AttendanceRecordEntity(
                accountId = "a1", externalId = "p2", epochDay = wed.plusDays(1).toEpochDay(),
                status = AttendanceStatus.PLANNED.name, isPlanned = true
            ),
            AttendanceRecordEntity(
                accountId = "a1", externalId = "old", epochDay = wed.minusDays(2).toEpochDay(),
                status = AttendanceStatus.PLANNED.name, isPlanned = true
            )
        )

        val normal = buildSchoolAttendanceSummary(
            today = wed, holidayEpochDays = emptySet(), visits = visits,
            isCurrentlyInSchool = false, attendanceRecords = planned,
            hasAttendanceSync = true, loading = false, errorKind = MealsErrorKind.NONE
        )
        assertEquals("08:05", normal.timeIn)
        assertEquals("14:40", normal.timeOut)
        assertEquals("2", normal.plannedAbsencesText)
        assertNull(normal.statusLabel)

        val inside = buildSchoolAttendanceSummary(
            today = wed, holidayEpochDays = emptySet(),
            visits = listOf(SchoolVisitRecord(dateIso = wed.toString(), timeIn = "08:10", timeOut = "В школе")),
            isCurrentlyInSchool = true, attendanceRecords = emptyList(),
            hasAttendanceSync = true, loading = false, errorKind = MealsErrorKind.NONE
        )
        assertEquals("08:10", inside.timeIn)
        assertEquals("В школе", inside.timeOut)
        assertTrue(inside.statusIsPositive)
        assertEquals("0", inside.plannedAbsencesText)

        val weekend = buildSchoolAttendanceSummary(
            today = sun, holidayEpochDays = emptySet(), visits = emptyList(),
            isCurrentlyInSchool = false, attendanceRecords = emptyList(),
            hasAttendanceSync = false, loading = false, errorKind = MealsErrorKind.NONE
        )
        assertEquals("—", weekend.timeIn)
        assertEquals("—", weekend.timeOut)
        assertEquals("—", weekend.plannedAbsencesText)
        assertEquals("Выходной", weekend.statusLabel)

        val holiday = buildSchoolAttendanceSummary(
            today = wed, holidayEpochDays = setOf(wed.toEpochDay()), visits = emptyList(),
            isCurrentlyInSchool = false, attendanceRecords = emptyList(),
            hasAttendanceSync = true, loading = false, errorKind = MealsErrorKind.NONE
        )
        assertEquals("Каникулы", holiday.statusLabel)

        val error = buildSchoolAttendanceSummary(
            today = wed, holidayEpochDays = emptySet(), visits = emptyList(),
            isCurrentlyInSchool = null, attendanceRecords = emptyList(),
            hasAttendanceSync = false, loading = false, errorKind = MealsErrorKind.NETWORK_ERROR
        )
        assertTrue(error.statusIsError)
        assertTrue(error.canRetry)
    }

    @Test
    fun compactRatingNeighborsHandleMiddleFirstLastTiesAndMissing() {
        fun row(rank: Int, avg: Double, me: Boolean = false, count: Int = 1) = ClassRatingRow(
            key = "r-$rank-$me",
            rankPlace = rank,
            averageMark = avg,
            studentCount = count,
            containsMe = me,
            trend = RankTrend.STABLE,
            barFraction = 0.8f,
            title = if (me) "Вы" else "$count уч."
        )

        assertTrue(selectCompactRatingNeighbors(emptyList()).isEmpty())
        assertTrue(selectCompactRatingNeighbors(listOf(row(1, 5.0), row(2, 4.8))).isEmpty())

        val five = listOf(row(1, 5.0), row(2, 4.9), row(3, 4.7, me = true, count = 2), row(4, 4.5), row(5, 4.2))
        assertEquals(listOf(2, 3, 4), selectCompactRatingNeighbors(five).map { it.rankPlace })
        assertEquals(2, selectCompactRatingNeighbors(five)[1].studentCount)

        val first = listOf(row(1, 5.0, me = true), row(2, 4.9), row(3, 4.7), row(4, 4.5))
        assertEquals(listOf(1, 2, 3), selectCompactRatingNeighbors(first).map { it.rankPlace })

        val last = listOf(row(1, 5.0), row(2, 4.9), row(3, 4.7), row(4, 4.5, me = true))
        assertEquals(listOf(2, 3, 4), selectCompactRatingNeighbors(last).map { it.rankPlace })

        val small = listOf(row(1, 5.0, me = true), row(2, 4.8))
        assertEquals(listOf(1, 2), selectCompactRatingNeighbors(small).map { it.rankPlace })
    }

    @Test
    fun schoolHubHasNoMealsBalanceOrExpensesCard() {
        val root = projectRoot()
        val hubKt = File(root, "app/src/main/java/app/schoolflow/ui/SchoolHubScreen.kt").readText(Charsets.UTF_8)
        assertFalse(hubKt.contains("Буфет"))
        assertFalse(hubKt.contains("Баланс"))
        assertFalse(hubKt.contains("balanceRub"))
        assertFalse(hubKt.contains("Расходы"))
    }
}
