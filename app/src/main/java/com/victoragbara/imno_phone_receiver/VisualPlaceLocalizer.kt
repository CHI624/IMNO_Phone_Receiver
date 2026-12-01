package com.victoragbara.imno_phone_receiver

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Topological Visual Place Recognition (VPR) Localizer & Visual-Inertial Trajectory Steering Predictor.
 *
 * - Matches live frame image embeddings against saved route waypoint embeddings using
 *   viewpoint-tolerant spatial similarity (60%–100% match scale).
 * - Protects against blank/featureless wall matches and wild backward jumps via low-texture
 *   gating and asymmetric forward/backward relocalization hysteresis.
 * - Fuses onboard IMU camera yaw (`liveYawDeg`) with recorded waypoint headings (`headingYawDeg`)
 *   when available so 90° indoor turns stay exact even while turning past featureless walls,
 *   while preserving a strengthened pure-visual fallback for non-IMU routes.
 */
class VisualPlaceLocalizer {

    private var smoothedScores: FloatArray? = null
    private var lastMatchedIndex: Int = -1
    private var activeRouteId: String? = null
    private var preparedWaypoints: List<VisualPlaceEmbeddingExtractor.PreparedEmbedding> = emptyList()
    private var routeImuHeadingsUsable: Boolean = false
    private var distantCandidateIndex: Int = -1
    private var consecutiveDistantCount: Int = 0
    private var consecutiveLowConfFrames: Int = 0
    private var smoothedTurnOffset: Float = 0f
    private var yawAlignmentOffsetDeg: Float? = null
    private var smoothedHeadingErrDeg: Float = 0f
    private var committedDirection: NavigationDirection? = null
    private var pendingDirection: NavigationDirection? = null
    private var pendingDirectionStreak: Int = 0

    fun reset() {
        smoothedScores = null
        lastMatchedIndex = -1
        activeRouteId = null
        preparedWaypoints = emptyList()
        routeImuHeadingsUsable = false
        distantCandidateIndex = -1
        consecutiveDistantCount = 0
        consecutiveLowConfFrames = 0
        smoothedTurnOffset = 0f
        yawAlignmentOffsetDeg = null
        smoothedHeadingErrDeg = 0f
        committedDirection = null
        pendingDirection = null
        pendingDirectionStreak = 0
    }

    /**
     * Localizes a live frame against [route] using its extracted [extraction], [config],
     * and optional live camera yaw [liveYawDeg] (clockwise-positive degrees from glasses/iPhone IMU).
     */
    fun localize(
        route: NavigationRoute,
        extraction: VisualPlaceEmbeddingExtractor.ExtractionOutput,
        config: NavigationConfig,
        liveYawDeg: Float? = null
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
            routeImuHeadingsUsable = hasUsableRecordedImuHeadings(waypoints, preparedWaypoints)
            lastMatchedIndex = -1
            distantCandidateIndex = -1
            consecutiveDistantCount = 0
            consecutiveLowConfFrames = 0
            smoothedTurnOffset = 0f
            yawAlignmentOffsetDeg = null
            smoothedHeadingErrDeg = 0f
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

        // Detect featureless blank walls (e.g. close-up painted wall during a tight corner turn)
        val isFeaturelessWall = route.id != RouteRepository.DEMO_ROUTE_ID &&
            extraction.metrics.edgeSharpness < BLANK_WALL_MAX_SHARPNESS &&
            extraction.metrics.contrastStd < BLANK_WALL_MAX_CONTRAST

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

        val liveRouteYawEstimate: Float? = if (routeImuHeadingsUsable && liveYawDeg != null && yawAlignmentOffsetDeg != null) {
            normalizeAngleDeg(liveYawDeg - yawAlignmentOffsetDeg!!)
        } else {
            null
        }

        // Evaluate local topological neighborhood vs distant relocalization candidates
        var allowDistantRelocalization = false
        if (config.useTopologicalPrior && lastMatchedIndex in 0 until n && !isFeaturelessWall) {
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
            val signedDelta = globalBestIdx - lastMatchedIndex
            val globalDelta = abs(signedDelta)
            val localStillValid = localBestSim >= config.similarityThreshold

            // Exact pre-Part-D relocalization thresholds: holds DESTINATION solidly while still there,
            // and relocalizes cleanly back to WP 1 as soon as localBestSim drops below threshold.
            val requiredMargin = if (localStillValid) 0.12f else 0.05f
            val requiredStreak = if (localStillValid) 5 else 3

            // Only apply IMU heading gate mid-route when local match is still valid and route IMU headings are healthy
            val headingConsistent = if (localStillValid &&
                liveRouteYawEstimate != null &&
                waypoints[globalBestIdx].headingYawDeg != null
            ) {
                abs(normalizeAngleDeg(waypoints[globalBestIdx].headingYawDeg!! - liveRouteYawEstimate)) <= 110f
            } else {
                true
            }

            if (globalDelta > 2 &&
                headingConsistent &&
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
        } else if (isFeaturelessWall) {
            distantCandidateIndex = -1
            consecutiveDistantCount = 0
        }

        // Apply topological sequence prior, gentle IMU heading tie-breaker, and monocular depth-zoom check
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

            // IMU heading anti-aliasing (only when route has verified healthy recorded IMU headings):
            // Strongly distinguishes opposite-direction views inside the same enclosed room (e.g., 180 deg U-turns).
            if (route.id != RouteRepository.DEMO_ROUTE_ID &&
                routeImuHeadingsUsable &&
                liveRouteYawEstimate != null &&
                waypoints[i].headingYawDeg != null
            ) {
                val headingErr = abs(normalizeAngleDeg(waypoints[i].headingYawDeg!! - liveRouteYawEstimate))
                score += when {
                    headingErr <= 38f -> 0.045f
                    headingErr >= 135f -> -0.085f
                    headingErr >= 95f -> -0.040f
                    else -> 0f
                }
            }

            rankingScores[i] = score
        }

        // Rank all waypoints by topological-adjusted score
        val rankedIndices = (0 until n).sortedByDescending { rankingScores[it] }
        val rankedBestIdx = rankedIndices[0]
        val secondBestSim = if (rankedIndices.size > 1) rawSims[rankedIndices[1]] else 0f
        val top3 = rankedIndices.take(min(3, n))

        val rankedRawSim = rawSims[rankedBestIdx]
        val rankedSmoothedSim = max(rankedRawSim, currentSmoothed[rankedBestIdx]).coerceIn(0f, 1f)
        val rawConfident = rankedSmoothedSim >= config.similarityThreshold || rankedRawSim >= config.similarityThreshold

        // Hold the previous waypoint briefly during featureless blank walls OR mid-turn visual dips
        // while calibrated IMU gyro is actively guiding the user through a tight enclosed-room turn.
        val hasCalibratedImu = routeImuHeadingsUsable && liveYawDeg != null && yawAlignmentOffsetDeg != null
        val isMidTurnWithImu = hasCalibratedImu &&
            lastMatchedIndex in 0 until n &&
            waypoints[lastMatchedIndex].headingYawDeg != null &&
            abs(normalizeAngleDeg(liveRouteYawEstimate!! - waypoints[lastMatchedIndex].headingYawDeg!!)) >= 20f
        val maxGraceFrames = when {
            isFeaturelessWall && hasCalibratedImu -> 5
            isMidTurnWithImu -> 6
            isFeaturelessWall -> 2
            else -> 0
        }
        val withinGrace = lastMatchedIndex in 0 until n &&
            route.id != RouteRepository.DEMO_ROUTE_ID &&
            consecutiveLowConfFrames < maxGraceFrames &&
            (isFeaturelessWall || (isMidTurnWithImu && rankedSmoothedSim >= config.similarityThreshold - 0.16f))

        val effectiveIdx: Int
        val isConfident: Boolean
        if (rawConfident && !isFeaturelessWall) {
            if (allowDistantRelocalization) {
                consecutiveDistantCount = 0
                distantCandidateIndex = -1
                // Re-anchor IMU yaw offset immediately after a distant jump
                yawAlignmentOffsetDeg = null
            }
            lastMatchedIndex = rankedBestIdx
            consecutiveLowConfFrames = 0
            effectiveIdx = rankedBestIdx
            isConfident = true
        } else if (withinGrace) {
            consecutiveLowConfFrames++
            effectiveIdx = lastMatchedIndex
            isConfident = true
        } else {
            consecutiveLowConfFrames++
            effectiveIdx = if (isFeaturelessWall && lastMatchedIndex in 0 until n) lastMatchedIndex else rankedBestIdx
            isConfident = rawConfident && !isFeaturelessWall
        }

        val bestRawSim = rawSims[effectiveIdx]
        val bestSmoothedSim = max(bestRawSim, currentSmoothed[effectiveIdx]).coerceIn(0f, 1f)

        val (recommendedDir, upcomingDir) = predictNavigationDirections(
            route = route,
            waypoints = waypoints,
            bestIdx = effectiveIdx,
            preparedQuery = preparedQuery,
            bestRawSim = bestRawSim,
            bestSmoothedSim = bestSmoothedSim,
            rawVisualConfident = rawConfident && !isFeaturelessWall,
            liveYawDeg = liveYawDeg,
            config = config
        )

        val progress = if (n <= 1) {
            1f
        } else {
            (effectiveIdx.toFloat() / (n - 1).toFloat()).coerceIn(0f, 1f)
        }

        return LocalizationResult(
            matchedWaypoint = waypoints[effectiveIdx],
            matchedIndex = effectiveIdx,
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
     * Predicts the immediate steering direction and upcoming turn direction by fusing:
     * 1. Live IMU camera yaw (`liveYawDeg`) vs recorded waypoint headings (`headingYawDeg`) when present
     * 2. Visual horizontal trajectory (`W_i -> W_{i+1}`) and live camera viewpoint alignment
     * 3. Non-latched explicit/inferred waypoint labels (fixing 90° out-of-FOV corner overlap drops)
     * 4. Hysteresis + streak commitment so active directions hold steady without flickering
     */
    private fun predictNavigationDirections(
        route: NavigationRoute,
        waypoints: List<RouteWaypoint>,
        bestIdx: Int,
        preparedQuery: VisualPlaceEmbeddingExtractor.PreparedEmbedding,
        bestRawSim: Float,
        bestSmoothedSim: Float,
        rawVisualConfident: Boolean,
        liveYawDeg: Float?,
        config: NavigationConfig
    ): Pair<NavigationDirection, NavigationDirection?> {
        val n = waypoints.size
        val matchedWp = waypoints[bestIdx]

        if (bestIdx == n - 1 || matchedWp.direction == NavigationDirection.DESTINATION) {
            smoothedTurnOffset = 0f
            smoothedHeadingErrDeg = 0f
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

        // Real recorded route — Path A: Visual-Inertial Heading Fusion (only when route has usable recorded IMU headings)
        val matchedYaw = matchedWp.headingYawDeg
        if (routeImuHeadingsUsable && liveYawDeg != null && matchedYaw != null) {
            if (rawVisualConfident) {
                // Fine-align recorded heading using live horizontal pixel offset (~±25° visual FOV span)
                val visualYawCorrection = (liveToMatchOffset * 25f).coerceIn(-25f, 25f)
                val impliedRouteYaw = normalizeAngleDeg(matchedYaw - visualYawCorrection)
                val instantOffset = normalizeAngleDeg(liveYawDeg - impliedRouteYaw)
                val prevOffset = yawAlignmentOffsetDeg
                yawAlignmentOffsetDeg = if (prevOffset == null) {
                    instantOffset
                } else {
                    val alpha = if (bestRawSim >= 0.78f) 0.30f else 0.16f
                    normalizeAngleDeg(prevOffset + alpha * normalizeAngleDeg(instantOffset - prevOffset))
                }
            }

            val alignOffset = yawAlignmentOffsetDeg
            if (alignOffset != null) {
                val targetRouteYaw = computeTargetRouteHeadingDeg(waypoints, bestIdx, matchedYaw)
                val currentRouteYaw = normalizeAngleDeg(liveYawDeg - alignOffset)
                val rawErrDeg = normalizeAngleDeg(targetRouteYaw - currentRouteYaw)
                val errDelta = normalizeAngleDeg(rawErrDeg - smoothedHeadingErrDeg)
                // Steady EMA smoothing so 1-waypoint boundary jitter never causes single-frame direction flips
                smoothedHeadingErrDeg = normalizeAngleDeg(smoothedHeadingErrDeg + 0.65f * errDelta)

                val recommended = commitHeadingDirection(
                    headingErrDeg = smoothedHeadingErrDeg,
                    isStrongConfidence = rawVisualConfident || consecutiveLowConfFrames <= 6
                )
                val upcomingDirection = findUpcomingDirection(route, waypoints, bestIdx, recommended)
                return recommended to upcomingDirection
            }
        }

        // Real recorded route — Path B: Strengthened Pure-Visual Steering (non-IMU / legacy routes)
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
        val effectivePathTurn = when {
            // At sharp 90° indoor corners, 2D shift correlation loses FOV overlap (pathTurnOffset ~ 0).
            // Trust the non-latched waypoint turn direction instead of diluting it into FORWARD.
            tagOffset != 0f && abs(pathTurnOffset) < 0.22f -> {
                tagOffset
            }
            tagOffset != 0f && tagOffset * pathTurnOffset > 0f && abs(tagOffset) > abs(pathTurnOffset) -> {
                0.60f * tagOffset + 0.40f * pathTurnOffset
            }
            else -> pathTurnOffset
        }

        // When W_{i+1} is around a 90° corner (liveToNext1 ~ 0), do not dilute effectivePathTurn by 0.55x.
        val rawSteer = if (abs(liveToNext1) >= 0.05f) {
            (0.55f * (liveToMatchOffset + effectivePathTurn) + 0.45f * liveToNext1).coerceIn(-1f, 1f)
        } else {
            (liveToMatchOffset + effectivePathTurn).coerceIn(-1f, 1f)
        }
        smoothedTurnOffset = 0.70f * rawSteer + 0.30f * smoothedTurnOffset

        val recommended = commitDirectionWithInsistence(
            offset = smoothedTurnOffset,
            bestRawSim = bestRawSim,
            bestSmoothedSim = bestSmoothedSim,
            similarityThreshold = config.similarityThreshold
        )

        val upcomingDirection = findUpcomingDirection(route, waypoints, bestIdx, recommended)
        return recommended to upcomingDirection
    }

    /**
     * Computes the desired heading along the recorded route starting at [index]:
     * - If the immediate segment W_i -> W_{i+1} turns (`|d1| >= 18°`), blends with W_{i+2} when
     *   continuing in the same turn direction so a 90° corner split over 2 keyframes gives a crisp
     *   full-turn target right at the corner entry.
     * - If the immediate segment is straight (`|d1| < 18°`), stays aligned to the straight corridor
     *   instead of firing an upcoming corner early (upcoming turn is shown in `nextDirection`).
     */
    private fun computeTargetRouteHeadingDeg(
        waypoints: List<RouteWaypoint>,
        index: Int,
        baseYaw: Float
    ): Float {
        val next1 = waypoints.getOrNull(index + 1)?.headingYawDeg
        val next2 = waypoints.getOrNull(index + 2)?.headingYawDeg
        if (next1 == null) return baseYaw

        val d1 = normalizeAngleDeg(next1 - baseYaw)
        val d2 = if (next2 != null) normalizeAngleDeg(next2 - baseYaw) else d1

        val turnFromBase = when {
            abs(d1) >= 18f && d1 * d2 > 0f && abs(d2) > abs(d1) && abs(d2) <= 135f -> {
                0.35f * d1 + 0.65f * d2
            }
            abs(d1) >= 16f -> d1
            else -> 0.50f * d1
        }
        return normalizeAngleDeg(baseYaw + turnFromBase)
    }

    private fun commitHeadingDirection(
        headingErrDeg: Float,
        isStrongConfidence: Boolean
    ): NavigationDirection {
        val prevCommitted = committedDirection
        var candidate = directionFromTurnAngleDeg(headingErrDeg, prevCommitted)
        if ((prevCommitted == NavigationDirection.LEFT && candidate == NavigationDirection.SLIGHT_RIGHT) ||
            (prevCommitted == NavigationDirection.RIGHT && candidate == NavigationDirection.SLIGHT_LEFT)
        ) {
            candidate = NavigationDirection.FORWARD
        }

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

        if (candidate == pendingDirection) {
            pendingDirectionStreak++
        } else {
            pendingDirection = candidate
            pendingDirectionStreak = 1
        }
        // Require 2 consecutive consistent frames (matching pre-Part-D hysteresis) so 1-frame
        // waypoint boundary jitter never flickers between GO STRAIGHT and TURN RIGHT.
        if (pendingDirectionStreak >= 2) {
            committedDirection = candidate
            pendingDirection = null
            pendingDirectionStreak = 0
        }
        return committedDirection ?: candidate
    }

    private fun findUpcomingDirection(
        route: NavigationRoute,
        waypoints: List<RouteWaypoint>,
        bestIdx: Int,
        recommended: NavigationDirection
    ): NavigationDirection? {
        val n = waypoints.size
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
        return upcomingDirection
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
        // Prefer recorded IMU heading delta when route has usable IMU headings
        val curYaw = waypoints[index].headingYawDeg
        val nextYaw = waypoints.getOrNull(index + 1)?.headingYawDeg
        if (routeImuHeadingsUsable && curYaw != null && nextYaw != null) {
            val delta = normalizeAngleDeg(nextYaw - curYaw)
            val imuDir = directionFromTurnAngleDeg(delta, prevDirection = null)
            if (imuDir != NavigationDirection.FORWARD) return imuDir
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
            NavigationDirection.RIGHT -> 0.56f
            NavigationDirection.SLIGHT_RIGHT -> 0.30f
            NavigationDirection.LEFT -> -0.56f
            NavigationDirection.SLIGHT_LEFT -> -0.30f
            NavigationDirection.TURN_AROUND -> 0.85f
            else -> 0f
        }
    }

    companion object {
        const val BLANK_WALL_MAX_SHARPNESS = 0.72f
        const val BLANK_WALL_MAX_CONTRAST = 16.0f

        /**
         * Detects whether a recorded route's `headingYawDeg` metadata is healthy and usable.
         * Guards against legacy/corrupted routes where waypoints have a frozen/flat yaw
         * (e.g., stuck near ±179° from an axis-transposed sensor, even if WP 1 had a startup tilt outlier).
         */
        fun hasUsableRecordedImuHeadings(
            waypoints: List<RouteWaypoint>,
            preparedWaypoints: List<VisualPlaceEmbeddingExtractor.PreparedEmbedding>
        ): Boolean {
            val yaws = waypoints.mapNotNull { it.headingYawDeg }
            if (yaws.size < 2) return false

            // Outlier-resistant stuck-at-pi check: if >= 75% of a route's yaws sit within 16 deg of ±180 deg,
            // it is the signature of an axis-transposed gravity reading (even if WP 1 differed while lifting the phone).
            if (yaws.size >= 5) {
                val nearPiCount = yaws.count { abs(abs(normalizeAngleDeg(it)) - 180f) <= 16f }
                if (nearPiCount * 4 >= yaws.size * 3) return false
            }

            // Use the median-like interior sample (index 1 when available) so a single WP 1 pickup outlier
            // cannot mask an otherwise completely flat/frozen yaw track.
            val checkSlice = if (yaws.size >= 4) yaws.drop(1) else yaws
            val baseYaw = checkSlice.first()
            var maxDeltaFromBase = 0f
            for (y in checkSlice) {
                val d = abs(normalizeAngleDeg(y - baseYaw))
                if (d > maxDeltaFromBase) maxDeltaFromBase = d
            }
            if (maxDeltaFromBase >= 14f) return true
            if (yaws.size < 6) return true

            val n = min(waypoints.size, preparedWaypoints.size)
            for (i in 0 until n - 1) {
                val visualTurn = VisualPlaceEmbeddingExtractor.estimateImmediateTurnOffsetAt(
                    waypoints = waypoints,
                    index = i,
                    preparedWaypoints = preparedWaypoints
                )
                if (abs(visualTurn) >= 0.22f) return false
            }
            return true
        }

        /**
         * Wraps any angle in degrees into `[-180, +180)`.
         */
        fun normalizeAngleDeg(deg: Float): Float {
            var a = deg % 360f
            if (a >= 180f) a -= 360f
            if (a < -180f) a += 360f
            return a
        }

        /**
         * Maps a signed turn angle in degrees (positive = clockwise / right, negative = left)
         * to a [NavigationDirection] with hysteresis against [prevDirection].
         */
        fun directionFromTurnAngleDeg(
            turnDeg: Float,
            prevDirection: NavigationDirection?
        ): NavigationDirection {
            val norm = normalizeAngleDeg(turnDeg)
            val mag = abs(norm)
            if (mag >= 135f || (prevDirection == NavigationDirection.TURN_AROUND && mag >= 115f)) {
                return NavigationDirection.TURN_AROUND
            }
            val isRight = norm >= 0f
            val hardDir = if (isRight) NavigationDirection.RIGHT else NavigationDirection.LEFT
            val slightDir = if (isRight) NavigationDirection.SLIGHT_RIGHT else NavigationDirection.SLIGHT_LEFT
            val sameHard = prevDirection == hardDir
            val sameAny = sameHard || prevDirection == slightDir
            return when {
                mag >= 34f || (sameHard && mag >= 22f) -> hardDir
                mag >= 16f || (sameAny && mag >= 10f) -> slightDir
                else -> NavigationDirection.FORWARD
            }
        }

        /**
         * Computes orientation-independent clockwise-positive camera yaw in degrees from a
         * 3x3 row-major device-to-world rotation matrix (`R * [0, 0, -1]^T` projected to world XY).
         * Returns `null` if the camera is pointing nearly straight up/down (gimbal vertical).
         */
        fun cameraForwardYawFromRotationMatrix(r: FloatArray): Float? {
            if (r.size < 9) return null
            val fx = -r[2]
            val fy = -r[5]
            if (hypot(fx.toDouble(), fy.toDouble()) < 0.25) return null
            val deg = (atan2(fx.toDouble(), fy.toDouble()) * (180.0 / PI)).toFloat()
            return normalizeAngleDeg(deg)
        }
    }
}
