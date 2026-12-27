package app.schoolflow.rating

import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * Class rating models adapted conceptually from MESH Expressive
 * (MIT License, Copyright (c) 2026 ametistik1337).
 *
 * Privacy invariants:
 * - Raw classmate `personId` GUIDs are NEVER stored in persisted snapshots, disk caches, logs,
 *   or SchoolFlow backend payloads.
 * - MЭШ-side name resolution runs strictly locally on-device using the caller's own authorized
 *   МЭШ session; resolved entries are cached on-device only under hashed `anon:<hex>` slot IDs.
 * - SchoolFlow's voluntary opt-in server rating never receives classmate data.
 */
@Serializable
enum class RatingPeriodMode(val wireKey: String, val title: String) {
    YEAR("year", "Год"),
    MONTH("month", "30 дней")
}

@Serializable
enum class IdentitySource(val label: String) {
    SELF("Вы"),
    HIDDEN("Скрыт"),
    GAMIFICATION_PROFILE("МЭШ"),
    PERSON_DATA("МЭШ"),
    ROSTER_EXACT_MATCH("МЭШ"),
    ROSTER_PARTIAL_MATCH("Совпадение"),
    UNIQUE_REMAINING("Исключение 1:1"),
    OPT_IN("SchoolFlow"),
    UNRESOLVED("")
}

@Serializable
data class ClassRatingHiddenState(
    val enabled: Boolean = false,
    val canHide: Boolean = false,
    val tier: String = "FREE",
    val updatedAtMs: Long = 0L
)

@Serializable
enum class IdentityConfidence {
    CONFIRMED,
    HIGH,
    INFERRED,
    UNKNOWN
}

@Serializable
data class ResolvedClassmateIdentity(
    val anonymousSlotId: String,
    val displayName: String,
    val firstName: String = "",
    val lastName: String = "",
    val source: IdentitySource = IdentitySource.UNRESOLVED,
    val confidence: IdentityConfidence = IdentityConfidence.UNKNOWN,
    val resolvedAtMs: Long = 0L,
    val imageId: Int? = null
)

data class ClassRosterEntry(
    val profileId: Long = 0L,
    val gamificationId: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val isBirthdayToday: Boolean = false
)

@Serializable
data class NamedRatingStats(
    val totalSlots: Int = 0,
    val resolvedCount: Int = 0,
    val confirmedCount: Int = 0,
    val inferredCount: Int = 0,
    val rosterCount: Int = 0,
    val gamificationAvailable: Boolean = true,
    val personDataAvailable: Boolean = true,
    val rateLimited: Boolean = false,
    val statusNote: String? = null
)

@Serializable
enum class RankTrend {
    UP,
    DOWN,
    STABLE;

    companion object {
        fun parse(raw: String?): RankTrend = when (raw?.trim()?.lowercase()) {
            "up", "grow", "increase", "rising" -> UP
            "down", "drop", "decrease", "falling" -> DOWN
            else -> STABLE
        }
    }
}

@Serializable
data class ClassRatingMember(
    val anonymousSlotId: String,
    val rankPlace: Int = 0,
    val averageMark: Double = 0.0,
    val trend: RankTrend = RankTrend.STABLE,
    val rankPlace30: Int = 0,
    val averageMark30: Double = 0.0,
    val trend30: RankTrend = RankTrend.STABLE,
    val isCurrentUser: Boolean = false,
    val displayName: String = "",
    val avatarUrl: String = "",
    val imageId: Int? = null
)

@Serializable
data class ClassRatingRow(
    val key: String,
    val rankPlace: Int,
    val averageMark: Double,
    val studentCount: Int,
    val containsMe: Boolean,
    val trend: RankTrend,
    val barFraction: Float,
    val title: String,
    val subtitle: String? = null,
    val avatarUrl: String = "",
    val isNamed: Boolean = false,
    val sourceBadge: String? = null,
    val isInferred: Boolean = false,
    val isHidden: Boolean = false,
    val isHiddenFromOthers: Boolean = false
)

@Serializable
data class ClassRatingSubjectOption(
    val externalSubjectId: Long,
    val name: String
)

@Serializable
data class ClassRatingSnapshot(
    val ownerKey: String,
    val accountId: String,
    val classScopeHash: String,
    val subjectKey: String = "all",
    val periodMode: RatingPeriodMode = RatingPeriodMode.YEAR,
    val members: List<ClassRatingMember> = emptyList(),
    val myRankPlace: Int = 0,
    val myAverageMark: Double = 0.0,
    val myTrend: RankTrend = RankTrend.STABLE,
    val totalInClass: Int = 0,
    val sourceLabel: String = "МЭШ",
    val fetchedAtMs: Long = 0L
)

@Serializable
data class OptInRatingEntry(
    val isCurrentUser: Boolean = false,
    val displayName: String = "",
    val avatarUrl: String = "",
    val rankPlace: Int = 0,
    val averageMark: Double = 0.0,
    val trend: RankTrend = RankTrend.STABLE,
    val updatedAtMs: Long = 0L
)

@Serializable
data class ClassRatingOptInState(
    val enabled: Boolean = false,
    val displayName: String = "",
    val avatarUrl: String = "",
    val updatedAtMs: Long = 0L
)

@Serializable
internal data class ClassRatingCachePayload(
    val snapshots: Map<String, ClassRatingSnapshot> = emptyMap(),
    val subjectsByAccount: Map<String, List<ClassRatingSubjectOption>> = emptyMap(),
    val classScopeByAccount: Map<String, String> = emptyMap(),
    val optInByOwner: Map<String, ClassRatingOptInState> = emptyMap(),
    val optInEntriesByKey: Map<String, List<OptInRatingEntry>> = emptyMap(),
    val resolvedIdentitiesByScope: Map<String, Map<String, ResolvedClassmateIdentity>> = emptyMap(),
    val hiddenSlotHashesByScope: Map<String, Set<String>> = emptyMap(),
    val developerRevealedSlotHashesByScope: Map<String, Set<String>> = emptyMap(),
    val myHiddenByOwner: Map<String, ClassRatingHiddenState> = emptyMap()
)

data class ClassRatingUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val offlineFallback: Boolean = false,
    val errorMessage: String? = null,
    val activeAccountId: String? = null,
    val canFetchMesh: Boolean = false,
    val isSignedIntoSkullFlow: Boolean = false,
    val periodMode: RatingPeriodMode = RatingPeriodMode.YEAR,
    val selectedSubjectId: Long? = null,
    val subjects: List<ClassRatingSubjectOption> = emptyList(),
    val snapshot: ClassRatingSnapshot? = null,
    val displayRows: List<ClassRatingRow> = emptyList(),
    val isAnonymousGrouped: Boolean = true,
    val namedRows: List<ClassRatingRow> = emptyList(),
    val namedResolving: Boolean = false,
    val namedStats: NamedRatingStats = NamedRatingStats(),
    val namedErrorMessage: String? = null,
    val optIn: ClassRatingOptInState = ClassRatingOptInState(),
    val optInEntries: List<OptInRatingEntry> = emptyList(),
    val optInOnlyEntries: List<OptInRatingEntry> = emptyList(),
    val optInBusy: Boolean = false,
    val optInMessage: String? = null,
    val hiddenState: ClassRatingHiddenState = ClassRatingHiddenState(),
    val hiddenBusy: Boolean = false,
    val hiddenMessage: String? = null,
    val myProfileName: String = "",
    val myAvatarUrl: String = ""
)

internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return buildString(digest.size * 2) {
        for (b in digest) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }
}

internal fun hashClassScope(providerId: String, classUnitId: Long): String =
    sha256Hex("${providerId.trim().lowercase()}|class|$classUnitId")

internal fun anonymousSlotHash(personGuid: String, fallbackIndex: Int): String =
    if (personGuid.isBlank()) "slot:$fallbackIndex"
    else "anon:" + sha256Hex("slot|" + personGuid.trim().lowercase()).take(12)

internal fun hiddenSlotHash(classScopeHash: String, personGuid: String): String =
    sha256Hex("sf-hide-slot|${classScopeHash.trim().lowercase()}|${personGuid.trim().lowercase()}")
