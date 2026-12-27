package app.schoolflow.meals

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.MeshAuthorizedHttp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.net.URLEncoder
import java.time.DayOfWeek
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authorized read-only client for verified МЭШ Meals & Entrance Pass endpoints:
 * - `api/food/meals/v3/clients/balance`
 * - `api/food/meals/v3/orders` (received canteen meals, buffet purchases & preorders)
 * - `api/food/meals/v3/menu/complexes` (fallback `/api/meals/v2/menu/complexes`)
 * - `api/food/meals/v3/menu/buffet` (fallback `/api/meals/v2/menu/buffet`)
 * - `api/pass/entrances/v1/visit_durations`
 * - `api/pass/entrances/v1/status`
 *
 * Strictly read-only: performs zero payments, top-ups, or card edits.
 * Paid vs Preferential classification relies strictly on explicit API flags/fields —
 * we NEVER infer preferential status solely from a missing or zero price and NEVER
 * substitute one menu type for the other.
 */
@Singleton
class MeshMealsClient @Inject constructor(
    private val http: MeshAuthorizedHttp
) {
    private fun enc(v: String): String = URLEncoder.encode(v, Charsets.UTF_8.name())

    suspend fun fetchSnapshot(
        ownerKey: String,
        account: DiaryAccountEntity,
        today: LocalDate = LocalDate.now(),
        ordersFrom: LocalDate = today.minusDays(60),
        ordersTo: LocalDate = today
    ): MealsSnapshot {
        val ctx = http.resolveStudentContext(account)
        val guid = ctx.personGuid
        val base = http.baseUrl()
        val nowMs = System.currentTimeMillis()
        if (guid.isBlank()) {
            return MealsSnapshot(
                ownerKey = ownerKey,
                accountId = account.id,
                cardsRequiresPortalNotice = true,
                fetchedAtMs = nowMs,
                balanceError = MealsErrorKind.NO_PROFILE,
                ordersError = MealsErrorKind.NO_PROFILE
            )
        }

        val clientIdsParam = enc("[{\"personId\":\"$guid\"}]")
        val clientObjParam = enc("{\"personId\":\"$guid\"}")
        val fromStr = ordersFrom.toString()
        val toStr = ordersTo.toString()
        val preorderToStr = maxOf(today, ordersTo).plusDays(14).toString()

        // 1. Billing account balance.
        var balanceError = MealsErrorKind.NONE
        val balanceResp = try {
            http.requestJson(
                account = account,
                url = "$base/api/food/meals/v3/clients/balance?clientIds=$clientIdsParam",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        } catch (_: IOException) {
            balanceError = MealsErrorKind.NETWORK_ERROR
            null
        }
        if (balanceResp != null && !balanceResp.isSuccessful) {
            balanceError = classifyHttpError(balanceResp)
        }
        val mealsAccount = parseBalance(balanceResp?.element, nowMs)

        // 2. Order history (received canteen meals + buffet purchases).
        var ordersError = MealsErrorKind.NONE
        val ordersResp = try {
            http.requestJson(
                account = account,
                url = "$base/api/food/meals/v3/orders?clientId=$clientObjParam&from=$fromStr&to=$toStr&limit=100",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        } catch (_: IOException) {
            ordersError = MealsErrorKind.NETWORK_ERROR
            null
        }
        if (ordersResp != null && !ordersResp.isSuccessful) {
            ordersError = classifyHttpError(ordersResp)
        }
        val transactions = parseTransactions(ordersResp?.element)

        // 3. Future preorders (`orderType=3`).
        val preordersResp = runCatching {
            http.requestJson(
                account = account,
                url = "$base/api/food/meals/v3/orders?clientId=$clientObjParam&from=$fromStr&to=$preorderToStr&limit=50&orderType=3&status=0&status=1&status=2&status=3",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        }.getOrNull()
        val preorders = parsePreorders(preordersResp?.element)

        // 4. Today's summary menu items (backward-compatible legacy field).
        val todayStr = today.toString()
        val menuItems = mutableListOf<MealMenuItem>()
        val cV3 = runCatching {
            http.requestJson(
                account = account,
                url = "$base/api/food/meals/v3/menu/complexes?clientId=$clientObjParam&from=$todayStr&to=$todayStr&withPreorder=in",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        }.getOrNull()
        if (cV3?.isSuccessful == true) {
            parseMenuJson(cV3.element, "Комплекс", menuItems)
        } else {
            val cV2 = runCatching {
                http.requestJson(
                    account = account,
                    url = "$base/api/meals/v2/menu/complexes?onDate=$todayStr&personId=${enc(guid)}",
                    profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                    subsystem = ctx.subsystem,
                    allowGateFallback = true
                )
            }.getOrNull()
            if (cV2?.isSuccessful == true) parseMenuJson(cV2.element, "Комплекс", menuItems)
        }

        val bV3 = runCatching {
            http.requestJson(
                account = account,
                url = "$base/api/food/meals/v3/menu/buffet?clientId=$clientObjParam&from=$todayStr&to=$todayStr&withFoodbox=in",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        }.getOrNull()
        if (bV3?.isSuccessful == true) {
            parseMenuJson(bV3.element, "Буфет", menuItems)
        } else {
            val bV2 = runCatching {
                http.requestJson(
                    account = account,
                    url = "$base/api/meals/v2/menu/buffet?onDate=$todayStr&personId=${enc(guid)}",
                    profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                    subsystem = ctx.subsystem,
                    allowGateFallback = true
                )
            }.getOrNull()
            if (bV2?.isSuccessful == true) parseMenuJson(bV2.element, "Буфет", menuItems)
        }

        // 5. Entrance turnstile visits (max 7 days per МЭШ request -> 4 x 7-day chunks).
        val allVisits = mutableListOf<SchoolVisitRecord>()
        var inferredInSchool: Boolean? = null
        for (chunk in 0 until 4) {
            val chunkTo = today.minusDays((chunk * 7).toLong())
            val chunkFrom = chunkTo.minusDays(6L)
            val visitsResp = runCatching {
                http.requestJson(
                    account = account,
                    url = "$base/api/pass/entrances/v1/visit_durations?personId=${enc(guid)}&from=$chunkFrom&to=$chunkTo",
                    profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                    subsystem = ctx.subsystem,
                    allowGateFallback = true
                )
            }.getOrNull()
            if (visitsResp?.isSuccessful == true) {
                val parsed = parseVisits(visitsResp.element)
                allVisits += parsed
                if (inferredInSchool == null) {
                    val todayVisit = parsed.firstOrNull { it.dateIso == todayStr }
                    if (todayVisit != null && todayVisit.timeOut == "В школе") inferredInSchool = true
                }
            }
        }
        val visits = allVisits
            .distinctBy { "${it.dateIso}|${it.timeIn}|${it.timeOut}" }
            .sortedWith(compareByDescending<SchoolVisitRecord> { it.dateIso }.thenByDescending { it.timeIn })

        val statusResp = runCatching {
            http.requestJson(
                account = account,
                url = "$base/api/pass/entrances/v1/status?personId=${enc(guid)}",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        }.getOrNull()
        val inSchool = parseInSchoolStatus(statusResp?.element) ?: inferredInSchool

        return MealsSnapshot(
            ownerKey = ownerKey,
            accountId = account.id,
            cards = emptyList(),
            cardsRequiresPortalNotice = true,
            account = mealsAccount,
            transactions = transactions,
            preorders = preorders,
            menuItems = menuItems.distinctBy { "${it.category}|${it.title}|${it.priceRub}" },
            visits = visits,
            isCurrentlyInSchool = inSchool,
            fetchedAtMs = nowMs,
            balanceError = balanceError,
            ordersError = ordersError,
            loadedOrdersFromIso = fromStr,
            loadedOrdersToIso = toStr
        )
    }

    /**
     * Fetches orders for a specific date range (e.g. when navigating to an older/newer week
     * outside the initial 60-day window).
     */
    suspend fun fetchOrdersForRange(
        account: DiaryAccountEntity,
        from: LocalDate,
        to: LocalDate
    ): Pair<List<MealTransaction>, MealsErrorKind> {
        val ctx = http.resolveStudentContext(account)
        val guid = ctx.personGuid
        if (guid.isBlank()) return emptyList<MealTransaction>() to MealsErrorKind.NO_PROFILE
        val clientObjParam = enc("{\"personId\":\"$guid\"}")
        val resp = try {
            http.requestJson(
                account = account,
                url = "${http.baseUrl()}/api/food/meals/v3/orders?clientId=$clientObjParam&from=$from&to=$to&limit=100",
                profileIdHeader = ctx.profileId.toString().takeIf { ctx.profileId > 0L },
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        } catch (_: IOException) {
            return emptyList<MealTransaction>() to MealsErrorKind.NETWORK_ERROR
        }
        if (!resp.isSuccessful) {
            return emptyList<MealTransaction>() to classifyHttpError(resp)
        }
        return parseTransactions(resp.element) to MealsErrorKind.NONE
    }

    /**
     * Fetches canteen menu strictly for [date] and [menuKind].
     * Never substitutes Paid for Preferential or vice versa, and never classifies
     * a complex as preferential merely because its price is missing or zero.
     */
    suspend fun fetchDayMenu(
        account: DiaryAccountEntity,
        date: LocalDate,
        menuKind: MealMenuKind,
        isHoliday: Boolean = false
    ): MealsDayMenu {
        val nowMs = System.currentTimeMillis()
        val dateIso = date.toString()
        val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        if (isHoliday || isWeekend) {
            return MealsDayMenu(
                dateIso = dateIso,
                menuKind = menuKind,
                status = MealsMenuStatus.WEEKEND_OR_HOLIDAY,
                fetchedAtMs = nowMs
            )
        }

        val ctx = http.resolveStudentContext(account)
        val guid = ctx.personGuid
        if (guid.isBlank()) {
            return MealsDayMenu(
                dateIso = dateIso,
                menuKind = menuKind,
                status = MealsMenuStatus.NETWORK_ERROR,
                fetchedAtMs = nowMs,
                diagnosticMessage = "Профиль учащегося не найден."
            )
        }

        val base = http.baseUrl()
        val clientObjParam = enc("{\"personId\":\"$guid\"}")
        val profileHdr = ctx.profileId.toString().takeIf { ctx.profileId > 0L }

        val v3Url = "$base/api/food/meals/v3/menu/complexes?clientId=$clientObjParam&from=$dateIso&to=$dateIso&withPreorder=in"
        val v3Resp = try {
            http.requestJson(
                account = account,
                url = v3Url,
                profileIdHeader = profileHdr,
                subsystem = ctx.subsystem,
                allowGateFallback = true
            )
        } catch (_: IOException) {
            return MealsDayMenu(
                dateIso = dateIso,
                menuKind = menuKind,
                status = MealsMenuStatus.NETWORK_ERROR,
                fetchedAtMs = nowMs,
                diagnosticMessage = "Не удалось загрузить меню. Проверьте подключение к интернету."
            )
        }

        val response = if (v3Resp.isSuccessful) {
            v3Resp
        } else if (v3Resp.statusCode == 401) {
            return MealsDayMenu(
                dateIso = dateIso,
                menuKind = menuKind,
                status = MealsMenuStatus.SESSION_EXPIRED,
                fetchedAtMs = nowMs,
                diagnosticMessage = "Сессия МЭШ истекла. Выполните вход заново."
            )
        } else if (v3Resp.statusCode == 429 || v3Resp.blockedByGate) {
            return MealsDayMenu(
                dateIso = dateIso,
                menuKind = menuKind,
                status = MealsMenuStatus.RATE_LIMITED,
                fetchedAtMs = nowMs,
                diagnosticMessage = "Слишком много запросов. Повторите позже."
            )
        } else {
            val v2Resp = try {
                http.requestJson(
                    account = account,
                    url = "$base/api/meals/v2/menu/complexes?onDate=$dateIso&personId=${enc(guid)}",
                    profileIdHeader = profileHdr,
                    subsystem = ctx.subsystem,
                    allowGateFallback = true
                )
            } catch (_: IOException) {
                return MealsDayMenu(
                    dateIso = dateIso,
                    menuKind = menuKind,
                    status = MealsMenuStatus.NETWORK_ERROR,
                    fetchedAtMs = nowMs,
                    diagnosticMessage = "Не удалось загрузить меню столовой."
                )
            }
            if (!v2Resp.isSuccessful) {
                val errStatus = when {
                    v2Resp.statusCode == 401 -> MealsMenuStatus.SESSION_EXPIRED
                    v2Resp.statusCode == 429 || v2Resp.blockedByGate -> MealsMenuStatus.RATE_LIMITED
                    v2Resp.statusCode == 404 -> if (menuKind == MealMenuKind.PREFERENTIAL) MealsMenuStatus.NO_PREFERENTIAL else MealsMenuStatus.EMPTY
                    else -> MealsMenuStatus.NETWORK_ERROR
                }
                return MealsDayMenu(
                    dateIso = dateIso,
                    menuKind = menuKind,
                    status = errStatus,
                    fetchedAtMs = nowMs
                )
            }
            v2Resp
        }

        val allComplexes = parseComplexes(response.element, dateIso)
        return filterMenuByKind(allComplexes, dateIso, menuKind, nowMs)
    }

    internal fun filterMenuByKind(
        allComplexes: List<MealComplex>,
        dateIso: String,
        menuKind: MealMenuKind,
        nowMs: Long
    ): MealsDayMenu {
        val targetClass = when (menuKind) {
            MealMenuKind.PAID -> MealMenuClassification.PAID
            MealMenuKind.PREFERENTIAL -> MealMenuClassification.PREFERENTIAL
        }
        val filtered = allComplexes.filter { targetClass in it.effectiveClassifications }
        val unknownCount = allComplexes.count { it.effectiveClassifications.isEmpty() }
        val status = when {
            filtered.isNotEmpty() && unknownCount > 0 -> MealsMenuStatus.PARTIAL
            filtered.isNotEmpty() -> MealsMenuStatus.LOADED
            menuKind == MealMenuKind.PREFERENTIAL -> MealsMenuStatus.NO_PREFERENTIAL
            unknownCount > 0 -> MealsMenuStatus.PARTIAL
            else -> MealsMenuStatus.EMPTY
        }
        val diag = when {
            filtered.isEmpty() && menuKind == MealMenuKind.PREFERENTIAL && unknownCount > 0 ->
                "Сервер МЭШ не передал явный признак льготного питания для этого меню."
            filtered.isEmpty() && menuKind == MealMenuKind.PAID && unknownCount > 0 ->
                "Сервер МЭШ не передал явный тип меню (платное или льготное)."
            else -> null
        }
        return MealsDayMenu(
            dateIso = dateIso,
            menuKind = menuKind,
            complexes = filtered,
            unknownComplexCount = unknownCount,
            status = status,
            fetchedAtMs = nowMs,
            diagnosticMessage = diag
        )
    }

    /**
     * Parses structured canteen complexes strictly preserving explicit Paid vs Preferential
     * metadata from the МЭШ payload. Never infers preferential status from absent/zero price.
     */
    internal fun parseComplexes(el: JsonElement?, fallbackDateIso: String): List<MealComplex> {
        if (el == null) return emptyList()
        val out = mutableListOf<MealComplex>()
        collectComplexes(el, fallbackDateIso, inheritedClass = null, inheritedDate = fallbackDateIso, out = out)
        return out.distinctBy { "${it.dateIso}|${it.id}|${it.mealType}|${it.title}|${it.classification}" }
    }

    private fun collectComplexes(
        el: JsonElement?,
        fallbackDateIso: String,
        inheritedClass: MealMenuClassification?,
        inheritedDate: String,
        out: MutableList<MealComplex>
    ) {
        when (el) {
            is JsonArray -> el.forEach { child ->
                collectComplexes(child, fallbackDateIso, inheritedClass, inheritedDate, out)
            }
            is JsonObject -> {
                val nodeDate = el.str("onDate").ifBlank { el.str("date") }.take(10).ifBlank { inheritedDate }
                val nodeClasses = detectMenuClassifications(el)
                val effectiveClasses = if (nodeClasses.isNotEmpty()) nodeClasses else inheritedClass?.let(::setOf).orEmpty()
                val singleInherited = if (effectiveClasses.size == 1) effectiveClasses.first() else inheritedClass

                val dishArr = (el["complexItems"] as? JsonArray)
                    ?: (el["dishes"] as? JsonArray)
                val nestedContainers = listOf("complexes", "items", "menu", "data", "menuItems", "days")
                    .mapNotNull { key -> key to (el[key] as? JsonArray ?: return@mapNotNull null) }

                val title = el.str("name").ifBlank { el.str("title") }
                val looksLikeComplex = title.isNotBlank() && (
                    dishArr != null ||
                        el.hasAny("price", "priceRub", "complexId", "mealType", "feedingType", "orderType", "menuType", "paymentTypes")
                    )

                if (looksLikeComplex) {
                    val dateIso = nodeDate.ifBlank { fallbackDateIso }
                    val dishes = parseDishes(dishArr)
                    val kindInt = el.int("kind")
                    val mealType = when (kindInt) {
                        0 -> "Завтрак"
                        1 -> "Второй завтрак"
                        2 -> "Обед"
                        3 -> "Полдник"
                        4 -> "Ужин"
                        else -> inferMealType(
                            el.str("mealType")
                                .ifBlank { el.str("feedingType") }
                                .ifBlank { el.str("category") }
                                .ifBlank { (el["feedingType"] as? JsonObject)?.str("name").orEmpty() }
                                .ifBlank { title }
                        )
                    }
                    val priceRub = parseMenuPriceRub(el)
                    val primaryCls = when {
                        effectiveClasses.size == 1 -> effectiveClasses.first()
                        MealMenuClassification.PAID in effectiveClasses -> MealMenuClassification.PAID
                        MealMenuClassification.PREFERENTIAL in effectiveClasses -> MealMenuClassification.PREFERENTIAL
                        else -> MealMenuClassification.UNKNOWN
                    }
                    val id = el.str("id").ifBlank { el.long("complexId")?.toString().orEmpty() }
                        .ifBlank { "${dateIso}_${mealType}_${title.hashCode()}" }
                    out += MealComplex(
                        id = id,
                        dateIso = dateIso,
                        mealType = mealType,
                        title = title,
                        priceRub = priceRub,
                        classification = primaryCls,
                        classifications = effectiveClasses,
                        dishes = dishes
                    )
                } else {
                    nestedContainers.forEach { (key, arr) ->
                        val nextClass = singleInherited ?: detectClassFromContainerKey(key)
                        arr.forEach { child ->
                            collectComplexes(child, fallbackDateIso, nextClass, nodeDate, out)
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    private fun detectClassFromContainerKey(key: String): MealMenuClassification? = when {
        key.contains("preferential", ignoreCase = true) || key.contains("free", ignoreCase = true) || key.contains("benefit", ignoreCase = true) ->
            MealMenuClassification.PREFERENTIAL
        key.contains("paid", ignoreCase = true) ->
            MealMenuClassification.PAID
        else -> null
    }

    /**
     * Explicit classification rules ONLY — price absence or `0` is strictly NOT treated
     * as preferential!
     * Verified against live МЭШ `api/food/meals/v3/menu/complexes`:
     * `paymentTypes` array encodes `0` = Preferential/Subsidized (matches `orders.orderType == 0`)
     * and `1` = Paid/Personal Account. A complex may list `[0, 1]` when available under both.
     */
    internal fun detectMenuClassifications(o: JsonObject): Set<MealMenuClassification> {
        val result = linkedSetOf<MealMenuClassification>()
        (o["paymentTypes"] as? JsonArray)?.forEach { el ->
            val p = el as? JsonPrimitive ?: return@forEach
            when (p.intOrNull) {
                0 -> result += MealMenuClassification.PREFERENTIAL
                1 -> result += MealMenuClassification.PAID
            }
        }
        if (result.isNotEmpty()) return result
        detectMenuClassification(o)?.let { result += it }
        return result
    }

    internal fun detectMenuClassification(o: JsonObject): MealMenuClassification? {
        // Explicit boolean flags.
        val boolPreferentialKeys = listOf("isPreferential", "preferential", "isFree", "free", "isSubsidized", "subsidized", "isBenefit", "benefit", "isPrivilege")
        for (k in boolPreferentialKeys) {
            val b = (o[k] as? JsonPrimitive)?.booleanOrNull ?: continue
            if (b) return MealMenuClassification.PREFERENTIAL
        }
        val boolPaidKeys = listOf("isPaid", "paid", "isCommercial")
        for (k in boolPaidKeys) {
            val b = (o[k] as? JsonPrimitive)?.booleanOrNull ?: continue
            if (b) return MealMenuClassification.PAID
        }
        // Explicit numeric `orderType`: in МЭШ meals v3 `0` = preferential, `1`/`2`/`3` = paid/preorder.
        o.int("orderType")?.let { ot ->
            return when (ot) {
                0 -> MealMenuClassification.PREFERENTIAL
                1, 2, 3 -> MealMenuClassification.PAID
                else -> null
            }
        }
        // Explicit string enum fields.
        val stringKeys = listOf("menuType", "tariffType", "complexType", "fundingType", "fundingSource", "paymentType", "benefitType", "category")
        for (k in stringKeys) {
            val v = (o[k] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
                .ifBlank { (o[k] as? JsonObject)?.str("code")?.lowercase().orEmpty() }
                .ifBlank { (o[k] as? JsonObject)?.str("name")?.lowercase().orEmpty() }
            if (v.isBlank()) continue
            if (
                "preferential" in v || "льгот" in v || "subsid" in v ||
                "budget" in v || "бюджет" in v || "free" in v || "бесплат" in v || "benefit" in v
            ) return MealMenuClassification.PREFERENTIAL
            if (
                "paid" in v || "платн" in v || "commercial" in v || "коммерч" in v || "preorder" in v
            ) return MealMenuClassification.PAID
        }
        return null
    }

    private fun parseDishes(arr: JsonArray?): List<MealDish> =
        arr.orEmpty().mapNotNull { el ->
            val wrapper = el as? JsonObject ?: return@mapNotNull null
            // МЭШ meals/v3 wraps each complex item inside `{"dish": {...}}`.
            val d = (wrapper["dish"] as? JsonObject) ?: wrapper
            val name = d.str("name").ifBlank { d.str("title") }
            if (name.isBlank()) return@mapNotNull null
            val rawWeight = d.str("weight").ifBlank {
                d.int("weight")?.takeIf { it > 0 }?.let { "$it г" }.orEmpty()
            }.ifBlank {
                d.int("mass")?.takeIf { it > 0 }?.let { "$it г" }.orEmpty()
            }.ifBlank {
                d.str("output").ifBlank { d.str("portion") }
            }
            val weight = if (rawWeight.isNotBlank() && rawWeight.all(Char::isDigit)) "$rawWeight г" else rawWeight
            val rawCal = d.str("calories").ifBlank { d.str("kcal") }
            val calNum = (d.dbl("calories") ?: d.dbl("kcal") ?: rawCal.replace(',', '.').toDoubleOrNull())
            val calories = when {
                calNum != null -> if (calNum > 0.0) "${calNum.toInt()} ккал" else ""
                else -> rawCal
            }
            val proteins = parseNutrient(d, listOf("protein", "proteins"), "Б")
            val fats = parseNutrient(d, listOf("fat", "fats"), "Ж")
            val carbs = parseNutrient(d, listOf("carbohydrates"), "У")
            val ingredients = d.str("ingredients").ifBlank { d.str("composition") }
            MealDish(
                id = d.str("id").ifBlank { d.long("dishId")?.toString().orEmpty() },
                name = name,
                weight = weight,
                calories = calories,
                proteins = proteins,
                fats = fats,
                carbohydrates = carbs,
                priceRub = parseMenuPriceRub(d),
                description = d.str("description"),
                ingredients = ingredients
            )
        }

    private fun parseNutrient(d: JsonObject, keys: List<String>, prefix: String): String {
        for (k in keys) {
            val num = d.dbl(k)
            if (num != null) return if (num > 0.0) formatNutrient(num, prefix) else ""
            val raw = d.str(k)
            if (raw.isNotBlank()) {
                val parsed = raw.replace(',', '.').toDoubleOrNull()
                return if (parsed != null) {
                    if (parsed > 0.0) formatNutrient(parsed, prefix) else ""
                } else {
                    raw
                }
            }
        }
        return ""
    }

    private fun formatNutrient(v: Double, prefix: String): String {
        val rounded = if (kotlin.math.abs(v - v.toLong()) < 0.05) v.toLong().toString() else String.format(java.util.Locale.forLanguageTag("ru-RU"), "%.1f", v)
        return "$prefix $rounded г"
    }

    private fun parseMenuPriceRub(o: JsonObject): Double? {
        val rubDirect = o.dbl("priceRub")?.takeIf { it > 0.0 }
        if (rubDirect != null) return rubDirect
        val rawPrice = o.int("price")?.takeIf { it > 0 }
        if (rawPrice != null) return rawPrice / 100.0
        return null
    }

    private fun inferMealType(raw: String): String {
        val low = raw.trim().lowercase()
        return when {
            "завтрак" in low || "breakfast" in low -> "Завтрак"
            "второй завтрак" in low -> "Второй завтрак"
            "обед" in low || "lunch" in low -> "Обед"
            "полдник" in low || "snack" in low -> "Полдник"
            "ужин" in low || "dinner" in low -> "Ужин"
            raw.isNotBlank() && raw.length <= 36 -> raw.trim()
            else -> "Питание"
        }
    }

    private fun classifyHttpError(resp: MeshAuthorizedHttp.HttpResponse): MealsErrorKind = when {
        resp.statusCode == 401 -> MealsErrorKind.SESSION_EXPIRED
        resp.statusCode == 429 || resp.blockedByGate -> MealsErrorKind.RATE_LIMITED
        else -> MealsErrorKind.NETWORK_ERROR
    }

    internal fun parseBalance(el: JsonElement?, nowMs: Long): MealsAccount {
        val arr = el as? JsonArray ?: return MealsAccount()
        val first = arr.firstOrNull() as? JsonObject ?: return MealsAccount()
        val rawBal = first.int("balance")
        val constraints = first["expenseConstraints"] as? JsonObject
        val contractId = first.str("contractId").ifBlank { first.long("contractId")?.toString().orEmpty() }
        return MealsAccount(
            contractId = contractId,
            balanceRub = rawBal?.let { it / 100.0 },
            dailyLimitRub = constraints?.dbl("expenseDayLimit")?.takeIf { it > 0.0 },
            balanceThresholdRub = constraints?.dbl("balanceThreshold")?.takeIf { it > 0.0 },
            updatedAtMs = nowMs
        )
    }

    internal fun parseTransactions(el: JsonElement?): List<MealTransaction> {
        val root = el as? JsonObject ?: return emptyList()
        val orders = root["orders"] as? JsonArray ?: return emptyList()
        return orders.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val orderId = o.long("orderId")?.toString() ?: o.str("orderId")
            val orderType = o.int("orderType") ?: 1
            val statusCode = o.int("status")
            val rawPrice = o.int("price") ?: o.int("totalPrice") ?: 0
            val priceRub = rawPrice / 100.0
            val rawDateTime = o.str("deliveredAt").ifBlank { o.str("createdAt") }.ifBlank { o.str("onDate") }
            val dateIso = rawDateTime.take(10)
            val timeLabel = if (rawDateTime.length >= 16 && rawDateTime[10] == 'T') rawDateTime.substring(11, 16) else ""
            val receiptItems = mutableListOf<MealReceiptItem>()
            val titles = mutableListOf<String>()
            var hasComplex = false
            var mealType = ""
            (o["items"] as? JsonArray).orEmpty().forEach { sub ->
                val so = sub as? JsonObject ?: return@forEach
                val complex = so["complex"] as? JsonObject
                if (complex != null) {
                    hasComplex = true
                    val cname = complex.str("name")
                    if (cname.isNotBlank()) {
                        titles += cname
                        if (mealType.isBlank()) mealType = inferMealType(cname)
                    }
                    (complex["complexItems"] as? JsonArray).orEmpty().forEach { ci ->
                        val co = ci as? JsonObject ?: return@forEach
                        val n = co.str("name")
                        if (n.isNotBlank()) {
                            receiptItems += MealReceiptItem(
                                name = n,
                                amount = co.int("amount") ?: 1,
                                priceRub = co.int("price")?.let { it / 100.0 },
                                isComplex = true
                            )
                        }
                    }
                }
                val dish = so["dish"] as? JsonObject
                if (dish != null) {
                    val dn = dish.str("name")
                    val amt = dish.int("amount") ?: 1
                    val dp = dish.int("price")?.let { it / 100.0 }
                    if (dn.isNotBlank()) {
                        titles += if (amt > 1) "$dn ×$amt" else dn
                        receiptItems += MealReceiptItem(name = dn, amount = amt, priceRub = dp, isComplex = false)
                    }
                }
            }
            val isPref = orderType == 0 || (priceRub <= 0.0 && hasComplex)
            val kind = when {
                rawPrice < 0 -> MealTransactionKind.TOP_UP
                orderType == 0 -> MealTransactionKind.PREFERENTIAL
                isPref -> MealTransactionKind.PREFERENTIAL
                else -> MealTransactionKind.PURCHASE
            }
            val scope = if (hasComplex || orderType == 0 || orderType == 3) {
                MealOrderScope.CANTEEN
            } else {
                MealOrderScope.BUFFET
            }
            val statusLabel = when {
                o.str("deliveredAt").isNotBlank() -> "Получено"
                statusCode == 3 || orderType == 3 -> "Предзаказ"
                statusCode == 4 -> "Отменено"
                statusCode == 2 -> "Выдан"
                else -> if (scope == MealOrderScope.CANTEEN) "Получено" else ""
            }
            val title = titles.distinct().joinToString(", ").ifBlank {
                when {
                    isPref -> "Льготное питание"
                    scope == MealOrderScope.CANTEEN -> "Питание в столовой"
                    else -> "Покупка в буфете"
                }
            }
            MealTransaction(
                id = orderId.ifBlank { "${dateIso}_${titles.hashCode()}" },
                title = title,
                amountRub = kotlin.math.abs(priceRub),
                dateIso = dateIso,
                timeLabel = timeLabel,
                kind = kind,
                scope = scope,
                statusLabel = statusLabel,
                mealType = if (scope == MealOrderScope.CANTEEN) mealType.ifBlank { inferMealType(title) } else "",
                items = receiptItems
            )
        }.sortedWith(compareByDescending<MealTransaction> { it.dateIso }.thenByDescending { it.timeLabel })
    }

    internal fun parsePreorders(el: JsonElement?): List<MealPreorder> {
        val root = el as? JsonObject ?: return emptyList()
        val orders = root["orders"] as? JsonArray ?: return emptyList()
        return orders.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val status = o.int("status") ?: 0
            if (status == 4) return@mapNotNull null
            val names = mutableListOf<String>()
            val dishes = mutableListOf<String>()
            (o["items"] as? JsonArray).orEmpty().forEach { sub ->
                val so = sub as? JsonObject ?: return@forEach
                val complex = so["complex"] as? JsonObject
                complex?.str("name")?.takeIf { it.isNotBlank() }?.let { names += it }
                (complex?.get("complexItems") as? JsonArray).orEmpty().forEach { ci ->
                    val co = ci as? JsonObject ?: return@forEach
                    co.str("name").takeIf { it.isNotBlank() }?.let { dishes += it }
                }
                (so["dish"] as? JsonObject)?.str("name")?.takeIf { it.isNotBlank() }?.let { dishes += it }
            }
            val dateIso = o.str("onDate").ifBlank { o.str("deliveredAt") }.ifBlank { o.str("createdAt") }.take(10)
            if (dateIso.isBlank()) return@mapNotNull null
            MealPreorder(
                id = o.long("orderId")?.toString().orEmpty().ifBlank { "$dateIso|${names.hashCode()}" },
                dateIso = dateIso,
                title = names.distinct().joinToString(", ").ifBlank { dishes.firstOrNull() ?: "Заказанный обед" },
                dishes = dishes.distinct(),
                priceRub = ((o.int("price") ?: o.int("totalPrice") ?: 0) / 100.0).coerceAtLeast(0.0),
                status = status
            )
        }.sortedBy { it.dateIso }
    }

    internal fun parseMenuJson(el: JsonElement?, category: String, out: MutableList<MealMenuItem>) {
        if (el == null) return
        val itemsArray: List<JsonElement> = when (el) {
            is JsonArray -> el
            is JsonObject -> listOf("items", "complexes", "dishes", "menu", "data")
                .firstNotNullOfOrNull { k -> el[k] as? JsonArray }
                .orEmpty()
            else -> emptyList()
        }
        itemsArray.forEachIndexed { idx, raw ->
            val o = raw as? JsonObject ?: return@forEachIndexed
            val title = o.str("name").ifBlank { o.str("title") }
            if (title.isBlank()) {
                listOf("items", "complexes", "dishes", "menuItems").forEach { k ->
                    parseMenuJson(o[k], category, out)
                }
                return@forEachIndexed
            }
            val priceRub = o.int("price")?.let { it / 100.0 }
                ?: o.dbl("priceRub")?.takeIf { it >= 0.0 }
            val subDishes = (o["complexItems"] as? JsonArray)
                ?: (o["items"] as? JsonArray)
                ?: (o["dishes"] as? JsonArray)
            val composition = subDishes.orEmpty().mapNotNull { sub ->
                (sub as? JsonObject)?.str("name")?.takeIf { it.isNotBlank() }
            }.joinToString(", ")
            val weight = o.str("weight").ifBlank { o.int("mass")?.let { "$it г" }.orEmpty() }
            val kcal = o.str("calories").ifBlank { o.dbl("kcal")?.let { "${it.toInt()} ккал" }.orEmpty() }
            out += MealMenuItem(
                id = o.str("id").ifBlank { "${category}_${idx}_${title.hashCode()}" },
                category = category,
                title = title,
                description = composition,
                priceRub = priceRub?.takeIf { it > 0.0 },
                weight = weight,
                calories = kcal
            )
        }
    }

    internal fun parseVisits(el: JsonElement?): List<SchoolVisitRecord> {
        val out = mutableListOf<SchoolVisitRecord>()
        val payloadArr = (el as? JsonObject)?.get("payload") as? JsonArray
        if (payloadArr != null) {
            payloadArr.forEach { dayEl ->
                val dayObj = dayEl as? JsonObject ?: return@forEach
                val dateIso = dayObj.str("date").take(10)
                if (dateIso.isBlank()) return@forEach
                val dayVisits = (dayObj["visits"] as? JsonArray).orEmpty()
                dayVisits.forEach { vEl ->
                    val v = vEl as? JsonObject ?: return@forEach
                    val rawIn = v.str("in").takeUnless { it == "-" }.orEmpty()
                    val rawOut = v.str("out").takeUnless { it == "-" }.orEmpty()
                    val incomplete = (v["isIncomplete"] as? JsonPrimitive)?.booleanOrNull == true
                    val dur = v.str("duration").takeUnless { it == "-" }.orEmpty()
                    out += SchoolVisitRecord(
                        dateIso = dateIso,
                        timeIn = extractTime(rawIn),
                        timeOut = if (incomplete && rawOut.isBlank()) "В школе" else extractTime(rawOut),
                        durationLabel = dur,
                        entranceName = v.str("address").ifBlank { v.str("buildingName") }
                    )
                }
            }
            return out.sortedWith(compareByDescending<SchoolVisitRecord> { it.dateIso }.thenByDescending { it.timeIn })
        }

        val rawList: List<JsonElement> = when (el) {
            is JsonArray -> el
            is JsonObject -> listOf("items", "visits", "data").firstNotNullOfOrNull { el[it] as? JsonArray }.orEmpty()
            else -> emptyList()
        }
        return rawList.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val dateIso = o.str("date").ifBlank { o.str("day") }.ifBlank { o.str("in") }.take(10)
            if (dateIso.isBlank()) return@mapNotNull null
            val timeIn = extractTime(o.str("in").ifBlank { o.str("in_time") }.ifBlank { o.str("firstEnterTime") }.takeUnless { it == "-" }.orEmpty())
            val timeOut = extractTime(o.str("out").ifBlank { o.str("out_time") }.ifBlank { o.str("lastExitTime") }.takeUnless { it == "-" }.orEmpty())
            val dur = o.str("duration").takeUnless { it == "-" }.orEmpty().ifBlank {
                val mins = o.int("duration_minutes") ?: o.int("durationMinutes") ?: 0
                if (mins > 0) "${mins / 60} ч ${mins % 60} мин" else ""
            }
            SchoolVisitRecord(
                dateIso = dateIso,
                timeIn = timeIn,
                timeOut = timeOut,
                durationLabel = dur,
                entranceName = o.str("address").ifBlank { o.str("buildingName") }
            )
        }.sortedByDescending { it.dateIso }
    }

    private fun extractTime(raw: String): String {
        val t = raw.trim()
        if (t.isBlank()) return ""
        val isoMatch = Regex("""T(\d{2}:\d{2})(?::\d{2})?""").find(t)
        if (isoMatch != null) return isoMatch.groupValues[1]
        val plainMatch = Regex("""(?:^|\s)(\d{2}:\d{2})(?::\d{2})?(?:$|\s)""").find(t)
        return plainMatch?.groupValues?.getOrNull(1) ?: t.take(5)
    }

    private fun parseInSchoolStatus(el: JsonElement?): Boolean? {
        val o = el as? JsonObject ?: return null
        return o["inSchool"]?.let { (it as? JsonPrimitive)?.booleanOrNull }
            ?: o["inside"]?.let { (it as? JsonPrimitive)?.booleanOrNull }
            ?: o["is_in_school"]?.let { (it as? JsonPrimitive)?.booleanOrNull }
    }

    private fun JsonObject.hasAny(vararg keys: String): Boolean = keys.any { containsKey(it) }
    private fun JsonObject.str(k: String): String =
        (get(k) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    private fun JsonObject.long(k: String): Long? =
        (get(k) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }
    private fun JsonObject.int(k: String): Int? =
        (get(k) as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.trim()?.toIntOrNull() }
    private fun JsonObject.dbl(k: String): Double? =
        (get(k) as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.trim()?.toDoubleOrNull() }
}
