package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.BackupFormat
import org.junit.Assert.*
import org.junit.Test

class SubjectCatalogTest {
    @Test fun allPresetsHaveTheirOwnIdIconAndColor() {
        val entries = SubjectCatalog.builtIn
        assertEquals(46, entries.size)
        assertEquals(46, entries.distinctBy { it.id }.size)
        assertEquals(46, entries.distinctBy { it.icon }.size)
        assertEquals(46, entries.distinctBy { SubjectCatalog.palette[it.color] }.size)
        assertEquals(listOf(5, 12, 8, 8, 13), entries.groupBy { it.category }.values.map { it.size })
    }

    @Test fun aliasesAndSpacingWorkWithoutConfusingDisciplines() {
        val aliases = mapOf("Алг" to "algebra", "Геом" to "geometry", "Англ" to "english", "Рус" to "russian",
            "Инфа" to "computing", "Физра" to "physical_education", "Литра" to "literature",
            "Общага" to "social_studies", "Биол" to "biology", "Матеша" to "math", "  ИСт.    РОС  " to "russian_history")
        aliases.forEach { (query, expected) ->
            val preset = requireNotNull(SubjectCatalog.presetFor(query))
            assertEquals(expected, preset.id)
            assertTrue(SubjectCatalog.matches(preset, SubjectCatalog.normalize(query)))
        }
        assertEquals("history", SubjectCatalog.presetFor("Ист")?.id)
        assertNull(SubjectCatalog.presetFor("Язык"))
        assertEquals("math", SubjectCatalog.presetFor("Математика")?.id)
        assertEquals("algebra", SubjectCatalog.presetFor("Алгебра")?.id)
    }

    @Test fun migrationKeepsNamesLinksAndManuallyChangedStyle() {
        val old = SubjectEntity("english", "Англ", 2, "shield")
        val mapped = SubjectCatalog.upgradeLegacy(old)
        assertEquals("english", mapped.catalogId)
        assertEquals(old, mapped.copy(catalogId = null))
        assertEquals(mapped, SubjectCatalog.existing(listOf(mapped), "Английский язык"))

        val russian = "Русский    язык."
        val legacyStyle = SubjectCatalog.legacyStyleFor(russian)
        val oldRussian = SubjectEntity("lang", russian, legacyStyle.color, legacyStyle.icon)
        assertEquals("subject_russian", SubjectCatalog.upgradeLegacy(oldRussian).icon)

        val algebra = SubjectEntity("algebra", "Алгебра", 0, "math")
        val legacy = SchoolData(subjects = listOf(algebra), lessons = listOf(
            LessonEntity(id = "class", subjectId = algebra.id, weekday = 1, position = 1, room = "305",
                startMinute = 480, endMinute = 525)
        ))
        val source = BackupFormat.encode(legacy).replace("\"version\": 5", "\"version\": 4")
        val imported = BackupFormat.decode(source)
        assertEquals("subject_algebra", imported.subjects.single().icon)
        assertEquals(algebra.id, imported.subjects.single().id)
        assertEquals(legacy.lessons, imported.lessons)
        assertEquals(imported, BackupFormat.decode(BackupFormat.encode(imported)))
    }

    @Test fun customSubjectsHaveNeutralArtworkAndStayDistinct() {
        val custom = styledSubject("  Киноклуб  ")
        assertNull(custom.catalogId)
        assertEquals(SubjectCatalog.DEFAULT_ICON, custom.icon)
        assertEquals("Киноклуб", custom.name)
        assertEquals(custom, SubjectCatalog.existing(listOf(custom), " КИНОКЛУБ "))
        assertNull(SubjectCatalog.existing(listOf(styledSubject("C++")), "C#"))
        assertEquals("Английский язык", styledSubject("англ").name)
    }
}
