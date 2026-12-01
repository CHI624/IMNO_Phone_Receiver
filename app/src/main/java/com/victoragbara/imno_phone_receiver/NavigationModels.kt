package com.victoragbara.imno_phone_receiver

/**
 * Directional instructions displayed on the smart glasses / receiver HUD
 * when a waypoint is recognized along a recorded indoor route.
 */
enum class NavigationDirection(
    val displayLabel: String,
    val shortLabel: String,
    val symbol: String,
    val angleDegrees: Float
) {
    FORWARD("Go Straight", "Straight", "⬆️", 0f),
    SLIGHT_LEFT("Keep Slight Left", "Slight L", "↖️", -35f),
    LEFT("Turn Left", "Left", "⬅️", -90f),
    SLIGHT_RIGHT("Keep Slight Right", "Slight R", "↗️", 35f),
    RIGHT("Turn Right", "Right", "➡️", 90f),
    STAIRS_UP("Stairs / Elevator Up", "Up", "⏫", 0f),
    STAIRS_DOWN("Stairs / Elevator Down", "Down", "⏬", 0f),
    TURN_AROUND("Turn Around", "U-Turn", "🔄", 180f),
    DESTINATION("Arrived at Destination", "Arrived", "🏁", 0f);

    companion object {
        fun fromNameOrDefault(name: String?): NavigationDirection {
            if (name == null) return FORWARD
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: FORWARD
        }
    }
}

/**
 * Embedding extraction modes for Visual Place Recognition (VPR).
 */
enum class EmbeddingMode(val title: String, val dimension: Int, val description: String) {
    HYBRID_SPATIAL_VPR(
        title = "Hybrid Spatial VPR (288-D)",
        dimension = 288,
        description = "Multi-scale oriented gradients (HOG) + illumination-invariant chromaticity + spatial layout"
    ),
    ILLUMINATION_INVARIANT_HOG(
        title = "Illumination-Invariant HOG (256-D)",
        dimension = 256,
        description = "Contrast-normalized structural edge orientation histograms for harsh lighting shifts"
    ),
    COMPACT_APPEARANCE(
        title = "Compact Appearance (192-D)",
        dimension = 192,
        description = "Fast spatial color-luminance grid baseline descriptor"
    );

    companion object {
        fun fromNameOrDefault(name: String?): EmbeddingMode {
            if (name == null) return HYBRID_SPATIAL_VPR
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: HYBRID_SPATIAL_VPR
        }
    }
}

/**
 * Video feed source supplying frames for visual place recognition.
 */
enum class VideoSourceMode {
    GLASSES_WEBSOCKET,
    RTSP_STREAM,
    LOCAL_CAMERA,
    DEMO_FEED
}

/**
 * Runtime execution state required by Part B ("controlled at runtime: start, stop and pause").
 */
enum class AiRuntimeState {
    STOPPED,
    RUNNING,
    PAUSED
}

/**
 * Operating mode of the Part B Indoor Visual Navigation system.
 */
enum class NavigationAppMode {
    STREAM_ONLY,
    RECORD_ROUTE,
    NAVIGATE_ROUTE
}

/**
 * Environmental condition tags for evaluating localization accuracy under varying conditions.
 */
enum class LightingCondition(val label: String) {
    NORMAL("Normal Indoor"),
    BRIGHT_GLARE("Bright / Glare"),
    DIM_LOW_LIGHT("Dim / Low-Light"),
    CHANGED_LIGHTING("Changed Lighting")
}

enum class CrowdCondition(val label: String) {
    EMPTY("Empty (0% Crowd)"),
    LOW("Low Crowd"),
    MEDIUM("Medium Crowd"),
    HEAVY("Heavy Crowd / Occlusion")
}

enum class StreamQualityCondition(val label: String) {
    HIGH("High (720p/1080p)"),
    MEDIUM("Medium (480p)"),
    LOW_DEGRADED("Low / Degraded (360p)")
}

/**
 * Field evaluation scenarios required by Part C (Lab / Office / Campus / Home).
 */
enum class TrialScenario(val shortLabel: String, val displayName: String) {
    LAB("Lab", "Lab / Classroom"),
    OFFICE("Office", "Office / Corridor"),
    CAMPUS("Campus", "Campus Indoor/Outdoor"),
    HOME("Home", "Home / Apartment")
}

/**
 * Wireless network types under field evaluation (PAL3.0, 5G, Hotspot, etc.).
 */
enum class TrialNetworkType(val shortLabel: String, val displayName: String) {
    PAL3_0("PAL3.0", "PAL3.0 Wi-Fi"),
    CELLULAR_5G("5G", "5G / Cellular"),
    HOTSPOT("Hotspot", "Phone Personal Hotspot"),
    WIFI_OTHER("Wi-Fi", "Other Wi-Fi")
}

/**
 * Advance configuration settings for the AI application (Part B requirement).
 */
data class NavigationConfig(
    val embeddingMode: EmbeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
    val inferenceIntervalMs: Long = 350L,
    val similarityThreshold: Float = 0.60f,
    val autoCaptureRecordIntervalMs: Long = 1400L,
    val autoCaptureMaxSimilarity: Float = 0.94f,
    val autoRecordWaypoints: Boolean = true,
    val useTopologicalPrior: Boolean = true,
    val temporalSmoothingAlpha: Float = 0.65f,
    val illuminationNormalization: Boolean = true,
    val lightingCondition: LightingCondition = LightingCondition.NORMAL,
    val crowdCondition: CrowdCondition = CrowdCondition.EMPTY,
    val streamQualityCondition: StreamQualityCondition = StreamQualityCondition.HIGH,
    val simulatedEnvPerturbation: Boolean = false,
    val trialScenario: TrialScenario = TrialScenario.LAB,
    val trialNetworkType: TrialNetworkType = TrialNetworkType.PAL3_0,
    val adaptiveBitrateEnabled: Boolean = true
)

/**
 * A recorded keyframe waypoint along an indoor route.
 */
data class RouteWaypoint(
    val index: Int,
    val id: String,
    val timestampMs: Long,
    val direction: NavigationDirection,
    val label: String,
    val embedding: FloatArray,
    val imagePath: String? = null,
    val referenceBrightness: Float = 128f,
    val referenceEdgeDensity: Float = 0.1f,
    val headingYawDeg: Float? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RouteWaypoint) return false
        return index == other.index &&
            id == other.id &&
            timestampMs == other.timestampMs &&
            direction == other.direction &&
            label == other.label &&
            embedding.contentEquals(other.embedding) &&
            imagePath == other.imagePath
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + id.hashCode()
        result = 31 * result + direction.hashCode()
        result = 31 * result + embedding.contentHashCode()
        return result
    }
}

/**
 * A complete indoor navigation route recorded by walking from start to destination once.
 */
data class NavigationRoute(
    val id: String,
    val name: String,
    val createdAtMs: Long,
    val embeddingMode: EmbeddingMode,
    val waypoints: MutableList<RouteWaypoint> = mutableListOf()
)

/**
 * Telemetry & quality metrics computed on each video frame.
 */
data class FrameEnvironmentMetrics(
    val meanBrightness: Float,
    val contrastStd: Float,
    val edgeSharpness: Float,
    val estimatedOcclusionRatio: Float
)

/**
 * Output of Visual Place Recognition on a single live frame.
 */
data class LocalizationResult(
    val matchedWaypoint: RouteWaypoint?,
    val matchedIndex: Int,
    val rawSimilarity: Float,
    val smoothedSimilarity: Float,
    val secondBestSimilarity: Float,
    val top3Indices: List<Int>,
    val isConfident: Boolean,
    val recommendedDirection: NavigationDirection,
    val nextDirection: NavigationDirection?,
    val progressFraction: Float,
    val inferenceLatencyMs: Double,
    val frameMetrics: FrameEnvironmentMetrics,
    val allSimilarities: FloatArray = FloatArray(0)
)

/**
 * Single evaluation trace entry logged during live navigation or benchmark runs.
 */
data class EvaluationTraceEntry(
    val timestampMs: Long,
    val routeId: String,
    val predictedIndex: Int,
    val groundTruthIndex: Int,
    val top3Indices: List<Int>,
    val rawSimilarity: Float,
    val smoothedSimilarity: Float,
    val isConfident: Boolean,
    val isTop1Correct: Boolean,
    val isTop3Correct: Boolean,
    val direction: NavigationDirection,
    val inferenceLatencyMs: Double,
    val meanBrightness: Float,
    val edgeSharpness: Float,
    val estimatedOcclusionRatio: Float,
    val lightingCondition: LightingCondition,
    val crowdCondition: CrowdCondition,
    val streamQualityCondition: StreamQualityCondition,
    val streamStallCount: Int,
    val streamJitterMs: Double
)

/**
 * Summary breakdown for a specific evaluation scenario (Lighting / Crowds / Stream Quality).
 */
data class ConditionEvaluationSummary(
    val categoryName: String,
    val conditionLabel: String,
    val sampleCount: Int,
    val top1AccuracyPercent: Float,
    val top3AccuracyPercent: Float,
    val meanSimilarity: Float,
    val meanLatencyMs: Double
)
