package app.schoolflow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.schoolflow.ai.*

@Composable
internal fun AiModelCatalogScreen(
    aiVm: AiViewModel,
    back: () -> Unit
) {
    val c = LocalFlow.current
    val settings by aiVm.settings.collectAsStateWithLifecycle()

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategory by rememberSaveable { mutableStateOf<ModelCategory?>(null) }

    val hasExperimental = settings.hasExperimentalAccess
    val matchingCloud = remember(searchQuery, hasExperimental, selectedCategory) {
        ModelRegistry.searchCloud(searchQuery, hasExperimental).filter { profile ->
            selectedCategory == null || profile.category == selectedCategory
        }
    }

    val cloudCategories = listOf(
        ModelCategory.OPENAI,
        ModelCategory.ANTHROPIC,
        ModelCategory.GOOGLE,
        ModelCategory.DEEPSEEK
    )

    Column(Modifier.fillMaxSize().background(c.background)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = FlowSpace.gutter)
                .padding(top = FlowSpace.gutter, bottom = FlowSpace.small),
            verticalArrangement = Arrangement.spacedBy(FlowSpace.small)
        ) {
            FlowTitle(
                "Каталог моделей",
                if (hasExperimental) "Выберите модель для общения"
                else "Режим Auto",
                back = back
            )
            if (hasExperimental) {
                Field(
                    label = "Поиск модели или разработчика",
                    value = searchQuery,
                    onChange = { searchQuery = it }
                )
            }
        }

        if (hasExperimental) {
            val options: List<ModelCategory?> = listOf(null) + ModelCategory.entries
            UnifiedSlidingSegmentedControl(
                options, selectedCategory, { selectedCategory = it },
                modifier = Modifier.padding(horizontal = FlowSpace.gutter).padding(bottom = FlowSpace.small),
                minSegmentWidth = 106.dp
            ) { category, _ ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (category != null) FlowIcon(category.glyph, LocalContentColor.current, Modifier.size(14.dp))
                    SegmentLabel(category?.title ?: "Все")
                }
            }
        }

        key(selectedCategory) {
            FlowPage(Modifier.weight(1f), itemSpacing = FlowSpace.small) {
                item("auto-mode-card") {
                    val isAutoActive = settings.useAutoMode || !hasExperimental
                    Panel(
                        Modifier
                            .clip(FlowShape.card)
                            .springClickable(pressedScale = 0.98f) {
                                aiVm.enableAutoMode()
                                back()
                            },
                        hero = isAutoActive
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                        ) {
                            Box(
                                Modifier.size(38.dp).clip(FlowShape.small)
                                    .background(if (isAutoActive) c.accent.copy(alpha = 0.16f) else c.raised),
                                contentAlignment = Alignment.Center
                            ) {
                                FlowIcon(Glyph.BRAND_AUTO, if (isAutoActive) c.accent else c.text, Modifier.size(20.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(AutoRequestRouter.MODE_TITLE, style = MaterialTheme.typography.titleMedium)
                                Caption(AutoRequestRouter.MODE_DESCRIPTION)
                            }
                            if (isAutoActive) FlowIcon(Glyph.CHECK, c.accent)
                        }
                    }
                }

                if (!hasExperimental) {
                    item("preview-banner") {
                        Panel {
                            Text("Тариф Free", style = MaterialTheme.typography.titleMedium)
                            Quiet("На бесплатном тарифе доступен режим Auto. Расширенный каталог моделей доступен с тарифами Lite, Pro и Ultra или по ключу Beta Premium Lifetime.")
                        }
                    }
                }

                if (hasExperimental) cloudCategories.forEach { category ->
                    val itemsForCategory = matchingCloud.filter { it.category == category }
                    if (itemsForCategory.isNotEmpty()) {
                        item("grp-${category.name}") {
                            Row(
                                Modifier.fillMaxWidth().padding(top = FlowSpace.small),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(FlowSpace.small)
                            ) {
                                FlowIcon(category.glyph, c.accent, Modifier.size(18.dp))
                                Section("${category.title} (${itemsForCategory.size})")
                            }
                        }
                        items(itemsForCategory, key = { it.id }) { profile ->
                            val isSelected = !settings.useAutoMode && settings.canonicalCloudProfileId == profile.id
                            Panel(
                                Modifier
                                    .clip(FlowShape.card)
                                    .springClickable(pressedScale = 0.98f) {
                                        aiVm.selectCloudProfile(profile.id)
                                        back()
                                    },
                                hero = isSelected
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(FlowSpace.compact)
                                ) {
                                    Box(
                                        Modifier.size(38.dp).clip(FlowShape.small)
                                            .background(if (isSelected) c.accent.copy(alpha = 0.16f) else c.raised),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        FlowIcon(profile.brandGlyph, if (isSelected) c.accent else c.text, Modifier.size(20.dp))
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            profile.displayName,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Quiet(profile.description)
                                    }
                                    if (isSelected) {
                                        FlowIcon(Glyph.CHECK, c.accent)
                                    }
                                }
                            }
                        }
                    }
                }

                if (matchingCloud.isEmpty()) {
                    item("empty-search") {
                        Empty(Glyph.SEARCH, "Модели не найдены", "Измените поисковый запрос или выберите другую категорию.")
                    }
                }
            }
        }
    }
}
