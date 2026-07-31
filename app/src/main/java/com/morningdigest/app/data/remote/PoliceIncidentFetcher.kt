package com.morningdigest.app.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Public Norwegian Police operational log. Uses the official Politiloggen API
 * (https://api.politiloggen.politiet.no), the same backend the official
 * "Politiloggen" app uses.
 *
 * Confirmed API contract (there is no public Swagger/OpenAPI description that
 * stays reachable, so this is verified against the official app's own
 * network calls):
 *   GET /messages?Take=&Skip=&SortBy=Date&SortOrder=Descending[&Districts=...][&Categories=...]
 *       -> { "messages": [ { id, threadId, category, district, municipality,
 *                             area, isActive, text, createdOn, updatedOn,
 *                             imageUrl, isEdited }, ... ], "totalCount": n }
 *   GET /districts               -> [ { id, name }, ... ]   (12 police districts)
 *   GET /categories?language=nb  -> [ { id, name }, ... ]
 *
 * Important: the API has no "municipality" filter parameter and no
 * "municipalities" list endpoint - Politiloggen only lets the server filter
 * by police district. Each message does carry its own `municipality` field
 * though, so municipality-level filtering (and the municipality picker) is
 * done client-side against paginated `/messages` results.
 */
class PoliceIncidentFetcher(private val client: OkHttpClient) {
    /**
     * Translations are cached for the process lifetime (this fetcher is a
     * singleton in [com.morningdigest.app.di.AppContainer]), so the same
     * incident - which shows up again and again across refreshes - is only
     * ever translated once instead of hitting a free translation API on
     * every single refresh. This is the main fix for slow police refreshes.
     */
    private val translationCache = ConcurrentHashMap<String, String>()

    /**
     * Translation hits third-party free services (no SLA) - give them a much
     * shorter leash than the main API client so a slow/hanging translation
     * call can never eat the whole refresh budget.
     */
    private val translationClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    data class DistrictItem(val id: String, val name: String)

    /** Cached for the process lifetime - the 12 police districts basically never change. */
    @Volatile private var cachedDistricts: List<DistrictItem>? = null

    data class Incident(
        val id: String,
        val categoryNo: String,
        val categoryEn: String,
        val municipality: String,
        val area: String,
        val createdMillis: Long,
        val norwegianText: String,
        val englishText: String,
        val isActive: Boolean,
        val sourceUrl: String = "https://www.politiet.no/politiloggen"
    )

    companion object {
        const val BASE_URL = "https://api.politiloggen.politiet.no"

        /** How many messages to request per page when paging through /messages. */
        private const val PAGE_SIZE = 100

        /** Safety cap so a rare/small municipality can't trigger unbounded paging. */
        private const val MAX_PAGES = 8

        /**
         * Hard wall-clock budget for the whole translation batch, regardless
         * of how many incidents are being translated. Whatever isn't done by
         * then keeps its Norwegian text - this is what stops a slow/rate
         * limited translation API from ever making the police report look
         * empty (previously, a stalled translation could eat the entire
         * outer 45s refresh timeout and cause the whole result to be
         * discarded, which is what "no police reports" traced back to).
         */
        private const val TRANSLATION_BUDGET_MILLIS = 8_000L

        /** How long to stop attempting translation after a fully-failed batch, before retrying once. */
        private const val TRANSLATION_COOLDOWN_MILLIS = 10 * 60 * 1000L

        /** Small always-available fallback if a live suggestions fetch fails (e.g. no network yet). */
        val FALLBACK_MUNICIPALITIES = listOf(
            "Oslo", "Bergen", "Trondheim", "Stavanger", "Bærum", "Kristiansand",
            "Fredrikstad", "Sandnes", "Tromsø", "Sarpsborg", "Skien", "Ålesund",
            "Sandefjord", "Haugesund", "Tønsberg", "Moss", "Porsgrunn", "Bodø",
            "Arendal", "Hamar", "Ringerike", "Larvik", "Asker", "Lillestrøm",
            "Drammen", "Lørenskog"
        )

        val CATEGORY_TRANSLATIONS = linkedMapOf(
            "Arrangement" to "Events",
            "Brann" to "Fire",
            "Dyr" to "Animals",
            "Innbrudd" to "Burglary",
            "Redning" to "Rescue",
            "Ro og orden" to "Public order",
            "Savnet" to "Missing person",
            "Sjø" to "Maritime incident",
            "Skadeverk" to "Vandalism / property damage",
            "Trafikk" to "Traffic",
            "Tyveri" to "Theft",
            "Ulykke" to "Accident",
            "Voldshendelse" to "Violence",
            "Vær" to "Weather",
            "Andre hendelser" to "Other incidents"
        )
    }

    /**
     * Municipality suggestions for the Settings autocomplete. There's no
     * dedicated municipality endpoint, so this pages through the most recent
     * real messages and collects the distinct `municipality` values actually
     * present in the live log - which also guarantees every suggestion is a
     * name the filter below will actually match.
     */
    suspend fun fetchMunicipalitySuggestions(): List<String> = withContext(Dispatchers.IO) {
        val found = linkedSetOf<String>()
        runCatching {
            var skip = 0
            repeat(3) {
                val page = fetchMessagePage(skip = skip, take = PAGE_SIZE)
                val items = page.first
                if (items.length() == 0) return@repeat
                for (i in 0 until items.length()) {
                    val o = items.optJSONObject(i) ?: continue
                    val m = o.optString("municipality").trim()
                    if (m.isNotBlank()) found += m
                }
                skip += PAGE_SIZE
            }
        }
        val live = found.filter { it.length in 2..80 }.sortedWith(String.CASE_INSENSITIVE_ORDER)
        if (live.isNotEmpty()) live else FALLBACK_MUNICIPALITIES
    }

    suspend fun fetch(municipality: String, enabledCategories: Set<String>, limit: Int = 30): List<Incident> = withContext(Dispatchers.IO) {
        fetch(listOf(municipality), enabledCategories, limit)
    }

    /**
     * The 12 real police districts, straight from the API - this is what
     * powers the first level ("District") of the Settings picker. Falls
     * back to our static district names (see [PoliceDistrictCatalog]) if
     * offline, so the picker still works without a connection; it just
     * won't be able to scope live lookups to a district id until it can
     * reach the network.
     */
    suspend fun fetchDistricts(): List<DistrictItem> = withContext(Dispatchers.IO) {
        cachedDistricts?.let { return@withContext it }
        val live = runCatching {
            val body = request("$BASE_URL/districts")
            val arr = JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.opt("id")?.toString()?.trim().orEmpty()
                val name = o.optString("name").trim()
                if (id.isBlank() || name.isBlank()) null else DistrictItem(id, name)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        val result = live ?: PoliceDistrictCatalog.DISTRICTS.map { DistrictItem(it.displayName, it.displayName) }
        cachedDistricts = result
        result
    }

    /**
     * Municipalities/cities inside one police district - the second level of
     * the picker, e.g. picking "Finnmark" then seeing "Kirkenes" (Sør-
     * Varanger) in the list even if Kirkenes hasn't had a recent incident.
     * Combines the curated static list for that district with anything
     * extra spotted in a quick live scan, so the picker both has full
     * coverage immediately and grows with the real log over time.
     */
    suspend fun fetchMunicipalitiesForDistrict(district: DistrictItem): List<String> = withContext(Dispatchers.IO) {
        val static = PoliceDistrictCatalog.municipalitiesFor(district.name).toMutableSet()
        runCatching {
            val (items, _) = fetchMessagePage(skip = 0, take = PAGE_SIZE, districtIds = listOf(district.id))
            for (i in 0 until items.length()) {
                val m = items.optJSONObject(i)?.optString("municipality")?.trim().orEmpty()
                if (m.isNotBlank()) static += m
            }
        }
        static.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /**
     * Fetches incidents for one or more municipalities in a single shared
     * pagination pass over /messages (newest first), matching each message's
     * own `municipality` field against the requested list. Paging stops once
     * enough matches are found, the server runs out of messages, or the
     * [MAX_PAGES] safety cap is hit.
     */
    suspend fun fetch(municipalities: List<String>, enabledCategories: Set<String>, limit: Int = 30): List<Incident> = withContext(Dispatchers.IO) {
        val targets = municipalities.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
        if (targets.isEmpty()) return@withContext emptyList()

        val wanted = limit.coerceIn(1, 200)
        val matches = mutableListOf<Incident>()
        val seenIds = mutableSetOf<String>()
        var skip = 0
        var totalCount = Int.MAX_VALUE
        var anyPageSucceeded = false
        var lastPageError: Exception? = null

        // If every target municipality maps to a known police district, scope
        // the query to just those districts (server-side). This is what makes
        // rare/small municipalities findable at all within the page budget -
        // e.g. without this, a handful of Kirkenes incidents a month can get
        // completely buried under nationwide traffic-and-theft volume from
        // Oslo/Bergen within the first few hundred results.
        val districtIds: List<String> = run {
            val staticDistrictNames = targets.mapNotNull { PoliceDistrictCatalog.districtFor(it) }.distinct()
            if (staticDistrictNames.size != targets.size || staticDistrictNames.isEmpty()) return@run emptyList()
            val live = runCatching { fetchDistricts() }.getOrNull().orEmpty()
            staticDistrictNames.mapNotNull { name ->
                live.firstOrNull { PoliceDistrictCatalog.normalize(it.name) == PoliceDistrictCatalog.normalize(name) }?.id
            }.distinct().takeIf { it.size == staticDistrictNames.size } ?: emptyList()
        }

        for (page in 0 until MAX_PAGES) {
            if (matches.size >= wanted || skip >= totalCount) break
            val (items, total) = runCatching { fetchMessagePage(skip = skip, take = PAGE_SIZE, districtIds = districtIds) }
                .onSuccess { anyPageSucceeded = true }
                .onFailure { lastPageError = it as? Exception ?: Exception(it) }
                .getOrElse { JSONArray() to 0 }
            totalCount = total
            if (items.length() == 0) break

            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val itemMunicipality = o.optString("municipality").trim()
                val matchesMunicipality = targets.any { it.equals(itemMunicipality, ignoreCase = true) }
                if (!matchesMunicipality) continue

                val category = o.optString("category").ifBlank { o.optString("categoryName") }
                // Only actually filter if the user has deliberately deselected
                // some categories in Settings. The untouched default is "every
                // known category selected", which should behave as "no filter"
                // - otherwise any category name the live API returns that
                // doesn't byte-for-byte match our hardcoded Norwegian list
                // (spelling/casing drift, a category we don't know about yet)
                // would silently drop every matching incident.
                val isCustomFilter = enabledCategories.isNotEmpty() && !enabledCategories.containsAll(CATEGORY_TRANSLATIONS.keys)
                if (isCustomFilter && category !in enabledCategories) continue

                val id = o.optString("id").trim()
                if (id.isBlank() || !seenIds.add(id)) continue

                val text = o.optString("text").ifBlank { o.optString("description") }
                matches += Incident(
                    id = id,
                    categoryNo = category,
                    categoryEn = CATEGORY_TRANSLATIONS[category] ?: category,
                    municipality = itemMunicipality.ifBlank { targets.first() },
                    area = o.optString("area"),
                    createdMillis = parseMillis(o.optString("createdOn").ifBlank { o.optString("createdAt") }),
                    norwegianText = text,
                    englishText = text,
                    isActive = o.optBoolean("isActive", true),
                    sourceUrl = listOf(o.optString("url"), o.optString("link"))
                        .map { it.trim() }
                        .firstOrNull { it.isNotBlank() && it.contains("/politiloggen/hendelse/") }
                        ?: "https://www.politiet.no/politiloggen/hendelse/#/$id"
                )
            }
            skip += PAGE_SIZE
        }

        if (!anyPageSucceeded && lastPageError != null) {
            // Every attempt to reach Politiloggen itself failed (DNS, TLS,
            // timeout, HTTP error...) - this is not "zero incidents", it's
            // "couldn't check". Throw so the UI can tell the difference and
            // show a real error instead of a silently empty report.
            throw PoliceApiException("Couldn't reach the police report service", lastPageError)
        }

        val result = matches.sortedByDescending { it.createdMillis }.take(wanted)
        translate(result)
    }

    /** Thrown when Politiloggen itself couldn't be reached at all, as opposed to "reached it, found nothing". */
    class PoliceApiException(message: String, cause: Throwable?) : Exception(message, cause)

    /** One page of /messages, newest first, optionally scoped to one or more police districts. Returns (messages array, totalCount). */
    private fun fetchMessagePage(skip: Int, take: Int, districtIds: List<String> = emptyList()): Pair<JSONArray, Int> {
        val builder = "$BASE_URL/messages".toHttpUrl().newBuilder()
            .addQueryParameter("Take", take.toString())
            .addQueryParameter("Skip", skip.toString())
            .addQueryParameter("SortBy", "Date")
            .addQueryParameter("SortOrder", "Descending")
        districtIds.forEach { builder.addQueryParameter("Districts", it) }
        val url = builder.build()
        val body = request(url.toString())
        val root = JSONObject(body)
        val items = when {
            root.has("messages") -> root.optJSONArray("messages")
            root.has("messageThreads") -> root.optJSONArray("messageThreads")
            root.has("data") -> root.optJSONArray("data")
            root.has("items") -> root.optJSONArray("items")
            else -> null
        } ?: JSONArray()
        val total = root.optInt("totalCount", if (items.length() < take) skip + items.length() else Int.MAX_VALUE)
        return items to total
    }

    /**
     * If translation keeps failing outright (e.g. mymemory.translated.net /
     * translate.googleapis.com are blocked or unreachable on this network -
     * some carriers, VPNs, and DNS filters do this), there's no point
     * paying the full timeout on every single refresh forever. After one
     * fully-failed attempt this trips for [TRANSLATION_COOLDOWN_MILLIS], and
     * every incident just keeps its Norwegian text near-instantly instead -
     * matching how fast a refresh feels on a network where translation
     * simply isn't reachable. It retries automatically once the cooldown
     * passes, in case the network situation changes (e.g. switching wifi).
     */
    @Volatile private var translationDisabledUntil: Long = 0L

    /**
     * Best-effort translation with a hard wall-clock budget for the whole
     * batch. Incidents are ALWAYS returned - any item whose translation
     * hasn't come back by [TRANSLATION_BUDGET_MILLIS] just keeps its
     * Norwegian text rather than delaying (or, previously, silently
     * discarding) the entire police report.
     */
    private suspend fun translate(items: List<Incident>): List<Incident> {
        if (items.isEmpty()) return items
        if (System.currentTimeMillis() < translationDisabledUntil) {
            // Translation is in cooldown after a recent full failure - skip
            // the network attempt entirely so refresh stays fast, and only
            // use whatever's already cached from before the outage.
            return items.map { item ->
                translationCache[item.norwegianText]?.let { item.copy(englishText = it) } ?: item
            }
        }
        val translated = withTimeoutOrNull(TRANSLATION_BUDGET_MILLIS) {
            coroutineScope {
                items.map { item ->
                    async(Dispatchers.IO) {
                        item.id to translateCached(item.norwegianText)
                    }
                }.awaitAll().toMap()
            }
        }.orEmpty()

        val anySucceeded = translated.values.any { !it.isNullOrBlank() }
        if (!anySucceeded) {
            translationDisabledUntil = System.currentTimeMillis() + TRANSLATION_COOLDOWN_MILLIS
        } else {
            translationDisabledUntil = 0L
        }

        return items.map { item ->
            val text = translated[item.id]
            if (text.isNullOrBlank()) item else item.copy(englishText = text)
        }
    }

    private fun translateCached(text: String): String? {
        if (text.isBlank()) return null
        translationCache[text]?.let { return it }
        val result = translateNoToEn(text) ?: return null
        translationCache[text] = result
        return result
    }

    /** Free online translation fallback. The original Norwegian is retained if translation fails. */
    private fun translateNoToEn(text: String): String? {
        val q = URLEncoder.encode(text.take(2000), "UTF-8")
        runCatching {
            val json = JSONObject(request(translationClient, "https://api.mymemory.translated.net/get?q=$q&langpair=no|en"))
            json.optJSONObject("responseData")?.optString("translatedText")?.takeIf { it.isNotBlank() }
        }.getOrNull()?.let { return it }
        // Secondary online fallback; if both services fail the Norwegian source text is retained.
        return runCatching {
            val json = JSONArray(request(translationClient, "https://translate.googleapis.com/translate_a/single?client=gtx&sl=no&tl=en&dt=t&q=$q"))
            val first = json.optJSONArray(0)?.optJSONArray(0)?.optString(0)
            first?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun request(url: String): String = request(client, url)

    private fun request(httpClient: OkHttpClient, url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "TheBrief/1.2 Android")
            .header("Accept", "application/json")
            .build()
        return httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            response.body?.string() ?: error("empty response")
        }
    }

    private fun parseMillis(value: String): Long = runCatching { Instant.parse(value).toEpochMilli() }.getOrElse { System.currentTimeMillis() }
}
