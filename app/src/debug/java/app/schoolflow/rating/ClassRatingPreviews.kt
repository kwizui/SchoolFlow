package app.schoolflow.rating

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.ui.SchoolTheme

private fun previewMembers(): List<ClassRatingMember> = listOf(
    ClassRatingMember("a1", rankPlace = 1, averageMark = 4.92, trend = RankTrend.UP, rankPlace30 = 1, averageMark30 = 4.95, trend30 = RankTrend.UP),
    ClassRatingMember("a2", rankPlace = 2, averageMark = 4.74, trend = RankTrend.STABLE, rankPlace30 = 2, averageMark30 = 4.70, trend30 = RankTrend.DOWN),
    ClassRatingMember("a3", rankPlace = 2, averageMark = 4.74, trend = RankTrend.STABLE, rankPlace30 = 2, averageMark30 = 4.70, trend30 = RankTrend.STABLE),
    ClassRatingMember("me", rankPlace = 3, averageMark = 4.62, trend = RankTrend.UP, rankPlace30 = 2, averageMark30 = 4.70, trend30 = RankTrend.UP, isCurrentUser = true, displayName = "Вы"),
    ClassRatingMember("a4", rankPlace = 4, averageMark = 4.30, trend = RankTrend.DOWN, rankPlace30 = 4, averageMark30 = 4.20, trend30 = RankTrend.DOWN)
)

@Preview(showBackground = true, backgroundColor = 0xFF000000, widthDp = 412, heightDp = 892)
@Composable
private fun ClassRatingAnonymousPreview() {
    val members = previewMembers()
    val (rows, grouped) = ClassRatingGrouper.buildDisplayRows(members, RatingPeriodMode.YEAR, fallbackMyRank = 3)
    SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
        ClassRatingScreen(
            state = ClassRatingUiState(
                canFetchMesh = true,
                isSignedIntoSkullFlow = true,
                subjects = listOf(
                    ClassRatingSubjectOption(1L, "Алгебра"),
                    ClassRatingSubjectOption(2L, "Физика"),
                    ClassRatingSubjectOption(3L, "Английский язык")
                ),
                snapshot = ClassRatingSnapshot(
                    ownerKey = "local",
                    accountId = "acc-1",
                    classScopeHash = "0".repeat(64),
                    members = members,
                    myRankPlace = 3,
                    myAverageMark = 4.62,
                    myTrend = RankTrend.UP,
                    totalInClass = members.size,
                    fetchedAtMs = System.currentTimeMillis() - 120_000L
                ),
                displayRows = rows,
                isAnonymousGrouped = grouped,
                optIn = ClassRatingOptInState(enabled = true, displayName = "Артём С."),
                optInEntries = listOf(
                    OptInRatingEntry(isCurrentUser = false, displayName = "Мария П.", rankPlace = 1, averageMark = 4.92, trend = RankTrend.UP),
                    OptInRatingEntry(isCurrentUser = true, displayName = "Артём С.", rankPlace = 3, averageMark = 4.62, trend = RankTrend.UP)
                )
            ),
            onSelectPeriod = {},
            onSelectSubject = {},
            onRefresh = {},
            onEnableOptIn = {},
            onDisableOptIn = {},
            onDismissOptInMessage = {},
            back = {}
        )
    }
}
