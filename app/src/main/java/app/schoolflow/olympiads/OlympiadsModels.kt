package app.schoolflow.olympiads

import kotlinx.serialization.Serializable

@Serializable
enum class OlympiadStatus(val label: String) {
    UPCOMING("Скоро"),
    REGISTERED("Участвую"),
    ACTIVE("Идёт"),
    COMPLETED("Завершена")
}

@Serializable
data class OlympiadStageResult(
    val name: String,
    val score: Double = 0.0,
    val maxScore: Double = 0.0
)

@Serializable
data class OlympiadAttachment(
    val id: Long,
    val name: String
)

@Serializable
data class OlympiadItem(
    val id: Long,
    val title: String,
    val description: String = "",
    val subjects: List<String> = emptyList(),
    val category: String = "",
    val level: String = "",
    val stageEvent: String = "",
    val startDate: String = "",
    val endDate: String = "",
    val registrationDeadline: String = "",
    val organization: String = "",
    val location: String = "",
    val status: OlympiadStatus = OlympiadStatus.COMPLETED,
    val resultText: String = "",
    val rewardName: String = "",
    val statusReward: String = "",
    val isVerified: Boolean = false,
    val score: Double? = null,
    val maxScore: Double? = null,
    val stages: List<OlympiadStageResult> = emptyList(),
    val files: List<OlympiadAttachment> = emptyList(),
    val officialUrl: String? = null
)

@Serializable
data class OlympiadsSnapshot(
    val ownerKey: String,
    val accountId: String,
    val items: List<OlympiadItem> = emptyList(),
    val fetchedAtMs: Long = 0L
)

@Serializable
internal data class OlympiadsCacheStore(
    val snapshotsByKey: Map<String, OlympiadsSnapshot> = emptyMap()
)

enum class OlympiadsFilter(val title: String) {
    ALL("Все"),
    ACTIVE("Актуальные"),
    COMPLETED("Завершённые")
}

data class OlympiadsUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val offlineFallback: Boolean = false,
    val canLoad: Boolean = false,
    val snapshot: OlympiadsSnapshot? = null,
    val filter: OlympiadsFilter = OlympiadsFilter.ALL,
    val selectedItem: OlympiadItem? = null,
    val errorMessage: String? = null
)
