package app.schoolflow.diary

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl

internal const val curriculumSubjectLink = "curriculum_subject"

internal data class MeshSubjectPage(val rows: JsonArray, val next: String?)

internal fun meshSubjectPage(element: JsonElement): MeshSubjectPage? {
    if (element is JsonArray) return MeshSubjectPage(element, null)
    val root = element as? JsonObject ?: return null
    val child = listOf("payload", "response", "data", "items", "subjects")
        .firstNotNullOfOrNull { key -> root[key]?.let(::meshSubjectPage) } ?: return null
    val next = listOf(root, root["pagination"] as? JsonObject, root["links"] as? JsonObject)
        .firstNotNullOfOrNull { (it?.get("next") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
    return MeshSubjectPage(child.rows, next ?: child.next)
}

internal fun meshSubjectContinuation(origin: HttpUrl, continuation: String): HttpUrl? {
    val next = origin.resolve(continuation) ?: return null
    if (next.scheme != origin.scheme || next.host != origin.host || next.port != origin.port ||
        next.encodedPath != origin.encodedPath || next.username.isNotEmpty() || next.password.isNotEmpty() ||
        next.fragment != null
    ) return null
    val allowed = setOf("cursor", "page", "limit", "offset", "per_page")
    if (next.queryParameterNames.any { it != "student_id" && it !in allowed } ||
        next.queryParameterNames.none { it in allowed }) return null
    val student = origin.queryParameter("student_id") ?: return null
    return when (next.queryParameterValues("student_id")) {
        emptyList<String?>() -> next.newBuilder().addQueryParameter("student_id", student).build()
        listOf(student) -> next
        else -> null
    }
}
