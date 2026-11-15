package com.victoragbara.imno_phone_receiver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Custom AR-style Head-Up Display (HUD) overlay for Smart Glasses / Receiver screen.
 *
 * Renders:
 * - High-contrast directional navigation arrows (Straight, Left, Right, Slight Turns, Stairs, Destination)
 * - Route progress timeline bar (Waypoint k of N)
 * - Matched saved keyframe thumbnail comparison + cosine similarity confidence bar
 * - Real-time AI & environment telemetry (Inference latency, Brightness, Sharpness, Runtime state)
 * - Optional simulated corridor camera feed backdrop when testing without a live RTSP stream
 */
class NavigationHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var appMode: NavigationAppMode = NavigationAppMode.STREAM_ONLY
        set(value) {
            field = value
            invalidate()
        }

    var runtimeState: AiRuntimeState = AiRuntimeState.STOPPED
        set(value) {
            field = value
            invalidate()
        }

    var activeRoute: NavigationRoute? = null
        set(value) {
            field = value
            invalidate()
        }

    var recordingSelectedDirection: NavigationDirection = NavigationDirection.FORWARD
        set(value) {
            field = value
            invalidate()
        }

    var latestLocalization: LocalizationResult? = null
        set(value) {
            field = value
            invalidate()
        }

    var matchedReferenceBitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var simulatedFeedBitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    private val bgBannerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 8, 16, 28)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 0, 230, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 0, 240, 180)
        style = Paint.Style.FILL
    }

    private val arrowGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 0, 255, 200)
        style = Paint.Style.STROKE
        strokeWidth = 14f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val arrowOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeJoin = Paint.Join.ROUND
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
        isFakeBoldText = true
    }

    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(180, 235, 255)
        textSize = 26f
    }

    private val telemetryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(150, 255, 180)
        textSize = 23f
        isFakeBoldText = true
    }

    private val nodeActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 255, 170)
        style = Paint.Style.FILL
    }

    private val nodePassedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 175, 230)
        style = Paint.Style.FILL
    }

    private val nodePendingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 120, 140, 165)
        style = Paint.Style.FILL
    }

    private val arrowPath = Path()
    private val cardRect = RectF()
    private val thumbSrcRect = Rect()
    private val thumbDstRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Draw optional simulated corridor camera stream backdrop if active
        simulatedFeedBitmap?.let { simBmp ->
            if (!simBmp.isRecycled) {
                thumbSrcRect.set(0, 0, simBmp.width, simBmp.height)
                thumbDstRect.set(0f, 0f, width.toFloat(), height.toFloat())
                canvas.drawBitmap(simBmp, thumbSrcRect, thumbDstRect, null)
            }
        }

        if (appMode == NavigationAppMode.STREAM_ONLY) {
            return
        }

        when (appMode) {
            NavigationAppMode.RECORD_ROUTE -> drawRecordingHud(canvas)
            NavigationAppMode.NAVIGATE_ROUTE -> drawNavigationHud(canvas)
            NavigationAppMode.STREAM_ONLY -> Unit
        }
    }

    private fun drawRecordingHud(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val route = activeRoute
        val wpCount = route?.waypoints?.size ?: 0

        // Center-bottom recording instruction card
        val cardW = min(w * 0.92f, 820f)
        val cardH = 175f
        val left = (w - cardW) / 2f
        val top = h - cardH - 28f
        cardRect.set(left, top, left + cardW, top + cardH)

        borderPaint.color = if (runtimeState == AiRuntimeState.RUNNING) {
            Color.rgb(255, 80, 80)
        } else {
            Color.rgb(255, 190, 50)
        }
        canvas.drawRoundRect(cardRect, 22f, 22f, bgBannerPaint)
        canvas.drawRoundRect(cardRect, 22f, 22f, borderPaint)

        // Draw direction preview icon on the left side of the card
        val arrowCx = left + 85f
        val arrowCy = top + cardH / 2f
        drawDirectionGlyph(
            canvas = canvas,
            cx = arrowCx,
            cy = arrowCy,
            radius = 52f,
            direction = recordingSelectedDirection,
            isConfident = true
        )

        val stateBadge = when (runtimeState) {
            AiRuntimeState.RUNNING -> "● REC ROUTE ACTIVE"
            AiRuntimeState.PAUSED -> "⏸ REC PAUSED"
            AiRuntimeState.STOPPED -> "⏹ REC READY (Tap Start)"
        }
        titlePaint.textSize = 32f
        titlePaint.color = borderPaint.color
        canvas.drawText(stateBadge, left + 160f, top + 48f, titlePaint)

        subtitlePaint.textSize = 26f
        subtitlePaint.color = Color.WHITE
        canvas.drawText(
            "Tagging: ${recordingSelectedDirection.symbol} ${recordingSelectedDirection.displayLabel}",
            left + 160f,
            top + 92f,
            subtitlePaint
        )

        telemetryPaint.textSize = 23f
        telemetryPaint.color = Color.rgb(170, 235, 255)
        val routeName = route?.name ?: "New Route"
        canvas.drawText(
            "$routeName • Saved Waypoints: $wpCount",
            left + 160f,
            top + 136f,
            telemetryPaint
        )

        // Draw latest recorded keyframe thumbnail in top-right if available
        matchedReferenceBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                val tw = 168f
                val th = 126f
                val tx = w - tw - 24f
                val ty = top - th - 16f
                if (ty > 80f) {
                    thumbDstRect.set(tx, ty, tx + tw, ty + th)
                    canvas.drawRoundRect(
                        RectF(tx - 6f, ty - 32f, tx + tw + 6f, ty + th + 6f),
                        12f,
                        12f,
                        bgBannerPaint
                    )
                    telemetryPaint.textSize = 20f
                    canvas.drawText("Last Keyframe #$wpCount", tx + 4f, ty - 8f, telemetryPaint)
                    thumbSrcRect.set(0, 0, bmp.width, bmp.height)
                    canvas.drawBitmap(bmp, thumbSrcRect, thumbDstRect, null)
                    canvas.drawRect(thumbDstRect, borderPaint)
                }
            }
        }
    }

    private fun drawNavigationHud(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val route = activeRoute ?: return
        val loc = latestLocalization

        // 1. Center AR Direction Arrow HUD
        val arrowCx = w * 0.5f
        val arrowCy = h * 0.46f
        val arrowRadius = min(w, h) * 0.17f

        if (loc != null && runtimeState != AiRuntimeState.STOPPED) {
            drawDirectionGlyph(
                canvas = canvas,
                cx = arrowCx,
                cy = arrowCy,
                radius = arrowRadius,
                direction = loc.recommendedDirection,
                isConfident = loc.isConfident
            )
        }

        // 2. Bottom HUD Navigation Card + Progress Timeline
        val cardW = min(w * 0.95f, 920f)
        val cardH = 225f
        val left = (w - cardW) / 2f
        val top = h - cardH - 20f
        cardRect.set(left, top, left + cardW, top + cardH)

        val isConfident = loc?.isConfident == true
        val isDestination = isConfident && loc?.recommendedDirection == NavigationDirection.DESTINATION

        borderPaint.color = when {
            runtimeState == AiRuntimeState.PAUSED -> Color.rgb(255, 195, 55)
            isDestination -> Color.rgb(50, 255, 130)
            isConfident -> Color.rgb(0, 230, 255)
            else -> Color.rgb(255, 120, 60)
        }

        canvas.drawRoundRect(cardRect, 24f, 24f, bgBannerPaint)
        canvas.drawRoundRect(cardRect, 24f, 24f, borderPaint)

        // Instruction Headline
        titlePaint.textSize = 35f
        titlePaint.color = Color.WHITE
        val headline = when {
            runtimeState == AiRuntimeState.STOPPED -> "⏹ Navigation Stopped — Tap Start"
            runtimeState == AiRuntimeState.PAUSED -> "⏸ Navigation Paused"
            loc == null -> "⏳ Waiting for video frames…"
            !loc.isConfident -> "⚠️ Low Confidence (${(loc.smoothedSimilarity * 100).toInt()}%) — Align Camera"
            else -> "${loc.recommendedDirection.symbol} ${loc.recommendedDirection.displayLabel.uppercase(Locale.US)}"
        }
        canvas.drawText(headline, left + 24f, top + 48f, titlePaint)

        // Matched Waypoint + Upcoming Turn Subtitle
        subtitlePaint.textSize = 24f
        subtitlePaint.color = Color.rgb(185, 235, 255)
        val wpText = if (loc?.matchedWaypoint != null) {
            val wpNum = loc.matchedIndex + 1
            val total = route.waypoints.size
            val nextInfo = loc.nextDirection?.let { "  •  Next: ${it.symbol} ${it.shortLabel}" } ?: ""
            "At: ${loc.matchedWaypoint.label} ($wpNum/$total)$nextInfo"
        } else {
            "Route: ${route.name} (${route.waypoints.size} waypoints)"
        }
        canvas.drawText(wpText, left + 24f, top + 86f, subtitlePaint)

        // Similarity & Inference Telemetry Line
        telemetryPaint.textSize = 21f
        telemetryPaint.color = if (isConfident) Color.rgb(120, 255, 175) else Color.rgb(255, 180, 110)
        if (loc != null) {
            val teleLine = String.format(
                Locale.US,
                "VPR Sim: %.0f%% (raw %.2f)  |  Latency: %.1f ms  |  Lum: %.0f  |  Sharp: %.2f",
                loc.smoothedSimilarity * 100f,
                loc.rawSimilarity,
                loc.inferenceLatencyMs,
                loc.frameMetrics.meanBrightness,
                loc.frameMetrics.edgeSharpness
            )
            canvas.drawText(teleLine, left + 24f, top + 122f, telemetryPaint)
        }

        // Route Waypoint Progress Timeline Bar
        drawRouteProgressTimeline(
            canvas = canvas,
            left = left + 28f,
            right = left + cardW - 190f,
            cy = top + 175f,
            waypointCount = route.waypoints.size,
            activeIndex = loc?.matchedIndex ?: -1
        )

        // Matched Saved Keyframe Thumbnail inside right side of HUD card
        matchedReferenceBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                val tw = 144f
                val th = 108f
                val tx = left + cardW - tw - 18f
                val ty = top + cardH - th - 18f
                thumbSrcRect.set(0, 0, bmp.width, bmp.height)
                thumbDstRect.set(tx, ty, tx + tw, ty + th)
                canvas.drawBitmap(bmp, thumbSrcRect, thumbDstRect, null)
                borderPaint.strokeWidth = 2f
                canvas.drawRect(thumbDstRect, borderPaint)
                borderPaint.strokeWidth = 3f

                telemetryPaint.textSize = 18f
                telemetryPaint.color = Color.WHITE
                canvas.drawText("Matched Ref", tx + 12f, ty - 6f, telemetryPaint)
            }
        }
    }

    private fun drawRouteProgressTimeline(
        canvas: Canvas,
        left: Float,
        right: Float,
        cy: Float,
        waypointCount: Int,
        activeIndex: Int
    ) {
        if (waypointCount <= 0 || right <= left) return
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 100, 130, 160)
            strokeWidth = 6f
        }
        canvas.drawLine(left, cy, right, cy, trackPaint)

        if (activeIndex > 0 && waypointCount > 1) {
            val activeX = left + (right - left) * (activeIndex.toFloat() / (waypointCount - 1).toFloat())
            val activeTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0, 235, 180)
                strokeWidth = 8f
            }
            canvas.drawLine(left, cy, activeX, cy, activeTrackPaint)
        }

        val step = if (waypointCount > 1) (right - left) / (waypointCount - 1) else 0f
        for (i in 0 until waypointCount) {
            val nx = if (waypointCount > 1) left + i * step else (left + right) / 2f
            val paint = when {
                i == activeIndex -> nodeActivePaint
                i < activeIndex -> nodePassedPaint
                else -> nodePendingPaint
            }
            val radius = if (i == activeIndex) 13f else 8f
            canvas.drawCircle(nx, cy, radius, paint)
            if (i == activeIndex) {
                canvas.drawCircle(nx, cy, radius + 4f, arrowOutlinePaint)
            }
        }
    }

    private fun drawDirectionGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        direction: NavigationDirection,
        isConfident: Boolean
    ) {
        canvas.save()
        canvas.translate(cx, cy)

        // Subtle translucent HUD reticle circle
        val hudCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(115, 0, 20, 38)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(0f, 0f, radius * 1.18f, hudCirclePaint)

        if (!isConfident) {
            arrowGlowPaint.color = Color.argb(120, 255, 140, 0)
            canvas.drawCircle(0f, 0f, radius * 0.95f, arrowGlowPaint)
            titlePaint.textSize = radius * 0.9f
            titlePaint.color = Color.rgb(255, 190, 60)
            canvas.drawText("?", -radius * 0.25f, radius * 0.32f, titlePaint)
            canvas.restore()
            return
        }

        if (direction == NavigationDirection.DESTINATION) {
            arrowGlowPaint.color = Color.argb(140, 40, 255, 120)
            arrowFillPaint.shader = LinearGradient(
                0f, -radius, 0f, radius,
                Color.rgb(0, 255, 140),
                Color.rgb(0, 180, 90),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(0f, 0f, radius * 0.85f, arrowGlowPaint)
            canvas.drawCircle(0f, 0f, radius * 0.80f, arrowFillPaint)
            canvas.drawCircle(0f, 0f, radius * 0.80f, arrowOutlinePaint)

            // Draw Checkmark inside destination badge
            arrowPath.reset()
            arrowPath.moveTo(-radius * 0.35f, 0f)
            arrowPath.lineTo(-radius * 0.08f, radius * 0.30f)
            arrowPath.lineTo(radius * 0.40f, -radius * 0.28f)
            val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = radius * 0.16f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            canvas.drawPath(arrowPath, checkPaint)
            arrowFillPaint.shader = null
            canvas.restore()
            return
        }

        // Rotate canvas according to directional angle for arrows
        val rotation = when (direction) {
            NavigationDirection.FORWARD -> 0f
            NavigationDirection.SLIGHT_LEFT -> -38f
            NavigationDirection.LEFT -> -90f
            NavigationDirection.SLIGHT_RIGHT -> 38f
            NavigationDirection.RIGHT -> 90f
            NavigationDirection.TURN_AROUND -> 180f
            NavigationDirection.STAIRS_UP -> 0f
            NavigationDirection.STAIRS_DOWN -> 180f
            NavigationDirection.DESTINATION -> 0f
        }
        canvas.rotate(rotation)

        // Glowing cyan/emerald gradient for smart-glasses visibility
        arrowFillPaint.shader = LinearGradient(
            0f, -radius, 0f, radius,
            Color.rgb(0, 255, 200),
            Color.rgb(0, 170, 255),
            Shader.TileMode.CLAMP
        )
        arrowGlowPaint.color = Color.argb(115, 0, 240, 255)

        // Construct bold 3D-style navigation arrow polygon pointing UP (0 deg)
        arrowPath.reset()
        arrowPath.moveTo(0f, -radius * 0.92f)               // Tip
        arrowPath.lineTo(radius * 0.72f, -radius * 0.10f)   // Right wing outer
        arrowPath.lineTo(radius * 0.30f, -radius * 0.10f)   // Right wing inner
        arrowPath.lineTo(radius * 0.30f, radius * 0.85f)    // Right stem bottom
        arrowPath.lineTo(0f, radius * 0.65f)                // Stem notch
        arrowPath.lineTo(-radius * 0.30f, radius * 0.85f)   // Left stem bottom
        arrowPath.lineTo(-radius * 0.30f, -radius * 0.10f)  // Left wing inner
        arrowPath.lineTo(-radius * 0.72f, -radius * 0.10f)  // Left wing outer
        arrowPath.close()

        canvas.drawPath(arrowPath, arrowGlowPaint)
        canvas.drawPath(arrowPath, arrowFillPaint)
        canvas.drawPath(arrowPath, arrowOutlinePaint)

        // If stairs up/down, draw a second chevron bar above tip
        if (direction == NavigationDirection.STAIRS_UP || direction == NavigationDirection.STAIRS_DOWN) {
            val chevronPath = Path().apply {
                moveTo(-radius * 0.55f, -radius * 0.70f)
                lineTo(0f, -radius * 1.12f)
                lineTo(radius * 0.55f, -radius * 0.70f)
            }
            canvas.drawPath(chevronPath, arrowOutlinePaint)
        }

        arrowFillPaint.shader = null
        canvas.restore()
    }
}
