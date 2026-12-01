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

    @Test
    fun imuHeadingFusionGuidesThrough90DegreeCornerAndBlankWallWithoutDropping() {
        val wp0Scene = RouteRepository.generateCorridorWaypointPixels(0, 64, 64)
        val wp1Scene = RouteRepository.generateCorridorWaypointPixels(4, 64, 64) // distinct scene around 90 deg right corner
        val wp2Scene = RouteRepository.generateCorridorWaypointPixels(6, 64, 64)
        val wp3Scene = RouteRepository.generateCorridorWaypointPixels(9, 64, 64)

        val route = NavigationRoute(
            id = "live_route_imu_90deg",
            name = "IMU 90-Degree Turn Route",
            createdAtMs = 0L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = listOf(
                Triple(wp0Scene, NavigationDirection.RIGHT, 0f),
                Triple(wp1Scene, NavigationDirection.FORWARD, 90f),
                Triple(wp2Scene, NavigationDirection.FORWARD, 90f),
                Triple(wp3Scene, NavigationDirection.DESTINATION, 90f)
            ).mapIndexed { idx, (px, dir, yaw) ->
                RouteWaypoint(
                    index = idx,
                    id = "imu_wp_$idx",
                    timestampMs = idx * 1400L,
                    direction = dir,
                    label = "WP ${idx + 1}",
                    embedding = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64).embedding,
                    headingYawDeg = yaw
                )
            }.toMutableList()
        )

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()

        // Suppose live session starts at an arbitrary gyro zero (+40 deg offset from recording)
        val wp0Ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(wp0Scene, 64, 64)
        val atCorner = localizer.localize(route, wp0Ext, config, liveYawDeg = 40f)
        assertTrue("Expected confident lock at WP 0", atCorner.isConfident)
        assertEquals("At 90 deg right corner, should immediately steer RIGHT", NavigationDirection.RIGHT, atCorner.recommendedDirection)

        // Mid-turn facing a completely blank beige wall (+45 deg rotated -> liveYaw = 85 deg)
        val blankWallPixels = IntArray(64 * 64) { 0xFFD2CCC0.toInt() }
        val blankExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(blankWallPixels, 64, 64)
        val midTurn = localizer.localize(route, blankExt, config, liveYawDeg = 85f)
        assertTrue("Blank wall mid-turn should hold confidence via IMU grace window", midTurn.isConfident)
        assertEquals("Should stay anchored at WP 0 during blank wall", 0, midTurn.matchedIndex)
        assertEquals("Halfway through right turn should still guide RIGHT", NavigationDirection.RIGHT, midTurn.recommendedDirection)

        // Completed the 90 deg right turn (liveYaw = 130 deg -> remaining turn = 0 deg):
        // smoothly transitions to FORWARD over a few steady frames without single-frame flicker
        var finishedTurn = midTurn
        repeat(4) {
            finishedTurn = localizer.localize(route, blankExt, config, liveYawDeg = 130f)
        }
        assertEquals("After rotating 90 deg right, should transition smoothly to FORWARD", NavigationDirection.FORWARD, finishedTurn.recommendedDirection)

        // User turns WRONG way (left instead of right -> liveYaw = 0 deg -> remaining = +130 deg)
        var wrongWay = finishedTurn
        repeat(3) {
            wrongWay = localizer.localize(route, wp0Ext, config, liveYawDeg = 0f)
        }
        assertEquals("Turning left at a right corner must still steer RIGHT", NavigationDirection.RIGHT, wrongWay.recommendedDirection)
    }

    @Test
    fun pureVisualZeroOverlap90DegreeCornerHonorsTurnTagAndBlocksBackwardBlankWallJump() {
        val scenes = (0 until 6).map { RouteRepository.generateCorridorWaypointPixels(it, 64, 64) }
        val route = NavigationRoute(
            id = "live_route_visual_90deg",
            name = "Visual 90-Degree Turn Route",
            createdAtMs = 0L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = scenes.mapIndexed { idx, px ->
                RouteWaypoint(
                    index = idx,
                    id = "vis_wp_$idx",
                    timestampMs = idx * 1400L,
                    direction = when (idx) {
                        3 -> NavigationDirection.LEFT
                        5 -> NavigationDirection.DESTINATION
                        else -> NavigationDirection.FORWARD
                    },
                    label = "WP ${idx + 1}",
                    embedding = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64).embedding
                )
            }.toMutableList()
        )
        // WP 3 is flanked by FORWARD (WP 2) and FORWARD (WP 4) -> mark WP 4 as LEFT too or verify non-isolated corner entry
        route.waypoints[4] = route.waypoints[4].copy(direction = NavigationDirection.SLIGHT_LEFT)

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()

        // Walk cleanly to WP 3 (sharp 90 deg LEFT corner where WP 3 & WP 4 are completely distinct scenes)
        for (i in 0..3) {
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[i], 64, 64)
            localizer.localize(route, ext, config)
        }
        val atCorner = localizer.localize(
            route,
            VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[3], 64, 64),
            config
        )
        assertEquals(3, atCorner.matchedIndex)
        assertTrue(
            "Zero-overlap 90 deg corner tagged LEFT should output LEFT/SLIGHT_LEFT instead of FORWARD, got ${atCorner.recommendedDirection}",
            atCorner.recommendedDirection == NavigationDirection.LEFT ||
                atCorner.recommendedDirection == NavigationDirection.SLIGHT_LEFT
        )

        // Blank wall frames must never trigger a wild backward jump to WP 0
        val blankExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(IntArray(64 * 64) { 0xFFD5D0C5.toInt() }, 64, 64)
        repeat(3) {
            val res = localizer.localize(route, blankExt, config)
            assertEquals("Blank wall should stay anchored at WP 3", 3, res.matchedIndex)
        }
    }

    @Test
    fun cameraForwardYawFromRotationMatrixMatchesClockwiseRightConvention() {
        // Portrait phone facing +Y (North): device -Z -> world +Y, so col3 = (0, -1, 0)
        val facingNorth = floatArrayOf(
            1f, 0f, 0f,
            0f, 0f, -1f,
            0f, 1f, 0f
        )
        assertEquals(0f, VisualPlaceLocalizer.cameraForwardYawFromRotationMatrix(facingNorth)!!, 0.5f)

        // Turned 90 deg clockwise (RIGHT) to face +X (East): device -Z -> world +X, so col3 = (-1, 0, 0)
        val facingEast = floatArrayOf(
            0f, 0f, -1f,
            -1f, 0f, 0f,
            0f, 1f, 0f
        )
        assertEquals(90f, VisualPlaceLocalizer.cameraForwardYawFromRotationMatrix(facingEast)!!, 0.5f)

        // Turned 90 deg counter-clockwise (LEFT) to face -X (West): device -Z -> world -X, so col3 = (+1, 0, 0)
        val facingWest = floatArrayOf(
            0f, 0f, 1f,
            1f, 0f, 0f,
            0f, 1f, 0f
        )
        assertEquals(-90f, VisualPlaceLocalizer.cameraForwardYawFromRotationMatrix(facingWest)!!, 0.5f)
    }

    @Test
    fun destinationRelocalizesBackToStartWhenUserWalksBackToBeginning() {
        val scenes = (0..7).map { RouteRepository.generateCorridorWaypointPixels(it, 64, 64) }
        val waypoints = scenes.mapIndexed { idx, px ->
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64)
            RouteWaypoint(
                index = idx,
                id = "reloc_$idx",
                timestampMs = idx * 1000L,
                direction = if (idx == 7) NavigationDirection.DESTINATION else NavigationDirection.FORWARD,
                label = "WP ${idx + 1}",
                embedding = ext.embedding
            )
        }.toMutableList()
        val route = NavigationRoute(
            id = "live_route_reloc_back",
            name = "Reloc Back Test",
            createdAtMs = 1L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = waypoints
        )

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()

        // User starts navigating while standing at the destination (WP 8/8)
        val atDest = localizer.localize(
            route,
            VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[7], 64, 64),
            config
        )
        assertEquals(7, atDest.matchedIndex)
        assertEquals(NavigationDirection.DESTINATION, atDest.recommendedDirection)

        // User walks back to WP 1 (index 0): must cleanly relocalize back to index 0 within 4 frames!
        var latest = atDest
        val wp0Ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[0], 64, 64)
        repeat(4) {
            latest = localizer.localize(route, wp0Ext, config)
        }
        assertEquals("Should relocalize from DESTINATION back to WP 1 instead of staying trapped", 0, latest.matchedIndex)
        assertTrue(latest.recommendedDirection != NavigationDirection.DESTINATION)
    }

    @Test
    fun degenerateFlatImuHeadingsNearPiFallBackToVisualSteering() {
        val scenes = (0..6).map { RouteRepository.generateCorridorWaypointPixels(it, 64, 64) }
        // Simulate old broken iOS route where all yaws were stuck at ~±179 deg
        val stuckYaws = listOf(-178f, -179f, 179.5f, -177.5f, -179.2f, 178.9f, -179.8f)
        val waypoints = scenes.mapIndexed { idx, px ->
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64)
            RouteWaypoint(
                index = idx,
                id = "flat_imu_$idx",
                timestampMs = idx * 1000L,
                direction = if (idx == 3) NavigationDirection.LEFT else NavigationDirection.FORWARD,
                label = "WP ${idx + 1}",
                embedding = ext.embedding,
                headingYawDeg = stuckYaws[idx]
            )
        }.toMutableList()
        waypoints[4] = waypoints[4].copy(direction = NavigationDirection.SLIGHT_LEFT)

        val prepared = waypoints.map { VisualPlaceEmbeddingExtractor.prepareEmbedding(it.embedding) }
        assertTrue(
            "Stuck ±179 deg yaws across 7 waypoints must be flagged as non-usable IMU",
            !VisualPlaceLocalizer.hasUsableRecordedImuHeadings(waypoints, prepared)
        )

        val route = NavigationRoute(
            id = "live_route_flat_imu",
            name = "Flat IMU Fallback",
            createdAtMs = 1L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = waypoints
        )
        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()

        for (i in 0..3) {
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[i], 64, 64)
            localizer.localize(route, ext, config, liveYawDeg = -179f)
        }
        val atCorner = localizer.localize(
            route,
            VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[3], 64, 64),
            config,
            liveYawDeg = -179f
        )
        assertTrue(
            "Should fall back to visual LEFT instead of being silenced to FORWARD by stuck IMU, got ${atCorner.recommendedDirection}",
            atCorner.recommendedDirection == NavigationDirection.LEFT ||
                atCorner.recommendedDirection == NavigationDirection.SLIGHT_LEFT
        )
    }

    @Test
    fun startupOutlierFollowedByStuckPiYawsStillFlaggedAsDegenerateImu() {
        val scenes = (0..10).map { RouteRepository.generateCorridorWaypointPixels(it % 8, 64, 64) }
        // Exact pattern observed on Route 31: WP 1 picked up at 79.65 deg, WP 2..11 frozen at ±179 deg
        val yaws = listOf(79.65f, -179.08f, -176.96f, 175.0f, 177.18f, -178.58f, 179.97f, 179.69f, 177.74f, 177.87f, 172.18f)
        val waypoints = scenes.mapIndexed { idx, px ->
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64)
            RouteWaypoint(
                index = idx,
                id = "r31_$idx",
                timestampMs = idx * 1000L,
                direction = NavigationDirection.FORWARD,
                label = "WP ${idx + 1}",
                embedding = ext.embedding,
                headingYawDeg = yaws[idx]
            )
        }
        val prepared = waypoints.map { VisualPlaceEmbeddingExtractor.prepareEmbedding(it.embedding) }
        assertTrue(
            "Single WP 1 outlier + 10 stuck ±179 deg yaws must be rejected as non-usable IMU",
            !VisualPlaceLocalizer.hasUsableRecordedImuHeadings(waypoints, prepared)
        )
    }

    @Test
    fun enclosedRoomDoubleLeftUTurnUsesImuHeadingToPreventOppositeViewAliasing() {
        // Enclosed room: WP 0..2 look into the room (yaw=0), WP 3 turns left (-90),
        // WP 4..6 turn left again (-180) looking back across the SAME visually similar room!
        val roomA = RouteRepository.generateCorridorWaypointPixels(1, 64, 64)
        val roomB = RouteRepository.generateCorridorWaypointPixels(2, 64, 64)
        val sideWall = RouteRepository.generateCorridorWaypointPixels(4, 64, 64)
        // Return leg visually resembles roomB/roomA (shifted slightly) to trigger perceptual aliasing
        val returnView1 = shiftImagePixels(roomB, 64, 64, shiftX = 2, shiftY = 0)
        val returnView2 = shiftImagePixels(roomA, 64, 64, shiftX = -2, shiftY = 0)
        val destTv = RouteRepository.generateCorridorWaypointPixels(6, 64, 64)

        val scenes = listOf(roomA, roomB, roomB, sideWall, returnView1, returnView2, destTv)
        val yaws = listOf(0f, 0f, 0f, -90f, -180f, -180f, -180f)
        val dirs = listOf(
            NavigationDirection.FORWARD,
            NavigationDirection.FORWARD,
            NavigationDirection.LEFT,
            NavigationDirection.LEFT,
            NavigationDirection.FORWARD,
            NavigationDirection.FORWARD,
            NavigationDirection.DESTINATION
        )
        val waypoints = scenes.mapIndexed { idx, px ->
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64)
            RouteWaypoint(
                index = idx,
                id = "uturn_$idx",
                timestampMs = idx * 1000L,
                direction = dirs[idx],
                label = "WP ${idx + 1}",
                embedding = ext.embedding,
                headingYawDeg = yaws[idx]
            )
        }.toMutableList()
        val route = NavigationRoute(
            id = "live_route_enclosed_uturn",
            name = "Enclosed Room Double Left",
            createdAtMs = 1L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = waypoints
        )

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()

        // Walk to WP 2 facing 0 deg (before double-left): commits cleanly to LEFT within 2 frames
        localizer.localize(route, VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[0], 64, 64), config, liveYawDeg = 0f)
        localizer.localize(route, VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[1], 64, 64), config, liveYawDeg = 0f)
        val wp2Ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[2], 64, 64)
        var atFirstLeft = localizer.localize(route, wp2Ext, config, liveYawDeg = 0f)
        atFirstLeft = localizer.localize(route, wp2Ext, config, liveYawDeg = 0f)
        assertEquals(2, atFirstLeft.matchedIndex)
        assertEquals(NavigationDirection.LEFT, atFirstLeft.recommendedDirection)

        // First left (-90 deg) facing side wall (WP 3): must STILL command LEFT for the second 90 deg turn
        val atSecondLeft = localizer.localize(route, VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[3], 64, 64), config, liveYawDeg = -90f)
        assertEquals(3, atSecondLeft.matchedIndex)
        assertEquals(NavigationDirection.LEFT, atSecondLeft.recommendedDirection)

        // Second left (-180 deg) looking back into the visually familiar room:
        // IMU heading anti-aliasing must advance to WP 4 (180 deg) instead of aliasing back onto WP 1/2 (0 deg)!
        val returnExt = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(returnView1, 64, 64)
        var afterUTurn = localizer.localize(route, returnExt, config, liveYawDeg = -180f)
        repeat(3) {
            afterUTurn = localizer.localize(route, returnExt, config, liveYawDeg = -180f)
        }
        assertEquals("After 180 deg double-left, must match return leg WP 4 instead of opposite-facing room WP 1/2", 4, afterUTurn.matchedIndex)
        assertEquals(NavigationDirection.FORWARD, afterUTurn.recommendedDirection)
    }

    @Test
    fun waypointBoundaryJitterDoesNotOscillateBetweenStraightAndRightTurn() {
        val scenes = (0..4).map { RouteRepository.generateCorridorWaypointPixels(it, 64, 64) }
        // Exact Route 36 WP 39..43 pattern: WP 1 straight (113 deg), WP 2 right turn entry (117 -> 142 -> 182 deg)
        val yaws = listOf(106f, 113f, 117f, 142f, -177f)
        val waypoints = scenes.mapIndexed { idx, px ->
            val ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(px, 64, 64)
            RouteWaypoint(
                index = idx,
                id = "jitter_$idx",
                timestampMs = idx * 1000L,
                direction = if (idx >= 2) NavigationDirection.RIGHT else NavigationDirection.FORWARD,
                label = "WP ${idx + 1}",
                embedding = ext.embedding,
                headingYawDeg = yaws[idx]
            )
        }.toMutableList()
        val route = NavigationRoute(
            id = "live_route_boundary_jitter",
            name = "Boundary Jitter Stability",
            createdAtMs = 1L,
            embeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            waypoints = waypoints
        )

        val localizer = VisualPlaceLocalizer()
        val config = NavigationConfig()
        val wp1Ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[1], 64, 64)
        val wp2Ext = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(scenes[2], 64, 64)

        // Lock onto WP 2 (turn entry) and commit to RIGHT
        repeat(3) { localizer.localize(route, wp2Ext, config, liveYawDeg = 117f) }
        val committed = localizer.localize(route, wp2Ext, config, liveYawDeg = 117f)
        assertEquals(NavigationDirection.RIGHT, committed.recommendedDirection)

        // Single-frame jitter back to WP 1 and immediately back to WP 2 must NOT flicker to FORWARD!
        val glitch1 = localizer.localize(route, wp1Ext, config, liveYawDeg = 117f)
        val backToWp2 = localizer.localize(route, wp2Ext, config, liveYawDeg = 117f)
        assertEquals("Single-frame boundary jitter must hold RIGHT steadily", NavigationDirection.RIGHT, glitch1.recommendedDirection)
        assertEquals("Returning to WP 2 must remain RIGHT", NavigationDirection.RIGHT, backToWp2.recommendedDirection)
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
