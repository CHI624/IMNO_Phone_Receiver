package com.victoragbara.imno_phone_receiver

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Continuous per-run raw telemetry & UX trace logger for CS536 Bonus Part C field trials.
 *
 * Stores each trial run inside its own timestamped directory under
 * `<externalFilesDir>/part_c_traces/<run_id>/`:
 *  - `session_meta.json`: scenario, wireless network, duration, and aggregated Part A & Part B KPIs
 *  - `stream_frames.csv`: packet-level & frame-level Part A metrics (bytes, RTT, jitter, stalls, seq gaps, failures)
 *  - `ai_nav_steps.csv`: AI inference latency, E2E pipeline latency, confidence, similarity, and UX stability KPIs
 *
 * Uses pure-Kotlin JSON serialization and `java.io.File` APIs so all core logging, math, and corpus
 * aggregation logic can be exhaustively tested in plain JVM unit tests.
 */
class PartCTraceLogger(
    val rootDir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    constructor(context: Context) : this(resolveDefaultTraceRoot(context))

    data class LiveRunSnapshot(
        val runId: String,
        val scenario: TrialScenario,
        val networkType: TrialNetworkType,
        val videoSource: VideoSourceMode,
        val appMode: NavigationAppMode,
        val routeId: String,
        val startedAtMs: Long,
        val elapsedMs: Long,
        val frameCount: Long,
        val rxBytes: Long,
        val txBytes: Long,
        val seqGapCount: Long,
        val droppedPackets: Long,
        val stallCount: Long,
        val decodeFailureCount: Long,
        val wsDisconnectCount: Long,
        val wsErrorCount: Long,
        val lastRttMs: Double,
        val meanRttMs: Double,
        val meanJitterMs: Double,
        val meanDlKbps: Double,
        val meanUlKbps: Double,
        val aiStepCount: Long,
        val confidentSteps: Long,
        val confidenceRatePct: Double,
        val meanAiLatencyMs: Double,
        val meanE2ELatencyMs: Double,
        val directionChanges: Long,
        val flipFlopCount: Long,
        val outputDirPath: String
    ) {
        val meetsMinimumDuration: Boolean get() = elapsedMs >= MIN_QUALIFYING_RUN_MS
    }

    data class ScenarioProgress(
        val scenario: TrialScenario,
        val totalRuns: Int,
        val qualifyingRuns: Int,
        val totalDurationMs: Long,
        val networksSeen: Set<String>
    )

    data class CorpusProgress(
        val traceRootPath: String,
        val totalRuns: Int,
        val qualifyingRuns: Int,
        val totalDurationMs: Long,
        val byScenario: Map<TrialScenario, ScenarioProgress>
    )

    private class ActiveRunState(
        val runId: String,
        val runDir: File,
        var scenario: TrialScenario,
        var networkType: TrialNetworkType,
        var videoSource: VideoSourceMode,
        var appMode: NavigationAppMode,
        var routeId: String,
        var peerIp: String,
        val startedAtMs: Long,
        val framesWriter: BufferedWriter,
        val aiWriter: BufferedWriter
    ) {
        var lastFlushAtMs: Long = startedAtMs
        var lastMetaWriteAtMs: Long = startedAtMs
        var writesSinceFlush: Int = 0
        var lastActivityAtMs: Long = startedAtMs

        // Part A networking & streaming state
        var frameCount: Long = 0L
        var rxBytes: Long = 0L
        var txBytes: Long = 0L
        var lastSeq: Int = -1
        var seqGapCount: Long = 0L
        var droppedPackets: Long = 0L
        var stallCount: Long = 0L
        var totalStallDurationMs: Double = 0.0
        var decodeFailureCount: Long = 0L
        var wsDisconnectCount: Long = 0L
        var wsErrorCount: Long = 0L

        var lastFrameArrivalMs: Long = -1L
        var lastSenderTsMs: Double = Double.NaN
        var smoothedIntervalMs: Double = 33.33
        var rfc3550JitterMs: Double = 0.0
        var latestRttMs: Double = -1.0
        var rtspBufferingStartMs: Long = -1L

        val rttSamplesMs = ArrayList<Double>(256)
        val jitterSamplesMs = ArrayList<Double>(1024)
        val decodeSamplesMs = ArrayList<Double>(1024)

        // Part B AI & UX state
        var aiStepCount: Long = 0L
        var confidentSteps: Long = 0L
        var rawSimSum: Double = 0.0
        var smoothedSimSum: Double = 0.0
        var directionChanges: Long = 0L
        var flipFlopCount: Long = 0L
        var lastAiDirection: NavigationDirection? = null
        var prevAiDirection: NavigationDirection? = null
        val aiLatencySamplesMs = ArrayList<Double>(512)
        val e2eLatencySamplesMs = ArrayList<Double>(512)
    }

    private val lock = Any()
    private var activeRun: ActiveRunState? = null
    private var lastCompletedSnapshot: LiveRunSnapshot? = null

    init {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
    }

    fun isRunActive(): Boolean = synchronized(lock) { activeRun != null }

    fun getCurrentSnapshot(): LiveRunSnapshot? = synchronized(lock) {
        activeRun?.let { buildSnapshotLocked(it, nowMs(), endReason = "in_progress") }
    }

    fun getLastCompletedSnapshot(): LiveRunSnapshot? = synchronized(lock) { lastCompletedSnapshot }

    /**
     * Starts a new Part C trace run, closing any previous active run first.
     */
    fun startRun(
        scenario: TrialScenario,
        networkType: TrialNetworkType,
        videoSource: VideoSourceMode,
        appMode: NavigationAppMode,
        routeId: String,
        peerIp: String = ""
    ): LiveRunSnapshot = synchronized(lock) {
        activeRun?.let { closeRunLocked(it, "superseded") }
        if (!rootDir.exists()) rootDir.mkdirs()

        val startedMs = nowMs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedMs))
        val safeScenario = scenario.shortLabel.replace(Regex("[^A-Za-z0-9_-]"), "")
        val safeNetwork = networkType.shortLabel.replace(Regex("[^A-Za-z0-9_.-]"), "")
        var runId = "${stamp}_${safeScenario}_${safeNetwork}"
        var runDir = File(rootDir, runId)
        var suffix = 1
        while (runDir.exists()) {
            suffix++
            runId = "${stamp}_${safeScenario}_${safeNetwork}_$suffix"
            runDir = File(rootDir, runId)
        }
        runDir.mkdirs()

        val framesWriter = BufferedWriter(FileWriter(File(runDir, STREAM_FRAMES_FILE), false), IO_BUFFER_BYTES).apply {
            write(STREAM_FRAMES_HEADER)
            newLine()
            flush()
        }
        val aiWriter = BufferedWriter(FileWriter(File(runDir, AI_STEPS_FILE), false), IO_BUFFER_BYTES).apply {
            write(AI_STEPS_HEADER)
            newLine()
            flush()
        }

        val state = ActiveRunState(
            runId = runId,
            runDir = runDir,
            scenario = scenario,
            networkType = networkType,
            videoSource = videoSource,
            appMode = appMode,
            routeId = routeId,
            peerIp = peerIp,
            startedAtMs = startedMs,
            framesWriter = framesWriter,
            aiWriter = aiWriter
        )
        activeRun = state
        writeSessionMetaLocked(state, endedAtMs = startedMs, endReason = "active")
        return buildSnapshotLocked(state, startedMs, "active")
    }

    /**
     * Ensures an active run exists (for seamless automatic logging when live traffic begins).
     */
    fun ensureRunActive(
        scenario: TrialScenario,
        networkType: TrialNetworkType,
        videoSource: VideoSourceMode,
        appMode: NavigationAppMode,
        routeId: String,
        peerIp: String = ""
    ): LiveRunSnapshot = synchronized(lock) {
        val current = activeRun
        if (current != null) {
            current.videoSource = videoSource
            current.appMode = appMode
            current.routeId = routeId
            if (peerIp.isNotBlank()) current.peerIp = peerIp
            return buildSnapshotLocked(current, nowMs(), "active")
        }
        return startRun(scenario, networkType, videoSource, appMode, routeId, peerIp)
    }

    fun updateActiveContext(
        scenario: TrialScenario? = null,
        networkType: TrialNetworkType? = null,
        videoSource: VideoSourceMode? = null,
        appMode: NavigationAppMode? = null,
        routeId: String? = null,
        peerIp: String? = null
    ) = synchronized(lock) {
        val run = activeRun ?: return
        if (scenario != null) run.scenario = scenario
        if (networkType != null) run.networkType = networkType
        if (videoSource != null) run.videoSource = videoSource
        if (appMode != null) run.appMode = appMode
        if (routeId != null) run.routeId = routeId
        if (!peerIp.isNullOrBlank()) run.peerIp = peerIp
    }

    /**
     * Records a decoded frame packet (Part A downlink throughput, decode latency, jitter, seq gap, stalls).
     */
    fun recordStreamFrame(
        source: VideoSourceMode,
        mode: NavigationAppMode,
        seq: Int,
        senderTimestampRaw: Long,
        payloadBytes: Int,
        decodeLatencyMs: Double
    ) = synchronized(lock) {
        val run = activeRun ?: return
        val tMs = nowMs()
        val elapsedMs = (tMs - run.startedAtMs).coerceAtLeast(0L)
        run.lastActivityAtMs = tMs

        val safeBytes = payloadBytes.coerceAtLeast(0)
        run.frameCount++
        run.rxBytes += safeBytes
        if (decodeLatencyMs >= 0.0) {
            run.decodeSamplesMs.add(decodeLatencyMs)
        }

        // Compute inter-frame arrival interval, RFC 3550 jitter, and stalls
        var interFrameMs = 0.0
        var isStall = false
        var stallDurationMs = 0.0
        val senderTsMs = normalizeSenderTimestampMs(senderTimestampRaw)

        if (run.lastFrameArrivalMs > 0L) {
            interFrameMs = (tMs - run.lastFrameArrivalMs).toDouble().coerceAtLeast(0.0)
            if (interFrameMs in 5.0..500.0) {
                run.smoothedIntervalMs = 0.9 * run.smoothedIntervalMs + 0.1 * interFrameMs
            }

            val senderDiffMs = if (!senderTsMs.isNaN() && !run.lastSenderTsMs.isNaN()) {
                senderTsMs - run.lastSenderTsMs
            } else {
                Double.NaN
            }

            val deviationMs = if (!senderDiffMs.isNaN() && senderDiffMs in 1.0..2000.0) {
                abs(interFrameMs - senderDiffMs)
            } else {
                abs(interFrameMs - run.smoothedIntervalMs)
            }
            run.rfc3550JitterMs += (deviationMs - run.rfc3550JitterMs) / 16.0
            run.jitterSamplesMs.add(run.rfc3550JitterMs)

            if (interFrameMs > STALL_THRESHOLD_MS) {
                isStall = true
                stallDurationMs = (interFrameMs - run.smoothedIntervalMs).coerceAtLeast(interFrameMs - STALL_THRESHOLD_MS)
                run.stallCount++
                run.totalStallDurationMs += stallDurationMs
            }
        }
        run.lastFrameArrivalMs = tMs
        if (!senderTsMs.isNaN()) {
            run.lastSenderTsMs = senderTsMs
        }

        // Sequence number gap check (for packet/frame loss rate)
        var seqGap = 0
        if (seq >= 0 && run.lastSeq >= 0 && seq > run.lastSeq + 1) {
            seqGap = seq - run.lastSeq - 1
            run.seqGapCount++
            run.droppedPackets += seqGap.toLong()
        }
        if (seq >= 0) {
            run.lastSeq = seq
        }

        // Optional clock offset snapshot if sender embeds epoch millis
        val clockDeltaMs = if (senderTimestampRaw in 1_000_000_000_000L..9_999_999_999_999L) {
            (tMs - senderTimestampRaw).toDouble()
        } else {
            Double.NaN
        }

        writeStreamRowLocked(
            run = run,
            wallTimeMs = tMs,
            elapsedMs = elapsedMs,
            source = source.name,
            mode = mode.name,
            seq = seq,
            senderTsRaw = senderTimestampRaw,
            payloadBytes = safeBytes,
            decodeLatencyMs = decodeLatencyMs,
            interFrameMs = interFrameMs,
            jitterMs = run.rfc3550JitterMs,
            isStall = isStall,
            stallDurationMs = stallDurationMs,
            seqGap = seqGap,
            eventType = if (isStall) "FRAME_STALL" else "FRAME",
            eventDetail = if (seqGap > 0) "gap=$seqGap" else "",
            clockDeltaMs = clockDeltaMs
        )
    }

    /**
     * Records active WebSocket PING/PONG RTT measurement (skew-free network latency).
     */
    fun recordNetworkRtt(rttMs: Double) = synchronized(lock) {
        val run = activeRun ?: return
        if (rttMs.isNaN() || rttMs < 0.0 || rttMs > 60_000.0) return
        val tMs = nowMs()
        val elapsedMs = (tMs - run.startedAtMs).coerceAtLeast(0L)
        run.latestRttMs = rttMs
        run.rttSamplesMs.add(rttMs)

        writeStreamRowLocked(
            run = run,
            wallTimeMs = tMs,
            elapsedMs = elapsedMs,
            source = run.videoSource.name,
            mode = run.appMode.name,
            seq = -1,
            senderTsRaw = 0L,
            payloadBytes = 0,
            decodeLatencyMs = -1.0,
            interFrameMs = 0.0,
            jitterMs = run.rfc3550JitterMs,
            isStall = false,
            stallDurationMs = 0.0,
            seqGap = 0,
            eventType = "RTT_PONG",
            eventDetail = fmt(rttMs, 2),
            clockDeltaMs = Double.NaN
        )
    }

    /**
     * Records uplink bytes transmitted from phone to glasses (HUD feedback JSON + control frames).
     */
    fun recordTxBytes(bytes: Int) = synchronized(lock) {
        val run = activeRun ?: return
        if (bytes <= 0) return
        run.txBytes += bytes.toLong()
    }

    fun recordDecodeFailure(payloadBytes: Int, detail: String = "") = synchronized(lock) {
        val run = activeRun ?: return
        val tMs = nowMs()
        val elapsedMs = (tMs - run.startedAtMs).coerceAtLeast(0L)
        run.decodeFailureCount++

        writeStreamRowLocked(
            run = run,
            wallTimeMs = tMs,
            elapsedMs = elapsedMs,
            source = run.videoSource.name,
            mode = run.appMode.name,
            seq = -1,
            senderTsRaw = 0L,
            payloadBytes = payloadBytes.coerceAtLeast(0),
            decodeLatencyMs = -1.0,
            interFrameMs = 0.0,
            jitterMs = run.rfc3550JitterMs,
            isStall = false,
            stallDurationMs = 0.0,
            seqGap = 0,
            eventType = "DECODE_FAIL",
            eventDetail = detail,
            clockDeltaMs = Double.NaN
        )
    }

    fun recordStreamEvent(eventType: String, detail: String = "") = synchronized(lock) {
        val run = activeRun ?: return
        val tMs = nowMs()
        val elapsedMs = (tMs - run.startedAtMs).coerceAtLeast(0L)
        var isStall = false
        var stallDurationMs = 0.0

        when (eventType) {
            "WS_DISCONNECTED" -> {
                run.wsDisconnectCount++
                run.lastFrameArrivalMs = -1L // Do not count time offline before reconnect as frame-gap stall
            }
            "WS_ERROR", "RTSP_ERROR" -> run.wsErrorCount++
            "RTSP_BUFFERING_START" -> {
                if (run.rtspBufferingStartMs < 0L) {
                    run.rtspBufferingStartMs = tMs
                }
                run.stallCount++
                isStall = true
            }
            "RTSP_BUFFERING_END" -> {
                if (run.rtspBufferingStartMs > 0L) {
                    stallDurationMs = (tMs - run.rtspBufferingStartMs).toDouble().coerceAtLeast(0.0)
                    run.totalStallDurationMs += stallDurationMs
                    run.rtspBufferingStartMs = -1L
                }
            }
        }

        writeStreamRowLocked(
            run = run,
            wallTimeMs = tMs,
            elapsedMs = elapsedMs,
            source = run.videoSource.name,
            mode = run.appMode.name,
            seq = -1,
            senderTsRaw = 0L,
            payloadBytes = 0,
            decodeLatencyMs = -1.0,
            interFrameMs = 0.0,
            jitterMs = run.rfc3550JitterMs,
            isStall = isStall,
            stallDurationMs = stallDurationMs,
            seqGap = 0,
            eventType = eventType,
            eventDetail = detail,
            clockDeltaMs = Double.NaN
        )
    }

    /**
     * Records an AI localization / recording step for Part B app-specific UX evaluation.
     */
    fun recordAiNavigationStep(
        mode: NavigationAppMode,
        routeId: String,
        waypointCount: Int,
        result: LocalizationResult,
        e2ePipelineMs: Double
    ) = synchronized(lock) {
        val run = activeRun ?: return
        val tMs = nowMs()
        val elapsedMs = (tMs - run.startedAtMs).coerceAtLeast(0L)
        run.lastActivityAtMs = tMs

        val dir = result.recommendedDirection
        val dirChanged = run.lastAiDirection != null && run.lastAiDirection != dir
        val isFlipFlop = run.prevAiDirection != null &&
            run.lastAiDirection != null &&
            dir == run.prevAiDirection &&
            dir != run.lastAiDirection

        run.aiStepCount++
        if (result.isConfident) run.confidentSteps++
        run.rawSimSum += result.rawSimilarity.toDouble()
        run.smoothedSimSum += result.smoothedSimilarity.toDouble()
        if (dirChanged) run.directionChanges++
        if (isFlipFlop) run.flipFlopCount++
        run.aiLatencySamplesMs.add(result.inferenceLatencyMs)
        if (e2ePipelineMs >= 0.0) run.e2eLatencySamplesMs.add(e2ePipelineMs)

        run.prevAiDirection = run.lastAiDirection
        run.lastAiDirection = dir

        val line = buildString {
            append(tMs).append(',')
            append(elapsedMs).append(',')
            append(csvEscape(mode.name)).append(',')
            append(csvEscape(routeId)).append(',')
            append(result.matchedIndex).append(',')
            append(waypointCount).append(',')
            append(csvEscape(dir.name)).append(',')
            append(if (dirChanged) 1 else 0).append(',')
            append(if (isFlipFlop) 1 else 0).append(',')
            append(fmt(result.rawSimilarity.toDouble(), 4)).append(',')
            append(fmt(result.smoothedSimilarity.toDouble(), 4)).append(',')
            append(fmt(result.secondBestSimilarity.toDouble(), 4)).append(',')
            append(if (result.isConfident) 1 else 0).append(',')
            append(fmt(result.inferenceLatencyMs, 2)).append(',')
            append(fmt(e2ePipelineMs, 2)).append(',')
            append(fmt(result.progressFraction.toDouble(), 4)).append(',')
            append(fmt(result.frameMetrics.meanBrightness.toDouble(), 2)).append(',')
            append(fmt(result.frameMetrics.contrastStd.toDouble(), 2)).append(',')
            append(fmt(result.frameMetrics.edgeSharpness.toDouble(), 4)).append(',')
            append(fmt(result.frameMetrics.estimatedOcclusionRatio.toDouble(), 4)).append(',')
            append(fmt(run.latestRttMs, 2)).append(',')
            append(fmt(run.rfc3550JitterMs, 2)).append(',')
            append(run.stallCount)
        }
        run.aiWriter.write(line)
        run.aiWriter.newLine()
        maybeFlushLocked(run, tMs)
    }

    fun flush() {
        synchronized(lock) {
            val run = activeRun ?: return
            runCatching {
                run.framesWriter.flush()
                run.aiWriter.flush()
                writeSessionMetaLocked(run, endedAtMs = nowMs(), endReason = "active")
            }
        }
    }

    fun endRun(reason: String = "user_stopped"): LiveRunSnapshot? = synchronized(lock) {
        val run = activeRun ?: return null
        return closeRunLocked(run, reason)
    }

    /**
     * Scans `part_c_traces/<run_id>/session_meta.json` across saved runs to summarize field trial progress
     * against CS536 Part C targets (>=10 runs/scenario, >=30s/run, >60 min total).
     */
    fun scanCorpusProgress(includeDemoFeed: Boolean = false): CorpusProgress {
        val scenarioMap = LinkedHashMap<TrialScenario, MutableList<ParsedMeta>>()
        TrialScenario.values().forEach { scenarioMap[it] = mutableListOf() }

        val dirs = rootDir.listFiles { f -> f.isDirectory } ?: emptyArray()
        for (dir in dirs) {
            val metaFile = File(dir, SESSION_META_FILE)
            if (!metaFile.exists()) continue
            val parsed = parseSimpleSessionMeta(metaFile) ?: continue
            if (!includeDemoFeed && parsed.videoSource == VideoSourceMode.DEMO_FEED.name) continue
            val sc = TrialScenario.values().firstOrNull {
                it.name.equals(parsed.scenario, ignoreCase = true) ||
                    it.shortLabel.equals(parsed.scenario, ignoreCase = true)
            } ?: continue
            scenarioMap[sc]?.add(parsed)
        }

        var totalRuns = 0
        var qualifyingRuns = 0
        var totalDurationMs = 0L
        val byScenario = LinkedHashMap<TrialScenario, ScenarioProgress>()

        for ((scenario, items) in scenarioMap) {
            val qual = items.count { it.durationMs >= MIN_QUALIFYING_RUN_MS }
            val dur = items.sumOf { it.durationMs }
            val nets = items.mapNotNull { it.networkType.takeIf { n -> n.isNotBlank() } }.toSet()
            totalRuns += items.size
            qualifyingRuns += qual
            totalDurationMs += dur
            byScenario[scenario] = ScenarioProgress(
                scenario = scenario,
                totalRuns = items.size,
                qualifyingRuns = qual,
                totalDurationMs = dur,
                networksSeen = nets
            )
        }

        return CorpusProgress(
            traceRootPath = rootDir.absolutePath,
            totalRuns = totalRuns,
            qualifyingRuns = qualifyingRuns,
            totalDurationMs = totalDurationMs,
            byScenario = byScenario
        )
    }

    private fun closeRunLocked(run: ActiveRunState, reason: String): LiveRunSnapshot {
        val endedMs = nowMs()
        runCatching {
            run.framesWriter.flush()
            run.framesWriter.close()
        }
        runCatching {
            run.aiWriter.flush()
            run.aiWriter.close()
        }
        writeSessionMetaLocked(run, endedAtMs = endedMs, endReason = reason)
        val snap = buildSnapshotLocked(run, endedMs, reason)
        lastCompletedSnapshot = snap
        activeRun = null
        return snap
    }

    private fun writeStreamRowLocked(
        run: ActiveRunState,
        wallTimeMs: Long,
        elapsedMs: Long,
        source: String,
        mode: String,
        seq: Int,
        senderTsRaw: Long,
        payloadBytes: Int,
        decodeLatencyMs: Double,
        interFrameMs: Double,
        jitterMs: Double,
        isStall: Boolean,
        stallDurationMs: Double,
        seqGap: Int,
        eventType: String,
        eventDetail: String,
        clockDeltaMs: Double
    ) {
        val line = buildString {
            append(wallTimeMs).append(',')
            append(elapsedMs).append(',')
            append(csvEscape(source)).append(',')
            append(csvEscape(mode)).append(',')
            append(seq).append(',')
            append(senderTsRaw).append(',')
            append(payloadBytes).append(',')
            append(fmt(decodeLatencyMs, 2)).append(',')
            append(fmt(interFrameMs, 2)).append(',')
            append(fmt(jitterMs, 3)).append(',')
            append(if (isStall) 1 else 0).append(',')
            append(fmt(stallDurationMs, 2)).append(',')
            append(seqGap).append(',')
            append(fmt(run.latestRttMs, 2)).append(',')
            append(if (clockDeltaMs.isNaN()) "" else fmt(clockDeltaMs, 2)).append(',')
            append(run.rxBytes).append(',')
            append(run.txBytes).append(',')
            append(csvEscape(eventType)).append(',')
            append(csvEscape(eventDetail))
        }
        run.framesWriter.write(line)
        run.framesWriter.newLine()
        maybeFlushLocked(run, wallTimeMs)
    }

    private fun maybeFlushLocked(run: ActiveRunState, now: Long) {
        run.writesSinceFlush++
        val shouldFlush = run.writesSinceFlush >= 15 || now - run.lastFlushAtMs >= 1000L
        if (shouldFlush) {
            runCatching {
                run.framesWriter.flush()
                run.aiWriter.flush()
            }
            run.writesSinceFlush = 0
            run.lastFlushAtMs = now
        }
        if (now - run.lastMetaWriteAtMs >= 3000L) {
            writeSessionMetaLocked(run, endedAtMs = now, endReason = "active")
            run.lastMetaWriteAtMs = now
        }
    }

    private fun buildSnapshotLocked(
        run: ActiveRunState,
        currentMs: Long,
        endReason: String
    ): LiveRunSnapshot {
        val elapsedMs = (currentMs - run.startedAtMs).coerceAtLeast(0L)
        val durationSec = (elapsedMs / 1000.0).coerceAtLeast(0.001)
        val dlKbps = (run.rxBytes * 8.0) / (durationSec * 1000.0)
        val ulKbps = (run.txBytes * 8.0) / (durationSec * 1000.0)
        val meanRtt = meanOf(run.rttSamplesMs)
        val meanJitter = meanOf(run.jitterSamplesMs)
        val meanAi = meanOf(run.aiLatencySamplesMs)
        val meanE2E = meanOf(run.e2eLatencySamplesMs)
        val confRate = if (run.aiStepCount > 0L) (run.confidentSteps * 100.0 / run.aiStepCount) else 0.0

        return LiveRunSnapshot(
            runId = run.runId,
            scenario = run.scenario,
            networkType = run.networkType,
            videoSource = run.videoSource,
            appMode = run.appMode,
            routeId = run.routeId,
            startedAtMs = run.startedAtMs,
            elapsedMs = elapsedMs,
            frameCount = run.frameCount,
            rxBytes = run.rxBytes,
            txBytes = run.txBytes,
            seqGapCount = run.seqGapCount,
            droppedPackets = run.droppedPackets,
            stallCount = run.stallCount,
            decodeFailureCount = run.decodeFailureCount,
            wsDisconnectCount = run.wsDisconnectCount,
            wsErrorCount = run.wsErrorCount,
            lastRttMs = run.latestRttMs,
            meanRttMs = meanRtt,
            meanJitterMs = meanJitter,
            meanDlKbps = dlKbps,
            meanUlKbps = ulKbps,
            aiStepCount = run.aiStepCount,
            confidentSteps = run.confidentSteps,
            confidenceRatePct = confRate,
            meanAiLatencyMs = meanAi,
            meanE2ELatencyMs = meanE2E,
            directionChanges = run.directionChanges,
            flipFlopCount = run.flipFlopCount,
            outputDirPath = run.runDir.absolutePath
        )
    }

    private fun writeSessionMetaLocked(run: ActiveRunState, endedAtMs: Long, endReason: String) {
        val elapsedMs = (endedAtMs - run.startedAtMs).coerceAtLeast(0L)
        val durationSec = elapsedMs / 1000.0
        val denomSec = durationSec.coerceAtLeast(0.001)
        val meanDlKbps = (run.rxBytes * 8.0) / (denomSec * 1000.0)
        val meanUlKbps = (run.txBytes * 8.0) / (denomSec * 1000.0)
        val meanFps = run.frameCount / denomSec
        val expectedTotalFrames = run.frameCount + run.droppedPackets
        val packetLossPct = if (expectedTotalFrames > 0L) (run.droppedPackets * 100.0 / expectedTotalFrames) else 0.0
        val confRatePct = if (run.aiStepCount > 0L) (run.confidentSteps * 100.0 / run.aiStepCount) else 0.0
        val meanRawSim = if (run.aiStepCount > 0L) (run.rawSimSum / run.aiStepCount) else 0.0
        val meanSmoothSim = if (run.aiStepCount > 0L) (run.smoothedSimSum / run.aiStepCount) else 0.0
        val flipFlopRatePct = if (run.aiStepCount > 0L) (run.flipFlopCount * 100.0 / run.aiStepCount) else 0.0

        val json = buildString {
            appendLine("{")
            appendLine("  \"run_id\": \"${jsonEscape(run.runId)}\",")
            appendLine("  \"scenario\": \"${jsonEscape(run.scenario.name)}\",")
            appendLine("  \"scenario_label\": \"${jsonEscape(run.scenario.shortLabel)}\",")
            appendLine("  \"network_type\": \"${jsonEscape(run.networkType.name)}\",")
            appendLine("  \"network_label\": \"${jsonEscape(run.networkType.shortLabel)}\",")
            appendLine("  \"video_source\": \"${jsonEscape(run.videoSource.name)}\",")
            appendLine("  \"app_mode\": \"${jsonEscape(run.appMode.name)}\",")
            appendLine("  \"route_id\": \"${jsonEscape(run.routeId)}\",")
            appendLine("  \"peer_ip\": \"${jsonEscape(run.peerIp)}\",")
            appendLine("  \"started_at_ms\": ${run.startedAtMs},")
            appendLine("  \"ended_at_ms\": $endedAtMs,")
            appendLine("  \"duration_ms\": $elapsedMs,")
            appendLine("  \"duration_sec\": ${fmt(durationSec, 3)},")
            appendLine("  \"meets_30s_minimum\": ${elapsedMs >= MIN_QUALIFYING_RUN_MS},")
            appendLine("  \"end_reason\": \"${jsonEscape(endReason)}\",")
            appendLine("  \"total_frames\": ${run.frameCount},")
            appendLine("  \"rx_bytes\": ${run.rxBytes},")
            appendLine("  \"tx_bytes\": ${run.txBytes},")
            appendLine("  \"mean_dl_kbps\": ${fmt(meanDlKbps, 3)},")
            appendLine("  \"mean_ul_kbps\": ${fmt(meanUlKbps, 3)},")
            appendLine("  \"mean_fps\": ${fmt(meanFps, 2)},")
            appendLine("  \"seq_gap_count\": ${run.seqGapCount},")
            appendLine("  \"dropped_packets\": ${run.droppedPackets},")
            appendLine("  \"packet_loss_pct\": ${fmt(packetLossPct, 3)},")
            appendLine("  \"stall_count\": ${run.stallCount},")
            appendLine("  \"total_stall_duration_ms\": ${fmt(run.totalStallDurationMs, 2)},")
            appendLine("  \"decode_failure_count\": ${run.decodeFailureCount},")
            appendLine("  \"ws_disconnect_count\": ${run.wsDisconnectCount},")
            appendLine("  \"ws_error_count\": ${run.wsErrorCount},")
            appendLine("  \"rtt_sample_count\": ${run.rttSamplesMs.size},")
            appendLine("  \"mean_rtt_ms\": ${fmt(meanOf(run.rttSamplesMs), 3)},")
            appendLine("  \"p95_rtt_ms\": ${fmt(percentileOf(run.rttSamplesMs, 95.0), 3)},")
            appendLine("  \"mean_jitter_ms\": ${fmt(meanOf(run.jitterSamplesMs), 3)},")
            appendLine("  \"p95_jitter_ms\": ${fmt(percentileOf(run.jitterSamplesMs, 95.0), 3)},")
            appendLine("  \"mean_decode_ms\": ${fmt(meanOf(run.decodeSamplesMs), 3)},")
            appendLine("  \"total_ai_steps\": ${run.aiStepCount},")
            appendLine("  \"confident_steps\": ${run.confidentSteps},")
            appendLine("  \"confidence_rate_pct\": ${fmt(confRatePct, 2)},")
            appendLine("  \"mean_raw_similarity\": ${fmt(meanRawSim, 4)},")
            appendLine("  \"mean_smoothed_similarity\": ${fmt(meanSmoothSim, 4)},")
            appendLine("  \"mean_ai_latency_ms\": ${fmt(meanOf(run.aiLatencySamplesMs), 3)},")
            appendLine("  \"p95_ai_latency_ms\": ${fmt(percentileOf(run.aiLatencySamplesMs, 95.0), 3)},")
            appendLine("  \"mean_e2e_latency_ms\": ${fmt(meanOf(run.e2eLatencySamplesMs), 3)},")
            appendLine("  \"p95_e2e_latency_ms\": ${fmt(percentileOf(run.e2eLatencySamplesMs, 95.0), 3)},")
            appendLine("  \"direction_changes\": ${run.directionChanges},")
            appendLine("  \"flip_flop_count\": ${run.flipFlopCount},")
            appendLine("  \"flip_flop_rate_pct\": ${fmt(flipFlopRatePct, 2)}")
            append("}")
        }
        runCatching {
            File(run.runDir, SESSION_META_FILE).writeText(json)
        }
    }

    private data class ParsedMeta(
        val scenario: String,
        val networkType: String,
        val videoSource: String,
        val durationMs: Long
    )

    private fun parseSimpleSessionMeta(file: File): ParsedMeta? {
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        fun extractString(key: String): String {
            val regex = Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"")
            return regex.find(text)?.groupValues?.getOrNull(1) ?: ""
        }
        fun extractLong(key: String): Long {
            val regex = Regex("\"$key\"\\s*:\\s*([0-9]+)")
            return regex.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        }
        val scenario = extractString("scenario")
        if (scenario.isBlank()) return null
        return ParsedMeta(
            scenario = scenario,
            networkType = extractString("network_label").ifBlank { extractString("network_type") },
            videoSource = extractString("video_source"),
            durationMs = extractLong("duration_ms")
        )
    }

    companion object {
        const val MIN_QUALIFYING_RUN_MS = 30_000L
        const val MIN_RUNS_PER_SCENARIO = 10
        const val MIN_TOTAL_DURATION_MS = 3_600_000L
        const val STALL_THRESHOLD_MS = 350.0
        const val SESSION_META_FILE = "session_meta.json"
        const val STREAM_FRAMES_FILE = "stream_frames.csv"
        const val AI_STEPS_FILE = "ai_nav_steps.csv"
        private const val IO_BUFFER_BYTES = 16 * 1024

        private const val STREAM_FRAMES_HEADER =
            "wall_time_ms,elapsed_ms,source,mode,seq,sender_ts_raw,payload_bytes,decode_latency_ms," +
                "inter_frame_ms,rfc3550_jitter_ms,is_stall,stall_duration_ms,seq_gap,latest_rtt_ms," +
                "clock_delta_ms,cumulative_rx_bytes,cumulative_tx_bytes,event_type,event_detail"

        private const val AI_STEPS_HEADER =
            "wall_time_ms,elapsed_ms,mode,route_id,matched_index,waypoint_count,direction," +
                "direction_changed,is_flip_flop,raw_similarity,smoothed_similarity,second_best_sim," +
                "is_confident,ai_inference_ms,e2e_pipeline_ms,progress_fraction,brightness," +
                "contrast_std,edge_sharpness,occlusion_ratio,latest_rtt_ms,stream_jitter_ms,stall_count"

        fun resolveDefaultTraceRoot(context: Context): File {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            return File(base, "part_c_traces")
        }

        internal fun normalizeSenderTimestampMs(raw: Long): Double {
            if (raw <= 0L) return Double.NaN
            return when {
                raw >= 10_000_000_000_000L -> raw / 1_000_000.0 // Nanoseconds (uptime or epoch ns)
                else -> raw.toDouble() // Epoch milliseconds or ms counter
            }
        }

        internal fun meanOf(values: List<Double>): Double {
            if (values.isEmpty()) return 0.0
            var sum = 0.0
            for (v in values) sum += v
            return sum / values.size
        }

        internal fun percentileOf(values: List<Double>, pct: Double): Double {
            if (values.isEmpty()) return 0.0
            val sorted = values.sorted()
            val idx = (((pct / 100.0) * (sorted.size - 1)).toInt()).coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }

        private fun fmt(v: Double, decimals: Int): String {
            if (v.isNaN() || v.isInfinite()) return "0"
            return String.format(Locale.US, "%.${decimals}f", v)
        }

        private fun csvEscape(value: String): String {
            if (!value.contains(',') && !value.contains('"') && !value.contains('\n')) return value
            return "\"${value.replace("\"", "\"\"")}\""
        }

        private fun jsonEscape(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}
