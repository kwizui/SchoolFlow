package app.schoolflow.ui

import androidx.annotation.DrawableRes
import app.schoolflow.R
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.domain.Phase

/**
 * Centralized AMOLED Minimalistic subject icon registry (School Flow 1.8.4 Alpha).
 *
 * All 47 bundled subject drawables conform to one shared visual grammar:
 * - 24x24dp viewport with optical safe box [3.5..20.5]
 * - Uniform 1.75dp rounded stroke weight and optical centering
 * - Clean tintable monochrome white vectors preserving each subject's individual color
 * - Shared verbatim between in-app Compose UI and Android App Widgets
 */
object SubjectIconRegistry {
    const val GRID_DP: Int = 24
    const val STROKE_WIDTH_DP: Float = 1.75f
    const val SYMBOL_SCALE_IN_CONTAINER: Float = 0.58f
    const val DARK_SURFACE_TINT_ALPHA: Float = 0.12f
    const val DARK_BORDER_TINT_ALPHA: Float = 0.22f
    const val LIGHT_SURFACE_TINT_ALPHA: Float = 0.11f
    const val LIGHT_BORDER_TINT_ALPHA: Float = 0.18f

    @DrawableRes
    fun exactDrawable(icon: String): Int? = when (icon) {
        "subject_math" -> R.drawable.ic_subject_math
        "subject_algebra" -> R.drawable.ic_subject_algebra
        "subject_geometry" -> R.drawable.ic_subject_geometry
        "subject_statistics" -> R.drawable.ic_subject_statistics
        "subject_computing" -> R.drawable.ic_subject_computing
        "subject_russian" -> R.drawable.ic_subject_russian
        "subject_english" -> R.drawable.ic_subject_english
        "subject_german" -> R.drawable.ic_subject_german
        "subject_french" -> R.drawable.ic_subject_french
        "subject_spanish" -> R.drawable.ic_subject_spanish
        "subject_chinese" -> R.drawable.ic_subject_chinese
        "subject_native_language" -> R.drawable.ic_subject_native_language
        "subject_chuvash" -> R.drawable.ic_subject_chuvash
        "subject_tatar" -> R.drawable.ic_subject_tatar
        "subject_literature" -> R.drawable.ic_subject_literature
        "subject_native_literature" -> R.drawable.ic_subject_native_literature
        "subject_reading" -> R.drawable.ic_subject_reading
        "subject_physics" -> R.drawable.ic_subject_physics
        "subject_chemistry" -> R.drawable.ic_subject_chemistry
        "subject_biology" -> R.drawable.ic_subject_biology
        "subject_geography" -> R.drawable.ic_subject_geography
        "subject_astronomy" -> R.drawable.ic_subject_astronomy
        "subject_world_studies" -> R.drawable.ic_subject_world_studies
        "subject_ecology" -> R.drawable.ic_subject_ecology
        "subject_natural_science" -> R.drawable.ic_subject_natural_science
        "subject_history" -> R.drawable.ic_subject_history
        "subject_russian_history" -> R.drawable.ic_subject_russian_history
        "subject_world_history" -> R.drawable.ic_subject_world_history
        "subject_social_studies" -> R.drawable.ic_subject_social_studies
        "subject_economics" -> R.drawable.ic_subject_economics
        "subject_law" -> R.drawable.ic_subject_law
        "subject_financial_literacy" -> R.drawable.ic_subject_financial_literacy
        "subject_local_studies" -> R.drawable.ic_subject_local_studies
        "subject_music" -> R.drawable.ic_subject_music
        "subject_art" -> R.drawable.ic_subject_art
        "subject_culture" -> R.drawable.ic_subject_culture
        "subject_drafting" -> R.drawable.ic_subject_drafting
        "subject_technology" -> R.drawable.ic_subject_technology
        "subject_craft" -> R.drawable.ic_subject_craft
        "subject_physical_education" -> R.drawable.ic_subject_physical_education
        "subject_life_safety" -> R.drawable.ic_subject_life_safety
        "subject_defence" -> R.drawable.ic_subject_defence
        "subject_robotics" -> R.drawable.ic_subject_robotics
        "subject_project" -> R.drawable.ic_subject_project
        "subject_important_talks" -> R.drawable.ic_subject_important_talks
        "subject_class_hour" -> R.drawable.ic_subject_class_hour
        "book" -> R.drawable.ic_subject_custom
        "math" -> R.drawable.ic_subject_math
        "language" -> R.drawable.ic_subject_english
        "atom" -> R.drawable.ic_subject_physics
        "flask" -> R.drawable.ic_subject_chemistry
        "leaf" -> R.drawable.ic_subject_ecology
        "globe" -> R.drawable.ic_subject_geography
        "clock" -> R.drawable.ic_subject_world_history
        "code" -> R.drawable.ic_subject_computing
        "sport" -> R.drawable.ic_subject_physical_education
        "music" -> R.drawable.ic_subject_music
        "art" -> R.drawable.ic_subject_art
        "tools" -> R.drawable.ic_subject_technology
        "shield" -> R.drawable.ic_subject_life_safety
        else -> null
    }

    @DrawableRes
    fun resolve(icon: String): Int = exactDrawable(icon) ?: R.drawable.ic_subject_custom

    /** All 47 subject vectors in 1.8.4 Alpha are unified tintable monochrome vectors preserving individual subject colors. */
    fun isMulticolor(icon: String): Boolean = false

    val allBuiltInIcons: List<String> = SubjectCatalog.builtIn.map { it.icon }
}

/**
 * Single centralized application-wide icon registry uniting navigation, settings,
 * timer phase indicators, functional controls, and subject icons so every surface
 * renders the exact same canonical symbol with unified 1.75dp stroke grammar.
 */
object AppIconRegistry {
    const val UNIFIED_STROKE_WIDTH_DP: Float = SubjectIconRegistry.STROKE_WIDTH_DP

    enum class Role {
        NAV_SCHEDULE,
        NAV_GRADES,
        NAV_TASKS,
        NAV_SCHOOL,
        NAV_SETTINGS,
        SETTINGS_ACCOUNT,
        SETTINGS_PRIVACY,
        SETTINGS_STUDY,
        SETTINGS_SUBJECTS,
        SETTINGS_IMPORT,
        SETTINGS_GRADES,
        SETTINGS_APPEARANCE,
        SETTINGS_HAPTICS,
        SETTINGS_WIDGETS,
        SETTINGS_NOTIFICATIONS,
        SETTINGS_AI,
        SETTINGS_ARCHIVE,
        TIMER_LESSON,
        TIMER_BREAK,
        TIMER_WAITING
    }

    fun glyphFor(role: Role): Glyph = when (role) {
        Role.NAV_SCHEDULE -> Glyph.CALENDAR
        Role.NAV_GRADES -> Glyph.GRADES
        Role.NAV_TASKS -> Glyph.TASKS
        Role.NAV_SCHOOL -> Glyph.SCHOOL
        Role.NAV_SETTINGS -> Glyph.SETTINGS
        Role.SETTINGS_ACCOUNT -> Glyph.USER
        Role.SETTINGS_PRIVACY -> Glyph.PRIVACY
        Role.SETTINGS_STUDY -> Glyph.CALENDAR
        Role.SETTINGS_SUBJECTS -> Glyph.BOOK
        Role.SETTINGS_IMPORT -> Glyph.IMAGE
        Role.SETTINGS_GRADES -> Glyph.GRADES
        Role.SETTINGS_APPEARANCE -> Glyph.PALETTE
        Role.SETTINGS_HAPTICS -> Glyph.HAPTICS
        Role.SETTINGS_WIDGETS -> Glyph.WIDGETS
        Role.SETTINGS_NOTIFICATIONS -> Glyph.BELL
        Role.SETTINGS_AI -> Glyph.BRAND_AUTO
        Role.SETTINGS_ARCHIVE -> Glyph.ARCHIVE
        Role.TIMER_LESSON -> Glyph.TIMER
        Role.TIMER_BREAK -> Glyph.BREAK_TIMER
        Role.TIMER_WAITING -> Glyph.CLOCK
    }

    fun glyphForPhase(phase: Phase): Glyph = when (phase) {
        Phase.LESSON -> Glyph.TIMER
        Phase.BREAK -> Glyph.BREAK_TIMER
        Phase.BEFORE, Phase.WAITING -> Glyph.CLOCK
        Phase.AFTER, Phase.FREE -> Glyph.CALENDAR
    }

    @DrawableRes
    fun subjectDrawable(iconKey: String): Int = SubjectIconRegistry.resolve(iconKey)

    @DrawableRes
    fun drawableForGlyph(glyph: Glyph): Int? = when (glyph) {
        Glyph.BRAND_OPENAI -> R.drawable.ic_brand_openai
        Glyph.BRAND_CLAUDE -> R.drawable.ic_brand_claude
        Glyph.BRAND_GEMINI -> R.drawable.ic_brand_gemini
        Glyph.BRAND_DEEPSEEK -> R.drawable.ic_brand_deepseek
        Glyph.BRAND_AUTO -> R.drawable.ic_brand_auto
        // Delegate legacy subject glyphs directly to canonical SubjectIconRegistry drawables (zero duplicates!)
        Glyph.MATH -> R.drawable.ic_subject_math
        Glyph.LANGUAGE -> R.drawable.ic_subject_english
        Glyph.ATOM -> R.drawable.ic_subject_physics
        Glyph.FLASK -> R.drawable.ic_subject_chemistry
        Glyph.LEAF -> R.drawable.ic_subject_ecology
        Glyph.GLOBE -> R.drawable.ic_subject_geography
        Glyph.CODE -> R.drawable.ic_subject_computing
        Glyph.SPORT -> R.drawable.ic_subject_physical_education
        Glyph.MUSIC -> R.drawable.ic_subject_music
        Glyph.ART -> R.drawable.ic_subject_art
        Glyph.TOOLS -> R.drawable.ic_subject_technology
        Glyph.SHIELD -> R.drawable.ic_subject_life_safety
        else -> null
    }
}

@DrawableRes
internal fun subjectArtwork(icon: String): Int? = SubjectIconRegistry.exactDrawable(icon)
