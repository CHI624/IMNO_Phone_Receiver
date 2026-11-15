package com.victoragbara.imno_phone_receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class VisualNavigationTest {

    @Test
    fun embeddingIsUnitNormalizedAndMatchesConfiguredDimension() {
        val pixels = RouteRepository.generateCorridorWaypointPixels(0, 64, 64)
        for (mode in EmbeddingMode.values()) {
            val out = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
                pixels = pixels,
                width = 64,
                height = 64,
                mode = mode,
                illuminationNormalization = true
            )
            assertEquals(mode.dimension, out.embedding.size)
            var normSq = 0f
            for (v in out.embedding) {
                normSq += v * v
            }
            val norm = sqrt(normSq)
            assertEquals(1.0f, norm, 1e-3f)
        }
    }

    @Test
    fun localizerCorrectlyRecognizesAllWaypointsOnRoute() {
        val route = RouteRepository.buildDemoIndoorRoute(EmbeddingMode.HYBRID_SPATIAL_VPR)
        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig(
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            similarityThreshold = 0.65f,
            useTopologicalPrior = true
        )

        for (i in route.waypoints.indices) {
            val framePixels = RouteRepository.generateCorridorWaypointPixels(i, 64, 64)
            val extraction = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
                pixels = framePixels,
                width = 64,
                height = 64,
                mode = EmbeddingMode.HYBRID_SPATIAL_VPR
            )
            val result = localizer.localize(route, extraction, config)
            assertTrue("Expected confident match at waypoint $i", result.isConfident)
            assertEquals("Expected waypoint index $i", i, result.matchedIndex)
            assertEquals(route.waypoints[i].direction, result.recommendedDirection)
            assertTrue("Expected high similarity > 0.95", result.rawSimilarity > 0.95f)
        }
    }

    @Test
    fun maintainsHighAccuracyUnderLightingCrowdsAndStreamDegradation() {
        val route = RouteRepository.buildDemoIndoorRoute(EmbeddingMode.HYBRID_SPATIAL_VPR)
        val evaluator = NavigationEvaluator(context = null)
        val config = NavigationConfig(
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            similarityThreshold = 0.60f,
            useTopologicalPrior = true,
            illuminationNormalization = true
        )

        val report = evaluator.runConditionBenchmark(
            route = route,
            baseConfig = config,
            trialsPerWaypoint = 2
        )

        assertTrue(report.summaries.isNotEmpty())
        for (summary in report.summaries) {
            // Every condition should achieve strong Top-1 and Top-3 localization accuracy
            assertTrue(
                "Condition ${summary.categoryName} - ${summary.conditionLabel} had low Top-1: ${summary.top1AccuracyPercent}%",
                summary.top1AccuracyPercent >= 70f
            )
            assertTrue(
                "Condition ${summary.categoryName} - ${summary.conditionLabel} had low Top-3: ${summary.top3AccuracyPercent}%",
                summary.top3AccuracyPercent >= 90f
            )
        }
    }

    @Test
    fun matchesWaypointsAt60To100PercentSimilarityUnderHeadPanAndTilt() {
        val route = RouteRepository.buildDemoIndoorRoute(EmbeddingMode.HYBRID_SPATIAL_VPR)
        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig(
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            similarityThreshold = 0.60f,
            useTopologicalPrior = true
        )

        for (i in route.waypoints.indices) {
            val basePixels = RouteRepository.generateCorridorWaypointPixels(i, 64, 64)
            // Simulate natural head placement offset (left/right yaw ±12.5%, up/down pitch ±9.5%)
            // while panning inward slightly when a blueprint vanishing point is already near an edge.
            val shiftX = if (i in listOf(3, 6, 8)) -8 else 8
            val shiftY = if (i % 2 == 0) 6 else -6
            val shiftedPixels = shiftImagePixels(basePixels, 64, 64, shiftX = shiftX, shiftY = shiftY)
            val extraction = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
                pixels = shiftedPixels,
                width = 64,
                height = 64,
                mode = EmbeddingMode.HYBRID_SPATIAL_VPR
            )
            val result = localizer.localize(route, extraction, config)
            assertTrue(
                "Expected similarity in 60%..100% under head pan/tilt at WP $i, got ${result.smoothedSimilarity}",
                result.smoothedSimilarity in 0.60f..1.00f
            )
            assertTrue("Expected confident match at WP $i under head offset", result.isConfident)
            assertEquals("Expected correct matched waypoint $i under head offset", i, result.matchedIndex)
        }

        // Also verify wider ±19% horizontal head pan stays in 60%..100% similarity range
        for (panPx in listOf(-12, 12)) {
            val basePixels = RouteRepository.generateCorridorWaypointPixels(1, 64, 64)
            val pannedPixels = shiftImagePixels(basePixels, 64, 64, shiftX = panPx, shiftY = 0)
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(pannedPixels, 64, 64)
            val sim = VisualPlaceEmbeddingExtractor.cosineSimilarity(ext.embedding, route.waypoints[1].embedding)
            assertTrue("Expected similarity in 60%..100% for pan=$panPx px, got $sim", sim in 0.60f..1.00f)
        }
    }

    @Test
    fun predictsTurnAndStraightDirectionsFromAcquiredPathAndUserViewpoint() {
        val baseScene = RouteRepository.generateCorridorWaypointPixels(1, 64, 64)
        // Simulate a 6-waypoint recorded path:
        // WP 0 -> WP 1 -> WP 2 (straight), WP 2 -> WP 3 (camera turns right), WP 3 -> WP 4 (straight), WP 5 (destination)
        val wpFrames = listOf(
            baseScene,
            baseScene,
            baseScene,
            shiftImagePixels(baseScene, 64, 64, shiftX = -16, shiftY = 0), // Camera panned right by 25% FOV
            shiftImagePixels(baseScene, 64, 64, shiftX = -16, shiftY = 0),
            shiftImagePixels(baseScene, 64, 64, shiftX = -16, shiftY = 0)
        )

        // Intentionally stamp all waypoints 0..4 with a latched RIGHT label (reproducing the video bug)
        val waypoints = wpFrames.mapIndexed { idx, px ->
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64)
            RouteWaypoint(
                index = idx,
                id = "test_wp_$idx",
                timestampMs = idx * 1400L,
                direction = if (idx == 5) NavigationDirection.DESTINATION else NavigationDirection.RIGHT,
                label = "WP ${idx + 1}",
                embedding = ext.embedding
            )
        }.toMutableList()

        // 1. Verify latched run sanitizer repairs straight segments to FORWARD while keeping the turn at WP 2
        val modified = VisualPlaceEmbeddingExtractor.sanitizeLatchedRouteDirections(waypoints, "live_route_test")
        assertTrue("Expected latched RIGHT run to be sanitized", modified)
        assertEquals("Straight start segment should be FORWARD", NavigationDirection.FORWARD, waypoints[0].direction)
        assertTrue(
            "Turn entry waypoint WP 2 should predict RIGHT or SLIGHT_RIGHT, got ${waypoints[2].direction}",
            waypoints[2].direction == NavigationDirection.RIGHT ||
                waypoints[2].direction == NavigationDirection.SLIGHT_RIGHT
        )
        assertEquals("Post-turn straight segment WP 3 should be FORWARD", NavigationDirection.FORWARD, waypoints[3].direction)

        // 2. Verify live localizer steers user right when standing at WP 0 facing left of the path
        val route = NavigationRoute(
            id = "live_route_test",
            name = "Test Acquired Path",
            createdAtMs = 0L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = waypoints
        )
        val localizer = VisualPlaceLocalizer()
        val userFacingLeftPixels = shiftImagePixels(baseScene, 64, 64, shiftX = 16, shiftY = 0)
        val userFacingLeftExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(userFacingLeftPixels, 64, 64)
        val steerRightResult = localizer.localize(route, userFacingLeftExt, NavigationConfig())
        assertTrue(
            "User facing left of path should be steered RIGHT or SLIGHT_RIGHT, got ${steerRightResult.recommendedDirection}",
            steerRightResult.recommendedDirection == NavigationDirection.RIGHT ||
                steerRightResult.recommendedDirection == NavigationDirection.SLIGHT_RIGHT
        )
    }

    @Test
    fun committedDirectionResistsTransientJitterAndCommitsOnSustainedTurn() {
        val baseFar = buildLoomingHallwayScene(128, 128)
        val baseCloser = zoomImagePixels(baseFar, 128, 128, scale = 1.42f)
        val turnedLeft = shiftImagePixels(baseCloser, 128, 128, shiftX = 32, shiftY = 0)
        val postTurn = zoomImagePixels(turnedLeft, 128, 128, scale = 1.25f)
        val route = NavigationRoute(
            id = "live_route_hysteresis_test",
            name = "Hysteresis Corridor",
            createdAtMs = 0L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = listOf(baseFar, baseCloser, turnedLeft, postTurn).mapIndexed { idx, px ->
                RouteWaypoint(
                    index = idx,
                    id = "hyst_wp_$idx",
                    timestampMs = idx * 1000L,
                    direction = when (idx) {
                        1 -> NavigationDirection.LEFT
                        3 -> NavigationDirection.DESTINATION
                        else -> NavigationDirection.FORWARD
                    },
                    label = "WP ${idx + 1}",
                    embedding = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 128, 128).embedding
                )
            }.toMutableList()
        )

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()
        val straightExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(baseFar, 128, 128)

        // Lock onto FORWARD at WP 0
        val initRes = localizer.localize(route, straightExt, config)
        assertEquals(NavigationDirection.FORWARD, initRes.recommendedDirection)

        // Single-frame head sway must not flicker away from committed FORWARD
        val briefJitterExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
            shiftImagePixels(baseFar, 128, 128, shiftX = -22, shiftY = 0),
            128,
            128
        )
        val jitterRes = localizer.localize(route, briefJitterExt, config)
        assertEquals(
            "Single jitter frame should not break committed FORWARD",
            NavigationDirection.FORWARD,
            jitterRes.recommendedDirection
        )

        // Advance to corner entry WP 1 (W_1 -> W_2 turns LEFT); 2+ sustained frames commit LEFT
        val cornerEntryExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(baseCloser, 128, 128)
        localizer.localize(route, cornerEntryExt, config)
        val committedTurn = localizer.localize(route, cornerEntryExt, config)
        assertTrue(
            "Expected sustained turn to commit to LEFT or SLIGHT_LEFT, got ${committedTurn.recommendedDirection}",
            committedTurn.recommendedDirection == NavigationDirection.LEFT ||
                committedTurn.recommendedDirection == NavigationDirection.SLIGHT_LEFT
        )

        // Brief partial opposite head sway must not flicker away from active committed turn
        val partialPullbackExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
            shiftImagePixels(baseCloser, 128, 128, shiftX = -10, shiftY = 0),
            128,
            128
        )
        val heldTurn = localizer.localize(route, partialPullbackExt, config)
        assertEquals(
            "Committed turn direction should resist transient pullback noise",
            committedTurn.recommendedDirection,
            heldTurn.recommendedDirection
        )
    }

    @Test
    fun straightHallwayDoesNotTriggerCornerTurnEarlyAndResistsZoomDrift() {
        val hallFar = buildLoomingHallwayScene(128, 128)
        val hallCloser = zoomImagePixels(hallFar, 128, 128, scale = 1.42f)
        val cornerLeft = shiftImagePixels(hallCloser, 128, 128, shiftX = 32, shiftY = 0)
        val postTurn = zoomImagePixels(cornerLeft, 128, 128, scale = 1.25f)

        // Verify zoomed center crop detects that hallFar is a farther-back view of hallCloser
        val pFar = VisualPlaceEmbeddingExtractor.prepareEmbedding(
            VisualPlaceEmbeddingExtractor.extractFromRgbPixels(hallFar, 128, 128).embedding
        )
        val pCloser = VisualPlaceEmbeddingExtractor.prepareEmbedding(
            VisualPlaceEmbeddingExtractor.extractFromRgbPixels(hallCloser, 128, 128).embedding
        )
        val zoomedMatch = VisualPlaceEmbeddingExtractor.zoomedCenterSimilarity(pFar, pCloser, 1.38f)
        var unshiftedMax = -1f
        for (dx8 in -1..1) {
            val s = VisualPlaceEmbeddingExtractor.spatialDebiasedShiftedSimilarity(pFar, pCloser, dx8.toFloat(), 0f)
            if (s > unshiftedMax) unshiftedMax = s
        }
        assertTrue(
            "Expected center zoom ($zoomedMatch) > max 1:1 ($unshiftedMax) + 0.020f when farther back",
            zoomedMatch > unshiftedMax + 0.020f
        )

        val route = NavigationRoute(
            id = "live_route_depth_test",
            name = "Mid-Hallway Depth Test",
            createdAtMs = 0L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = listOf(hallFar, hallCloser, cornerLeft, postTurn).mapIndexed { idx, px ->
                RouteWaypoint(
                    index = idx,
                    id = "depth_wp_$idx",
                    timestampMs = idx * 1000L,
                    direction = when (idx) {
                        1 -> NavigationDirection.LEFT
                        3 -> NavigationDirection.DESTINATION
                        else -> NavigationDirection.FORWARD
                    },
                    label = "WP ${idx + 1}",
                    embedding = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 128, 128).embedding
                )
            }.toMutableList()
        )

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()
        val farExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(hallFar, 128, 128)

        // Repeatedly observing the mid-hallway frame must stay at WP 0, recommend FORWARD, and show upcoming turn
        var midHallRes = localizer.localize(route, farExt, config)
        repeat(4) {
            midHallRes = localizer.localize(route, farExt, config)
        }
        assertEquals("Mid-hallway frame should stay anchored at WP 0", 0, midHallRes.matchedIndex)
        assertEquals(
            "Mid-hallway should not fire turn arrow early before reaching corner",
            NavigationDirection.FORWARD,
            midHallRes.recommendedDirection
        )
        assertTrue(
            "Expected upcoming LEFT/SLIGHT_LEFT turn warning, got ${midHallRes.nextDirection}",
            midHallRes.nextDirection == NavigationDirection.LEFT ||
                midHallRes.nextDirection == NavigationDirection.SLIGHT_LEFT
        )

        // Advancing closer toward WP 1 where W_1 -> W_2 turns LEFT transitions to turn guidance
        val closerExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(hallCloser, 128, 128)
        var cornerRes = localizer.localize(route, closerExt, config)
        repeat(2) {
            cornerRes = localizer.localize(route, closerExt, config)
        }
        assertEquals("Closer frame should advance cleanly to WP 1 at the corner", 1, cornerRes.matchedIndex)
        assertTrue(
            "At the corner entry W_1 -> W_2, expected LEFT/SLIGHT_LEFT guidance, got ${cornerRes.recommendedDirection}",
            cornerRes.recommendedDirection == NavigationDirection.LEFT ||
                cornerRes.recommendedDirection == NavigationDirection.SLIGHT_LEFT
        )
    }

    private fun buildLoomingHallwayScene(width: Int, height: Int): IntArray {
        val pixels = RouteRepository.generateCorridorWaypointPixels(2, width, height).copyOf()
        // Realistic corridor with mid-field double-door jambs at ~28%..72% that expand outward
        // across grid cells (into 0..25% and 75..100%) as the camera approaches closer.
        for (y in 0 until height) {
            for (x in 0 until width) {
                val outerJamb = (x in (width * 27 / 100)..(width * 34 / 100) ||
                    x in (width * 66 / 100)..(width * 73 / 100)) &&
                    y in (height * 22 / 100)..(height * 78 / 100)
                val lintelBar = y in (height * 20 / 100)..(height * 27 / 100) &&
                    x in (width * 27 / 100)..(width * 73 / 100)
                val innerOpening = x in (width * 36 / 100)..(width * 64 / 100) &&
                    y in (height * 29 / 100)..(height * 75 / 100)
                if (outerJamb || lintelBar) {
                    pixels[y * width + x] = 0xFFA83226.toInt()
                } else if (innerOpening) {
                    pixels[y * width + x] = 0xFFF2EDE0.toInt()
                }
            }
        }
        return pixels
    }

    private fun zoomImagePixels(
        src: IntArray,
        width: Int,
        height: Int,
        scale: Float
    ): IntArray {
        val out = IntArray(width * height)
        val cx = (width - 1) * 0.5f
        val cy = (height - 1) * 0.5f
        val invS = 1f / scale.coerceAtLeast(0.1f)
        for (y in 0 until height) {
            val sy = (cy + (y - cy) * invS).toInt().coerceIn(0, height - 1)
            for (x in 0 until width) {
                val sx = (cx + (x - cx) * invS).toInt().coerceIn(0, width - 1)
                out[y * width + x] = src[sy * width + sx]
            }
        }
        return out
    }

    private fun shiftImagePixels(
        src: IntArray,
        width: Int,
        height: Int,
        shiftX: Int,
        shiftY: Int
    ): IntArray {
        val out = IntArray(width * height)
        for (y in 0 until height) {
            val sy = (y - shiftY).coerceIn(0, height - 1)
            for (x in 0 until width) {
                val sx = (x - shiftX).coerceIn(0, width - 1)
                out[y * width + x] = src[sy * width + sx]
            }
        }
        return out
    }
}
