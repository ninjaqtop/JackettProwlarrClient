package com.aggregatorx.app.engine.ml

import com.aggregatorx.app.engine.ai.AiInferenceEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * AI-backed analysis helper.
 *
 * The embedded Llama on-device runtime was removed; every analysis now runs
 * through the OpenRouter AI service when an API key is configured
 * (see [AiInferenceEngine]), with deterministic heuristic fallbacks so all
 * callers keep working unchanged when no key is set or a call fails.
 */
object AnalysisHelper {
    fun analyzeResults(rawData: String, providerId: String): Flow<AnalysisResult> =
        run(AnalysisMode.RESULT_PARSING, rawData, providerId)
    fun fixCategory(resultItem: String, providerId: String): Flow<AnalysisResult> =
        run(AnalysisMode.CATEGORY_FIX, resultItem, providerId)
    fun validateSavedData(data: String, providerId: String): Flow<AnalysisResult> =
        run(AnalysisMode.DATA_VALIDATION, data, providerId)
    fun checkFreshness(newData: String, oldData: String): Flow<AnalysisResult> =
        run(AnalysisMode.FRESHNESS_CHECK, """{"new":$newData,"old":$oldData}""", "global")
    fun diffResults(newData: String, oldData: String, providerId: String): Flow<AnalysisResult> =
        run(AnalysisMode.RESULT_DIFF, """{"new":$newData,"old":$oldData}""", providerId)
    fun repairUrls(resultItem: String, providerId: String): Flow<AnalysisResult> =
        run(AnalysisMode.URL_REPAIR, resultItem, providerId)
    fun checkResponseQuality(responseBody: String): Flow<AnalysisResult> =
        run(AnalysisMode.RESPONSE_QUALITY, responseBody, "global")
    fun analyzePagination(responseBody: String, providerId: String): Flow<AnalysisResult> =
        run(AnalysisMode.PAGINATION_ANALYSIS, responseBody, providerId)

    private fun run(mode: AnalysisMode, input: String, providerId: String): Flow<AnalysisResult> = flow {
        val usedModel = AiInferenceEngine.isConfigured
        val json = AiInferenceEngine.analyze(input, mode, providerId)
        emit(AnalysisResult(mode, providerId, json, confidence = if (usedModel) 0.92f else 0.75f, usedModel = usedModel))
    }
}
