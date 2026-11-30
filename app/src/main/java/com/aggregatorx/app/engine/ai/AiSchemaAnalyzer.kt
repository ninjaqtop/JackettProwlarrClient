package com.aggregatorx.app.engine.ai

import android.content.Context
import com.aggregatorx.app.data.memory.ProviderMemoryStore
import com.aggregatorx.app.data.model.Provider
import com.aggregatorx.app.data.model.ScrapingConfig
import com.aggregatorx.app.data.model.ScrapingStrategy
import com.aggregatorx.app.data.model.SiteAnalysis
import com.aggregatorx.app.data.security.SecureKeyStore
import com.aggregatorx.app.engine.util.EngineUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

// ═══════════════════════════════════════════════════════════════════════
//  AI schema contract — the exact JSON structure the model must return.
//  Every field has a default so partial or malformed answers still parse.
// ═══════════════════════════════════════════════════════════════════════

@Serializable
data class AiSiteInfo(
    val title: String = "",
    @SerialName("base_url") val baseUrl: String = "",
    val description: String = "",
    val language: String = ""
)

@Serializable
data class AiCookie(
    val name: String = "",
    val value: String = "",
    val domain: String = "",
    val path: String = "/",
    @SerialName("http_only") val httpOnly: Boolean = false,
    val secure: Boolean = true,
    val expires: String = ""
)

@Serializable
data class AiMetadata(
    val description: String = "",
    val keywords: String = "",
    val author: String = "",
    val generator: String = "",
    @SerialName("og_title") val ogTitle: String = "",
    @SerialName("og_image") val ogImage: String = "",
    val favicon: String = ""
)

@Serializable
data class AiSearchInfo(
    val available: Boolean = true,
    @SerialName("form_selector") val formSelector: String = "",
    @SerialName("input_selector") val inputSelector: String = "",
    val method: String = "GET",
    @SerialName("query_param") val queryParam: String = "q",
    @SerialName("url_template") val urlTemplate: String = "",
    @SerialName("hidden_fields") val hiddenFields: Map<String, String> = emptyMap(),
    @SerialName("extra_params") val extraParams: Map<String, String> = emptyMap()
)

@Serializable
data class AiResultFields(
    val title: String = "",
    val url: String = "",
    val description: String = "",
    val thumbnail: String = "",
    val date: String = "",
    val size: String = "",
    val seeders: String = "",
    val leechers: String = "",
    val rating: String = "",
    val category: String = ""
)

@Serializable
data class AiResultsInfo(
    @SerialName("container_selector") val containerSelector: String = "",
    @SerialName("item_selector") val itemSelector: String = "",
    val fields: AiResultFields = AiResultFields()
)

@Serializable
data class AiPaginationInfo(
    val type: String = "query",
    val selector: String = "",
    @SerialName("url_template") val urlTemplate: String = "",
    @SerialName("next_value") val nextValue: String = "",
    @SerialName("has_more") val hasMore: Boolean = true
)

@Serializable
data class AiStrategyInfo(
    val type: String = "HTML_PARSING",
    @SerialName("requires_javascript") val requiresJavaScript: Boolean = false,
    @SerialName("requires_auth") val requiresAuth: Boolean = false,
    @SerialName("rate_limit_per_minute") val rateLimitPerMinute: Int = 10,
    val headers: Map<String, String> = emptyMap(),
    @SerialName("user_agent") val userAgent: String = "",
    val cookies: Map<String, String> = emptyMap()
)

/**
 * Full structured result of the AI site analysis: site info, cookies,
 * metadata, search form, result selectors, pagination and scraping strategy.
 */
@Serializable
data class AiSchemaAnalysis(
    val site: AiSiteInfo = AiSiteInfo(),
    val cookies: List<AiCookie> = emptyList(),
    val metadata: AiMetadata = AiMetadata(),
    val search: AiSearchInfo = AiSearchInfo(),
    val results: AiResultsInfo = AiResultsInfo(),
    val pagination: AiPaginationInfo = AiPaginationInfo(),
    val strategy: AiStrategyInfo = AiStrategyInfo(),
    val confidence: Float = 0f,
    val notes: String = ""
)

/**
 * Result of a deep AI schema pass: whether the freshly produced OpenRouter
 * schema scored better than the saved one, and by how much.
 */
data class DeepSchemaReport(
    val improved: Boolean,
    val previousScore: Float,
    val newScore: Float,
    val analysis: SiteAnalysis
)

/**
 * AI-powered schema discovery via OpenRouter.
 *
 * Sends the FULL page HTML to the configured OpenRouter model and maps the
 * structured answer (cookies, metadata, pagination, selectors, strategy)
 * onto the app's existing SiteAnalysis / ScrapingConfig shapes. Used by both
 * add-by-URL and Re-analyze; fully optional and best-effort.
 */
class AiSchemaAnalyzer(
    @ApplicationContext private val appContext: Context,
    private val httpClient: OkHttpClient,
    private val secureKeyStore: SecureKeyStore,
    private val openRouterClient: OpenRouterClient
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    val isConfigured: Boolean get() = secureKeyStore.isConfigured()

    /**
     * Enrich a deterministic [SiteAnalysis] with the AI-derived schema.
     * Returns the original analysis untouched when no key is configured,
     * no HTML is available, or the AI call fails.
     */
    suspend fun enrich(provider: Provider, analysis: SiteAnalysis): SiteAnalysis = withContext(Dispatchers.IO) {
        if (!secureKeyStore.isConfigured()) return@withContext analysis
        // 1) Render the page in an Android WebView first: this executes the site
        //    JavaScript and captures the session cookies the page actually sets,
        //    the same result a Puppeteer run would produce on desktop.
        val rendered = runCatching {
            WebViewRenderFetcher.render(appContext, analysis.url)
        }.getOrNull()
        // 2) Fall back to the deterministic analyzer HTML, then to a plain fetch.
        val html = rendered?.html?.takeIf { it.length > 500 }
            ?: analysis.rawHtml?.takeIf { it.isNotBlank() }
            ?: fetchHtml(analysis.url)
        if (html.isNullOrBlank()) return@withContext analysis
        val ai = analyzeSiteHtml(analysis.url, html, provider.name) ?: return@withContext analysis
        // 3) Merge the real WebView session cookies into the schema.
        val aiMerged = rendered?.let { r ->
            ai.copy(
                cookies = mergeAiCookies(ai.cookies, r.cookies),
                strategy = ai.strategy.copy(cookies = ai.strategy.cookies + r.cookies)
            )
        } ?: ai
        val enriched = applyTo(analysis, aiMerged)
        // Persist the learned schema so future scraping keeps improving.
        runCatching {
            ProviderMemoryStore.updateProviderSchema(provider.id, enriched.aiSchemaJson, ai.confidence)
            if (ai.pagination.type.isNotBlank() && ai.pagination.selector.isNotBlank()) {
                ProviderMemoryStore.savePaginationSchema(provider.id, ai.pagination.type, ai.pagination.selector)
            }
        }
        enriched
    }

    /** Ask OpenRouter to analyze the full HTML and return the strict AggregatorX schema. */
    suspend fun analyzeSiteHtml(url: String, html: String, providerName: String?): AiSchemaAnalysis? {
        if (!secureKeyStore.isConfigured()) return null
        val user = buildString {
            appendLine("TASK: Build a complete AggregatorX provider scraping schema from this fully rendered page HTML.")
            appendLine("This schema will be saved into the Android app database and used by Jsoup scrapers.")
            appendLine("Page URL: $url")
            if (!providerName.isNullOrBlank()) appendLine("Provider name: $providerName")
            appendLine()
            appendLine("REQUIREMENTS:")
            appendLine("1. Return ONLY one JSON object matching the schema below — no markdown, no prose, no code fences.")
            appendLine("2. Every key in the schema MUST be present (empty string / [] / {} / false when unknown).")
            appendLine("3. All CSS selectors MUST be valid for Jsoup and should match real elements in the HTML.")
            appendLine("4. search.url_template MUST include {query}; include {page} when pagination uses a page number.")
            appendLine("5. results.item_selector must select one repeating result card/row, not the whole page.")
            appendLine("6. results.fields.title and results.fields.url must be relative selectors inside each item.")
            appendLine("7. Prefer data-* attributes, stable class names, and semantic tags over nth-child.")
            appendLine("8. If the site has no search, set search.available=false and leave search selectors empty.")
            appendLine("9. confidence is 0.0–1.0 reflecting how sure you are the selectors will work.")
            appendLine()
            appendLine("SCHEMA (fill every key):")
            appendLine(SCHEMA_EXAMPLE)
            appendLine()
            appendLine("FULLY RENDERED PAGE HTML (from Android WebView):")
            appendLine(truncateHtml(html))
        }
        val raw = runCatching {
            openRouterClient.completeJson(systemPrompt = SYSTEM_PROMPT, userPrompt = user, maxTokens = 8192).getOrThrow()
        }.getOrElse { return null }
        return runCatching { json.decodeFromString<AiSchemaAnalysis>(raw) }.getOrNull()
    }

    /** Merge the AI schema into the existing deterministic analysis. */
    fun applyTo(analysis: SiteAnalysis, ai: AiSchemaAnalysis): SiteAnalysis {
        val strategy = runCatching { ScrapingStrategy.valueOf(ai.strategy.type.trim().uppercase()) }
            .getOrDefault(analysis.scrapingStrategy)
        val schemaJson = runCatching { json.encodeToString(ai) }.getOrDefault("{}")
        return analysis.copy(
            searchFormSelector = ai.search.formSelector.ifBlank { analysis.searchFormSelector },
            searchInputSelector = ai.search.inputSelector.ifBlank { analysis.searchInputSelector },
            resultContainerSelector = ai.results.containerSelector.ifBlank { analysis.resultContainerSelector },
            resultItemSelector = ai.results.itemSelector.ifBlank { analysis.resultItemSelector },
            paginationSelector = ai.pagination.selector.ifBlank { analysis.paginationSelector },
            titleSelector = ai.results.fields.title.ifBlank { analysis.titleSelector },
            descriptionSelector = ai.results.fields.description.ifBlank { analysis.descriptionSelector },
            thumbnailSelector = ai.results.fields.thumbnail.ifBlank { analysis.thumbnailSelector },
            dateSelector = ai.results.fields.date.ifBlank { analysis.dateSelector },
            ratingSelector = ai.results.fields.rating.ifBlank { analysis.ratingSelector },
            scrapingStrategy = strategy,
            requiresJavaScript = ai.strategy.requiresJavaScript || analysis.requiresJavaScript,
            requiresAuth = ai.strategy.requiresAuth || analysis.requiresAuth,
            rateLimit = if (ai.strategy.rateLimitPerMinute > 0) ai.strategy.rateLimitPerMinute else analysis.rateLimit,
            cookies = runCatching { json.encodeToString(ai.cookies) }.getOrDefault(analysis.cookies),
            aiSchemaJson = schemaJson
        )
    }

    /** AI-provided search URL template; always contains the {query} token. */
    fun aiSearchUrlTemplate(analysis: SiteAnalysis): String? {
        val ai = parseSchema(analysis.aiSchemaJson) ?: return null
        val template = ai.search.urlTemplate.trim()
        if (!template.contains("{query}")) return null
        var result = template
        if (ai.pagination.type.equals("query", ignoreCase = true) && !result.contains("{page}")) {
            result += if (result.contains('?')) "&page={page}" else "?page={page}"
        }
        return result
    }

    /**
     * Merge the full AI schema into ScrapingConfig so the provider is
     * immediately usable for search: selectors, search template, headers,
     * cookies, rate limits, and field extractors.
     */
    fun applyToConfig(config: ScrapingConfig, analysis: SiteAnalysis): ScrapingConfig {
        val ai = parseSchema(analysis.aiSchemaJson) ?: return config
        val fields = ai.results.fields
        val searchTemplate = ai.search.urlTemplate.trim().takeIf { it.contains("{query}") }
            ?: config.searchUrlTemplate
        return config.copy(
            searchUrlTemplate = searchTemplate,
            resultSelector = ai.results.itemSelector.ifBlank {
                ai.results.containerSelector.ifBlank { config.resultSelector }
            },
            titleSelector = fields.title.ifBlank { config.titleSelector },
            urlSelector = fields.url.ifBlank { config.urlSelector },
            descriptionSelector = fields.description.ifBlank { config.descriptionSelector },
            thumbnailSelector = fields.thumbnail.ifBlank { config.thumbnailSelector },
            dateSelector = fields.date.ifBlank { config.dateSelector },
            sizeSelector = fields.size.ifBlank { config.sizeSelector },
            seedersSelector = fields.seeders.ifBlank { config.seedersSelector },
            leechersSelector = fields.leechers.ifBlank { config.leechersSelector },
            ratingSelector = fields.rating.ifBlank { config.ratingSelector },
            categorySelector = fields.category.ifBlank { config.categorySelector },
            nextPageSelector = ai.pagination.selector.ifBlank { config.nextPageSelector },
            headers = mergeJsonObjects(config.headers, ai.strategy.headers),
            cookies = mergeJsonObjects(config.cookies, ai.strategy.cookies),
            userAgent = ai.strategy.userAgent.ifBlank { config.userAgent },
            rateLimitMs = if (ai.strategy.rateLimitPerMinute > 0)
                (60_000L / ai.strategy.rateLimitPerMinute).coerceAtLeast(100L)
            else config.rateLimitMs
        )
    }

    // ════════════════════════════════════════════════════════════════════
    //  Deep analysis ("AI Schema" button): render → OpenRouter → verify →
    //  replace the saved schema ONLY when the new one scores better.
    // ════════════════════════════════════════════════════════════════════

    suspend fun deepAnalyze(provider: Provider, analysis: SiteAnalysis): DeepSchemaReport = withContext(Dispatchers.IO) {
        val previousScore = schemaQualityScore(analysis)
        if (!secureKeyStore.isConfigured()) {
            return@withContext DeepSchemaReport(false, previousScore, previousScore, analysis)
        }
        val rendered = runCatching { WebViewRenderFetcher.render(appContext, analysis.url) }.getOrNull()
        val html = rendered?.html?.takeIf { it.length > 500 }
            ?: analysis.rawHtml?.takeIf { it.isNotBlank() }
            ?: fetchHtml(analysis.url)
        if (html.isNullOrBlank()) {
            return@withContext DeepSchemaReport(false, previousScore, previousScore, analysis)
        }
        val ai = deepAnalyzeHtml(analysis.url, html, provider.name, analysis.aiSchemaJson)
            ?: return@withContext DeepSchemaReport(false, previousScore, previousScore, analysis)
        val aiMerged = rendered?.let { r ->
            ai.copy(
                cookies = mergeAiCookies(ai.cookies, r.cookies),
                strategy = ai.strategy.copy(cookies = ai.strategy.cookies + r.cookies)
            )
        } ?: ai
        val newScore = schemaQualityScore(aiMerged)
        if (newScore <= previousScore) {
            // The saved schema is still the best available: keep it untouched.
            return@withContext DeepSchemaReport(false, previousScore, newScore, analysis)
        }
        val updated = applyTo(analysis, aiMerged)
        runCatching {
            ProviderMemoryStore.updateProviderSchema(provider.id, updated.aiSchemaJson, aiMerged.confidence)
            if (aiMerged.pagination.type.isNotBlank() && aiMerged.pagination.selector.isNotBlank()) {
                ProviderMemoryStore.savePaginationSchema(provider.id, aiMerged.pagination.type, aiMerged.pagination.selector)
            }
        }
        DeepSchemaReport(true, previousScore, newScore, updated)
    }

    /**
     * Deep analysis pass: sends the rendered HTML AND the currently saved
     * schema to OpenRouter, instructing the model to verify every selector
     * against the HTML, fix broken ones and fill missing ones.
     */
    suspend fun deepAnalyzeHtml(url: String, html: String, providerName: String?, currentSchemaJson: String): AiSchemaAnalysis? {
        if (!secureKeyStore.isConfigured()) return null
        val user = buildString {
            appendLine("DEEP PROVIDER SCHEMA ANALYSIS. Your job: produce the most accurate, complete and functional scraping schema possible for this site.")
            appendLine("Page URL: $url")
            if (!providerName.isNullOrBlank()) appendLine("Provider name: $providerName")
            appendLine()
            if (currentSchemaJson.isNotBlank() && currentSchemaJson != "{}") {
                appendLine("CURRENTLY SAVED SCHEMA — verify every selector in it against the rendered HTML; keep the correct ones, fix broken ones, fill missing ones:")
                appendLine(currentSchemaJson.take(8000))
                appendLine()
            }
            appendLine("Return exactly ONE JSON object matching this schema (all keys required):")
            appendLine(SCHEMA_EXAMPLE)
            appendLine()
            appendLine("VERIFICATION RULES:")
            appendLine("- Every selector you output MUST match real elements in the HTML below; mentally query the DOM before answering.")
            appendLine("- results.item_selector must match the repeated result/item elements, not a page-level container.")
            appendLine("- search.url_template must be an absolute URL containing the literal token {query}.")
            appendLine("- pagination must describe how to reach page 2, 3, ... (query param, path segment, cursor token, or a load-more button selector).")
            appendLine("- Include every cookie the page sets, plus strategy.headers and strategy.user_agent when the site needs them.")
            appendLine("- confidence must reflect how certain you are that all selectors are correct (0.0-1.0).")
            appendLine()
            appendLine("FULL RENDERED PAGE HTML:")
            appendLine(truncateHtml(html))
        }
        val raw = runCatching {
            openRouterClient.completeJson(systemPrompt = DEEP_SYSTEM_PROMPT, userPrompt = user, maxTokens = 8192).getOrThrow()
        }.getOrElse { return null }
        return runCatching { json.decodeFromString<AiSchemaAnalysis>(raw) }.getOrNull()
    }

    /** Deterministic 0-100 quality score of a saved analysis/schema. */
    fun schemaQualityScore(analysis: SiteAnalysis): Float {
        val ai = parseSchema(analysis.aiSchemaJson)
        var score = 0f
        if (!analysis.resultItemSelector.isNullOrBlank()) score += 20f
        if (!analysis.titleSelector.isNullOrBlank()) score += 10f
        if (!analysis.searchFormSelector.isNullOrBlank()) score += 8f
        if (!analysis.searchInputSelector.isNullOrBlank()) score += 5f
        if (!analysis.resultContainerSelector.isNullOrBlank()) score += 5f
        if (!analysis.paginationSelector.isNullOrBlank()) score += 12f
        if (!analysis.thumbnailSelector.isNullOrBlank()) score += 5f
        if (!analysis.descriptionSelector.isNullOrBlank()) score += 4f
        if (!analysis.dateSelector.isNullOrBlank()) score += 2f
        if (!analysis.ratingSelector.isNullOrBlank()) score += 2f
        if (aiSearchUrlTemplate(analysis) != null) score += 10f
        if (ai != null) {
            if (ai.cookies.isNotEmpty()) score += 4f
            if (ai.metadata.ogTitle.isNotBlank() || ai.metadata.description.isNotBlank()) score += 3f
            if (ai.pagination.type.isNotBlank() && !ai.pagination.type.equals("none", ignoreCase = true)) score += 3f
        }
        return score.coerceIn(0f, 100f)
    }

    /** Deterministic 0-100 quality score of a freshly returned AI schema. */
    fun schemaQualityScore(ai: AiSchemaAnalysis): Float {
        var score = 0f
        if (ai.results.itemSelector.isNotBlank()) score += 20f
        if (ai.results.fields.title.isNotBlank()) score += 10f
        if (ai.search.formSelector.isNotBlank()) score += 8f
        if (ai.search.inputSelector.isNotBlank()) score += 5f
        if (ai.results.containerSelector.isNotBlank()) score += 5f
        if (ai.pagination.selector.isNotBlank()) score += 12f
        if (ai.results.fields.thumbnail.isNotBlank()) score += 5f
        if (ai.results.fields.description.isNotBlank()) score += 4f
        if (ai.results.fields.date.isNotBlank()) score += 2f
        if (ai.results.fields.rating.isNotBlank()) score += 2f
        if (ai.results.fields.size.isNotBlank()) score += 2f
        if (ai.results.fields.seeders.isNotBlank()) score += 2f
        if (ai.search.urlTemplate.contains("{query}")) score += 10f
        if (ai.cookies.isNotEmpty()) score += 4f
        if (ai.strategy.cookies.isNotEmpty()) score += 2f
        if (ai.metadata.ogTitle.isNotBlank() || ai.metadata.description.isNotBlank()) score += 3f
        if (ai.strategy.type.isNotBlank() && ScrapingStrategy.entries.any { it.name.equals(ai.strategy.type.trim(), ignoreCase = true) }) score += 3f
        score += ai.confidence.coerceIn(0f, 1f)
        return score.coerceIn(0f, 100f)
    }

    // ── internals ──────────────────────────────────────────────────────

    /** Overlay real WebView session cookies onto the AI-reported cookie list. */
    private fun mergeAiCookies(existing: List<AiCookie>, sessionCookies: Map<String, String>): List<AiCookie> {
        if (sessionCookies.isEmpty()) return existing
        val byName = existing.associateBy { it.name }.toMutableMap()
        sessionCookies.forEach { (name, value) ->
            byName[name] = AiCookie(name = name, value = value, secure = true)
        }
        return byName.values.toList()
    }

    private fun parseSchema(raw: String): AiSchemaAnalysis? =
        runCatching { json.decodeFromString<AiSchemaAnalysis>(raw) }.getOrNull()

    private fun mergeJsonObjects(current: String, additions: Map<String, String>): String {
        if (additions.isEmpty()) return current
        val base = runCatching { json.decodeFromString<Map<String, String>>(current) }.getOrDefault(emptyMap())
        val merged = base + additions
        return runCatching { json.encodeToString(merged) }.getOrDefault(current)
    }

    private suspend fun fetchHtml(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", EngineUtils.getRandomUserAgent())
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()
            }
        }.getOrNull()
    }

    /** Keep the full document whenever possible; trim the middle only for huge pages. */
    private fun truncateHtml(html: String, maxChars: Int = 400_000): String {
        if (html.length <= maxChars) return html
        val head = maxChars * 4 / 5
        val tail = maxChars - head
        return html.take(head) + "\n<!-- ... middle truncated for length ... -->\n" + html.takeLast(tail)
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "You are AggregatorX's provider-schema engine for an Android torrent/media search aggregator. " +
            "Your only job is to convert fully rendered page HTML into a complete scraping schema that the app " +
            "will persist and use with Jsoup. Reply with ONE valid JSON object and nothing else — no markdown, " +
            "no code fences, no explanations, no tool descriptions, no generic assistant text. " +
            "Selectors must be CSS selectors valid for Jsoup. Prefer stable structural selectors (ids, semantic " +
            "classes, data attributes) over generated or positional ones. If the page has no search form, set " +
            "search.available=false and leave the search selectors empty. strategy.type must be exactly one of: " +
            "HTML_PARSING, DYNAMIC_CONTENT, API_BASED, HYBRID, HEADLESS_BROWSER, TAB_CRAWL. pagination.type must " +
            "be exactly one of: query, path, cursor, load_more, infinite, none. Never invent marketing copy " +
            "about OpenRouter or models — only the schema JSON."

        private const val DEEP_SYSTEM_PROMPT =
            "You are AggregatorX's deep provider-schema engine. You receive fully rendered HTML and the currently " +
            "saved scraping schema. Improve the schema only where the HTML proves better selectors. Return ONE " +
            "compact valid JSON object, no markdown, no code fences, no prose. Every CSS selector must be valid " +
            "for Jsoup and should match elements in the HTML. Prefer stable structural selectors. strategy.type " +
            "must be exactly one of: HTML_PARSING, DYNAMIC_CONTENT, API_BASED, HYBRID, HEADLESS_BROWSER, TAB_CRAWL. " +
            "pagination.type must be exactly one of: query, path, cursor, load_more, infinite, none. When unsure, " +
            "leave a field empty rather than guessing — a wrong selector breaks the provider in the app."

        private val SCHEMA_EXAMPLE = """
            {
              "site": { "title": "", "base_url": "", "description": "", "language": "" },
              "cookies": [ { "name": "", "value": "", "domain": "", "path": "/", "http_only": false, "secure": true, "expires": "" } ],
              "metadata": { "description": "", "keywords": "", "author": "", "generator": "", "og_title": "", "og_image": "", "favicon": "" },
              "search": { "available": true, "form_selector": "form[role=search]", "input_selector": "input[name=q]", "method": "GET", "query_param": "q", "url_template": "https://example.com/search?q={query}&page={page}", "hidden_fields": {}, "extra_params": {} },
              "results": {
                "container_selector": ".results, #search-results, table.list",
                "item_selector": ".result, .item, tr, article",
                "fields": { "title": "a.title, h2 a, .name a", "url": "a[href]", "description": ".desc, .summary, p", "thumbnail": "img[src]", "date": ".date, time", "size": ".size", "seeders": ".seeders, .seeds", "leechers": ".leechers, .leech", "rating": ".rating", "category": ".category, .cat" }
              },
              "pagination": { "type": "query", "selector": "a.next, .pagination a[rel=next]", "url_template": "https://example.com/search?q={query}&page={page}", "next_value": "2", "has_more": true },
              "strategy": { "type": "HTML_PARSING", "requires_javascript": false, "requires_auth": false, "rate_limit_per_minute": 10, "headers": {}, "user_agent": "", "cookies": {} },
              "confidence": 0.0,
              "notes": ""
            }
        """.trimIndent()
    }
}
