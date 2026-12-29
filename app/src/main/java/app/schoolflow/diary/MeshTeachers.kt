package app.schoolflow.diary

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

internal data class MeshTeacherSelection(
    val names: List<String>,
    val ids: Set<String>,
    val hasReplacement: Boolean
) {
    val name get() = names.joinToString(", ").take(240)
    fun reference(group: String?): String? =
        if (ids.isEmpty() && group == null && !hasReplacement) null
        else "${if (hasReplacement) "replacement" else "assigned"}|${group.orEmpty()}|${ids.sorted().joinToString(",")}"

    fun resolve(directory: Map<String, String>): MeshTeacherSelection {
        if (names.size > 1 || ids.isEmpty()) return this
        val known = ids.mapNotNull(directory::get)
        return if (ids.size == 1) copy(names = (names + known).maxByOrNull(String::length)?.let(::listOf).orEmpty())
        else copy(names = (names + known).distinct())
    }
}

internal fun JsonObject.teacherField(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.teacherFlag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
private fun teacherId(value: String): String? = value.trim().takeIf { it.isNotBlank() && it.all(Char::isDigit) && it != "0" }

internal fun collectTeacherDirectoryEntries(obj: JsonObject, target: MutableMap<String, String>) {
    fun remember(id: String?, rawName: String) {
        val cleanId = id?.let(::teacherId) ?: return
        val cleanName = OctoDiaryCompatibleParser.sanitizeTeacherName(rawName)
        if (cleanName.isNotBlank() && cleanName.any(Char::isLetter) &&
            cleanName.length > target[cleanId].orEmpty().length
        ) {
            target[cleanId] = cleanName
        }
    }

    fun inspectPerson(value: kotlinx.serialization.json.JsonElement?) {
        when (value) {
            is JsonObject -> {
                val id = listOf("user_id", "teacher_id", "staff_id", "person_id", "id")
                    .firstNotNullOfOrNull { teacherId(value.teacherField(it)) }
                val parts = listOf(
                    value.teacherField("last_name").ifBlank { value.teacherField("surname") },
                    value.teacherField("first_name").ifBlank { value.teacherField("name") },
                    value.teacherField("middle_name").ifBlank { value.teacherField("patronymic") }
                ).map(OctoDiaryCompatibleParser::sanitizeTeacherName).filter(String::isNotBlank)
                val fullName = parts.joinToString(" ").ifBlank {
                    value.teacherField("fio")
                        .ifBlank { value.teacherField("full_name") }
                        .ifBlank { value.teacherField("display_name") }
                        .ifBlank { value.teacherField("short_name") }
                }
                remember(id, fullName)
            }
            is JsonArray -> value.forEach(::inspectPerson)
            else -> Unit
        }
    }

    inspectPerson(obj["teacher"])
    inspectPerson(obj["teachers"])
    inspectPerson(obj["replacement_teacher"])
    inspectPerson(obj["author"])
    inspectPerson(obj["created_by"])
    inspectPerson(obj["created_by_user"])
    inspectPerson(obj["evaluator"])
    inspectPerson(obj["given_by"])
    inspectPerson(obj["updated_by"])
    (obj["replacement"] as? JsonObject)?.let { rep ->
        inspectPerson(rep["teacher"])
        remember(
            rep.teacherField("teacher_id"),
            rep.teacherField("teacher_fio").ifBlank { rep.teacherField("teacher_name") }
        )
    }
    val flatName = obj.teacherField("teacher_fio")
        .ifBlank { obj.teacherField("teacher_full_name") }
        .ifBlank { obj.teacherField("teacher_name") }
    remember(obj.teacherField("teacher_id"), flatName)
    remember(
        obj.teacherField("author_id").ifBlank { obj.teacherField("created_by_user_id") },
        obj.teacherField("author_fio")
            .ifBlank { obj.teacherField("author_full_name") }
            .ifBlank { obj.teacherField("author_name") }
            .ifBlank { obj.teacherField("created_by_fio") }
            .ifBlank { obj.teacherField("created_by_name") }
    )
    (obj["lesson"] as? JsonObject)?.let { collectTeacherDirectoryEntries(it, target) }
    (obj["details"] as? JsonObject)?.let { collectTeacherDirectoryEntries(it, target) }
    (obj["info"] as? JsonObject)?.let { collectTeacherDirectoryEntries(it, target) }
}

internal fun meshTeacherSelection(obj: JsonObject): MeshTeacherSelection {
    val replacement = obj["replacement"] as? JsonObject
    val details = obj["details"] as? JsonObject
    val info = obj["info"] as? JsonObject
    val explicitReplacedId = teacherId(obj.teacherField("replaced_teacher_id"))
        ?: teacherId(obj.teacherField("replacement_teacher_id"))
    val hasExplicitReplacementObject =
        obj["replacement_teacher"]?.let { it !is kotlinx.serialization.json.JsonNull } == true ||
            replacement?.let {
                it["teacher"]?.let { t -> t !is kotlinx.serialization.json.JsonNull } == true ||
                    it.teacherField("teacher_name").isNotBlank() ||
                    it.teacherField("teacher_fio").isNotBlank() ||
                    teacherId(it.teacherField("teacher_id")) != null
            } == true
    val hasReplacement = obj.teacherFlag("is_teacher_replaced") ||
        explicitReplacedId != null ||
        hasExplicitReplacementObject

    val names = linkedSetOf<String>()
    val ids = linkedSetOf<String>()
    fun name(value: String) {
        val clean = OctoDiaryCompatibleParser.sanitizeTeacherName(value)
        if (clean.isNotBlank() && clean.any(Char::isLetter)) names += clean
        else teacherId(clean)?.let(ids::add)
    }
    fun person(value: kotlinx.serialization.json.JsonElement?) {
        when (value) {
            is JsonObject -> {
                listOf("user_id", "teacher_id", "staff_id", "person_id", "id")
                    .firstNotNullOfOrNull { teacherId(value.teacherField(it)) }?.let(ids::add)
                val parts = listOf(
                    value.teacherField("last_name").ifBlank { value.teacherField("surname") },
                    value.teacherField("first_name").ifBlank { value.teacherField("name") },
                    value.teacherField("middle_name").ifBlank { value.teacherField("patronymic") }
                ).map(OctoDiaryCompatibleParser::sanitizeTeacherName).filter(String::isNotBlank)
                name(parts.joinToString(" ").ifBlank {
                    value.teacherField("fio")
                        .ifBlank { value.teacherField("full_name") }
                        .ifBlank { value.teacherField("display_name") }
                        .ifBlank { value.teacherField("short_name") }
                })
            }
            is JsonArray -> value.forEach(::person)
            is JsonPrimitive -> name(value.contentOrNull.orEmpty())
            else -> Unit
        }
    }
    fun readDirectTeacher(source: JsonObject) {
        person(source["teacher"])
        person(source["teachers"])
        person(source["teacher_ids"])
        name(source.teacherField("teacher_id"))
        if (names.isEmpty()) {
            name(
                source.teacherField("teacher_fio")
                    .ifBlank { source.teacherField("teacher_full_name") }
                    .ifBlank { source.teacherField("teacher_name") }
                    .ifBlank { source.teacherField("teacher_short_name") }
            )
        }
    }

    if (hasReplacement) {
        person(obj["replacement_teacher"])
        person(replacement?.get("teacher"))
        explicitReplacedId?.let(ids::add)
        name(replacement?.teacherField("teacher_id").orEmpty())
        name(
            replacement?.teacherField("teacher_fio").orEmpty()
                .ifBlank { replacement?.teacherField("teacher_full_name").orEmpty() }
                .ifBlank { replacement?.teacherField("teacher_name").orEmpty() }
        )
        // On historical/past replaced lessons, МЭШ often sets `is_teacher_replaced=true` and writes
        // the actual substitute directly into `teacher`/`teachers` without a separate `replacement_teacher`
        // or `replaced_teacher_id`. Also fall back when replacement carried only an unresolved ID.
        if (names.isEmpty() && (ids.isEmpty() && explicitReplacedId == null && !hasExplicitReplacementObject)) {
            readDirectTeacher(obj)
            if (names.isEmpty() && ids.isEmpty() && details != null) readDirectTeacher(details)
            if (names.isEmpty() && ids.isEmpty() && info != null) readDirectTeacher(info)
        }
    } else {
        readDirectTeacher(obj)
        if (names.isEmpty() && details != null) {
            val detailSel = meshTeacherSelection(details)
            if (detailSel.hasReplacement) return detailSel
            names += detailSel.names
            ids += detailSel.ids
        }
        if (names.isEmpty() && info != null) {
            val infoSel = meshTeacherSelection(info)
            if (infoSel.hasReplacement) return infoSel
            names += infoSel.names
            ids += infoSel.ids
        }
    }
    return MeshTeacherSelection(names.toList(), ids, hasReplacement)
}

/**
 * Extracts the actual author who put a grade/mark (never falls back to subject teachers).
 * Prefers direct `teacher`/`replacement_teacher` fields on the mark object, then explicit
 * mark-author fields (`author`, `created_by`, `created_by_user`, `evaluator`, `given_by`, `updated_by`).
 */
internal fun meshMarkAuthorSelection(mark: JsonObject): MeshTeacherSelection {
    val direct = meshTeacherSelection(mark)
    if (direct.names.isNotEmpty() || direct.hasReplacement) return direct

    val names = linkedSetOf<String>()
    val ids = linkedSetOf<String>().apply { addAll(direct.ids) }
    fun addName(value: String) {
        val clean = OctoDiaryCompatibleParser.sanitizeTeacherName(value)
        if (clean.isNotBlank() && clean.any(Char::isLetter)) names += clean
        else teacherId(clean)?.let(ids::add)
    }
    fun inspect(value: kotlinx.serialization.json.JsonElement?) {
        when (value) {
            is JsonObject -> {
                listOf("user_id", "teacher_id", "staff_id", "person_id", "id")
                    .firstNotNullOfOrNull { teacherId(value.teacherField(it)) }?.let(ids::add)
                val parts = listOf(
                    value.teacherField("last_name").ifBlank { value.teacherField("surname") },
                    value.teacherField("first_name").ifBlank { value.teacherField("name") },
                    value.teacherField("middle_name").ifBlank { value.teacherField("patronymic") }
                ).map(OctoDiaryCompatibleParser::sanitizeTeacherName).filter(String::isNotBlank)
                addName(parts.joinToString(" ").ifBlank {
                    value.teacherField("fio")
                        .ifBlank { value.teacherField("full_name") }
                        .ifBlank { value.teacherField("display_name") }
                        .ifBlank { value.teacherField("short_name") }
                })
            }
            is JsonArray -> value.forEach(::inspect)
            is JsonPrimitive -> addName(value.contentOrNull.orEmpty())
            else -> Unit
        }
    }

    listOf("author", "created_by", "created_by_user", "evaluator", "given_by", "updated_by").forEach { key ->
        if (names.isEmpty()) inspect(mark[key])
    }
    listOf("author_id", "created_by_user_id", "updated_by_user_id", "teacher_user_id").forEach { key ->
        teacherId(mark.teacherField(key))?.let(ids::add)
    }
    if (names.isEmpty()) {
        addName(
            mark.teacherField("author_fio")
                .ifBlank { mark.teacherField("author_full_name") }
                .ifBlank { mark.teacherField("author_name") }
                .ifBlank { mark.teacherField("created_by_fio") }
                .ifBlank { mark.teacherField("created_by_name") }
                .ifBlank { mark.teacherField("updated_by_fio") }
                .ifBlank { mark.teacherField("updated_by_name") }
        )
    }
    return MeshTeacherSelection(names.toList(), ids, direct.hasReplacement)
}

internal fun chooseMeshTeacher(primary: MeshTeacherSelection, detail: MeshTeacherSelection?): MeshTeacherSelection {
    if (detail == null) return primary
    val matchingIds = primary.ids.isNotEmpty() && detail.ids.isNotEmpty() && primary.ids == detail.ids
    val conflictingIds = primary.ids.isNotEmpty() && detail.ids.isNotEmpty() && !matchingIds
    if (primary.hasReplacement && !detail.hasReplacement && !matchingIds) return primary
    if (!primary.hasReplacement && detail.hasReplacement) return detail
    if (conflictingIds) return primary
    if (primary.name.isBlank() || (matchingIds && detail.name.length > primary.name.length) ||
        (primary.ids.isEmpty() && detail.name.length > primary.name.length)
    ) {
        return detail.copy(ids = detail.ids.ifEmpty { primary.ids }, hasReplacement = primary.hasReplacement || detail.hasReplacement)
    }
    return primary.copy(ids = primary.ids.ifEmpty { detail.ids })
}

private data class ParsedTeacherRef(
    val replacement: Boolean,
    val group: String,
    val ids: Set<String>
)

private fun parseTeacherRef(raw: String?): ParsedTeacherRef? {
    if (raw.isNullOrBlank()) return null
    val parts = raw.split('|')
    if (parts.size < 3) return null
    val ids = parts[2].split(',').map(String::trim).filter(String::isNotBlank).toSet()
    return ParsedTeacherRef(
        replacement = parts[0] == "replacement",
        group = parts[1].trim(),
        ids = ids
    )
}

internal fun teacherRefsCompatible(incoming: String?, cached: String?): Boolean {
    val inc = parseTeacherRef(incoming) ?: return true
    val prev = parseTeacherRef(cached) ?: return true
    if (inc.replacement != prev.replacement) return false
    if (inc.group.isNotEmpty() && prev.group.isNotEmpty() && inc.group != prev.group) return false
    // Allow partial co-teacher ID subsets (e.g. {123} vs {123, 456}) without wiping cached teacher names.
    if (inc.ids.isNotEmpty() && prev.ids.isNotEmpty() && inc.ids.intersect(prev.ids).isEmpty()) return false
    return true
}

internal fun mergeCachedTeacherRef(
    incoming: String?,
    cached: String?,
    incomingReplaced: Boolean,
    cachedReplaced: Boolean?
): String? {
    if (cachedReplaced != null && cachedReplaced != incomingReplaced) return incoming
    if (!teacherRefsCompatible(incoming, cached)) return incoming
    val inc = parseTeacherRef(incoming) ?: return cached
    val prev = parseTeacherRef(cached) ?: return incoming
    val mergedGroup = inc.group.ifBlank { prev.group }
    val mergedIds = (inc.ids + prev.ids).sorted()
    val kind = if (incomingReplaced || inc.replacement) "replacement" else "assigned"
    return "$kind|$mergedGroup|${mergedIds.joinToString(",")}"
}

internal fun keepCachedMeshTeacher(
    teacher: String,
    reference: String?,
    replaced: Boolean,
    cached: app.schoolflow.data.LessonEntity?
): String = teacher.ifBlank {
    cached?.takeIf {
        it.replaced == replaced && teacherRefsCompatible(reference, it.diaryTeacherRef)
    }?.teacher.orEmpty()
}
