package app.schoolflow.olympiads

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.MeshAuthorizedHttp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authorized read-only client for verified МЭШ Portfolio / Olympiads endpoints:
 * - `api/portfolio/app/persons/{personId}/events/list?size=200`
 * - `api/portfolio/app/persons/{personId}/rewards/list?size=200`
 *
 * Strictly read-only: never registers the user automatically. Opens official `https://`
 * registration pages only when the user explicitly taps the button.
 */
@Singleton
class MeshOlympiadsClient @Inject constructor(
    private val http: MeshAuthorizedHttp
) {
    private fun enc(v: String): String = URLEncoder.encode(v, Charsets.UTF_8.name())

    suspend fun fetchOlympiads(
        ownerKey: String,
        account: DiaryAccountEntity,
        today: LocalDate = LocalDate.now()
    ): OlympiadsSnapshot {
        val ctx = http.resolveStudentContext(account)
        val guid = ctx.personGuid
        if (guid.isBlank()) {
            return OlympiadsSnapshot(ownerKey, account.id, emptyList(), System.currentTimeMillis())
        }
        val base = http.baseUrl()
        val profileHdr = ctx.profileId.toString().takeIf { ctx.profileId > 0L }

        val eventsResp = http.requestJson(
            account = account,
            url = "$base/api/portfolio/app/persons/${enc(guid)}/events/list?size=200",
            profileIdHeader = profileHdr,
            subsystem = ctx.subsystem,
            allowGateFallback = true
        )
        val rewardsResp = runCatching {
            http.requestJson(
                account = account,
                url = "$base/api/portfolio/app/persons/${enc(guid)}/rewards/list?size=200",
                profileIdHeader = profileHdr,
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        }.getOrNull()

        val items = parseOlympiads(
            eventsJson = eventsResp.element as? JsonObject,
            rewardsJson = rewardsResp?.element as? JsonObject,
            today = today
        )
        return OlympiadsSnapshot(
            ownerKey = ownerKey,
            accountId = account.id,
            items = items,
            fetchedAtMs = System.currentTimeMillis()
        )
    }

    internal fun parseOlympiads(
        eventsJson: JsonObject?,
        rewardsJson: JsonObject?,
        today: LocalDate
    ): List<OlympiadItem> {
        val events = (eventsJson?.get("data") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val rewards = (rewardsJson?.get("data") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val rewardsByEntity = rewards
            .filter { it.str("entityId").isNotBlank() }
            .associateBy { it.str("entityId") }
        val matchedRewardIds = mutableSetOf<Long>()
        val result = mutableListOf<OlympiadItem>()

        events.forEach { ev ->
            val id = ev.long("id") ?: return@forEach
            val name = ev.str("name")
            val typeCode = ev.int("typeCode") ?: 0
            val stages = (ev["olympiadResult"] as? JsonArray).orEmpty().mapNotNull { raw ->
                val so = raw as? JsonObject ?: return@mapNotNull null
                OlympiadStageResult(
                    name = so.str("nameContest").ifBlank { "Этап" },
                    score = so.dbl("contestScore") ?: 0.0,
                    maxScore = so.dbl("maxContestScore") ?: 0.0
                )
            }
            val isOlympiad = typeCode == 8 ||
                name.contains("олимпиад", ignoreCase = true) ||
                name.contains("всош", ignoreCase = true) ||
                name.contains("мош", ignoreCase = true) ||
                stages.isNotEmpty()
            if (!isOlympiad) return@forEach

            val reward = rewardsByEntity[id.toString()]
            reward?.long("id")?.let { matchedRewardIds += it }

            val startDate = ev.str("startDate").take(10)
            val endDate = ev.str("endDate").take(10)
            val regDeadline = ev.str("registrationEndDate").ifBlank { ev.str("registrationDeadline") }.take(10)
            val rawResText = ev.str("result")
            val resText = rawResText.toDoubleOrNull()?.let { d ->
                if (kotlin.math.abs(d - d.toLong()) < 0.005) d.toLong().toString() else rawResText
            } ?: rawResText
            val rawOrg = ev.str("organizators")
            val org = rawOrg.takeUnless { it.all(Char::isDigit) }.orEmpty()
            val rewardName = reward?.obj("rewardType")?.str("value").orEmpty().ifBlank { reward?.str("name").orEmpty() }
            val status = inferStatus(startDate, endDate, resText, rewardName, stages, today)
            val files = parseFiles(ev["fileReferences"] as? JsonArray) +
                parseFiles(reward?.get("fileReferences") as? JsonArray)
            val url = ev.str("url").ifBlank { ev.str("link") }
                .takeIf { it.startsWith("https://", ignoreCase = true) }

            val subjects = (ev["subjects"] as? JsonArray).orEmpty().mapNotNull { se ->
                (se as? JsonObject)?.str("value")?.takeIf { it.isNotBlank() }
            }.distinct()

            result += OlympiadItem(
                id = id,
                title = name.ifBlank { "Олимпиада" },
                description = ev.str("description"),
                subjects = subjects,
                category = ev.obj("category")?.str("value").orEmpty().ifBlank { "Олимпиада" },
                level = ev.obj("levelOlympiad")?.str("value").orEmpty()
                    .ifBlank { ev.obj("levelEvent")?.str("value").orEmpty() }
                    .ifBlank { reward?.obj("levelReward")?.str("value").orEmpty() },
                stageEvent = ev.str("stageEvent"),
                startDate = startDate,
                endDate = endDate,
                registrationDeadline = regDeadline,
                organization = org,
                location = ev.str("locationName").ifBlank { ev.str("location") },
                status = status,
                resultText = resText,
                rewardName = rewardName,
                statusReward = reward?.obj("statusReward")?.str("value").orEmpty(),
                isVerified = ev.obj("source")?.int("code") == 12 || reward?.obj("source")?.int("code") == 12,
                score = stages.lastOrNull()?.score,
                maxScore = stages.lastOrNull()?.maxScore?.takeIf { it > 0.0 } ?: ev.dbl("maxScore"),
                stages = stages,
                files = files.distinctBy { it.id },
                officialUrl = url
            )
        }

        // Also include standalone Olympiad rewards not matched to an event row.
        rewards.forEach { r ->
            val rid = r.long("id") ?: return@forEach
            if (rid in matchedRewardIds) return@forEach
            val name = r.str("name")
            val isOlympiad = name.contains("олимпиад", ignoreCase = true) ||
                name.contains("всош", ignoreCase = true) ||
                name.contains("мош", ignoreCase = true)
            if (!isOlympiad) return@forEach
            result += OlympiadItem(
                id = rid + 10_000_000L,
                title = name.ifBlank { "Олимпиада" },
                description = r.str("description"),
                category = r.obj("category")?.str("value").orEmpty().ifBlank { "Олимпиада" },
                level = r.obj("levelReward")?.str("value").orEmpty(),
                startDate = r.str("date").take(10),
                status = OlympiadStatus.COMPLETED,
                rewardName = r.obj("rewardType")?.str("value").orEmpty().ifBlank { name },
                statusReward = r.obj("statusReward")?.str("value").orEmpty(),
                isVerified = r.obj("source")?.int("code") == 12,
                files = parseFiles(r["fileReferences"] as? JsonArray),
                officialUrl = r.str("url").takeIf { it.startsWith("https://", ignoreCase = true) }
            )
        }

        return result.sortedWith(
            compareBy<OlympiadItem> { it.status == OlympiadStatus.COMPLETED }
                .thenByDescending { it.startDate }
                .thenBy { it.title.lowercase() }
        )
    }

    private fun inferStatus(
        startIso: String,
        endIso: String,
        resultText: String,
        rewardName: String,
        stages: List<OlympiadStageResult>,
        today: LocalDate
    ): OlympiadStatus {
        if (resultText.isNotBlank() || rewardName.isNotBlank() || stages.isNotEmpty()) {
            return OlympiadStatus.COMPLETED
        }
        val start = runCatching { LocalDate.parse(startIso) }.getOrNull()
        val end = runCatching { LocalDate.parse(endIso) }.getOrNull() ?: start
        return when {
            start != null && start.isAfter(today) -> OlympiadStatus.UPCOMING
            end != null && !end.isBefore(today) && start != null && !start.isAfter(today) -> OlympiadStatus.ACTIVE
            end != null && end.isBefore(today) -> OlympiadStatus.COMPLETED
            else -> OlympiadStatus.REGISTERED
        }
    }

    private fun parseFiles(arr: JsonArray?): List<OlympiadAttachment> =
        arr.orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val deleted = (o["deleted"] as? JsonPrimitive)?.booleanOrNull == true
            val id = o.long("id") ?: 0L
            if (deleted || id <= 0L) null else OlympiadAttachment(id, o.str("name").ifBlank { "Документ_$id.pdf" })
        }

    private fun JsonObject.obj(k: String): JsonObject? = get(k) as? JsonObject
    private fun JsonObject.str(k: String): String = (get(k) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    private fun JsonObject.long(k: String): Long? = (get(k) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
    private fun JsonObject.int(k: String): Int? = (get(k) as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
    private fun JsonObject.dbl(k: String): Double? = (get(k) as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
}
