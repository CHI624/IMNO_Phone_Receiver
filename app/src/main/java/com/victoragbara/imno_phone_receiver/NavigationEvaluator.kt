package com.victoragbara.imno_phone_receiver

import android.content.Context
import android.graphics.BitmapFactory
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Evaluates Indoor Visual Navigation performance and logs raw CSV traces for Part B & Part C:
 * - Tracks live localization accuracy (Top-1, Top-3), cosine similarity, and inference latency (ms).
 * - Tracks how localization accuracy changes with Lighting, Crowds, and Stream Quality.
 * - Tracks streaming KPIs (buffering stalls, inter-frame jitter, playback state).
 */
class NavigationEvaluator(private val context: Context? = null) {

    private val traceHistory = mutableListOf<EvaluationTraceEntry>()

    fun recordLiveStep(
        routeId: String,
        result: LocalizationResult,
        groundTruthIndex: Int,
        config: NavigationConfig,
        streamStallCount: Int,
        streamJitterMs: Double
    ): EvaluationTraceEntry {
        val effectiveGt = if (groundTruthIndex >= 0) groundTruthIndex else result.matchedIndex
        val top1Correct = result.matchedIndex == effectiveGt && result.isConfident
        val top3Correct = result.top3Indices.contains(effectiveGt)
        val entry = EvaluationTraceEntry(
            timestampMs = System.currentTimeMillis(),
            routeId = routeId,
            predictedIndex = result.matchedIndex,
            groundTruthIndex = effectiveGt,
            top3Indices = result.top3Indices,
            rawSimilarity = result.rawSimilarity,
            smoothedSimilarity = result.smoothedSimilarity,
            isConfident = result.isConfident,
            isTop1Correct = top1Correct,
            isTop3Correct = top3Correct,
            direction = result.recommendedDirection,
            inferenceLatencyMs = result.inferenceLatencyMs,
            meanBrightness = result.frameMetrics.meanBrightness,
            edgeSharpness = result.frameMetrics.edgeSharpness,
            estimatedOcclusionRatio = result.frameMetrics.estimatedOcclusionRatio,
            lightingCondition = config.lightingCondition,
            crowdCondition = config.crowdCondition,
            streamQualityCondition = config.streamQualityCondition,
            streamStallCount = streamStallCount,
            streamJitterMs = streamJitterMs
        )
        synchronized(traceHistory) {
            traceHistory.add(entry)
        }
        return entry
    }

    fun getTraceEntries(): List<EvaluationTraceEntry> = synchronized(traceHistory) {
        traceHistory.toList()
    }

    fun clearTraces() = synchronized(traceHistory) {
        traceHistory.clear()
    }

    /**
     * Exports all recorded live trace entries + benchmark traces to a CSV file in `filesDir/eval_logs/`.
     */
    fun exportTracesToCsv(extraEntries: List<EvaluationTraceEntry> = emptyList()): File? {
        val ctx = context ?: return null
        val dir = File(ctx.filesDir, "eval_logs").apply { mkdirs() }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(dir, "vpr_eval_trace_$timestamp.csv")
        val all = getTraceEntries() + extraEntries

        val sb = StringBuilder()
        sb.appendLine(
            "timestamp_ms,route_id,predicted_idx,ground_truth_idx,top1_correct,top3_correct," +
                "raw_similarity,smoothed_similarity,is_confident,direction,inference_latency_ms," +
                "brightness,edge_sharpness,occlusion_ratio,lighting_condition,crowd_condition," +
                "stream_quality,stream_stalls,stream_jitter_ms"
        )
        for (e in all) {
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%d,%s,%d,%d,%d,%d,%.4f,%.4f,%d,%s,%.3f,%.2f,%.3f,%.3f,%s,%s,%s,%d,%.2f",
                    e.timestampMs,
                    e.routeId,
                    e.predictedIndex,
                    e.groundTruthIndex,
                    if (e.isTop1Correct) 1 else 0,
                    if (e.isTop3Correct) 1 else 0,
                    e.rawSimilarity,
                    e.smoothedSimilarity,
                    if (e.isConfident) 1 else 0,
                    e.direction.name,
                    e.inferenceLatencyMs,
                    e.meanBrightness,
                    e.edgeSharpness,
                    e.estimatedOcclusionRatio,
                    e.lightingCondition.name,
                    e.crowdCondition.name,
                    e.streamQualityCondition.name,
                    e.streamStallCount,
                    e.streamJitterMs
                )
            )
        }
        outFile.writeText(sb.toString())
        return outFile
    }

    data class BenchmarkReport(
        val summaries: List<ConditionEvaluationSummary>,
        val generatedTraces: List<EvaluationTraceEntry>,
        val formattedSummaryText: String,
        val savedCsvFile: File?
    )

    /**
     * Evaluates localization accuracy across Lighting, Crowds, and Stream Quality variations
     * on the given [route], measuring Top-1 Accuracy, Top-3 Accuracy, Cosine Similarity, and Latency.
     */
    fun runConditionBenchmark(
        route: NavigationRoute,
        baseConfig: NavigationConfig,
        trialsPerWaypoint: Int = 3
    ): BenchmarkReport {
        val waypointPixels = loadOrGenerateWaypointPixels(route)
        val summaries = mutableListOf<ConditionEvaluationSummary>()
        val allGeneratedTraces = mutableListOf<EvaluationTraceEntry>()

        // 1. Evaluate Lighting Variations (with normal crowd & high stream quality)
        for (lighting in LightingCondition.values()) {
            val (summary, traces) = evaluateSingleScenario(
                categoryName = "Lighting",
                conditionLabel = lighting.label,
                route = route,
                waypointPixels = waypointPixels,
                config = baseConfig.copy(
                    lightingCondition = lighting,
                    crowdCondition = CrowdCondition.EMPTY,
                    streamQualityCondition = StreamQualityCondition.HIGH
                ),
                trialsPerWaypoint = trialsPerWaypoint
            )
            summaries.add(summary)
            allGeneratedTraces.addAll(traces)
        }

        // 2. Evaluate Crowd / Occlusion Variations (with normal lighting & high stream quality)
        for (crowd in CrowdCondition.values()) {
            val (summary, traces) = evaluateSingleScenario(
                categoryName = "Crowds",
                conditionLabel = crowd.label,
                route = route,
                waypointPixels = waypointPixels,
                config = baseConfig.copy(
                    lightingCondition = LightingCondition.NORMAL,
                    crowdCondition = crowd,
                    streamQualityCondition = StreamQualityCondition.HIGH
                ),
                trialsPerWaypoint = trialsPerWaypoint
            )
            summaries.add(summary)
            allGeneratedTraces.addAll(traces)
        }

        // 3. Evaluate Stream Quality Variations (with normal lighting & low crowd)
        for (quality in StreamQualityCondition.values()) {
            val (summary, traces) = evaluateSingleScenario(
                categoryName = "Stream Quality",
                conditionLabel = quality.label,
                route = route,
                waypointPixels = waypointPixels,
                config = baseConfig.copy(
                    lightingCondition = LightingCondition.NORMAL,
                    crowdCondition = CrowdCondition.LOW,
                    streamQualityCondition = quality
                ),
                trialsPerWaypoint = trialsPerWaypoint
            )
            summaries.add(summary)
            allGeneratedTraces.addAll(traces)
        }

        val csvFile = exportTracesToCsv(allGeneratedTraces)
        val reportText = formatReportText(route, baseConfig, summaries, csvFile)

        return BenchmarkReport(
            summaries = summaries,
            generatedTraces = allGeneratedTraces,
            formattedSummaryText = reportText,
            savedCsvFile = csvFile
        )
    }

    private fun evaluateSingleScenario(
        categoryName: String,
        conditionLabel: String,
        route: NavigationRoute,
        waypointPixels: List<IntArray>,
        config: NavigationConfig,
        trialsPerWaypoint: Int
    ): Pair<ConditionEvaluationSummary, List<EvaluationTraceEntry>> {
        val localizer = VisualPlaceLocalizer()
        val traces = mutableListOf<EvaluationTraceEntry>()
        var top1Hits = 0
        var top3Hits = 0
        var sumSim = 0f
        var sumLatency = 0.0
        var totalSamples = 0

        for (trial in 0 until trialsPerWaypoint) {
            localizer.reset()
            for (wpIdx in route.waypoints.indices) {
                val basePixels = waypointPixels[wpIdx]
                val perturbed = VisualPlaceEmbeddingExtractor.applyEnvironmentalPerturbations(
                    sourcePixels = basePixels,
                    width = 64,
                    height = 64,
                    lighting = config.lightingCondition,
                    crowd = config.crowdCondition,
                    streamQuality = config.streamQualityCondition,
                    seed = trial * 131 + wpIdx * 17 + 7
                )
                val extraction = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
                    pixels = perturbed,
                    width = 64,
                    height = 64,
                    mode = route.embeddingMode,
                    illuminationNormalization = config.illuminationNormalization,
                    referenceEmbedding = route.waypoints[wpIdx].embedding
                )
                val result = localizer.localize(route, extraction, config)
                val top1 = result.matchedIndex == wpIdx
                val top3 = result.top3Indices.contains(wpIdx)
                if (top1) top1Hits++
                if (top3) top3Hits++
                sumSim += result.rawSimilarity
                sumLatency += result.inferenceLatencyMs
                totalSamples++

                traces.add(
                    EvaluationTraceEntry(
                        timestampMs = System.currentTimeMillis() + totalSamples,
                        routeId = route.id,
                        predictedIndex = result.matchedIndex,
                        groundTruthIndex = wpIdx,
                        top3Indices = result.top3Indices,
                        rawSimilarity = result.rawSimilarity,
                        smoothedSimilarity = result.smoothedSimilarity,
                        isConfident = result.isConfident,
                        isTop1Correct = top1,
                        isTop3Correct = top3,
                        direction = result.recommendedDirection,
                        inferenceLatencyMs = result.inferenceLatencyMs,
                        meanBrightness = result.frameMetrics.meanBrightness,
                        edgeSharpness = result.frameMetrics.edgeSharpness,
                        estimatedOcclusionRatio = result.frameMetrics.estimatedOcclusionRatio,
                        lightingCondition = config.lightingCondition,
                        crowdCondition = config.crowdCondition,
                        streamQualityCondition = config.streamQualityCondition,
                        streamStallCount = 0,
                        streamJitterMs = 0.0
                    )
                )
            }
        }

        val denom = totalSamples.coerceAtLeast(1).toFloat()
        val summary = ConditionEvaluationSummary(
            categoryName = categoryName,
            conditionLabel = conditionLabel,
            sampleCount = totalSamples,
            top1AccuracyPercent = (top1Hits * 100f) / denom,
            top3AccuracyPercent = (top3Hits * 100f) / denom,
            meanSimilarity = sumSim / denom,
            meanLatencyMs = sumLatency / denom
        )
        return summary to traces
    }

    private fun loadOrGenerateWaypointPixels(route: NavigationRoute): List<IntArray> {
        return route.waypoints.mapIndexed { idx, wp ->
            val path = wp.imagePath
            if (!path.isNullOrBlank() && File(path).exists()) {
                val bmp = runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
                if (bmp != null) {
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, 64, 64, true)
                    val px = IntArray(64 * 64)
                    scaled.getPixels(px, 0, 64, 0, 0, 64, 64)
                    if (scaled !== bmp) scaled.recycle()
                    bmp.recycle()
                    return@mapIndexed px
                }
            }
            RouteRepository.generateCorridorWaypointPixels(idx, 64, 64)
        }
    }

    private fun formatReportText(
        route: NavigationRoute,
        config: NavigationConfig,
        summaries: List<ConditionEvaluationSummary>,
        csvFile: File?
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Route: ${route.name} (${route.waypoints.size} waypoints)")
        sb.appendLine("Embedding: ${route.embeddingMode.title}")
        sb.appendLine("Topological Prior: ${if (config.useTopologicalPrior) "ON" else "OFF"} | Illum. Norm: ${if (config.illuminationNormalization) "ON" else "OFF"}")
        sb.appendLine()

        val grouped = summaries.groupBy { it.categoryName }
        for ((category, items) in grouped) {
            sb.appendLine("=== $category Impact ===")
            for (item in items) {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "• %-24s | Top-1: %5.1f%% | Top-3: %5.1f%% | Sim: %.2f | %.2f ms",
                        item.conditionLabel,
                        item.top1AccuracyPercent,
                        item.top3AccuracyPercent,
                        item.meanSimilarity,
                        item.meanLatencyMs
                    )
                )
            }
            sb.appendLine()
        }

        if (traceHistory.isNotEmpty()) {
            val liveEntries = getTraceEntries()
            val liveTop1 = liveEntries.count { it.isTop1Correct } * 100f / liveEntries.size
            val liveSim = liveEntries.map { it.rawSimilarity }.average()
            val liveLat = liveEntries.map { it.inferenceLatencyMs }.average()
            sb.appendLine("=== Live Session Telemetry (${liveEntries.size} frames) ===")
            sb.appendLine(
                String.format(
                    Locale.US,
                    "• Live Top-1 Match Rate: %.1f%% | Mean Sim: %.2f | Mean Latency: %.2f ms",
                    liveTop1,
                    liveSim,
                    liveLat
                )
            )
            sb.appendLine()
        }

        if (csvFile != null) {
            sb.appendLine("Saved CSV Trace: ${csvFile.name}")
            sb.appendLine("Path: ${csvFile.absolutePath}")
        }
        return sb.toString()
    }
}
