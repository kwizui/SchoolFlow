package app.schoolflow.rating

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale
import kotlin.math.abs

/**
 * Deterministic multi-pass identity correlation engine with fixed-point constraint propagation
 * for МЭШ class ratings.
 *
 * Adapted and improved from MESH Expressive (`MeshRepository.resolveClassmateIdentity`,
 * `extractPersonNameFromJson`, `isCurrentUserRatingItem` — MIT License, Copyright (c) 2026 ametistik1337).
 *
 * Key mechanisms:
 * - Parses `persondata/v1` across lowercase (`lastname`/`firstname`/`patronymic`), snake_case,
 *   camelCase, and nested response envelopes.
 * - Merges `persons/rating` (paginated + academic-year fallback), `persons/search`, and
 *   `profiles/{id}/rewards` peers into one deduplicated roster without empty-key collisions.
 * - Picks the fullest non-abbreviated `firstName` and `lastName` across sources.
 * - Enforces strict 1-to-1 assignment (`usedRoster`) with fixed-point constraint propagation:
 *   iteratively applies unique partial/initial/surname/hyphenated matching and guarded 1-to-1
 *   bijection elimination (overall class rating only) until convergence.
 * - Reuses confirmed/high identities across subjects and periods strictly via hashed `anon:<hex>`
 *   slot IDs (no raw classmate GUIDs persisted on disk or uploaded to the backend).
 * - Projects clean deanonymized rows without exposing internal resolution stages in the UI.
 */
object ClassmateIdentityCorrelator {

    const val IDENTITY_CACHE_TTL_MS = 24 * 60 * 60_000L
    private const val OPT_IN_SCORE_TOLERANCE = 0.005

    private val edgePunctuation = charArrayOf(
        '.', ',', ';', ':', '·', '•', '…', '-', '–', '—', '(', ')', '[', ']', '"', '\'', '«', '»'
    )
    private val placeholderRegex = Regex("""^(ученик(\s+\d+)?|одноклассник|не\s+определ[её]н|вы)$""", RegexOption.IGNORE_CASE)
    private val ruLocale = Locale.forLanguageTag("ru-RU")

    data class ParsedPersonName(
        val firstName: String = "",
        val lastName: String = "",
        val patronymic: String = "",
        val fullNameFallback: String = ""
    ) {
        val displayName: String
            get() = when {
                firstName.isNotBlank() && lastName.isNotBlank() -> "$firstName $lastName"
                fullNameFallback.isNotBlank() -> fullNameFallback
                firstName.isNotBlank() -> firstName
                lastName.isNotBlank() -> lastName
                else -> ""
            }

        val isUseful: Boolean
            get() = isRealName(displayName)
    }

    sealed interface LookupOutcome {
        data class ProfileHit(
            val profileId: Long = 0L,
            val gamificationId: String = "",
            val firstName: String = "",
            val lastName: String = ""
        ) : LookupOutcome

        data class NameHit(
            val parsed: ParsedPersonName,
            val source: IdentitySource = IdentitySource.PERSON_DATA
        ) : LookupOutcome

        data object None : LookupOutcome
    }

    data class CorrelationResult(
        val identitiesBySlot: Map<String, ResolvedClassmateIdentity>,
        val stats: NamedRatingStats
    )

    data class NamedProjection(
        val rows: List<ClassRatingRow>,
        val optInOnlyEntries: List<OptInRatingEntry>,
        val stats: NamedRatingStats
    )

    fun cleanPart(raw: String?): String {
        val trimmed = raw.orEmpty()
            .replace('\u00A0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim(*edgePunctuation)
            .trim()
        return if (trimmed.any { it.isLetter() }) trimmed else ""
    }

    fun normalizeToken(raw: String?): String =
        cleanPart(raw)
            .lowercase(ruLocale)
            .replace('ё', 'е')
            .replace(Regex("""[\-–—]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    fun normalizeGamifId(raw: String?): String =
        raw.orEmpty().trim().uppercase(Locale.ROOT)

    fun isAbbreviated(raw: String?): Boolean {
        val cleaned = cleanPart(raw)
        if (cleaned.isEmpty()) return true
        val rawTrimmed = raw.orEmpty().trim()
        return cleaned.length == 1 || (rawTrimmed.endsWith(".") && cleaned.length <= 2)
    }

    fun isRealName(raw: String?): Boolean {
        val trimmed = raw.orEmpty().replace('\u00A0', ' ').trim()
        if (trimmed.isBlank()) return false
        if (!trimmed.any { it.isLetter() }) return false
        val stripped = trimmed.replace(Regex("""\s*\(вы\)\s*$""", RegexOption.IGNORE_CASE), "").trim()
        if (stripped.isBlank()) return false
        return !placeholderRegex.matches(stripped)
    }

    internal fun chooseFullerPart(primary: String?, secondary: String?): String {
        val a = cleanPart(primary)
        val b = cleanPart(secondary)
        if (a.isBlank()) return b
        if (b.isBlank()) return a
        val aAbbr = isAbbreviated(primary)
        val bAbbr = isAbbreviated(secondary)
        if (aAbbr && !bAbbr) return b
        if (!aAbbr && bAbbr) return a
        if (b.length == a.length && b.any { it == 'ё' || it == 'Ё' } && a.none { it == 'ё' || it == 'Ё' }) return b
        return if (b.length > a.length) b else a
    }

    private fun JsonObject.strOrBlank(vararg keys: String): String {
        for (k in keys) {
            val v = (get(k) as? JsonPrimitive)?.contentOrNull?.trim()
            if (!v.isNullOrBlank()) return v
        }
        return ""
    }

    /**
     * Parses a student name from `api/persondata/v1/persons/{personId}` or nested envelopes.
     * Supports lowercase (`lastname`/`firstname`/`patronymic`), snake_case, and camelCase keys.
     */
    fun extractPersonNameFromJson(element: JsonElement?): ParsedPersonName {
        val root = element as? JsonObject ?: return ParsedPersonName()
        val obj = listOf("person", "data", "payload", "profile", "student")
            .firstNotNullOfOrNull { key -> root[key] as? JsonObject }
            ?: root
        val last = cleanPart(obj.strOrBlank("last_name", "lastName", "lastname", "surname"))
        val first = cleanPart(obj.strOrBlank("first_name", "firstName", "firstname", "given_name", "givenName"))
        val patronymic = cleanPart(obj.strOrBlank("middle_name", "middleName", "patronymic"))
        val rawFull = obj.strOrBlank("full_name", "fullName", "fio", "short_name", "shortName", "name")
            .replace('\u00A0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        val fallback = rawFull.takeIf(::isRealName).orEmpty()
        return ParsedPersonName(
            firstName = first,
            lastName = last,
            patronymic = patronymic,
            fullNameFallback = fallback
        )
    }

    /**
     * Merges roster entries from `persons/rating`, `persons/search`, and `profiles/{id}/rewards`
     * into one deduplicated class roster. Ignores `profileId <= 0` and blank `gamificationId`.
     */
    fun mergeRoster(
        ratingItems: List<ClassRosterEntry>,
        searchItems: List<ClassRosterEntry>,
        extraItems: List<ClassRosterEntry> = emptyList()
    ): List<ClassRosterEntry> {
        val merged = mutableListOf<ClassRosterEntry>()
        val byPid = mutableMapOf<Long, Int>()
        val byGamif = mutableMapOf<String, Int>()

        fun upsert(raw: ClassRosterEntry) {
            val pid = raw.profileId.takeIf { it > 0L } ?: 0L
            val gamif = normalizeGamifId(raw.gamificationId)
            val first = cleanPart(raw.firstName)
            val last = cleanPart(raw.lastName)
            if (pid == 0L && gamif.isEmpty() && first.isEmpty() && last.isEmpty()) return

            val existingIdx = (pid.takeIf { it > 0L }?.let { byPid[it] })
                ?: (gamif.takeIf { it.isNotEmpty() }?.let { byGamif[it] })

            if (existingIdx != null) {
                val cur = merged[existingIdx]
                val nextPid = if (cur.profileId > 0L) cur.profileId else pid
                val nextGamif = cur.gamificationId.ifBlank { gamif }
                val updated = cur.copy(
                    profileId = nextPid,
                    gamificationId = nextGamif,
                    firstName = chooseFullerPart(cur.firstName, raw.firstName),
                    lastName = chooseFullerPart(cur.lastName, raw.lastName),
                    isBirthdayToday = cur.isBirthdayToday || raw.isBirthdayToday
                )
                merged[existingIdx] = updated
                if (nextPid > 0L) byPid[nextPid] = existingIdx
                if (nextGamif.isNotEmpty()) byGamif[nextGamif] = existingIdx
            } else {
                val idx = merged.size
                merged += ClassRosterEntry(
                    profileId = pid,
                    gamificationId = gamif,
                    firstName = first,
                    lastName = last,
                    isBirthdayToday = raw.isBirthdayToday
                )
                if (pid > 0L) byPid[pid] = idx
                if (gamif.isNotEmpty()) byGamif[gamif] = idx
            }
        }

        ratingItems.forEach(::upsert)
        searchItems.forEach(::upsert)
        extraItems.forEach(::upsert)
        return merged
    }

    /**
     * Exact current-user match preserving namesake protection:
     * prefers IDs (`gamificationId`, `profileId`); falls back to full name only when both IDs are absent.
     */
    fun isCurrentUserRosterEntry(
        entry: ClassRosterEntry,
        myGamificationId: String,
        myProfileId: Long,
        myFirstName: String,
        myLastName: String
    ): Boolean {
        val normMyGamif = normalizeGamifId(myGamificationId)
        val normEntryGamif = normalizeGamifId(entry.gamificationId)
        if (normMyGamif.isNotEmpty() && normEntryGamif.isNotEmpty()) {
            return normMyGamif == normEntryGamif
        }
        if (myProfileId > 0L && entry.profileId > 0L) {
            return myProfileId == entry.profileId
        }
        val mf = normalizeToken(myFirstName)
        val ml = normalizeToken(myLastName)
        val ef = normalizeToken(entry.firstName)
        val el = normalizeToken(entry.lastName)
        return normMyGamif.isEmpty() && myProfileId <= 0L && mf.isNotEmpty() && ml.isNotEmpty() && mf == ef && ml == el
    }

    private fun nameTokens(raw: String): Set<String> =
        normalizeToken(raw).split(' ').filter { it.isNotBlank() }.toSet()

    private fun formatFullName(first: String, last: String, fallback: String = ""): String {
        val f = cleanPart(first)
        val l = cleanPart(last)
        return when {
            f.isNotBlank() && l.isNotBlank() -> "$f $l"
            fallback.isNotBlank() -> fallback.trim()
            f.isNotBlank() -> f
            l.isNotBlank() -> l
            else -> ""
        }
    }

    private fun splitDisplayNamePair(raw: String): Pair<String, String> {
        val parts = raw.replace('\u00A0', ' ').trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
        return if (parts.size >= 2) parts[0] to parts[1] else parts.firstOrNull().orEmpty() to ""
    }

    private fun matchesFullNameOrderInsensitive(a: String, bFirst: String, bLast: String): Boolean {
        val afTokens = normalizeToken(bFirst).split(' ').filter { it.isNotBlank() }
        val alTokens = normalizeToken(bLast).split(' ').filter { it.isNotBlank() }
        if (afTokens.isEmpty() || alTokens.isEmpty()) return false
        val expected = (afTokens + alTokens).toSet()
        val tokens = nameTokens(a)
        if (tokens.size < expected.size) return false
        return if (tokens.size == expected.size) {
            tokens == expected
        } else {
            // Handles "Фамилия Имя Отчество" and hyphenated compound names cleanly.
            expected.all { it in tokens }
        }
    }

    private fun tokenMatches(rawPart: String, normPart: String, targetNorm: String): Boolean {
        if (normPart.isEmpty() || targetNorm.isEmpty()) return false
        if (normPart == targetNorm) return true
        return isAbbreviated(rawPart) && targetNorm.startsWith(normPart)
    }

    private fun matchesNameCandidate(
        rawFirst: String,
        rawLast: String,
        rawFullFallback: String,
        candidate: ClassRosterEntry
    ): Boolean {
        val cf = normalizeToken(candidate.firstName)
        val cl = normalizeToken(candidate.lastName)
        if (cf.isEmpty() && cl.isEmpty()) return false

        val f = normalizeToken(rawFirst)
        val l = normalizeToken(rawLast)

        if (f.isNotEmpty() && l.isNotEmpty()) {
            // Direct or reversed order, supporting initials on either or both parts ("Иван П.", "П. Иван", "И. П.").
            if (tokenMatches(rawFirst, f, cf) && tokenMatches(rawLast, l, cl)) return true
            if (tokenMatches(rawFirst, f, cl) && tokenMatches(rawLast, l, cf)) return true
            return false
        }

        if (rawFullFallback.isNotBlank()) {
            if (matchesFullNameOrderInsensitive(rawFullFallback, candidate.firstName, candidate.lastName)) return true
            val parts = splitDisplayNamePair(rawFullFallback)
            val pf = normalizeToken(parts.first)
            val pl = normalizeToken(parts.second)
            if (pf.isNotEmpty() && pl.isNotEmpty()) {
                if (tokenMatches(parts.first, pf, cf) && tokenMatches(parts.second, pl, cl)) return true
                if (tokenMatches(parts.first, pf, cl) && tokenMatches(parts.second, pl, cf)) return true
                return false
            }
            if (pf.isNotEmpty() && pl.isEmpty()) {
                return pf == cf || pf == cl
            }
            return false
        }

        // Single token (first name or surname only): eligible strictly when unique among unclaimed roster entries.
        val single = f.ifEmpty { l }
        val rawSingle = if (f.isNotEmpty()) rawFirst else rawLast
        return single.isNotEmpty() && !isAbbreviated(rawSingle) && (single == cf || single == cl)
    }

    private fun hasAbbreviatedParts(parsed: ParsedPersonName): Boolean =
        isAbbreviated(parsed.firstName) ||
            (parsed.lastName.isNotBlank() && isAbbreviated(parsed.lastName)) ||
            (parsed.firstName.isBlank() && parsed.lastName.isBlank() &&
                parsed.fullNameFallback.split(' ').any { it.endsWith(".") && it.length <= 3 })

    private fun isIncompleteName(parsed: ParsedPersonName): Boolean {
        val hasBothParts = parsed.firstName.isNotBlank() && parsed.lastName.isNotBlank()
        val hasMultiWordFallback = parsed.fullNameFallback.trim().split(Regex("""\s+""")).count { it.isNotBlank() } >= 2
        return hasAbbreviatedParts(parsed) || (!hasBothParts && !hasMultiWordFallback)
    }

    /**
     * Runs the deterministic correlation pipeline with fixed-point AC-3 constraint propagation.
     */
    fun correlate(
        members: List<ClassRatingMember>,
        lookupResults: Map<String, LookupOutcome>,
        cachedIdentities: Map<String, ResolvedClassmateIdentity> = emptyMap(),
        roster: List<ClassRosterEntry> = emptyList(),
        myDisplayName: String = "",
        myProfileId: Long = 0L,
        myGamificationId: String = "",
        allowBijectionElimination: Boolean = false,
        hiddenSlotIds: Set<String> = emptySet(),
        gamificationAvailable: Boolean = true,
        personDataAvailable: Boolean = true,
        rateLimited: Boolean = false,
        statusNote: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CorrelationResult {
        if (members.isEmpty()) {
            return CorrelationResult(
                identitiesBySlot = emptyMap(),
                stats = NamedRatingStats(
                    totalSlots = 0,
                    resolvedCount = 0,
                    rosterCount = roster.size,
                    gamificationAvailable = gamificationAvailable,
                    personDataAvailable = personDataAvailable,
                    rateLimited = rateLimited,
                    statusNote = statusNote
                )
            )
        }

        val resolved = linkedMapOf<String, ResolvedClassmateIdentity>()
        val usedRoster = mutableSetOf<Int>()
        val rosterByPid = roster.withIndex()
            .filter { it.value.profileId > 0L }
            .groupBy({ it.value.profileId }, { it.index })
        val rosterByGamif = roster.withIndex()
            .filter { normalizeGamifId(it.value.gamificationId).isNotEmpty() }
            .groupBy({ normalizeGamifId(it.value.gamificationId) }, { it.index })

        val (myFirstRaw, myLastRaw) = splitDisplayNamePair(myDisplayName)

        // Pass 0: Current user (always confirmed and claims matching roster entry safely).
        members.filter { it.isCurrentUser }.forEach { me ->
            val label = me.displayName.takeIf(::isRealName)
                ?: myDisplayName.takeIf(::isRealName)
                ?: "Вы"
            val (df, dl) = splitDisplayNamePair(label)
            resolved[me.anonymousSlotId] = ResolvedClassmateIdentity(
                anonymousSlotId = me.anonymousSlotId,
                displayName = label,
                firstName = df,
                lastName = dl,
                source = IdentitySource.SELF,
                confidence = IdentityConfidence.CONFIRMED,
                resolvedAtMs = nowMs,
                imageId = me.imageId
            )
            val rosterMatches = roster.withIndex().filter { (idx, entry) ->
                idx !in usedRoster && isCurrentUserRosterEntry(
                    entry = entry,
                    myGamificationId = myGamificationId,
                    myProfileId = myProfileId,
                    myFirstName = myFirstRaw.ifBlank { df },
                    myLastName = myLastRaw.ifBlank { dl }
                )
            }
            if (rosterMatches.size == 1) {
                usedRoster += rosterMatches.single().index
            } else if (rosterMatches.size > 1) {
                val byId = rosterMatches.firstOrNull { (_, e) ->
                    (myGamificationId.isNotBlank() && normalizeGamifId(e.gamificationId) == normalizeGamifId(myGamificationId)) ||
                        (myProfileId > 0L && e.profileId == myProfileId)
                }
                if (byId != null) usedRoster += byId.index
            }
        }

        // Pass 0.5: Lock Skull Flow Pro+/Developer hidden slots before any cache, lookup, or inference.
        members.filter { !it.isCurrentUser && it.anonymousSlotId in hiddenSlotIds }.forEach { hidden ->
            resolved[hidden.anonymousSlotId] = ResolvedClassmateIdentity(
                anonymousSlotId = hidden.anonymousSlotId,
                displayName = "Скрыт",
                source = IdentitySource.HIDDEN,
                confidence = IdentityConfidence.CONFIRMED,
                resolvedAtMs = nowMs,
                imageId = hidden.imageId
            )
        }

        val freshCache = cachedIdentities.filterValues { entry ->
            entry.confidence in setOf(IdentityConfidence.CONFIRMED, IdentityConfidence.HIGH) &&
                isRealName(entry.displayName) &&
                (entry.resolvedAtMs <= 0L || (nowMs - entry.resolvedAtMs) < IDENTITY_CACHE_TTL_MS)
        }

        // Pass 1: Exact ID join via gamification/profiles + merged roster.
        for (member in members) {
            if (member.anonymousSlotId in resolved) continue
            val outcome = lookupResults[member.anonymousSlotId]
            if (outcome is LookupOutcome.ProfileHit) {
                val pidCandidates = outcome.profileId.takeIf { it > 0L }
                    ?.let { rosterByPid[it].orEmpty().filter { idx -> idx !in usedRoster } }
                    .orEmpty()
                val gamifKey = normalizeGamifId(outcome.gamificationId)
                val gamifCandidates = gamifKey.takeIf { it.isNotEmpty() }
                    ?.let { rosterByGamif[it].orEmpty().filter { idx -> idx !in usedRoster } }
                    .orEmpty()
                val matchedIdx = when {
                    pidCandidates.size == 1 -> pidCandidates.single()
                    gamifCandidates.size == 1 -> gamifCandidates.single()
                    else -> null
                }
                if (matchedIdx != null) {
                    usedRoster += matchedIdx
                    val cm = roster[matchedIdx]
                    val first = chooseFullerPart(outcome.firstName, cm.firstName)
                    val last = chooseFullerPart(outcome.lastName, cm.lastName)
                    val full = formatFullName(first, last)
                    if (isRealName(full)) {
                        val isExactComplete = !isAbbreviated(first) && last.isNotBlank() && !isAbbreviated(last)
                        resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                            anonymousSlotId = member.anonymousSlotId,
                            displayName = full,
                            firstName = first,
                            lastName = last,
                            source = if (isExactComplete && outcome.firstName.isBlank()) {
                                IdentitySource.ROSTER_EXACT_MATCH
                            } else {
                                IdentitySource.GAMIFICATION_PROFILE
                            },
                            confidence = IdentityConfidence.CONFIRMED,
                            resolvedAtMs = nowMs,
                            imageId = member.imageId
                        )
                    }
                } else {
                    val full = formatFullName(outcome.firstName, outcome.lastName)
                    if (isRealName(full) && outcome.lastName.isNotBlank() && !isAbbreviated(outcome.lastName)) {
                        resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                            anonymousSlotId = member.anonymousSlotId,
                            displayName = full,
                            firstName = cleanPart(outcome.firstName),
                            lastName = cleanPart(outcome.lastName),
                            source = IdentitySource.GAMIFICATION_PROFILE,
                            confidence = IdentityConfidence.CONFIRMED,
                            resolvedAtMs = nowMs,
                            imageId = member.imageId
                        )
                    }
                }
            }
        }

        // Pass 2: PersonData exact hits (and cached CONFIRMED hits) + unique roster reconciliation.
        for (member in members) {
            if (member.anonymousSlotId in resolved) continue
            val outcome = lookupResults[member.anonymousSlotId]
            val parsed: ParsedPersonName?
            val source: IdentitySource
            val resolvedTs: Long

            when {
                outcome is LookupOutcome.NameHit && outcome.parsed.isUseful -> {
                    parsed = outcome.parsed
                    source = outcome.source
                    resolvedTs = nowMs
                }
                freshCache[member.anonymousSlotId]?.confidence == IdentityConfidence.CONFIRMED -> {
                    val c = freshCache.getValue(member.anonymousSlotId)
                    parsed = ParsedPersonName(c.firstName, c.lastName, fullNameFallback = c.displayName)
                    source = c.source
                    resolvedTs = c.resolvedAtMs.takeIf { it > 0L } ?: nowMs
                }
                else -> {
                    parsed = null
                    source = IdentitySource.UNRESOLVED
                    resolvedTs = nowMs
                }
            }

            if (parsed != null) {
                val exactMatches = roster.withIndex().filter { (idx, cm) ->
                    idx !in usedRoster && (
                        (parsed.firstName.isNotBlank() && parsed.lastName.isNotBlank() &&
                            !hasAbbreviatedParts(parsed) &&
                            ((normalizeToken(parsed.firstName) == normalizeToken(cm.firstName) &&
                                normalizeToken(parsed.lastName) == normalizeToken(cm.lastName)) ||
                                (normalizeToken(parsed.firstName) == normalizeToken(cm.lastName) &&
                                    normalizeToken(parsed.lastName) == normalizeToken(cm.firstName)))) ||
                            (parsed.fullNameFallback.isNotBlank() &&
                                matchesFullNameOrderInsensitive(parsed.fullNameFallback, cm.firstName, cm.lastName))
                        )
                }
                if (exactMatches.size == 1) {
                    val (idx, cm) = exactMatches.single()
                    usedRoster += idx
                    val first = chooseFullerPart(parsed.firstName, cm.firstName)
                    val last = chooseFullerPart(parsed.lastName, cm.lastName)
                    val full = formatFullName(first, last, parsed.fullNameFallback)
                    resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                        anonymousSlotId = member.anonymousSlotId,
                        displayName = full,
                        firstName = first,
                        lastName = last,
                        source = source,
                        confidence = IdentityConfidence.CONFIRMED,
                        resolvedAtMs = resolvedTs,
                        imageId = member.imageId
                    )
                } else if (!isIncompleteName(parsed) || roster.isEmpty()) {
                    val full = parsed.displayName
                    if (isRealName(full)) {
                        val (df, dl) = if (parsed.firstName.isNotBlank() || parsed.lastName.isNotBlank()) {
                            cleanPart(parsed.firstName) to cleanPart(parsed.lastName)
                        } else {
                            splitDisplayNamePair(full)
                        }
                        resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                            anonymousSlotId = member.anonymousSlotId,
                            displayName = full,
                            firstName = df,
                            lastName = dl,
                            source = source,
                            confidence = IdentityConfidence.CONFIRMED,
                            resolvedAtMs = resolvedTs,
                            imageId = member.imageId
                        )
                    }
                }
            }
        }

        // Pass 3: Cached HIGH matches (if not colliding with already claimed roster/names).
        val usedFullNames = resolved.values.mapNotNull { id ->
            id.displayName.takeIf(::isRealName)?.let { nameTokens(it) }?.takeIf { it.isNotEmpty() }
        }.toMutableSet()
        for (member in members) {
            if (member.anonymousSlotId in resolved) continue
            val cached = freshCache[member.anonymousSlotId] ?: continue
            if (cached.confidence != IdentityConfidence.HIGH) continue
            val tokens = nameTokens(cached.displayName)
            if (tokens.isEmpty() || tokens in usedFullNames) continue
            val rosterMatch = roster.withIndex().filter { (idx, cm) ->
                idx !in usedRoster && matchesFullNameOrderInsensitive(cached.displayName, cm.firstName, cm.lastName)
            }
            if (rosterMatch.size == 1) usedRoster += rosterMatch.single().index
            usedFullNames += tokens
            resolved[member.anonymousSlotId] = cached.copy(imageId = member.imageId ?: cached.imageId)
        }

        // Pass 4: Fixed-point constraint propagation (AC-3 style):
        // repeatedly applies unique partial/initial/surname matching AND guarded 1:1 elimination
        // so claiming one classmate cascades to unlock previously ambiguous classmates.
        var changed = true
        var iterations = 0
        val maxIterations = members.size + 4
        while (changed && iterations++ < maxIterations) {
            changed = false

            // 4a. Unique partial/initial/surname-only match against unclaimed roster entries.
            for (member in members) {
                if (member.anonymousSlotId in resolved) continue
                val outcome = lookupResults[member.anonymousSlotId] ?: continue
                val (pf, pl, pFull) = when (outcome) {
                    is LookupOutcome.ProfileHit -> Triple(outcome.firstName, outcome.lastName, "")
                    is LookupOutcome.NameHit -> Triple(outcome.parsed.firstName, outcome.parsed.lastName, outcome.parsed.fullNameFallback)
                    LookupOutcome.None -> continue
                }
                if (pf.isBlank() && pl.isBlank() && pFull.isBlank()) continue

                val candidates = roster.withIndex().filter { (idx, cm) ->
                    idx !in usedRoster && matchesNameCandidate(pf, pl, pFull, cm)
                }
                if (candidates.size == 1) {
                    val (idx, cm) = candidates.single()
                    val first = chooseFullerPart(pf, cm.firstName)
                    val last = chooseFullerPart(pl, cm.lastName)
                    val full = formatFullName(first, last)
                    if (isRealName(full)) {
                        usedRoster += idx
                        usedFullNames += nameTokens(full)
                        resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                            anonymousSlotId = member.anonymousSlotId,
                            displayName = full,
                            firstName = first,
                            lastName = last,
                            source = IdentitySource.ROSTER_PARTIAL_MATCH,
                            confidence = IdentityConfidence.HIGH,
                            resolvedAtMs = nowMs,
                            imageId = member.imageId
                        )
                        changed = true
                    }
                }
            }

            // 4b. Guarded 1-to-1 pigeonhole elimination (overall class rating ONLY, disabled when hidden slots exist).
            if (allowBijectionElimination && hiddenSlotIds.isEmpty() && roster.isNotEmpty() && roster.size == members.size) {
                val unresolvedSlots = members.filter { it.anonymousSlotId !in resolved }
                val unclaimedRoster = roster.withIndex().filter { it.index !in usedRoster }
                if (unresolvedSlots.size == 1 && unclaimedRoster.size == 1) {
                    val slot = unresolvedSlots.single()
                    val (idx, cm) = unclaimedRoster.single()
                    val full = formatFullName(cm.firstName, cm.lastName)
                    if (isRealName(full)) {
                        usedRoster += idx
                        usedFullNames += nameTokens(full)
                        resolved[slot.anonymousSlotId] = ResolvedClassmateIdentity(
                            anonymousSlotId = slot.anonymousSlotId,
                            displayName = full,
                            firstName = cm.firstName,
                            lastName = cm.lastName,
                            source = IdentitySource.UNIQUE_REMAINING,
                            confidence = IdentityConfidence.INFERRED,
                            resolvedAtMs = nowMs,
                            imageId = slot.imageId
                        )
                        changed = true
                    }
                }
            }
        }

        // Pass 5: Preserve ambiguous partial real names (e.g. "Александр П.") rather than losing them.
        for (member in members) {
            if (member.anonymousSlotId in resolved) continue
            val outcome = lookupResults[member.anonymousSlotId]
            val rawLabel = when (outcome) {
                is LookupOutcome.ProfileHit -> formatFullName(outcome.firstName, outcome.lastName)
                is LookupOutcome.NameHit -> formatFullName(outcome.parsed.firstName, outcome.parsed.lastName, outcome.parsed.fullNameFallback)
                else -> ""
            }
            if (isRealName(rawLabel)) {
                val (df, dl) = splitDisplayNamePair(rawLabel)
                resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                    anonymousSlotId = member.anonymousSlotId,
                    displayName = rawLabel,
                    firstName = df,
                    lastName = dl,
                    source = if (outcome is LookupOutcome.ProfileHit) IdentitySource.GAMIFICATION_PROFILE else IdentitySource.PERSON_DATA,
                    confidence = IdentityConfidence.HIGH,
                    resolvedAtMs = nowMs,
                    imageId = member.imageId
                )
            }
        }

        // Pass 6: Fill remaining unresolved slots neutrally (never fabricate "Ученик N").
        for (member in members) {
            if (member.anonymousSlotId !in resolved) {
                resolved[member.anonymousSlotId] = ResolvedClassmateIdentity(
                    anonymousSlotId = member.anonymousSlotId,
                    displayName = "Одноклассник",
                    source = IdentitySource.UNRESOLVED,
                    confidence = IdentityConfidence.UNKNOWN,
                    resolvedAtMs = 0L,
                    imageId = member.imageId
                )
            }
        }

        val resolvedCount = resolved.values.count { it.source != IdentitySource.UNRESOLVED }
        val confirmedCount = resolved.values.count { it.confidence == IdentityConfidence.CONFIRMED }
        val inferredCount = resolved.values.count {
            it.confidence == IdentityConfidence.HIGH || it.confidence == IdentityConfidence.INFERRED
        }
        return CorrelationResult(
            identitiesBySlot = resolved,
            stats = NamedRatingStats(
                totalSlots = members.size,
                resolvedCount = resolvedCount,
                confirmedCount = confirmedCount,
                inferredCount = inferredCount,
                rosterCount = roster.size,
                gamificationAvailable = gamificationAvailable,
                personDataAvailable = personDataAvailable,
                rateLimited = rateLimited,
                statusNote = statusNote
            )
        )
    }

    /**
     * Projects deanonymized class rating members + optional Skull Flow opt-in entries into clean
     * individual leaderboard rows for the selected [periodMode] (no stage/correlation badges).
     */
    fun buildNamedProjection(
        members: List<ClassRatingMember>,
        periodMode: RatingPeriodMode,
        identitiesBySlot: Map<String, ResolvedClassmateIdentity>,
        optInEntries: List<OptInRatingEntry>,
        baseStats: NamedRatingStats,
        myDisplayName: String = "",
        myAvatarUrl: String = "",
        hiddenSlotIds: Set<String> = emptySet(),
        revealedHiddenSlotIds: Set<String> = emptySet()
    ): NamedProjection {
        val projected = members.map { m ->
            if (periodMode == RatingPeriodMode.MONTH) {
                m.copy(
                    rankPlace = m.rankPlace30,
                    averageMark = m.averageMark30,
                    trend = m.trend30
                )
            } else {
                m
            }
        }.filter { it.rankPlace > 0 || it.averageMark > 0.0 || it.isCurrentUser }

        if (projected.isEmpty()) {
            val sortedOptIn = ClassRatingGrouper.sortOptInEntries(optInEntries)
            return NamedProjection(
                rows = emptyList(),
                optInOnlyEntries = sortedOptIn,
                stats = baseStats.copy(totalSlots = 0, resolvedCount = 0)
            )
        }

        val validMarks = projected.map { it.averageMark }.filter { it > 0.0 }
        val maxMark = validMarks.maxOrNull() ?: 5.0
        val minMark = validMarks.minOrNull() ?: 2.0

        fun widthFor(avg: Double): Float =
            if (avg > 0.0 && maxMark >= minMark) {
                (((avg - minMark) + 2.5) / ((maxMark - minMark) + 2.5)).toFloat().coerceIn(0.30f, 1f)
            } else {
                0.30f
            }

        val effectiveBySlot = linkedMapOf<String, ResolvedClassmateIdentity>()
        val optInMatchedSlots = mutableSetOf<String>()
        val optInAvatarBySlot = mutableMapOf<String, String>()
        val matchedOptInIndices = mutableSetOf<Int>()

        for (member in projected) {
            val existing = identitiesBySlot[member.anonymousSlotId]
            effectiveBySlot[member.anonymousSlotId] = when {
                member.isCurrentUser -> {
                    val label = existing?.displayName?.takeIf(::isRealName)
                        ?: member.displayName.takeIf(::isRealName)
                        ?: myDisplayName.takeIf(::isRealName)
                        ?: "Вы"
                    ResolvedClassmateIdentity(
                        anonymousSlotId = member.anonymousSlotId,
                        displayName = label,
                        source = IdentitySource.SELF,
                        confidence = IdentityConfidence.CONFIRMED,
                        resolvedAtMs = existing?.resolvedAtMs ?: 0L,
                        imageId = member.imageId
                    )
                }
                member.anonymousSlotId in hiddenSlotIds || existing?.source == IdentitySource.HIDDEN -> ResolvedClassmateIdentity(
                    anonymousSlotId = member.anonymousSlotId,
                    displayName = "Скрыт",
                    source = IdentitySource.HIDDEN,
                    confidence = IdentityConfidence.CONFIRMED,
                    imageId = member.imageId
                )
                existing != null -> existing
                else -> ResolvedClassmateIdentity(
                    anonymousSlotId = member.anonymousSlotId,
                    displayName = "Одноклассник",
                    source = IdentitySource.UNRESOLVED,
                    confidence = IdentityConfidence.UNKNOWN,
                    imageId = member.imageId
                )
            }
        }

        // Fuse voluntary Skull Flow opt-in entries silently by unique normalized name match.
        val sortedOptIn = ClassRatingGrouper.sortOptInEntries(optInEntries)
        sortedOptIn.forEachIndexed { idx, entry ->
            if (entry.isCurrentUser) {
                val me = projected.firstOrNull { it.isCurrentUser }
                if (me != null) {
                    optInMatchedSlots += me.anonymousSlotId
                    if (entry.avatarUrl.startsWith("https://", ignoreCase = true)) {
                        optInAvatarBySlot[me.anonymousSlotId] = entry.avatarUrl
                    }
                    matchedOptInIndices += idx
                }
                return@forEachIndexed
            }
            val nameCandidates = projected.filter { m ->
                !m.isCurrentUser &&
                    m.anonymousSlotId !in optInMatchedSlots &&
                    effectiveBySlot[m.anonymousSlotId]?.let { id ->
                        id.source != IdentitySource.UNRESOLVED &&
                            (nameTokens(id.displayName).isNotEmpty() && nameTokens(id.displayName) == nameTokens(entry.displayName))
                    } == true
            }
            if (nameCandidates.size == 1) {
                val target = nameCandidates.single()
                optInMatchedSlots += target.anonymousSlotId
                if (entry.avatarUrl.startsWith("https://", ignoreCase = true)) {
                    optInAvatarBySlot[target.anonymousSlotId] = entry.avatarUrl
                }
                matchedOptInIndices += idx
            }
        }

        // Fuse remaining opt-in entries by unique exact (rankPlace, averageMark) on unresolved slots.
        val unmatchedWithScores = sortedOptIn.withIndex().filter { (idx, e) ->
            idx !in matchedOptInIndices && !e.isCurrentUser && e.rankPlace > 0 && e.averageMark > 0.0
        }
        val optInSlotHits = mutableMapOf<String, MutableList<Int>>()
        for ((idx, entry) in unmatchedWithScores) {
            val slotCandidates = projected.filter { m ->
                !m.isCurrentUser &&
                    effectiveBySlot[m.anonymousSlotId]?.source == IdentitySource.UNRESOLVED &&
                    m.rankPlace == entry.rankPlace &&
                    m.averageMark > 0.0 &&
                    abs(m.averageMark - entry.averageMark) <= OPT_IN_SCORE_TOLERANCE
            }
            if (slotCandidates.size == 1) {
                optInSlotHits.getOrPut(slotCandidates.single().anonymousSlotId) { mutableListOf() }.add(idx)
            }
        }
        optInSlotHits.forEach { (slotId, indices) ->
            if (indices.size == 1) {
                val idx = indices.single()
                val entry = sortedOptIn[idx]
                effectiveBySlot[slotId] = ResolvedClassmateIdentity(
                    anonymousSlotId = slotId,
                    displayName = entry.displayName.trim(),
                    source = IdentitySource.OPT_IN,
                    confidence = IdentityConfidence.HIGH,
                    resolvedAtMs = entry.updatedAtMs
                )
                optInMatchedSlots += slotId
                if (entry.avatarUrl.startsWith("https://", ignoreCase = true)) {
                    optInAvatarBySlot[slotId] = entry.avatarUrl
                }
                matchedOptInIndices += idx
            }
        }

        // Completely omit non-self hidden slots so paid/developer-hidden users vanish from the rating list.
        val visibleMembers = projected.filter { member ->
            member.isCurrentUser || member.anonymousSlotId !in hiddenSlotIds
        }
        val sortedMembers = visibleMembers.sortedWith(
            compareBy<ClassRatingMember> { if (it.rankPlace > 0) it.rankPlace else Int.MAX_VALUE }
                .thenByDescending { it.averageMark }
                .thenByDescending { it.isCurrentUser }
                .thenBy { effectiveBySlot[it.anonymousSlotId]?.displayName?.lowercase(ruLocale).orEmpty() }
        )

        val rows = sortedMembers.mapIndexedNotNull { idx, member ->
            val identity = effectiveBySlot.getValue(member.anonymousSlotId)
            val isMe = member.isCurrentUser
            if (!isMe && identity.source == IdentitySource.HIDDEN) return@mapIndexedNotNull null
            val revealedFromOthers = !isMe && member.anonymousSlotId in revealedHiddenSlotIds
            val title = when {
                isMe -> {
                    val base = identity.displayName.takeIf(::isRealName) ?: "Вы"
                    if (base.equals("Вы", ignoreCase = true) || base.contains("(Вы)", ignoreCase = true)) base else "$base (Вы)"
                }
                else -> identity.displayName.takeIf(::isRealName) ?: "Одноклассник"
            }
            val avatar = if (isMe) {
                member.avatarUrl.ifBlank { myAvatarUrl }.ifBlank { optInAvatarBySlot[member.anonymousSlotId].orEmpty() }
            } else {
                optInAvatarBySlot[member.anonymousSlotId].orEmpty()
            }
            val rowSubtitle = when {
                isMe -> ClassRatingGrouper.trendLabel(member.trend)
                revealedFromOthers -> "Скрыт от других"
                else -> null
            }
            ClassRatingRow(
                key = if (isMe) "named-me-${member.anonymousSlotId}" else "named-${member.anonymousSlotId}-$idx",
                rankPlace = member.rankPlace.coerceAtLeast(0),
                averageMark = member.averageMark,
                studentCount = 1,
                containsMe = isMe,
                trend = member.trend,
                barFraction = widthFor(member.averageMark),
                title = title,
                subtitle = rowSubtitle,
                avatarUrl = avatar,
                isNamed = identity.source != IdentitySource.UNRESOLVED,
                sourceBadge = null,
                isInferred = false,
                isHidden = false,
                isHiddenFromOthers = revealedFromOthers
            )
        }

        val resolvedCount = effectiveBySlot.values.count { it.source != IdentitySource.UNRESOLVED }
        val confirmedCount = effectiveBySlot.values.count { it.confidence == IdentityConfidence.CONFIRMED }
        val inferredCount = effectiveBySlot.values.count {
            it.confidence == IdentityConfidence.HIGH || it.confidence == IdentityConfidence.INFERRED
        }
        val extraOptIn = sortedOptIn.withIndex()
            .filter { it.index !in matchedOptInIndices }
            .map { it.value }

        return NamedProjection(
            rows = rows,
            optInOnlyEntries = extraOptIn,
            stats = baseStats.copy(
                totalSlots = projected.size,
                resolvedCount = resolvedCount,
                confirmedCount = confirmedCount,
                inferredCount = inferredCount
            )
        )
    }
}
