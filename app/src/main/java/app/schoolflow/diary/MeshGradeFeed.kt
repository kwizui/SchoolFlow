package app.schoolflow.diary

import app.schoolflow.data.schoolDateRange
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Proof is created by the authenticated marks request and is never imported from a file. */
@ConsistentCopyVisibility
data class CompleteGradeFeed internal constructor(
    val studentId: String,
    val fromDay: Long,
    val toDay: Long,
    val markIds: Set<String>
)

internal fun JsonObject.meshMarkId(): String? = meshId("mark_id") ?: meshId("id")

/** Room link keys are limited to 120 chars; longer server ids are hashed instead of truncated (no collisions). */
internal fun meshGradeLinkKey(serverId: String): String =
    if (serverId.length <= 120) serverId
    else "sha:" + java.security.MessageDigest.getInstance("SHA-256")
        .digest(serverId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(64)

private val legacySyntheticMarkId = Regex("""^(ev-.+-m-\d+|sm-.+-\d+|m-\d+)$""")

/** Positional ids invented by 2.1.5 Alpha for marks that had no server id. */
internal fun isLegacySyntheticMarkId(id: String): Boolean = legacySyntheticMarkId.matches(id)

/** Mark ids mentioned by subject_marks (short + for_subject) inside [span]; used to corroborate the marks feed. */
internal fun meshSubjectMarkIds(subjectMarks: JsonArray, studentId: String, span: LongRange): Set<String> {
    val out = hashSetOf<String>()
    fun take(el: kotlinx.serialization.json.JsonElement?) {
        val mark = el as? JsonObject ?: return
        if (!mark.meshStudentMatches(studentId)) return
        val id = mark.meshMarkId() ?: return
        if ((mark["value"] as? JsonPrimitive).meshMarkValue() == null) return
        val day = mark.meshMarkDay()
        if (day != null && day !in span) return
        out += id
    }
    for (el in subjectMarks) {
        val sm = el as? JsonObject ?: continue
        if (!sm.meshStudentMatches(studentId)) continue
        (sm["marks"] as? JsonArray)?.forEach(::take)
        (sm["periods"] as? JsonArray)?.forEach { p -> ((p as? JsonObject)?.get("marks") as? JsonArray)?.forEach(::take) }
    }
    return out
}

internal fun JsonObject.meshSubjectId(): String? = meshId("subject_id")
    ?: (this["subject"] as? JsonObject)?.meshId("id")

internal fun JsonObject.meshStudentMatches(studentId: String): Boolean {
    val declared = this["student_id"] ?: return true
    if (declared is JsonNull) return true
    val raw = (declared as? JsonPrimitive)?.contentOrNull?.trim() ?: return false
    if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return true
    return raw == studentId
}

private fun JsonObject.meshId(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotBlank() && it !in setOf("0", "true", "false", "null") && it.length <= 512 }

private val moscowZone: ZoneId = ZoneId.of("Europe/Moscow")
private val ruDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")

internal fun JsonObject.meshMarkDay(): Long? {
    return sequenceOf("date", "created_at").mapNotNull { key ->
        val raw = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val epoch = raw.toLongOrNull()?.takeIf { it in 946_684_800L..7_258_118_400_000L }?.let { ts ->
            val inst = if (ts >= 100_000_000_000L) Instant.ofEpochMilli(ts) else Instant.ofEpochSecond(ts)
            inst.atZone(moscowZone).toLocalDate().toEpochDay()
        }
        val parsed = epoch
            ?: runCatching { OffsetDateTime.parse(raw).atZoneSameInstant(moscowZone).toLocalDate().toEpochDay() }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(raw).withZoneSameInstant(moscowZone).toLocalDate().toEpochDay() }.getOrNull()
            ?: runCatching { Instant.parse(raw).atZone(moscowZone).toLocalDate().toEpochDay() }.getOrNull()
            ?: runCatching { LocalDate.parse(raw.take(10)).toEpochDay() }.getOrNull()
            ?: runCatching { LocalDate.parse(raw.take(10), ruDateFormatter).toEpochDay() }.getOrNull()
        parsed?.takeIf { it in schoolDateRange }
    }.firstOrNull()
}

internal data class MeshMarkValue(val numeric: Int?, val text: String? = null)

internal fun JsonPrimitive?.meshMarkValue(): MeshMarkValue? {
    val raw = this?.contentOrNull?.replace('\u00A0', ' ')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val normalized = raw.trimEnd('*', '.').trim().replace(',', '.')
    val decimal = normalized.toBigDecimalOrNull()
    if (decimal != null) {
        return (1..5).firstOrNull { decimal.compareTo(it.toBigDecimal()) == 0 }?.let(::MeshMarkValue)
    }
    if (!isString || !raw.any(Char::isLetter) ||
        raw.lowercase() in setOf("null", "true", "false", "nan", "infinity", "+infinity", "-infinity")
    ) return null
    return MeshMarkValue(null, raw.take(40))
}

internal data class MeshGradePage(
    val rows: JsonArray,
    val total: Int?,
    val next: String?,
    val hasMore: Boolean?,
    val validMetadata: Boolean
)

internal fun readMeshGradePage(payload: JsonElement, rowKey: String = "marks"): MeshGradePage? {
    val rowKeys = listOf("payload", rowKey, "items", "response", "data")
    val sources = mutableListOf<JsonObject>()
    fun readRows(element: JsonElement): JsonArray? = when (element) {
        is JsonArray -> element
        is JsonObject -> rowKeys.firstNotNullOfOrNull { key -> element[key]?.let(::readRows) }?.also {
            sources += element
            (element["pagination"] as? JsonObject)?.let(sources::add)
            (element["meta"] as? JsonObject)?.let(sources::add)
        }
        else -> null
    }
    val rows = readRows(payload) ?: return null
    val totals = sources.flatMap { listOfNotNull(it["total"], it["total_count"]) }
    val counts = totals.map { (it as? JsonPrimitive)?.intOrNull?.takeIf { value -> value >= 0 } }
    val more = sources.mapNotNull { it["has_more"] }.map { (it as? JsonPrimitive)?.booleanOrNull }
    val links = sources.flatMap { listOfNotNull(it["next"], (it["links"] as? JsonObject)?.get("next")) }
    val nextUrls = links.map { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    val validMetadata = counts.all { it != null } && counts.distinct().size <= 1 &&
        more.all { it != null } && more.distinct().size <= 1 && nextUrls.distinct().size <= 1 &&
        links.all { it is JsonNull || (it is JsonPrimitive && it.isString) }
    return MeshGradePage(rows, counts.firstOrNull(), nextUrls.firstOrNull(), more.firstOrNull(), validMetadata)
}

/** A discovered continuation can only request another page of the original student/window. */
internal fun meshContinuation(origin: HttpUrl, continuation: String): HttpUrl? {
    val next = origin.resolve(continuation) ?: return null
    if (next.scheme != origin.scheme || next.host != origin.host || next.port != origin.port ||
        next.encodedPath != origin.encodedPath || next.username.isNotEmpty() || next.password.isNotEmpty() ||
        next.fragment != null
    ) return null
    val scope = setOf("student_id", "from", "to")
    val pagination = setOf("cursor", "page", "limit", "offset", "per_page")
    if (next.queryParameterNames.any { it !in scope && it !in pagination }) return null
    if (next.queryParameterNames.none { it in pagination }) return null
    val builder = next.newBuilder()
    for (key in scope) {
        val expected = origin.queryParameter(key) ?: return null
        when (val supplied = next.queryParameterValues(key)) {
            emptyList<String?>() -> builder.addQueryParameter(key, expected)
            listOf(expected) -> Unit
            else -> return null
        }
    }
    return builder.build()
}

/**
 * Builds the completeness proof. [declaredTotal] is optional (the plain `payload` array has none) but, when the
 * server declares it, it must equal the number of rows. Every row must be a valid mark of this student, and every
 * mark that subject_marks mentions ([corroboratingIds]) must also be present in the feed.
 */
internal fun completeMeshGradeFeed(
    rows: List<kotlinx.serialization.json.JsonElement>,
    declaredTotal: Int?,
    studentId: String,
    from: LocalDate,
    to: LocalDate,
    corroboratingIds: Set<String> = emptySet()
): CompleteGradeFeed? {
    if (studentId.isBlank() || (declaredTotal != null && rows.size != declaredTotal)) return null
    val span = from.toEpochDay()..to.toEpochDay()
    val identities = hashSetOf<String>()
    for (el in rows) {
        val mark = el as? JsonObject ?: return null
        val id = mark.meshMarkId() ?: return null
        val day = mark.meshMarkDay() ?: return null
        if (!mark.meshStudentMatches(studentId) || mark.meshSubjectId() == null ||
            (mark["value"] as? JsonPrimitive).meshMarkValue() == null || day !in span || !identities.add(id)
        ) return null
    }
    if (!identities.containsAll(corroboratingIds)) return null
    return CompleteGradeFeed(studentId, span.first, span.last, identities)
}
