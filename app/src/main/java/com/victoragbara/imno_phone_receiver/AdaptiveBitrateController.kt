package com.victoragbara.imno_phone_receiver

import kotlin.math.abs

/**
 * Part D: Closed-Loop Adaptive Bitrate (ABR) & Frame Pacing Controller.
 *
 * Motivated by Part C field-trial findings:
 * - On-device VPR operates at 64x64 (`VisualPlaceEmbeddingExtractor.CANONICAL_SIZE`) in ~2–7 ms,
 *   so fixed 640x480 JPEG quality=72 @ 15 FPS (~3.1 Mbps) over-provisions bandwidth on 2-hop Wi-Fi
 *   (Home Wi-Fi: 219 ms mean / 1096 ms P95 RTT, 11.9 stalls/min) and interfered links (Lab Hotspot:
 *   807 kbps, 520.6 ms E2E HUD latency).
 * - Uses asymmetric AIMD-style congestion control (fast backoff on RTT/jitter/stalls, cautious
 *   hysteresis-gated recovery) to emit compact JSON `ctrl` updates to `:glasses`.
 */
class AdaptiveBitrateController(
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    enum class Tier(val label: String, val jpegQuality: Int, val minIntervalMs: Long) {
        HIGH("HIGH", jpegQuality = 72, minIntervalMs = 66L),     // ~15.0 FPS, ~3.1 Mbps (clean 1-hop)
        MEDIUM("MED", jpegQuality = 50, minIntervalMs = 95L),    // ~10.5 FPS, ~1.3 Mbps (2-hop / mild Wi-Fi)
        LOW("LOW", jpegQuality = 35, minIntervalMs = 135L)       //  ~7.4 FPS, ~0.65 Mbps (congested / walls)
    }

    data class StreamProfile(
        val tier: Tier,
        val jpegQuality: Int = tier.jpegQuality,
        val minIntervalMs: Long = tier.minIntervalMs,
        val reason: String = "init"
    )

    private val lock = Any()
    private var enabled: Boolean = true
    private var currentTier: Tier = Tier.HIGH
    private var smoothedRttMs: Double = -1.0
    private var rfc3550JitterMs: Double = 0.0
    private var lastFrameArrivalMs: Long = -1L
    private var smoothedIntervalMs: Double = 66.7

    private var lastTransitionAtMs: Long = 0L
    private var lastCongestionEventMs: Long = 0L
    private var consecutiveMildCongestion: Int = 0
    private var consecutiveCleanRtt: Int = 0
    private val recentStallTimestamps = ArrayDeque<Long>()

    fun currentProfile(): StreamProfile = synchronized(lock) {
        val t = if (enabled) currentTier else Tier.HIGH
        StreamProfile(tier = t, reason = if (enabled) "active" else "abr_disabled")
    }

    fun isEnabled(): Boolean = synchronized(lock) { enabled }

    /**
     * Enables or disables ABR (for Part D A/B baseline vs. ABR field evaluation).
     * Returns a profile update when the effective output profile changes.
     */
    fun setEnabled(enable: Boolean): StreamProfile? = synchronized(lock) {
        if (enabled == enable) return null
        enabled = enable
        if (!enable) {
            val wasNotHigh = currentTier != Tier.HIGH
            currentTier = Tier.HIGH
            resetCountersLocked()
            return if (wasNotHigh) StreamProfile(Tier.HIGH, reason = "abr_disabled") else null
        } else {
            resetCountersLocked()
            return StreamProfile(currentTier, reason = "abr_enabled")
        }
    }

    fun reset(): StreamProfile = synchronized(lock) {
        currentTier = Tier.HIGH
        smoothedRttMs = -1.0
        rfc3550JitterMs = 0.0
        lastFrameArrivalMs = -1L
        smoothedIntervalMs = 66.7
        lastTransitionAtMs = 0L
        lastCongestionEventMs = 0L
        resetCountersLocked()
        StreamProfile(Tier.HIGH, reason = "reset")
    }

    /**
     * Feeds a WebSocket PING/PONG RTT sample (ms). Returns a new [StreamProfile] if a tier change
     * should be sent to the smart glasses.
     */
    fun onRttSample(rttMs: Double): StreamProfile? = synchronized(lock) {
        if (!enabled || rttMs.isNaN() || rttMs < 0.0 || rttMs > 60_000.0) return null
        val t = nowMs()
        pruneStallsLocked(t)

        smoothedRttMs = if (smoothedRttMs < 0.0) {
            rttMs
        } else {
            0.35 * rttMs + 0.65 * smoothedRttMs
        }

        val severe = rttMs >= SEVERE_RTT_MS ||
            smoothedRttMs >= HIGH_SMOOTHED_RTT_MS ||
            recentStallTimestamps.size >= 2 ||
            rfc3550JitterMs >= SEVERE_JITTER_MS
        val moderate = rttMs >= MODERATE_RTT_MS ||
            smoothedRttMs >= MODERATE_SMOOTHED_RTT_MS ||
            recentStallTimestamps.isNotEmpty() ||
            rfc3550JitterMs >= MODERATE_JITTER_MS

        if (severe) {
            consecutiveCleanRtt = 0
            consecutiveMildCongestion++
            lastCongestionEventMs = t
            return maybeTransitionLocked(
                target = Tier.LOW,
                now = t,
                urgent = true,
                reason = "rtt=${rttMs.toInt()}ms,ewma=${smoothedRttMs.toInt()}ms,stalls=${recentStallTimestamps.size}"
            )
        }

        if (moderate) {
            consecutiveCleanRtt = 0
            consecutiveMildCongestion++
            lastCongestionEventMs = t
            if (currentTier == Tier.HIGH && consecutiveMildCongestion >= MILD_DOWNGRADE_STREAK) {
                return maybeTransitionLocked(
                    target = Tier.MEDIUM,
                    now = t,
                    urgent = false,
                    reason = "rtt=${rttMs.toInt()}ms,ewma=${smoothedRttMs.toInt()}ms,jit=${rfc3550JitterMs.toInt()}ms"
                )
            }
            return null
        }

        // Healthy RTT sample: evaluate cautious step-up recovery
        consecutiveMildCongestion = 0
        consecutiveCleanRtt++
        val quietSinceCongestion = t - lastCongestionEventMs >= RECOVERY_HOLD_MS
        if (!quietSinceCongestion || recentStallTimestamps.isNotEmpty()) return null

        return when (currentTier) {
            Tier.LOW -> {
                if (smoothedRttMs < RECOVER_TO_MEDIUM_RTT_MS &&
                    rfc3550JitterMs < MODERATE_JITTER_MS &&
                    consecutiveCleanRtt >= UPGRADE_STREAK
                ) {
                    maybeTransitionLocked(Tier.MEDIUM, t, urgent = false, reason = "recovered_ewma=${smoothedRttMs.toInt()}ms")
                } else {
                    null
                }
            }
            Tier.MEDIUM -> {
                if (smoothedRttMs < RECOVER_TO_HIGH_RTT_MS &&
                    rfc3550JitterMs < HEALTHY_JITTER_MS &&
                    consecutiveCleanRtt >= UPGRADE_STREAK
                ) {
                    maybeTransitionLocked(Tier.HIGH, t, urgent = false, reason = "clean_ewma=${smoothedRttMs.toInt()}ms")
                } else {
                    null
                }
            }
            Tier.HIGH -> null
        }
    }

    /**
     * Feeds decoded frame arrival timing to detect inter-frame stalls (>350 ms) and RFC 3550 jitter.
     * Returns a new [StreamProfile] if immediate backoff is triggered by a frame stall.
     */
    fun onFrameArrival(): StreamProfile? = synchronized(lock) {
        if (!enabled) return null
        val t = nowMs()
        pruneStallsLocked(t)

        if (lastFrameArrivalMs > 0L) {
            val interFrameMs = (t - lastFrameArrivalMs).toDouble().coerceAtLeast(0.0)
            if (interFrameMs in 10.0..500.0) {
                smoothedIntervalMs = 0.9 * smoothedIntervalMs + 0.1 * interFrameMs
            }
            val dev = abs(interFrameMs - smoothedIntervalMs)
            rfc3550JitterMs += (dev - rfc3550JitterMs) / 16.0

            if (interFrameMs > STALL_THRESHOLD_MS) {
                recentStallTimestamps.addLast(t)
                lastCongestionEventMs = t
                consecutiveCleanRtt = 0
                lastFrameArrivalMs = t

                val target = if (recentStallTimestamps.size >= 2 || interFrameMs >= SEVERE_STALL_MS) {
                    Tier.LOW
                } else if (currentTier == Tier.HIGH) {
                    Tier.MEDIUM
                } else {
                    currentTier
                }
                return maybeTransitionLocked(
                    target = target,
                    now = t,
                    urgent = target == Tier.LOW,
                    reason = "stall=${interFrameMs.toInt()}ms,recent=${recentStallTimestamps.size}"
                )
            }
        }
        lastFrameArrivalMs = t
        return null
    }

    private fun maybeTransitionLocked(
        target: Tier,
        now: Long,
        urgent: Boolean,
        reason: String
    ): StreamProfile? {
        if (target == currentTier) return null
        val minCooldown = if (urgent) URGENT_COOLDOWN_MS else NORMAL_COOLDOWN_MS
        if (lastTransitionAtMs > 0L && now - lastTransitionAtMs < minCooldown) return null

        currentTier = target
        lastTransitionAtMs = now
        consecutiveCleanRtt = 0
        consecutiveMildCongestion = 0
        return StreamProfile(tier = target, reason = reason)
    }

    private fun pruneStallsLocked(now: Long) {
        while (recentStallTimestamps.isNotEmpty() && now - recentStallTimestamps.first() > STALL_WINDOW_MS) {
            recentStallTimestamps.removeFirst()
        }
    }

    private fun resetCountersLocked() {
        consecutiveMildCongestion = 0
        consecutiveCleanRtt = 0
        recentStallTimestamps.clear()
    }

    companion object {
        private const val MODERATE_RTT_MS = 45.0
        private const val MODERATE_SMOOTHED_RTT_MS = 32.0
        private const val HIGH_SMOOTHED_RTT_MS = 100.0
        private const val SEVERE_RTT_MS = 200.0

        private const val RECOVER_TO_MEDIUM_RTT_MS = 65.0
        private const val RECOVER_TO_HIGH_RTT_MS = 24.0

        private const val HEALTHY_JITTER_MS = 14.0
        private const val MODERATE_JITTER_MS = 24.0
        private const val SEVERE_JITTER_MS = 45.0

        private const val STALL_THRESHOLD_MS = 350.0
        private const val SEVERE_STALL_MS = 800.0
        private const val STALL_WINDOW_MS = 6_000L

        private const val MILD_DOWNGRADE_STREAK = 2
        private const val UPGRADE_STREAK = 5
        private const val RECOVERY_HOLD_MS = 6_000L
        private const val NORMAL_COOLDOWN_MS = 2_000L
        private const val URGENT_COOLDOWN_MS = 500L
    }
}
