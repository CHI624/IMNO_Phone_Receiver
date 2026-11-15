package com.victoragbara.imno_phone_receiver

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Topological Visual Place Recognition (VPR) Localizer & Visual Trajectory Steering Predictor.
 *
 * - Matches live frame image embeddings against saved route waypoint embeddings using
 *   viewpoint-tolerant spatial similarity (60%–100% match scale).
 * - Enforces local topological continuity along the route with multi-frame relocalization
 *   hysteresis to prevent single-frame perceptual aliasing jumps across distant hallways.
 * - Predicts real-time navigation directions by combining the visual horizontal trajectory
 *   of the acquired route (W_i -> W_{i+1}, W_{i+2}) with the user's live camera viewpoint
 *   offset relative to the path.
 */
class VisualPlaceLocalizer {

    private var smoothedScores: FloatArray? = null
    private var lastMatchedIndex: Int = -1
    private var activeRouteId: String? = null
    private var preparedWaypoints: List<VisualPlaceEmbeddingExtractor.PreparedEmbedding> = emptyList()
    private var distantCandidateIndex: Int = -1
    private var consecutiveDistantCount: Int = 0
    private var smoothedTurnOffset: Float = 0f
    private var committedDirection: NavigationDirection? = null
    private var pendingDirection: NavigationDirection? = null
    private var pendingDirectionStreak: Int = 0

    fun reset() {
        smoothedScores = null
        lastMatchedIndex = -1
        activeRouteId = null
        preparedWaypoints = emptyList()
        distantCandidateIndex = -1
        consecutiveDistantCount = 0
        smoothedTurnOffset = 0f
        committedDirection = null
        pendingDirection = null
        pendingDirectionStreak = 0
    }

    /**
     * Localizes a live frame against [route] using its extracted [extraction] and [config].
     */
    fun localize(
        route: NavigationRoute,
        extraction: VisualPlaceEmbeddingExtractor.ExtractionOutput,
        config: NavigationConfig
    ): LocalizationResult {
        val waypoints = route.waypoints
        if (waypoints.isEmpty()) {
            return LocalizationResult(
                matchedWaypoint = null,
                matchedIndex = -1,
                rawSimilarity = 0f,
                smoothedSimilarity = 0f,
                secondBestSimilarity = 0f,
                top3Indices = emptyList(),
                isConfident = false,
                recommendedDirection = NavigationDirection.FORWARD,
                nextDirection = null,
                progressFraction = 0f,
                inferenceLatencyMs = extraction.latencyMs,
                frameMetrics = extraction.metrics
            )
        }

        if (activeRouteId != route.id || smoothedScores?.size != waypoints.size || preparedWaypoints.size != waypoints.size) {
            activeRouteId = route.id
            smoothedScores = FloatArray(waypoints.size)
            preparedWaypoints = waypoints.map { VisualPlaceEmbeddingExtractor.prepareEmbedding(it.embedding) }
            lastMatchedIndex = -1
            distantCandidateIndex = -1
            consecutiveDistantCount = 0
            smoothedTurnOffset = 0f
            committedDirection = null
            pendingDirection = null
            pendingDirectionStreak = 0
        }

        val n = waypoints.size
        val preparedQuery = VisualPlaceEmbeddingExtractor.prepareEmbedding(extraction.embedding)
        val rawSims = FloatArray(n)
        for (i in 0 until n) {
            rawSims[i] = VisualPlaceEmbeddingExtractor.cosineSimilarity(
                preparedQuery,
                preparedWaypoints[i]
            )
        }

        // Temporal EMA smoothing: responsive rise on new matches, fast enough decay to advance steps
        val prevSmoothed = smoothedScores ?: FloatArray(n)
        val isFirstFrame = lastMatchedIndex < 0
        val currentSmoothed = FloatArray(n)
        for (i in 0 until n) {
            currentSmoothed[i] = if (isFirstFrame) {
                rawSims[i]
            } else if (rawSims[i] >= prevSmoothed[i]) {
                0.90f * rawSims[i] + 0.10f * prevSmoothed[i]
            } else {
                0.85f * rawSims[i] + 0.15f * prevSmoothed[i]
            }
        }
        smoothedScores = currentSmoothed

        // Evaluate local topological neighborhood vs distant relocalization candidates
        var allowDistantRelocalization = false
        if (config.useTopologicalPrior && lastMatchedIndex in 0 until n) {
            var localBestSim = -1f
            var globalBestIdx = 0
            var globalBestSim = -1f
            for (i in 0 until n) {
                val s = currentSmoothed[i]
                if (s > globalBestSim) {
                    globalBestSim = s
                    globalBestIdx = i
                }
                val delta = i - lastMatchedIndex
                if (delta in -1..2 && s > localBestSim) {
                    localBestSim = s
                }
            }
            val globalDelta = abs(globalBestIdx - lastMatchedIndex)
            val localStillValid = localBestSim >= config.similarityThreshold
            val requiredMargin = if (localStillValid) 0.12f else 0.05f
            val requiredStreak = if (localStillValid) 5 else 3
            if (globalDelta > 2 &&
                globalBestSim >= config.similarityThreshold &&
                globalBestSim > localBestSim + requiredMargin
            ) {
                if (distantCandidateIndex >= 0 && abs(globalBestIdx - distantCandidateIndex) <= 3) {
                    consecutiveDistantCount++
                } else {
                    distantCandidateIndex = globalBestIdx
                    consecutiveDistantCount = 1
                }
                if (consecutiveDistantCount >= requiredStreak) {
                    allowDistantRelocalization = true
                }
            } else {
                distantCandidateIndex = -1
                consecutiveDistantCount = 0
            }
        }

        // Apply topological sequence prior and monocular depth-zoom check for candidate ranking
        val rankingScores = FloatArray(n)
        for (i in 0 until n) {
            var score = currentSmoothed[i]
            if (config.useTopologicalPrior && lastMatchedIndex in 0 until n && !allowDistantRelocalization) {
                val stepDelta = i - lastMatchedIndex
                var topologicalBonus = when (stepDelta) {
                    0 -> 0.046f       // Staying at same waypoint unless visually passed
                    1 -> 0.048f       // Gentle advance to next waypoint when not looming
                    2 -> 0.015f       // Advancing 2 waypoints forward
                    -1 -> 0.010f      // Slight step back
                    else -> -0.030f * min(abs(stepDelta), 5)
                }
                if (route.id != RouteRepository.DEMO_ROUTE_ID &&
                    stepDelta in 1..2 &&
                    currentSmoothed[i] >= 0.45f
                ) {
                    val zoomedSim = VisualPlaceEmbeddingExtractor.zoomedCenterSimilarity(
                        a = preparedQuery,
                        b = preparedWaypoints[i],
                        scale = 1.38f
                    )
                    var unshiftedMax = -1f
                    for (dx8 in -1..1) {
                        val s = VisualPlaceEmbeddingExtractor.spatialDebiasedShiftedSimilarity(
                            a = preparedQuery,
                            b = preparedWaypoints[i],
                            dx8 = dx8.toFloat(),
                            dy8 = 0f
                        )
                        if (s > unshiftedMax) {
                            unshiftedMax = s
                        }
                    }
                    if (zoomedSim > unshiftedMax + 0.020f) {
                        // Future corner matches center-zoom crop better -> user is still farther back down hall
                        topologicalBonus -= 0.045f
                    }
                }
                score += topologicalBonus
            }
            rankingScores[i] = score
        }

        // Rank all waypoints by topological-adjusted score
        val rankedIndices = (0 until n).sortedByDescending { rankingScores[it] }
        val bestIdx = rankedIndices[0]
        val secondBestSim = if (rankedIndices.size > 1) rawSims[rankedIndices[1]] else 0f
        val top3 = rankedIndices.take(min(3, n))

        val bestRawSim = rawSims[bestIdx]
        val bestSmoothedSim = max(bestRawSim, currentSmoothed[bestIdx]).coerceIn(0f, 1f)
        val isConfident = bestSmoothedSim >= config.similarityThreshold || bestRawSim >= config.similarityThreshold

        if (isConfident) {
            if (allowDistantRelocalization) {
                consecutiveDistantCount = 0
                distantCandidateIndex = -1
            }
            lastMatchedIndex = bestIdx
        }

        val (recommendedDir, upcomingDir) = predictNavigationDirections(
            route = route,
            waypoints = waypoints,
            bestIdx = bestIdx,
            preparedQuery = preparedQuery,
            bestRawSim = bestRawSim,
            bestSmoothedSim = bestSmoothedSim,
            config = config
        )

        val progress = if (n <= 1) {
            1f
        } else {
            (bestIdx.toFloat() / (n - 1).toFloat()).coerceIn(0f, 1f)
        }

        return LocalizationResult(
            matchedWaypoint = waypoints[bestIdx],
            matchedIndex = bestIdx,
            rawSimilarity = bestRawSim,
            smoothedSimilarity = bestSmoothedSim,
            secondBestSimilarity = secondBestSim,
            top3Indices = top3,
            isConfident = isConfident,
            recommendedDirection = recommendedDir,
            nextDirection = upcomingDir,
            progressFraction = progress,
            inferenceLatencyMs = extraction.latencyMs,
            frameMetrics = extraction.metrics,
            allSimilarities = rawSims
        )
    }

    /**
     * Predicts the immediate steering direction and upcoming turn direction based on:
     * 1. The immediate path segment from [bestIdx] -> [bestIdx + 1] (preventing early corner leaks)
     * 2. The user's live camera orientation ([preparedQuery]) relative to [bestIdx] and [bestIdx + 1]
     * 3. Filtered explicit waypoint labels (ignoring latched button runs and isolated glitches)
     * 4. Hysteresis + streak commitment so active directions hold steady once confident
     */
    private fun predictNavigationDirections(
        route: NavigationRoute,
        waypoints: List<RouteWaypoint>,
        bestIdx: Int,
        preparedQuery: VisualPlaceEmbeddingExtractor.PreparedEmbedding,
        bestRawSim: Float,
        bestSmoothedSim: Float,
        config: NavigationConfig
    ): Pair<NavigationDirection, NavigationDirection?> {
        val n = waypoints.size
        val matchedWp = waypoints[bestIdx]

        if (bestIdx == n - 1 || matchedWp.direction == NavigationDirection.DESTINATION) {
            smoothedTurnOffset = 0f
            committedDirection = NavigationDirection.DESTINATION
            pendingDirection = null
            pendingDirectionStreak = 0
            return NavigationDirection.DESTINATION to null
        }

        if (matchedWp.direction == NavigationDirection.STAIRS_UP ||
            matchedWp.direction == NavigationDirection.STAIRS_DOWN
        ) {
            committedDirection = matchedWp.direction
            pendingDirection = null
            pendingDirectionStreak = 0
            val nextDir = if (bestIdx + 1 < n) effectiveWaypointDirection(route, waypoints, bestIdx + 1) else null
            return matchedWp.direction to nextDir
        }

        val liveToMatchOffset = VisualPlaceEmbeddingExtractor.estimateHorizontalTurnOffset(
            fromEmb = preparedQuery,
            toEmb = preparedWaypoints[bestIdx]
        )

        // For the synthetic 10-waypoint Demo Route, honor blueprint directions when aligned,
        // and apply visual steering correction when the live camera is panned off-center.
        if (route.id == RouteRepository.DEMO_ROUTE_ID) {
            val recommended = if (abs(liveToMatchOffset) >= 0.24f) {
                val baseBias = directionToNominalOffset(matchedWp.direction)
                VisualPlaceEmbeddingExtractor.inferDirectionFromOffset(
                    (liveToMatchOffset + 0.5f * baseBias).coerceIn(-1f, 1f)
                )
            } else {
                matchedWp.direction
            }
            var upcoming: NavigationDirection? = null
            for (j in (bestIdx + 1) until min(n, bestIdx + 4)) {
                if (waypoints[j].direction != recommended) {
                    upcoming = waypoints[j].direction
                    break
                }
            }
            if (upcoming == null && bestIdx + 1 < n) {
                upcoming = waypoints[bestIdx + 1].direction
            }
            return recommended to upcoming
        }

        // Real recorded route: rely on immediate 1-step trajectory W_i -> W_{i+1} plus live alignment
        val pathTurnOffset = VisualPlaceEmbeddingExtractor.estimateImmediateTurnOffsetAt(
            waypoints = waypoints,
            index = bestIdx,
            preparedWaypoints = preparedWaypoints
        )
        val liveToNext1 = if (bestIdx + 1 < n) {
            VisualPlaceEmbeddingExtractor.estimateHorizontalTurnOffset(
                fromEmb = preparedQuery,
                toEmb = preparedWaypoints[bestIdx + 1]
            )
        } else {
            liveToMatchOffset
        }

        val tagOffset = filteredTagOffset(waypoints, bestIdx)
        val effectivePathTurn = if (tagOffset != 0f && abs(tagOffset) > abs(pathTurnOffset)) {
            0.25f * tagOffset + 0.75f * pathTurnOffset
        } else {
            pathTurnOffset
        }

        val rawSteer = (0.55f * (liveToMatchOffset + effectivePathTurn) + 0.45f * liveToNext1)
            .coerceIn(-1f, 1f)
        smoothedTurnOffset = 0.55f * rawSteer + 0.45f * smoothedTurnOffset

        val recommended = commitDirectionWithInsistence(
            offset = smoothedTurnOffset,
            bestRawSim = bestRawSim,
            bestSmoothedSim = bestSmoothedSim,
            similarityThreshold = config.similarityThreshold
        )

        // Look ahead 1..4 waypoints for the next upcoming turn warning along the acquired path
        var upcomingDirection: NavigationDirection? = null
        for (j in (bestIdx + 1) until min(n, bestIdx + 5)) {
            val stepDir = effectiveWaypointDirection(route, waypoints, j)
            if (stepDir != recommended) {
                upcomingDirection = stepDir
                break
            }
        }
        if (upcomingDirection == null && bestIdx + 1 < n) {
            upcomingDirection = effectiveWaypointDirection(route, waypoints, bestIdx + 1)
        }

        return recommended to upcomingDirection
    }

    /**
     * Stabilizes navigation guidance using Schmitt-trigger hysteresis, opposite-side bounce
     * suppression, and multi-frame direction commitment once confident.
     */
    private fun commitDirectionWithInsistence(
        offset: Float,
        bestRawSim: Float,
        bestSmoothedSim: Float,
        similarityThreshold: Float
    ): NavigationDirection {
        val prevCommitted = committedDirection
        var candidate = VisualPlaceEmbeddingExtractor.inferDirectionWithHysteresis(
            offset = offset,
            prevDirection = prevCommitted
        )
        if ((prevCommitted == NavigationDirection.LEFT && candidate == NavigationDirection.SLIGHT_RIGHT) ||
            (prevCommitted == NavigationDirection.RIGHT && candidate == NavigationDirection.SLIGHT_LEFT)
        ) {
            candidate = NavigationDirection.FORWARD
        }

        val isStrongConfidence = bestSmoothedSim >= similarityThreshold || bestRawSim >= similarityThreshold
        if (prevCommitted == null ||
            prevCommitted == NavigationDirection.DESTINATION ||
            prevCommitted == NavigationDirection.STAIRS_UP ||
            prevCommitted == NavigationDirection.STAIRS_DOWN
        ) {
            if (isStrongConfidence) {
                committedDirection = candidate
                pendingDirection = null
                pendingDirectionStreak = 0
            }
            return candidate
        }

        if (candidate == prevCommitted) {
            pendingDirection = null
            pendingDirectionStreak = 0
            return prevCommitted
        }

        if (bestSmoothedSim < similarityThreshold - 0.05f && bestRawSim < similarityThreshold - 0.05f) {
            return prevCommitted
        }

        if (candidate == pendingDirection) {
            pendingDirectionStreak++
        } else {
            pendingDirection = candidate
            pendingDirectionStreak = 1
        }

        val isOppositeHardTurn =
            (prevCommitted == NavigationDirection.LEFT && candidate == NavigationDirection.RIGHT) ||
            (prevCommitted == NavigationDirection.RIGHT && candidate == NavigationDirection.LEFT)
        val isSharpConfidentTurn = isStrongConfidence &&
            !isOppositeHardTurn &&
            bestRawSim >= 0.76f &&
            abs(offset) >= 0.56f &&
            (candidate == NavigationDirection.LEFT || candidate == NavigationDirection.RIGHT)

        if (pendingDirectionStreak >= 2 || isSharpConfidentTurn) {
            committedDirection = candidate
            pendingDirection = null
            pendingDirectionStreak = 0
        }
        return committedDirection ?: candidate
    }

    private fun filteredTagOffset(waypoints: List<RouteWaypoint>, index: Int): Float {
        val dir = waypoints[index].direction
        if (dir == NavigationDirection.FORWARD ||
            VisualPlaceEmbeddingExtractor.isLatchedTurnRun(waypoints, index)
        ) {
            return 0f
        }
        val nominal = directionToNominalOffset(dir)
        if (nominal == 0f) return 0f
        val prevDir = if (index > 0) waypoints[index - 1].direction else null
        val nextDir = if (index + 1 < waypoints.size) waypoints[index + 1].direction else null
        val flankedByForward = prevDir == NavigationDirection.FORWARD && nextDir == NavigationDirection.FORWARD
        val oppositeAfterHardTurn = (prevDir == NavigationDirection.LEFT && nominal > 0f) ||
            (prevDir == NavigationDirection.RIGHT && nominal < 0f)
        return if (flankedByForward || oppositeAfterHardTurn) 0f else nominal
    }

    private fun effectiveWaypointDirection(
        route: NavigationRoute,
        waypoints: List<RouteWaypoint>,
        index: Int
    ): NavigationDirection {
        val n = waypoints.size
        if (index !in 0 until n) return NavigationDirection.FORWARD
        if (index == n - 1 || waypoints[index].direction == NavigationDirection.DESTINATION) {
            return NavigationDirection.DESTINATION
        }
        val stored = waypoints[index].direction
        if (route.id == RouteRepository.DEMO_ROUTE_ID) return stored
        if (stored == NavigationDirection.STAIRS_UP || stored == NavigationDirection.STAIRS_DOWN) {
            return stored
        }
        val pathOffset = VisualPlaceEmbeddingExtractor.estimatePathTurnOffsetAt(
            waypoints = waypoints,
            index = index,
            preparedWaypoints = preparedWaypoints
        )
        val visualDir = VisualPlaceEmbeddingExtractor.inferDirectionFromOffset(pathOffset)
        if (visualDir != NavigationDirection.FORWARD) {
            return visualDir
        }
        return if (filteredTagOffset(waypoints, index) != 0f) stored else NavigationDirection.FORWARD
    }

    private fun directionToNominalOffset(direction: NavigationDirection): Float {
        return when (direction) {
            NavigationDirection.RIGHT -> 0.50f
            NavigationDirection.SLIGHT_RIGHT -> 0.26f
            NavigationDirection.LEFT -> -0.50f
            NavigationDirection.SLIGHT_LEFT -> -0.26f
            NavigationDirection.TURN_AROUND -> 0.85f
            else -> 0f
        }
    }
}
