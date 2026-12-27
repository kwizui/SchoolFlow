package app.schoolflow.domain

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.diary.DiaryProviderId

internal fun DiaryAccountEntity.isActiveMesh(owner: String) =
    ownerKey == owner && active && !isSyntheticDemo && providerId == DiaryProviderId.MESH.wireId

internal class MeshReadOnly : IllegalStateException("Данные МЭШ доступны только для просмотра")

internal data class MeshProtection(val homeworkIds: Set<String>, val subjectIds: Set<String>)

internal fun SchoolData.preserveMeshData(existing: SchoolData, protection: MeshProtection): SchoolData {
    val protectedHomework = existing.homework.filter { it.id in protection.homeworkIds }
    val protectedSubjects = (existing.grades.map { it.subjectId } + existing.lessons.map { it.subjectId } +
        protectedHomework.map { it.subjectId }).toSet() + protection.subjectIds
    val subjects = subjects.associateBy { it.id }.toMutableMap()
    existing.subjects.filter { it.id in protectedSubjects }.forEach { subjects[it.id] = it }
    return copy(
        subjects = subjects.values.toList(),
        overrides = existing.overrides,
        lessons = existing.lessons,
        grades = existing.grades,
        gradeTypes = existing.gradeTypes,
        years = existing.years,
        periods = existing.periods,
        holidays = existing.holidays,
        homework = homework.filterNot { it.id in protection.homeworkIds } + protectedHomework,
        config = config.copy(studyDays = existing.config.studyDays, academicSystem = existing.config.academicSystem)
    )
}

internal fun SchoolData.requireMeshReadOnly(existing: SchoolData, protection: MeshProtection) {
    val protected = preserveMeshData(existing, protection)
    if (subjects.toSet() != protected.subjects.toSet() || overrides.toSet() != protected.overrides.toSet() ||
        lessons.toSet() != protected.lessons.toSet() || grades.toSet() != protected.grades.toSet() ||
        gradeTypes.toSet() != protected.gradeTypes.toSet() || years.toSet() != protected.years.toSet() ||
        periods.toSet() != protected.periods.toSet() || holidays.toSet() != protected.holidays.toSet() ||
        homework.toSet() != protected.homework.toSet() || config != protected.config
    ) throw MeshReadOnly()
}
