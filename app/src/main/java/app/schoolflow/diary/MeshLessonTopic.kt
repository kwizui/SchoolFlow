package app.schoolflow.diary

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal sealed interface LessonTopicResult {
    data class Loaded(val topic: String) : LessonTopicResult
    data object NotPublished : LessonTopicResult
    data class Failed(val message: String? = null) : LessonTopicResult
}

internal data class MeshLessonDetail(val topic: LessonTopicResult, val payload: JsonObject? = null)

internal fun parseMeshLessonTopic(document: JsonElement?): LessonTopicResult {
    val root = document as? JsonObject ?: return LessonTopicResult.Failed()
    if (root["error"]?.let { it != JsonNull } == true) return LessonTopicResult.Failed()
    val lesson = root["lesson"] as? JsonObject
    val candidates = listOfNotNull(lesson?.get("lesson_topic"), root["lesson_topic"],
        (lesson?.get("details") as? JsonObject)?.get("lesson_topic"),
        (root["details"] as? JsonObject)?.get("lesson_topic")).filterNot { it == JsonNull }
    val topic = candidates.filterIsInstance<JsonPrimitive>()
        .firstNotNullOfOrNull { it.takeIf(JsonPrimitive::isString)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    return when {
        topic != null -> LessonTopicResult.Loaded(topic)
        candidates.any { it !is JsonPrimitive || !it.isString } -> LessonTopicResult.Failed()
        else -> LessonTopicResult.NotPublished
    }
}

internal const val lessonTopicSourceLink = "lesson_topic_source"

internal fun meshLessonScheduleItemId(externalId: String): String =
    if (externalId.startsWith("ovr:")) externalId.substringAfter(':').substringAfter(':') else externalId
