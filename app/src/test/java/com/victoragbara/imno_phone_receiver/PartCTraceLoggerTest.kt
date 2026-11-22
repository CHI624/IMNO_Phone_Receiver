package com.victoragbara.imno_phone_receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class PartCTraceLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun recordsPartAAndPartBMetricsAndClosesCleanly() {
        val fakeClock = AtomicLong(1_794_500_000_000L)
        val rootDir = tempFolder.newFolder("part_c_traces")
        val logger = PartCTraceLogger(rootDir = rootDir, nowMs = { fakeClock.get() })

        val startSnap = logger.startRun(
            scenario = TrialScenario.OFFICE,
            networkType = TrialNetworkType.PAL3_0,
            videoSource = VideoSourceMode.GLASSES_WEBSOCKET,
            appMode = NavigationAppMode.NAVIGATE_ROUTE,
            routeId = "office_hallway_1",
            peerIp = "10.189.83.69"
        )
        assertTrue(logger.isRunActive())

        // Frame 1 (seq 100)
        logger.recordStreamFrame(
            source = VideoSourceMode.GLASSES_WEBSOCKET,
            mode = NavigationAppMode.NAVIGATE_ROUTE,
            seq = 100,
            senderTimestampRaw = fakeClock.get() - 12L,
            payloadBytes = 25_000,
            decodeLatencyMs = 4.2
        )

        // Advance 40 ms -> seq 101 (normal frame)
        fakeClock.addAndGet(40L)
        logger.recordStreamFrame(
            source = VideoSourceMode.GLASSES_WEBSOCKET,
            mode = NavigationAppMode.NAVIGATE_ROUTE,
            seq = 101,
            senderTimestampRaw = fakeClock.get() - 14L,
            payloadBytes = 24_000,
            decodeLatencyMs = 3.8
        )

        // Advance 420 ms -> seq 104 (skipped 102, 103 -> seq_gap=2 AND triggers >350ms stall!)
        fakeClock.addAndGet(420L)
        logger.recordStreamFrame(
            source = VideoSourceMode.GLASSES_WEBSOCKET,
            mode = NavigationAppMode.NAVIGATE_ROUTE,
            seq = 104,
            senderTimestampRaw = fakeClock.get() - 15L,
            payloadBytes = 26_000,
            decodeLatencyMs = 5.1
        )

        logger.recordNetworkRtt(18.5)
        logger.recordNetworkRtt(22.5)
        logger.recordTxBytes(512)
        logger.recordDecodeFailure(1200, "FF001122")

        // Log AI steps including a LEFT -> RIGHT -> LEFT flip-flop
        val env = FrameEnvironmentMetrics(meanBrightness = 118f, contrastStd = 42f, edgeSharpness = 0.14f, estimatedOcclusionRatio = 0.05f)
        fun loc(dir: NavigationDirection, sim: Float, conf: Boolean) = LocalizationResult(
            matchedWaypoint = null,
            matchedIndex = 3,
            rawSimilarity = sim,
            smoothedSimilarity = sim,
            secondBestSimilarity = 0.45f,
            top3Indices = listOf(3, 2, 4),
            isConfident = conf,
            recommendedDirection = dir,
            nextDirection = null,
            progressFraction = 0.4f,
            inferenceLatencyMs = 12.0,
            frameMetrics = env
        )

        logger.recordAiNavigationStep(NavigationAppMode.NAVIGATE_ROUTE, "office_hallway_1", 10, loc(NavigationDirection.LEFT, 0.78f, true), 25.0)
        logger.recordAiNavigationStep(NavigationAppMode.NAVIGATE_ROUTE, "office_hallway_1", 10, loc(NavigationDirection.RIGHT, 0.62f, true), 28.0)
        logger.recordAiNavigationStep(NavigationAppMode.NAVIGATE_ROUTE, "office_hallway_1", 10, loc(NavigationDirection.LEFT, 0.74f, true), 26.0)
        logger.recordAiNavigationStep(NavigationAppMode.NAVIGATE_ROUTE, "office_hallway_1", 10, loc(NavigationDirection.LEFT, 0.42f, false), 22.0)

        // Advance to >30s total run length
        fakeClock.addAndGet(32_000L)
        val endSnap = logger.endRun("test_complete")
        assertNotNull(endSnap)
        assertFalse(logger.isRunActive())

        endSnap!!
        assertTrue(endSnap.meetsMinimumDuration)
        assertEquals(3L, endSnap.frameCount)
        assertEquals(75_000L, endSnap.rxBytes)
        assertEquals(512L, endSnap.txBytes)
        assertEquals(1L, endSnap.seqGapCount)
        assertEquals(2L, endSnap.droppedPackets)
        assertEquals(1L, endSnap.stallCount)
        assertEquals(1L, endSnap.decodeFailureCount)
        assertEquals(20.5, endSnap.meanRttMs, 0.01)
        assertTrue(endSnap.meanJitterMs > 0.0)

        assertEquals(4L, endSnap.aiStepCount)
        assertEquals(3L, endSnap.confidentSteps)
        assertEquals(75.0, endSnap.confidenceRatePct, 0.01)
        assertEquals(2L, endSnap.directionChanges) // LEFT->RIGHT, RIGHT->LEFT
        assertEquals(1L, endSnap.flipFlopCount)    // LEFT->RIGHT->LEFT
        assertEquals(25.25, endSnap.meanE2ELatencyMs, 0.01)

        // Verify output files on disk
        val runDir = File(startSnap.outputDirPath)
        val metaFile = File(runDir, PartCTraceLogger.SESSION_META_FILE)
        val framesFile = File(runDir, PartCTraceLogger.STREAM_FRAMES_FILE)
        val aiFile = File(runDir, PartCTraceLogger.AI_STEPS_FILE)
        assertTrue(metaFile.exists())
        assertTrue(framesFile.exists())
        assertTrue(aiFile.exists())

        val metaText = metaFile.readText()
        assertTrue(metaText.contains("\"scenario\": \"OFFICE\""))
        assertTrue(metaText.contains("\"network_label\": \"PAL3.0\""))
        assertTrue(metaText.contains("\"meets_30s_minimum\": true"))
        assertTrue(metaText.contains("\"flip_flop_count\": 1"))

        val frameLines = framesFile.readLines()
        // header + 3 FRAME + 2 RTT_PONG + 1 DECODE_FAIL = 7 lines
        assertEquals(7, frameLines.size)
        val aiLines = aiFile.readLines()
        // header + 4 AI steps = 5 lines
        assertEquals(5, aiLines.size)

        // Check corpus progress scanner
        val corpus = logger.scanCorpusProgress()
        assertEquals(1, corpus.totalRuns)
        assertEquals(1, corpus.qualifyingRuns)
        assertEquals(1, corpus.byScenario[TrialScenario.OFFICE]?.qualifyingRuns)
        assertEquals(0, corpus.byScenario[TrialScenario.LAB]?.qualifyingRuns)
    }

    @Test
    fun staysIdleAndWritesNoFilesUntilStartRunIsExplicitlyCalled() {
        val rootDir = tempFolder.newFolder("part_c_idle_test")
        val logger = PartCTraceLogger(rootDir = rootDir)

        logger.recordStreamEvent("WS_CONNECTED", "192.168.175.141")
        logger.recordStreamFrame(
            source = VideoSourceMode.GLASSES_WEBSOCKET,
            mode = NavigationAppMode.STREAM_ONLY,
            seq = 1,
            senderTimestampRaw = 1_794_500_000_000L,
            payloadBytes = 24_000,
            decodeLatencyMs = 5.0
        )
        logger.recordNetworkRtt(10.0)
        logger.recordTxBytes(128)

        assertFalse(logger.isRunActive())
        assertEquals(null, logger.getCurrentSnapshot())
        assertEquals(0, rootDir.listFiles()?.size ?: 0)
    }
}
