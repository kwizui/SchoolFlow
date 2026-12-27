package app.schoolflow.meals

import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * Moskvenok & School Meals domain models.
 * Keeps `MoskvenokCard` (pass/card entity) strictly separate from `MealsAccount` (billing account).
 * Also cleanly separates canteen complex meals (`MealComplex` / `MealReceivedItem`) from buffet
 * purchases (`BuffetPurchaseItem`), and Paid vs Preferential menus without guessing from price.
 */
@Serializable
data class MoskvenokCard(
    val id: String,
    val title: String,
    val cardNumberMasked: String = "",
    val statusLabel: String = "",
    val fields: List<Pair<String, String>> = emptyList(),
    val barcodePayload: String? = null,
    val validUntilMs: Long = 0L
)

@Serializable
data class MealsAccount(
    val contractId: String = "",
    val balanceRub: Double? = null,
    val dailyLimitRub: Double? = null,
    val balanceThresholdRub: Double? = null,
    val updatedAtMs: Long = 0L
)

@Serializable
enum class MealTransactionKind {
    PURCHASE,
    PREFERENTIAL,
    TOP_UP
}

@Serializable
enum class MealOrderScope {
    CANTEEN,
    BUFFET
}

@Serializable
data class MealReceiptItem(
    val name: String,
    val amount: Int = 1,
    val priceRub: Double? = null,
    val isComplex: Boolean = false
)

@Serializable
data class MealTransaction(
    val id: String,
    val title: String,
    val amountRub: Double,
    val dateIso: String,
    val timeLabel: String = "",
    val kind: MealTransactionKind = MealTransactionKind.PURCHASE,
    val scope: MealOrderScope = MealOrderScope.BUFFET,
    val statusLabel: String = "",
    val mealType: String = "",
    val items: List<MealReceiptItem> = emptyList()
)

@Serializable
data class MealPreorder(
    val id: String,
    val dateIso: String,
    val title: String,
    val dishes: List<String> = emptyList(),
    val priceRub: Double = 0.0,
    val status: Int = 0
)

@Serializable
data class MealMenuItem(
    val id: String,
    val category: String,
    val title: String,
    val description: String = "",
    val priceRub: Double? = null,
    val weight: String = "",
    val calories: String = ""
)

@Serializable
enum class MealMenuKind(val title: String) {
    PAID("Платное меню"),
    PREFERENTIAL("Льготное меню")
}

@Serializable
enum class MealMenuClassification {
    PAID,
    PREFERENTIAL,
    UNKNOWN
}

@Serializable
data class MealDish(
    val id: String = "",
    val name: String,
    val weight: String = "",
    val calories: String = "",
    val proteins: String = "",
    val fats: String = "",
    val carbohydrates: String = "",
    val priceRub: Double? = null,
    val description: String = "",
    val ingredients: String = ""
)

@Serializable
data class MealComplex(
    val id: String,
    val dateIso: String,
    val mealType: String,
    val title: String,
    val priceRub: Double? = null,
    val classification: MealMenuClassification = MealMenuClassification.UNKNOWN,
    val classifications: Set<MealMenuClassification> = emptySet(),
    val dishes: List<MealDish> = emptyList()
) {
    val dishCount: Int get() = dishes.size
    val effectiveClassifications: Set<MealMenuClassification>
        get() = classifications.ifEmpty {
            if (classification == MealMenuClassification.UNKNOWN) emptySet() else setOf(classification)
        }
}

@Serializable
data class MealsDayMenu(
    val dateIso: String,
    val menuKind: MealMenuKind,
    val complexes: List<MealComplex> = emptyList(),
    val unknownComplexCount: Int = 0,
    val status: MealsMenuStatus = MealsMenuStatus.LOADED,
    val fetchedAtMs: Long = 0L,
    val diagnosticMessage: String? = null
)

@Serializable
enum class MealsMenuStatus {
    LOADED,
    EMPTY,
    WEEKEND_OR_HOLIDAY,
    NO_PREFERENTIAL,
    SESSION_EXPIRED,
    RATE_LIMITED,
    NETWORK_ERROR,
    PARTIAL
}

@Serializable
enum class MealsErrorKind {
    NONE,
    NO_PROFILE,
    SESSION_EXPIRED,
    RATE_LIMITED,
    NETWORK_ERROR
}

@Serializable
data class SchoolVisitRecord(
    val dateIso: String,
    val timeIn: String = "",
    val timeOut: String = "",
    val durationLabel: String = "",
    val entranceName: String = ""
)

@Serializable
data class MealsSnapshot(
    val ownerKey: String,
    val accountId: String,
    val cards: List<MoskvenokCard> = emptyList(),
    val cardsRequiresPortalNotice: Boolean = false,
    val account: MealsAccount = MealsAccount(),
    val transactions: List<MealTransaction> = emptyList(),
    val preorders: List<MealPreorder> = emptyList(),
    val menuItems: List<MealMenuItem> = emptyList(),
    val visits: List<SchoolVisitRecord> = emptyList(),
    val isCurrentlyInSchool: Boolean? = null,
    val fetchedAtMs: Long = 0L,
    val balanceError: MealsErrorKind = MealsErrorKind.NONE,
    val ordersError: MealsErrorKind = MealsErrorKind.NONE,
    val loadedOrdersFromIso: String = "",
    val loadedOrdersToIso: String = ""
) {
    val hasAnyData: Boolean
        get() = cards.isNotEmpty() || account.balanceRub != null || transactions.isNotEmpty() ||
            preorders.isNotEmpty() || menuItems.isNotEmpty() || visits.isNotEmpty()

    val isPartialFailure: Boolean
        get() = (balanceError != MealsErrorKind.NONE) != (ordersError != MealsErrorKind.NONE)
}

@Serializable
internal data class MealsCacheStore(
    val snapshotsByKey: Map<String, MealsSnapshot> = emptyMap()
)

@Serializable
internal data class MealsMenuCacheStore(
    val menusByKey: Map<String, MealsDayMenu> = emptyMap()
)

enum class MealsSection(val title: String) {
    HOME("Главная"),
    CANTEEN("Столовая")
}

// Retained for backward compatibility with existing tests/references.
enum class TransactionsFilter(val title: String) {
    ALL("Все"),
    PURCHASES("Списания"),
    TOP_UPS("Пополнения")
}

data class MealsUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val offlineFallback: Boolean = false,
    val canLoad: Boolean = false,
    val snapshot: MealsSnapshot? = null,
    val selectedCardId: String? = null,
    val section: MealsSection = MealsSection.HOME,
    val selectedDateIso: String = LocalDate.now().toString(),
    val selectedMenuKind: MealMenuKind = MealMenuKind.PAID,
    val menuLoading: Boolean = false,
    val dayMenu: MealsDayMenu? = null,
    val txFilter: TransactionsFilter = TransactionsFilter.ALL,
    val errorKind: MealsErrorKind = MealsErrorKind.NONE,
    val errorMessage: String? = null
) {
    val selectedDate: LocalDate
        get() = runCatching { LocalDate.parse(selectedDateIso) }.getOrElse { LocalDate.now() }
}
