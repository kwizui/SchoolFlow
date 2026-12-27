package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.isEnglishDisciplineName

private val subjectPalette = SubjectCatalog.palette.map(::Color)

internal fun subjectColor(index: Int): Color = subjectPalette.getOrElse(index) { subjectPalette.first() }

@Composable
internal fun SubjectIcon(icon: String, tint: Color, modifier: Modifier = Modifier) {
    val artwork = SubjectIconRegistry.resolve(icon)
    val effectiveTint = if (SubjectIconRegistry.isMulticolor(icon)) Color.Unspecified else tint
    Icon(painterResource(artwork), contentDescription = null, modifier = modifier, tint = effectiveTint)
}

@Composable
internal fun SubjectMark(color: Int, icon: String, size: Dp = 36.dp, modifier: Modifier = Modifier) {
    val flow = LocalFlow.current
    val tint = subjectColor(color)
    val isDark = !flow.isLight
    val containerFill = tint
        .copy(alpha = if (isDark) SubjectIconRegistry.DARK_SURFACE_TINT_ALPHA else SubjectIconRegistry.LIGHT_SURFACE_TINT_ALPHA)
        .compositeOver(if (isDark) flow.surface else flow.surface)
    Box(
        modifier
            .size(size)
            .clip(FlowShape.control)
            .background(containerFill),
        contentAlignment = Alignment.Center
    ) {
        SubjectIcon(icon, tint, Modifier.size(size * SubjectIconRegistry.SYMBOL_SCALE_IN_CONTAINER))
    }
}

@Composable
internal fun SubjectMark(subject: SubjectEntity, size: Dp = 36.dp, modifier: Modifier = Modifier) =
    SubjectMark(subject.color, subject.icon, size, modifier)

@Composable
internal fun JournalSubjectMark(subject: SubjectEntity, size: Dp, muted: Boolean = false) {
    val preset = SubjectCatalog.byId(subject.catalogId) ?: SubjectCatalog.presetFor(subject.name)
        ?: if (isEnglishDisciplineName(subject.name)) SubjectCatalog.byId("english") else null
    val icon = if (subject.icon in setOf(SubjectCatalog.DEFAULT_ICON, "star", "sparkle")) {
        preset?.icon ?: SubjectCatalog.DEFAULT_ICON
    } else subject.icon
    SubjectIcon(icon, if (muted) JournalMuted else subjectColor(subject.color), Modifier.size(size))
}

internal fun subjectIconLabel(icon: String): String =
    SubjectCatalog.byId(icon.removePrefix("subject_"))?.name?.takeIf { icon.startsWith("subject_") } ?: when (icon) {
    "math" -> copyText(R.string.subject_icon_math)
    "language" -> copyText(R.string.subject_icon_language)
    "atom" -> copyText(R.string.subject_icon_atom)
    "flask" -> copyText(R.string.subject_icon_flask)
    "leaf" -> copyText(R.string.subject_icon_leaf)
    "globe" -> copyText(R.string.subject_icon_globe)
    "clock" -> copyText(R.string.subject_icon_clock)
    "code" -> copyText(R.string.subject_icon_code)
    "sport" -> copyText(R.string.subject_icon_sport)
    "music" -> copyText(R.string.subject_icon_music)
    "art" -> copyText(R.string.subject_icon_art)
    "tools" -> copyText(R.string.subject_icon_tools)
    "shield" -> copyText(R.string.subject_icon_shield)
    else -> copyText(R.string.subject_icon_book)
}

internal val subjectIcons = SubjectCatalog.builtIn.map { it.icon } + listOf(SubjectCatalog.DEFAULT_ICON)
