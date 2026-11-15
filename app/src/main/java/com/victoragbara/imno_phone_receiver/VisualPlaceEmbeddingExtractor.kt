package com.victoragbara.imno_phone_receiver

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * On-device Visual Place Recognition (VPR) image embedding extractor and frame environment analyzer.
 *
 * Designed specifically for indoor corridor/building navigation without GPS or Wi-Fi positioning:
 * - Extracts compact, zero-centered, L2-normalized image embeddings from live video frames.
 * - Uses local illumination normalization + normalized chromaticity so lighting changes
 *   (bright glare, dim hallways, lights turned off/on) preserve high cosine similarity.
 * - Uses spatial attention weighting (emphasizing upper/mid architectural structures such as walls,
 *   doorframes, ceiling lights, and signs while down-weighting the lower-center pedestrian zone)
 *   to improve robustness against crowds and dynamic foreground occlusions.
 */
object VisualPlaceEmbeddingExtractor {

    const val CANONICAL_SIZE = 64
    private const val EPS = 1e-6f

    data class ExtractionOutput(
        val embedding: FloatArray,
        val metrics: FrameEnvironmentMetrics,
        val latencyMs: Double
    )

    /**
     * Extracts an L2-normalized embedding and frame environment metrics from an Android [Bitmap].
     */
    fun extract(
        bitmap: Bitmap,
        mode: EmbeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
        illuminationNormalization: Boolean = true,
        referenceEmbedding: FloatArray? = null
    ): ExtractionOutput {
        val startNs = System.nanoTime()
        val scaled = if (bitmap.width == CANONICAL_SIZE && bitmap.height == CANONICAL_SIZE) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, CANONICAL_SIZE, CANONICAL_SIZE, true)
        }
        val pixels = IntArray(CANONICAL_SIZE * CANONICAL_SIZE)
        scaled.getPixels(pixels, 0, CANONICAL_SIZE, 0, 0, CANONICAL_SIZE, CANONICAL_SIZE)
        if (scaled !== bitmap) {
            scaled.recycle()
        }
        return extractFromPixelsInternal(
            pixels = pixels,
            width = CANONICAL_SIZE,
            height = CANONICAL_SIZE,
            mode = mode,
            illuminationNormalization = illuminationNormalization,
            referenceEmbedding = referenceEmbedding,
            startNs = startNs
        )
    }

    /**
     * Extracts an L2-normalized embedding directly from an ARGB pixel buffer of any size.
     * Downsamples via area-box filtering to [CANONICAL_SIZE] x [CANONICAL_SIZE].
     */
    fun extractFromRgbPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        mode: EmbeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
        illuminationNormalization: Boolean = true,
        referenceEmbedding: FloatArray? = null
    ): ExtractionOutput {
        val startNs = System.nanoTime()
        val canonicalPixels = if (width == CANONICAL_SIZE && height == CANONICAL_SIZE) {
            pixels
        } else {
            resampleToCanonical(pixels, width, height)
        }
        return extractFromPixelsInternal(
            pixels = canonicalPixels,
            width = CANONICAL_SIZE,
            height = CANONICAL_SIZE,
            mode = mode,
            illuminationNormalization = illuminationNormalization,
            referenceEmbedding = referenceEmbedding,
            startNs = startNs
        )
    }

    private fun extractFromPixelsInternal(
        pixels: IntArray,
        width: Int,
        height: Int,
        mode: EmbeddingMode,
        illuminationNormalization: Boolean,
        referenceEmbedding: FloatArray?,
        startNs: Long
    ): ExtractionOutput {
        val totalPixels = width * height
        val lum = FloatArray(totalPixels)
        val normR = FloatArray(totalPixels)
        val normG = FloatArray(totalPixels)
        val oppRG = FloatArray(totalPixels)
        val oppYB = FloatArray(totalPixels)
        val sat = FloatArray(totalPixels)

        var sumLum = 0f
        var sumLumSq = 0f

        for (i in 0 until totalPixels) {
            val c = pixels[i]
            val r = ((c ushr 16) and 0xFF).toFloat()
            val g = ((c ushr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()

            val y = 0.299f * r + 0.587f * g + 0.114f * b
            lum[i] = y
            sumLum += y
            sumLumSq += y * y

            val rgbSum = r + g + b + 1f
            normR[i] = r / rgbSum
            normG[i] = g / rgbSum
            oppRG[i] = (r - g) / rgbSum
            oppYB[i] = (0.5f * (r + g) - b) / rgbSum

            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            sat[i] = if (maxC > 1f) (maxC - minC) / maxC else 0f
        }

        val meanBrightness = sumLum / totalPixels
        val variance = max(0f, (sumLumSq / totalPixels) - (meanBrightness * meanBrightness))
        val contrastStd = sqrt(variance)

        // Local block illumination normalization for structural invariance across lighting changes
        val workLum = if (illuminationNormalization) {
            normalizeLocalIllumination(lum, width, height)
        } else {
            FloatArray(totalPixels) { idx -> (lum[idx] - meanBrightness) / max(contrastStd, 12f) }
        }

        // Compute oriented gradients (Sobel 3x3)
        val gradMag = FloatArray(totalPixels)
        val gradBin = IntArray(totalPixels)
        var sumGrad = 0f

        for (y in 1 until height - 1) {
            val rowOffset = y * width
            for (x in 1 until width - 1) {
                val idx = rowOffset + x
                val gx = (
                    -workLum[idx - width - 1] + workLum[idx - width + 1]
                        - 2f * workLum[idx - 1] + 2f * workLum[idx + 1]
                        - workLum[idx + width - 1] + workLum[idx + width + 1]
                    )
                val gy = (
                    -workLum[idx - width - 1] - 2f * workLum[idx - width] - workLum[idx - width + 1]
                        + workLum[idx + width - 1] + 2f * workLum[idx + width] + workLum[idx + width + 1]
                    )
                val mag = sqrt(gx * gx + gy * gy)
                gradMag[idx] = mag
                sumGrad += mag

                // Unsigned orientation in [0, PI) mapped to 8 bins
                var angle = atan2(gy, gx)
                if (angle < 0f) angle += PI.toFloat()
                val bin = ((angle / PI.toFloat()) * 8f).toInt().coerceIn(0, 7)
                gradBin[idx] = bin
            }
        }

        val edgeSharpness = sumGrad / totalPixels

        val normalizedEmbedding = when (mode) {
            EmbeddingMode.HYBRID_SPATIAL_VPR -> buildHybridSpatialVprDescriptor(
                workLum = workLum,
                normR = normR,
                normG = normG,
                oppRG = oppRG,
                oppYB = oppYB,
                sat = sat,
                gradMag = gradMag,
                gradBin = gradBin,
                width = width,
                height = height
            )
            EmbeddingMode.ILLUMINATION_INVARIANT_HOG -> buildIlluminationInvariantHogDescriptor(
                workLum = workLum,
                gradMag = gradMag,
                gradBin = gradBin,
                width = width,
                height = height
            )
            EmbeddingMode.COMPACT_APPEARANCE -> buildCompactAppearanceDescriptor(
                workLum = workLum,
                normR = normR,
                normG = normG,
                sat = sat,
                width = width,
                height = height
            )
        }

        val occlusionRatio = if (referenceEmbedding != null && referenceEmbedding.size == normalizedEmbedding.size) {
            val sim = cosineSimilarity(normalizedEmbedding, referenceEmbedding)
            (1f - sim.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        } else {
            estimateLowerZoneAnomaly(gradMag, width, height)
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        return ExtractionOutput(
            embedding = normalizedEmbedding,
            metrics = FrameEnvironmentMetrics(
                meanBrightness = meanBrightness,
                contrastStd = contrastStd,
                edgeSharpness = edgeSharpness,
                estimatedOcclusionRatio = occlusionRatio
            ),
            latencyMs = elapsedMs
        )
    }

    /**
     * 288-D Hybrid Spatial VPR Embedding:
     * - 128 dims: 4x4 spatial grid x 8-bin HOG with crowd-resistant spatial weights (zero-centered & L2-weighted)
     * - 32 dims:  8x4 spatial structural luminance pool (captures landmark positions in hallway)
     * - 96 dims:  4x4 spatial grid x 6 illumination-invariant chromaticity & opponent color moments
     * - 32 dims:  4x8 2D DCT global structural layout coefficients
     */
    private fun buildHybridSpatialVprDescriptor(
        workLum: FloatArray,
        normR: FloatArray,
        normG: FloatArray,
        oppRG: FloatArray,
        oppYB: FloatArray,
        sat: FloatArray,
        gradMag: FloatArray,
        gradBin: IntArray,
        width: Int,
        height: Int
    ): FloatArray {
        val out = FloatArray(EmbeddingMode.HYBRID_SPATIAL_VPR.dimension)

        // Block 1: 4x4 fine grid x 8-bin HOG (128 dims, indices 0..127)
        val cellW4 = width / 4
        val cellH4 = height / 4
        var offset = 0
        for (cy in 0 until 4) {
            for (cx in 0 until 4) {
                val weight = spatialCrowdResistantWeight(cx, cy)
                val yStart = max(1, cy * cellH4)
                val yEnd = min(height - 1, (cy + 1) * cellH4)
                val xStart = max(1, cx * cellW4)
                val xEnd = min(width - 1, (cx + 1) * cellW4)
                for (y in yStart until yEnd) {
                    val row = y * width
                    for (x in xStart until xEnd) {
                        val idx = row + x
                        out[offset + gradBin[idx]] += gradMag[idx] * weight
                    }
                }
                offset += 8
            }
        }
        zeroCenterAndNormalizeBlock(out, 0, 128, weight = 0.48f)

        // Block 2: 8x4 spatial structural contrast grid (32 dims, indices 128..159)
        val cellW8 = width / 8
        for (cy in 0 until 4) {
            val rowWeight = if (cy <= 2) 1.2f else 0.5f
            for (cx in 0 until 8) {
                var sumL = 0f
                for (y in cy * cellH4 until (cy + 1) * cellH4) {
                    val row = y * width
                    for (x in cx * cellW8 until (cx + 1) * cellW8) {
                        sumL += workLum[row + x]
                    }
                }
                out[offset++] = (sumL / (cellW8 * cellH4)) * rowWeight
            }
        }
        zeroCenterAndNormalizeBlock(out, 128, 32, weight = 0.52f)

        // Block 3: 4x4 grid x 6 chromaticity & structural moments (96 dims, indices 160..255)
        for (cy in 0 until 4) {
            for (cx in 0 until 4) {
                val weight = spatialCrowdResistantWeight(cx, cy)
                val yStart = cy * cellH4
                val yEnd = (cy + 1) * cellH4
                val xStart = cx * cellW4
                val xEnd = (cx + 1) * cellW4
                val count = max(1, (yEnd - yStart) * (xEnd - xStart)).toFloat()

                var sumR = 0f
                var sumG = 0f
                var sumRG = 0f
                var sumYB = 0f
                var sumSat = 0f
                var sumAbsLum = 0f

                for (y in yStart until yEnd) {
                    val row = y * width
                    for (x in xStart until xEnd) {
                        val idx = row + x
                        sumR += normR[idx]
                        sumG += normG[idx]
                        sumRG += oppRG[idx]
                        sumYB += oppYB[idx]
                        sumSat += sat[idx]
                        sumAbsLum += abs(workLum[idx])
                    }
                }

                out[offset + 0] = ((sumR / count) - 0.333f) * 3.5f * weight
                out[offset + 1] = ((sumG / count) - 0.333f) * 3.5f * weight
                out[offset + 2] = (sumRG / count) * 3.5f * weight
                out[offset + 3] = (sumYB / count) * 3.5f * weight
                out[offset + 4] = (sumSat / count) * 1.6f * weight
                out[offset + 5] = (sumAbsLum / count) * 1.2f * weight
                offset += 6
            }
        }
        zeroCenterAndNormalizeBlock(out, 160, 96, weight = 0.55f)

        // Block 4: 32 dims: 4x8 low-frequency 2D DCT over an 8x8 pooled structural map (indices 256..287)
        val grid8 = FloatArray(64)
        val stepX = width / 8
        val stepY = height / 8
        for (gy in 0 until 8) {
            for (gx in 0 until 8) {
                var s = 0f
                for (y in gy * stepY until (gy + 1) * stepY) {
                    val row = y * width
                    for (x in gx * stepX until (gx + 1) * stepX) {
                        s += workLum[row + x]
                    }
                }
                grid8[gy * 8 + gx] = s / (stepX * stepY)
            }
        }

        for (u in 0 until 4) {
            for (v in 0 until 8) {
                if (u == 0 && v == 0) {
                    out[offset++] = 0f
                    continue
                }
                var coeff = 0f
                for (y in 0 until 8) {
                    val cosU = cos(((2 * y + 1) * u * PI) / 16.0).toFloat()
                    for (x in 0 until 8) {
                        val cosV = cos(((2 * x + 1) * v * PI) / 16.0).toFloat()
                        coeff += grid8[y * 8 + x] * cosU * cosV
                    }
                }
                out[offset++] = coeff
            }
        }
        zeroCenterAndNormalizeBlock(out, 256, 32, weight = 0.42f)

        return l2Normalize(out)
    }

    /**
     * 256-D Pure Illumination-Invariant Structural HOG Descriptor:
     * - 128 dims: 4x4 fine spatial HOG (8 bins)
     * - 64 dims:  8x8 cell gradient energy map
     * - 64 dims:  8x8 normalized structural contrast map
     */
    private fun buildIlluminationInvariantHogDescriptor(
        workLum: FloatArray,
        gradMag: FloatArray,
        gradBin: IntArray,
        width: Int,
        height: Int
    ): FloatArray {
        val out = FloatArray(EmbeddingMode.ILLUMINATION_INVARIANT_HOG.dimension)
        var offset = 0

        val cellW4 = width / 4
        val cellH4 = height / 4
        for (cy in 0 until 4) {
            for (cx in 0 until 4) {
                val weight = spatialCrowdResistantWeight(cx, cy)
                val yStart = max(1, cy * cellH4)
                val yEnd = min(height - 1, (cy + 1) * cellH4)
                val xStart = max(1, cx * cellW4)
                val xEnd = min(width - 1, (cx + 1) * cellW4)
                for (y in yStart until yEnd) {
                    val row = y * width
                    for (x in xStart until xEnd) {
                        val idx = row + x
                        out[offset + gradBin[idx]] += gradMag[idx] * weight
                    }
                }
                offset += 8
            }
        }
        zeroCenterAndNormalizeBlock(out, 0, 128, weight = 0.55f)

        val cellW8 = width / 8
        val cellH8 = height / 8
        for (cy in 0 until 8) {
            val w = if (cy <= 5) 1.15f else 0.5f
            for (cx in 0 until 8) {
                var sumMag = 0f
                var sumLum = 0f
                for (y in cy * cellH8 until (cy + 1) * cellH8) {
                    val row = y * width
                    for (x in cx * cellW8 until (cx + 1) * cellW8) {
                        val idx = row + x
                        sumMag += gradMag[idx]
                        sumLum += workLum[idx]
                    }
                }
                val area = (cellW8 * cellH8).toFloat()
                out[offset + cy * 8 + cx] = (sumMag / area) * w
                out[offset + 64 + cy * 8 + cx] = (sumLum / area) * w
            }
        }
        zeroCenterAndNormalizeBlock(out, 128, 64, weight = 0.45f)
        zeroCenterAndNormalizeBlock(out, 192, 64, weight = 0.65f)

        return l2Normalize(out)
    }

    /**
     * 192-D Compact Appearance Descriptor:
     * - 8x8 spatial cells x 3 channels (normalized luminance, R-chromaticity, G-chromaticity)
     */
    private fun buildCompactAppearanceDescriptor(
        workLum: FloatArray,
        normR: FloatArray,
        normG: FloatArray,
        sat: FloatArray,
        width: Int,
        height: Int
    ): FloatArray {
        val out = FloatArray(EmbeddingMode.COMPACT_APPEARANCE.dimension)
        val cellW8 = width / 8
        val cellH8 = height / 8
        for (cy in 0 until 8) {
            val w = if (cy <= 5) 1.15f else 0.55f
            for (cx in 0 until 8) {
                var sLum = 0f
                var sR = 0f
                var sG = 0f
                for (y in cy * cellH8 until (cy + 1) * cellH8) {
                    val row = y * width
                    for (x in cx * cellW8 until (cx + 1) * cellW8) {
                        val idx = row + x
                        sLum += workLum[idx]
                        sR += (normR[idx] - 0.333f) * (1f + sat[idx])
                        sG += (normG[idx] - 0.333f) * (1f + sat[idx])
                    }
                }
                val invArea = (1f / (cellW8 * cellH8).toFloat()) * w
                val cellIdx = cy * 8 + cx
                out[cellIdx] = sLum * invArea
                out[64 + cellIdx] = sR * invArea
                out[128 + cellIdx] = sG * invArea
            }
        }
        zeroCenterAndNormalizeBlock(out, 0, 64, weight = 0.55f)
        zeroCenterAndNormalizeBlock(out, 64, 64, weight = 0.50f)
        zeroCenterAndNormalizeBlock(out, 128, 64, weight = 0.50f)
        return l2Normalize(out)
    }

    /**
     * Subtracts the block mean and normalizes the sub-block to unit L2 norm scaled by [weight].
     * This eliminates non-negative DC bias in histograms and ensures balanced multi-modal fusion.
     */
    private fun zeroCenterAndNormalizeBlock(vec: FloatArray, start: Int, length: Int, weight: Float) {
        var sum = 0f
        for (i in start until start + length) {
            sum += vec[i]
        }
        val mean = sum / length.toFloat()
        var normSq = 0f
        for (i in start until start + length) {
            val centered = vec[i] - mean
            val rooted = sign(centered) * sqrt(abs(centered))
            vec[i] = rooted
            normSq += rooted * rooted
        }
        val invNorm = if (normSq > EPS) weight / sqrt(normSq) else 0f
        for (i in start until start + length) {
            vec[i] *= invNorm
        }
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        val out = FloatArray(vec.size)
        var normSq = 0f
        for (v in vec) {
            normSq += v * v
        }
        val invNorm = 1f / max(sqrt(normSq), EPS)
        for (i in vec.indices) {
            out[i] = vec[i] * invNorm
        }
        return out
    }

    /**
     * Emphasizes upper and lateral architectural structures (ceiling signs, upper walls, door headers)
     * while reducing weight on the bottom-center region where pedestrians typically occlude the view.
     */
    private fun spatialCrowdResistantWeight(cx: Int, cy: Int): Float {
        return when {
            cy <= 1 -> 1.35f // Upper half of corridor (signs, ceiling, upper walls/doors)
            cy == 2 && (cx == 0 || cx == 3) -> 1.20f // Mid-lateral walls
            cy == 3 && (cx == 1 || cx == 2) -> 0.25f // Lower-center pedestrian occlusion zone
            else -> 0.70f
        }
    }

    /**
     * Block-wise local illumination normalization (divides image into 4x4 blocks with bilinear
     * mean/std interpolation so harsh lighting gradients or dim bulbs are equalized).
     */
    private fun normalizeLocalIllumination(lum: FloatArray, width: Int, height: Int): FloatArray {
        val out = FloatArray(width * height)
        val grid = 4
        val blockW = width / grid
        val blockH = height / grid
        val means = FloatArray(grid * grid)
        val stds = FloatArray(grid * grid)

        for (by in 0 until grid) {
            for (bx in 0 until grid) {
                var sum = 0f
                var sumSq = 0f
                val count = (blockW * blockH).toFloat()
                for (y in by * blockH until (by + 1) * blockH) {
                    val row = y * width
                    for (x in bx * blockW until (bx + 1) * blockW) {
                        val v = lum[row + x]
                        sum += v
                        sumSq += v * v
                    }
                }
                val m = sum / count
                val s = sqrt(max(0f, (sumSq / count) - m * m))
                means[by * grid + bx] = m
                stds[by * grid + bx] = max(s, 8f)
            }
        }

        for (y in 0 until height) {
            val gy = ((y + 0.5f) / blockH) - 0.5f
            val by0 = gy.toInt().coerceIn(0, grid - 1)
            val by1 = (by0 + 1).coerceIn(0, grid - 1)
            val wy = (gy - by0).coerceIn(0f, 1f)
            val row = y * width

            for (x in 0 until width) {
                val gx = ((x + 0.5f) / blockW) - 0.5f
                val bx0 = gx.toInt().coerceIn(0, grid - 1)
                val bx1 = (bx0 + 1).coerceIn(0, grid - 1)
                val wx = (gx - bx0).coerceIn(0f, 1f)

                val m00 = means[by0 * grid + bx0]
                val m01 = means[by0 * grid + bx1]
                val m10 = means[by1 * grid + bx0]
                val m11 = means[by1 * grid + bx1]
                val localMean = (1f - wy) * ((1f - wx) * m00 + wx * m01) +
                    wy * ((1f - wx) * m10 + wx * m11)

                val s00 = stds[by0 * grid + bx0]
                val s01 = stds[by0 * grid + bx1]
                val s10 = stds[by1 * grid + bx0]
                val s11 = stds[by1 * grid + bx1]
                val localStd = (1f - wy) * ((1f - wx) * s00 + wx * s01) +
                    wy * ((1f - wx) * s10 + wx * s11)

                out[row + x] = (lum[row + x] - localMean) / max(localStd, 8f)
            }
        }
        return out
    }

    /**
     * Precomputed spatially-debiased descriptor representation for zero-allocation shifted matching
     * and turn estimation in [VisualPlaceLocalizer].
     */
    class PreparedEmbedding(val raw: FloatArray) {
        val len: Int = raw.size
        val hogDebiased: FloatArray
        val colDebiased: FloatArray
        val lumDebiased: FloatArray
        val normHog: Float
        val normLum: Float
        val normCol: Float

        init {
            when {
                len >= 288 -> {
                    hogDebiased = debiasChannelsAcrossCells(raw, start = 0, cells = 16, channels = 8)
                    lumDebiased = FloatArray(32) { i -> raw[128 + i] }
                    colDebiased = debiasChannelsAcrossCells(raw, start = 160, cells = 16, channels = 6)
                }
                len >= 256 -> {
                    hogDebiased = debiasChannelsAcrossCells(raw, start = 0, cells = 16, channels = 8)
                    val lumCombined = FloatArray(128)
                    val gDeb = debiasChannelsAcrossCells(raw, start = 128, cells = 64, channels = 1)
                    val lDeb = debiasChannelsAcrossCells(raw, start = 192, cells = 64, channels = 1)
                    gDeb.copyInto(lumCombined, 0)
                    lDeb.copyInto(lumCombined, 64)
                    lumDebiased = lumCombined
                    colDebiased = FloatArray(0)
                }
                len >= 192 -> {
                    hogDebiased = FloatArray(0)
                    lumDebiased = debiasChannelsAcrossCells(raw, start = 0, cells = 64, channels = 1)
                    val cCombined = FloatArray(128)
                    debiasChannelsAcrossCells(raw, start = 64, cells = 64, channels = 1).copyInto(cCombined, 0)
                    debiasChannelsAcrossCells(raw, start = 128, cells = 64, channels = 1).copyInto(cCombined, 64)
                    colDebiased = cCombined
                }
                else -> {
                    hogDebiased = FloatArray(0)
                    lumDebiased = raw
                    colDebiased = FloatArray(0)
                }
            }
            normHog = l2Norm(hogDebiased)
            normLum = l2Norm(lumDebiased)
            normCol = l2Norm(colDebiased)
        }
    }

    fun prepareEmbedding(embedding: FloatArray): PreparedEmbedding = PreparedEmbedding(embedding)

    private fun debiasChannelsAcrossCells(
        vec: FloatArray,
        start: Int,
        cells: Int,
        channels: Int
    ): FloatArray {
        val out = FloatArray(cells * channels)
        val invCells = 1f / cells.toFloat()
        for (ch in 0 until channels) {
            var sum = 0f
            for (c in 0 until cells) {
                sum += vec[start + c * channels + ch]
            }
            val mean = sum * invCells
            for (c in 0 until cells) {
                val idx = c * channels + ch
                out[idx] = vec[start + idx] - mean
            }
        }
        return out
    }

    private fun l2Norm(vec: FloatArray): Float {
        var sq = 0f
        for (v in vec) sq += v * v
        return sqrt(sq)
    }

    /**
     * Computes raw cell-locked dot-product cosine similarity in [-1, 1] without shift search.
     */
    fun rawDirectCosineSimilarity(a: FloatArray, b: FloatArray): Float {
        val len = min(a.size, b.size)
        if (len == 0) return 0f
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in 0 until len) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA * normB)
        return if (denom > EPS) (dot / denom).coerceIn(-1f, 1f) else 0f
    }

    /**
     * Computes viewpoint-tolerant visual place similarity on a calibrated [0.0, 1.0] (0%–100%) scale.
     *
     * Tolerates natural head pan/yaw (±25% horizontal FOV) and pitch/tilt (±15% vertical FOV)
     * using spatially-debiased multi-shift correlation (without indoor uniform color bias), so the
     * same place scores 60%–100% across realistic head movement while distinct rooms stay < 60%.
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (rawDirectCosineSimilarity(a, b) >= 0.995f) return 1.0f
        return cosineSimilarity(PreparedEmbedding(a), PreparedEmbedding(b))
    }

    /**
     * Fast overload using precomputed [PreparedEmbedding] descriptors for real-time navigation.
     */
    fun cosineSimilarity(a: PreparedEmbedding, b: PreparedEmbedding): Float {
        val minLen = min(a.len, b.len)
        if (minLen == 0) return 0f
        if (minLen < 192) {
            val raw = rawDirectCosineSimilarity(a.raw, b.raw)
            return if (raw <= 0f) 0f else raw.pow(0.67f).coerceIn(0f, 1f)
        }
        if (rawDirectCosineSimilarity(a.raw, b.raw) >= 0.995f) return 1.0f

        var bestRaw = spatialDebiasedShiftedSimilarity(a, b, 0f, 0f)
        var bestDx = 0
        var bestDy = 0
        for (dy8 in -1..1) {
            for (dx8 in -2..2) {
                if (dx8 == 0 && dy8 == 0) continue
                val sim = spatialDebiasedShiftedSimilarity(a, b, dx8.toFloat(), dy8.toFloat())
                if (sim > bestRaw) {
                    bestRaw = sim
                    bestDx = dx8
                    bestDy = dy8
                }
            }
        }
        // Sub-eighth horizontal refinement (±0.5 eighth = ±4px) to remove dead-zone between cells
        for (delta in floatArrayOf(-0.5f, 0.5f)) {
            val candDx = bestDx + delta
            if (candDx in -2.5f..2.5f) {
                val sim = spatialDebiasedShiftedSimilarity(a, b, candDx, bestDy.toFloat())
                if (sim > bestRaw) {
                    bestRaw = sim
                }
            }
        }
        if (bestRaw <= 0f) return 0f
        return bestRaw.pow(0.67f).coerceIn(0f, 1.0f)
    }

    /**
     * Backward-compatible integer shift overload delegating to fractional spatial correlation.
     */
    fun spatialDebiasedShiftedSimilarity(
        a: PreparedEmbedding,
        b: PreparedEmbedding,
        dx8: Int,
        dy8: Int
    ): Float = spatialDebiasedShiftedSimilarity(a, b, dx8.toFloat(), dy8.toFloat(), 1.0f)

    /**
     * Computes overlap-normalized, spatially-debiased correlation between [a] and [b] when [a]
     * is shifted by ([dx8] eighths horizontally, [dy8] eighths vertically) and optionally zoomed
     * around center by [scaleA] relative to [b], with bilinear interpolation on both 8x4 and 4x4
     * spatial grids and a gentle shift-distance prior.
     */
    fun spatialDebiasedShiftedSimilarity(
        a: PreparedEmbedding,
        b: PreparedEmbedding,
        dx8: Float,
        dy8: Float,
        scaleA: Float = 1.0f
    ): Float {
        val len = min(a.len, b.len)
        if (len == 0) return 0f
        val isZoomed = abs(scaleA - 1.0f) > 1e-3f
        val shiftPenalty = if (isZoomed) {
            1.0f
        } else {
            (1.0f - 0.030f * abs(dx8) - 0.035f * abs(dy8)).coerceAtLeast(0.75f)
        }

        if (len >= 288) {
            val invS = if (isZoomed) 1.0f / scaleA.coerceIn(0.5f, 2.5f) else 1.0f
            var dotH = 0f
            var normAH = 0f
            var normBH = 0f
            var dotL = 0f
            var normAL = 0f
            var normBL = 0f
            var dotC = 0f
            var normAC = 0f
            var normBC = 0f

            for (cyB in 0 until 4) {
                val fyA = if (isZoomed) {
                    1.5f + (cyB - 1.5f) * invS + dy8 * 0.5f
                } else {
                    cyB + dy8 * 0.5f
                }
                val y0 = floor(fyA.toDouble()).toInt()
                val wy = fyA - y0
                val y1 = y0 + (if (wy > 1e-4f) 1 else 0)
                if (y0 !in 0..3 || y1 !in 0..3) continue

                for (cxB in 0 until 8) {
                    val fx8A = if (isZoomed) {
                        3.5f + (cxB - 3.5f) * invS + dx8
                    } else {
                        cxB + dx8
                    }
                    val x80 = floor(fx8A.toDouble()).toInt()
                    val wx8 = fx8A - x80
                    val x81 = x80 + (if (wx8 > 1e-4f) 1 else 0)
                    if (x80 !in 0..7 || x81 !in 0..7) continue
                    val w00 = (1f - wy) * (1f - wx8)
                    val w01 = (1f - wy) * wx8
                    val w10 = wy * (1f - wx8)
                    val w11 = wy * wx8
                    val va = w00 * a.lumDebiased[y0 * 8 + x80] +
                        w01 * a.lumDebiased[y0 * 8 + x81] +
                        w10 * a.lumDebiased[y1 * 8 + x80] +
                        w11 * a.lumDebiased[y1 * 8 + x81]
                    val vb = b.lumDebiased[cyB * 8 + cxB]
                    dotL += va * vb
                    normAL += va * va
                    normBL += vb * vb
                }

                for (cxB in 0 until 4) {
                    val fxA = if (isZoomed) {
                        1.5f + (cxB - 1.5f) * invS + dx8 * 0.5f
                    } else {
                        cxB + dx8 * 0.5f
                    }
                    val x0 = floor(fxA.toDouble()).toInt()
                    val wx = fxA - x0
                    val x1 = x0 + (if (wx > 1e-4f) 1 else 0)
                    if (x0 !in 0..3 || x1 !in 0..3) continue

                    val w00 = (1f - wy) * (1f - wx)
                    val w01 = (1f - wy) * wx
                    val w10 = wy * (1f - wx)
                    val w11 = wy * wx
                    val i00 = y0 * 4 + x0
                    val i01 = y0 * 4 + x1
                    val i10 = y1 * 4 + x0
                    val i11 = y1 * 4 + x1
                    val ib = cyB * 4 + cxB

                    val h00 = i00 * 8
                    val h01 = i01 * 8
                    val h10 = i10 * 8
                    val h11 = i11 * 8
                    val hb = ib * 8
                    for (k in 0 until 8) {
                        val va = w00 * a.hogDebiased[h00 + k] +
                            w01 * a.hogDebiased[h01 + k] +
                            w10 * a.hogDebiased[h10 + k] +
                            w11 * a.hogDebiased[h11 + k]
                        val vb = b.hogDebiased[hb + k]
                        dotH += va * vb
                        normAH += va * va
                        normBH += vb * vb
                    }

                    val c00 = i00 * 6
                    val c01 = i01 * 6
                    val c10 = i10 * 6
                    val c11 = i11 * 6
                    val cb = ib * 6
                    for (k in 0 until 6) {
                        val va = w00 * a.colDebiased[c00 + k] +
                            w01 * a.colDebiased[c01 + k] +
                            w10 * a.colDebiased[c10 + k] +
                            w11 * a.colDebiased[c11 + k]
                        val vb = b.colDebiased[cb + k]
                        dotC += va * vb
                        normAC += va * va
                        normBC += vb * vb
                    }
                }
            }

            val sH = if (normAH * normBH > EPS) dotH / sqrt(normAH * normBH) else 0f
            val sL = if (normAL * normBL > EPS) dotL / sqrt(normAL * normBL) else 0f
            val sC = if (normAC * normBC > EPS) dotC / sqrt(normAC * normBC) else 0f
            return ((0.44f * sH + 0.34f * sL + 0.22f * sC) * shiftPenalty).coerceIn(-1f, 1f)
        } else if (len >= 256) {
            val dx8i = dx8.toInt()
            val dy8i = dy8.toInt()
            var dotH = 0f
            var normAH = 0f
            var normBH = 0f
            var dotL = 0f
            var normAL = 0f
            var normBL = 0f
            for (cyB in 0 until 8) {
                val cyA = cyB + dy8i
                if (cyA !in 0..7) continue
                for (cxB in 0 until 8) {
                    val cxA = cxB + dx8i
                    if (cxA !in 0..7) continue
                    val idxA = cyA * 8 + cxA
                    val idxB = cyB * 8 + cxB
                    val va1 = a.lumDebiased[idxA]
                    val vb1 = b.lumDebiased[idxB]
                    val va2 = a.lumDebiased[64 + idxA]
                    val vb2 = b.lumDebiased[64 + idxB]
                    dotL += va1 * vb1 + va2 * vb2
                    normAL += va1 * va1 + va2 * va2
                    normBL += vb1 * vb1 + vb2 * vb2
                }
            }
            for (cyB in 0 until 4) {
                val fyA = cyB + dy8 * 0.5f
                val y0 = floor(fyA.toDouble()).toInt()
                val wy = fyA - y0
                val y1 = y0 + (if (wy > 1e-4f) 1 else 0)
                if (y0 !in 0..3 || y1 !in 0..3) continue
                for (cxB in 0 until 4) {
                    val fxA = cxB + dx8 * 0.5f
                    val x0 = floor(fxA.toDouble()).toInt()
                    val wx = fxA - x0
                    val x1 = x0 + (if (wx > 1e-4f) 1 else 0)
                    if (x0 !in 0..3 || x1 !in 0..3) continue
                    val w00 = (1f - wy) * (1f - wx)
                    val w01 = (1f - wy) * wx
                    val w10 = wy * (1f - wx)
                    val w11 = wy * wx
                    val h00 = (y0 * 4 + x0) * 8
                    val h01 = (y0 * 4 + x1) * 8
                    val h10 = (y1 * 4 + x0) * 8
                    val h11 = (y1 * 4 + x1) * 8
                    val hb = (cyB * 4 + cxB) * 8
                    for (k in 0 until 8) {
                        val va = w00 * a.hogDebiased[h00 + k] +
                            w01 * a.hogDebiased[h01 + k] +
                            w10 * a.hogDebiased[h10 + k] +
                            w11 * a.hogDebiased[h11 + k]
                        val vb = b.hogDebiased[hb + k]
                        dotH += va * vb
                        normAH += va * va
                        normBH += vb * vb
                    }
                }
            }
            val sH = if (normAH * normBH > EPS) dotH / sqrt(normAH * normBH) else 0f
            val sL = if (normAL * normBL > EPS) dotL / sqrt(normAL * normBL) else 0f
            return ((0.48f * sH + 0.52f * sL) * shiftPenalty).coerceIn(-1f, 1f)
        } else if (len >= 192) {
            val dx8i = dx8.toInt()
            val dy8i = dy8.toInt()
            var dotL = 0f
            var normAL = 0f
            var normBL = 0f
            var dotC = 0f
            var normAC = 0f
            var normBC = 0f
            for (cyB in 0 until 8) {
                val cyA = cyB + dy8i
                if (cyA !in 0..7) continue
                for (cxB in 0 until 8) {
                    val cxA = cxB + dx8i
                    if (cxA !in 0..7) continue
                    val idxA = cyA * 8 + cxA
                    val idxB = cyB * 8 + cxB
                    val vaL = a.lumDebiased[idxA]
                    val vbL = b.lumDebiased[idxB]
                    dotL += vaL * vbL
                    normAL += vaL * vaL
                    normBL += vbL * vbL

                    val va1 = a.colDebiased[idxA]
                    val vb1 = b.colDebiased[idxB]
                    val va2 = a.colDebiased[64 + idxA]
                    val vb2 = b.colDebiased[64 + idxB]
                    dotC += va1 * vb1 + va2 * vb2
                    normAC += va1 * va1 + va2 * va2
                    normBC += vb1 * vb1 + vb2 * vb2
                }
            }
            val sL = if (normAL * normBL > EPS) dotL / sqrt(normAL * normBL) else 0f
            val sC = if (normAC * normBC > EPS) dotC / sqrt(normAC * normBC) else 0f
            return ((0.55f * sL + 0.45f * sC) * shiftPenalty).coerceIn(-1f, 1f)
        }
        return rawDirectCosineSimilarity(a.raw, b.raw)
    }

    /**
     * Checks whether the zoomed center crop of query [a] (around [scale]x magnification) matches
     * target waypoint [b] better than full-frame 1:1 alignment, indicating the user is still
     * several steps farther back down a corridor relative to [b].
     */
    fun zoomedCenterSimilarity(
        a: PreparedEmbedding,
        b: PreparedEmbedding,
        scale: Float = 1.38f
    ): Float {
        if (min(a.len, b.len) < 288) return 0f
        var best = -1f
        for (dx8 in -1..1) {
            val sim = spatialDebiasedShiftedSimilarity(a, b, dx8.toFloat(), 0f, scale)
            if (sim > best) {
                best = sim
            }
        }
        return best
    }

    /**
     * Estimates the horizontal visual turn offset in [-1.0, +1.0] required to rotate the camera
     * from [fromEmb] (current live frame or waypoint W_i) toward [toEmb] (target waypoint W_{i+k}).
     *
     * Sign convention:
     * - Positive (> 0): The target scene in [toEmb] lies to the RIGHT of [fromEmb]'s center
     *   (user should turn RIGHT / SLIGHT_RIGHT).
     * - Negative (< 0): The target scene in [toEmb] lies to the LEFT of [fromEmb]'s center
     *   (user should turn LEFT / SLIGHT_LEFT).
     * - Near zero (~0): [fromEmb] is aligned straight toward [toEmb] (GO STRAIGHT / FORWARD).
     */
    fun estimateHorizontalTurnOffset(fromEmb: FloatArray, toEmb: FloatArray): Float {
        if (min(fromEmb.size, toEmb.size) < 192) return 0f
        return estimateHorizontalTurnOffset(PreparedEmbedding(fromEmb), PreparedEmbedding(toEmb))
    }

    fun estimateHorizontalTurnOffset(fromEmb: PreparedEmbedding, toEmb: PreparedEmbedding): Float {
        if (min(fromEmb.len, toEmb.len) < 192) return 0f

        // Compute 7-point horizontal correlation curve for dx8 in -3..+3 (steps of 12.5% FOV width)
        val corr = FloatArray(7)
        var bestIdx = 3 // dx8 = 0
        var bestVal = -2f

        for (dx8 in -3..3) {
            var maxForDx = -2f
            for (dy8 in -1..1) {
                val dyWeight = if (dy8 == 0) 1.0f else 0.96f
                val c = spatialDebiasedShiftedSimilarity(fromEmb, toEmb, dx8, dy8) * dyWeight
                if (c > maxForDx) {
                    maxForDx = c
                }
            }
            val arrIdx = dx8 + 3
            corr[arrIdx] = maxForDx
            if (maxForDx > bestVal) {
                bestVal = maxForDx
                bestIdx = arrIdx
            }
        }

        // Require meaningful visual overlap between frames to infer turn direction
        if (bestVal < 0.25f) return 0f

        val c0 = corr[3]
        val cLeft = max(corr[2], max(corr[1], 0.94f * corr[0]))   // dx8 = -1, -2, -3
        val cRight = max(corr[4], max(corr[5], 0.94f * corr[6]))  // dx8 = +1, +2, +3
        val bestDx8 = bestIdx - 3

        if (bestDx8 == 0 && c0 >= max(cLeft, cRight) + 0.02f) {
            return 0f
        }

        val shiftGain = bestVal - c0
        val lrDiff = cRight - cLeft
        if (shiftGain < 0.045f || abs(lrDiff) < 0.075f) {
            // Centered or symmetric corridor flow -> Go Straight
            return 0f
        }

        // Parabolic sub-step peak interpolation around bestIdx
        var subDelta = 0f
        if (bestIdx in 1..5) {
            val yMinus = corr[bestIdx - 1]
            val y0 = corr[bestIdx]
            val yPlus = corr[bestIdx + 1]
            val denom = yMinus - 2f * y0 + yPlus
            if (abs(denom) > 1e-4f) {
                subDelta = (0.5f * (yMinus - yPlus) / denom).coerceIn(-0.5f, 0.5f)
            }
        }

        val continuousDx8 = bestDx8.toFloat() + subDelta
        val decisive = ((shiftGain - 0.03f) / 0.14f).coerceIn(0f, 1f) *
            (abs(lrDiff) / 0.16f).coerceIn(0f, 1f)
        val confScale = sqrt(max(0f, decisive)).coerceIn(0.35f, 1.0f)
        return ((continuousDx8 / 2.3f) * confScale).coerceIn(-1.0f, 1.0f)
    }

    /**
     * Maps a normalized horizontal turn offset in [-1.0, +1.0] to a [NavigationDirection].
     */
    fun inferDirectionFromOffset(offset: Float): NavigationDirection {
        return when {
            offset >= 0.44f -> NavigationDirection.RIGHT
            offset >= 0.26f -> NavigationDirection.SLIGHT_RIGHT
            offset <= -0.44f -> NavigationDirection.LEFT
            offset <= -0.26f -> NavigationDirection.SLIGHT_LEFT
            else -> NavigationDirection.FORWARD
        }
    }

    /**
     * Maps a normalized horizontal turn offset in [-1.0, +1.0] to a [NavigationDirection]
     * using Schmitt-trigger hysteresis relative to [prevDirection] to stop arrow flickering.
     */
    fun inferDirectionWithHysteresis(
        offset: Float,
        prevDirection: NavigationDirection?
    ): NavigationDirection {
        val isRight = offset >= 0f
        val mag = abs(offset)
        val hardDir = if (isRight) NavigationDirection.RIGHT else NavigationDirection.LEFT
        val slightDir = if (isRight) NavigationDirection.SLIGHT_RIGHT else NavigationDirection.SLIGHT_LEFT
        val sameHard = prevDirection == hardDir
        val sameAny = sameHard || prevDirection == slightDir
        return when {
            mag >= 0.46f || (sameHard && mag >= 0.32f) -> hardDir
            mag >= 0.28f || (sameAny && mag >= 0.18f) -> slightDir
            else -> NavigationDirection.FORWARD
        }
    }

    /**
     * Computes the immediate 1-step visual turn offset at waypoint [index] (W_i -> W_{i+1}),
     * preventing premature corner leakage from W_{i+2} on long straight hallways.
     */
    fun estimateImmediateTurnOffsetAt(
        waypoints: List<RouteWaypoint>,
        index: Int,
        preparedWaypoints: List<PreparedEmbedding>? = null
    ): Float {
        if (index !in 0 until (waypoints.size - 1)) return 0f
        val emb0 = preparedWaypoints?.get(index) ?: PreparedEmbedding(waypoints[index].embedding)
        val emb1 = preparedWaypoints?.get(index + 1) ?: PreparedEmbedding(waypoints[index + 1].embedding)
        return estimateHorizontalTurnOffset(emb0, emb1)
    }

    /**
     * Computes the multi-step visual path turn offset at waypoint [index] along [waypoints]
     * by looking ahead 1..2 steps (W_i -> W_{i+1}, W_{i+2}).
     */
    fun estimatePathTurnOffsetAt(
        waypoints: List<RouteWaypoint>,
        index: Int,
        preparedWaypoints: List<PreparedEmbedding>? = null
    ): Float {
        val n = waypoints.size
        if (index !in 0 until (n - 1)) return 0f
        val emb0 = preparedWaypoints?.get(index) ?: PreparedEmbedding(waypoints[index].embedding)
        val emb1 = preparedWaypoints?.get(index + 1) ?: PreparedEmbedding(waypoints[index + 1].embedding)
        val d01 = estimateHorizontalTurnOffset(emb0, emb1)

        if (index + 2 >= n) {
            return d01
        }
        val emb2 = preparedWaypoints?.get(index + 2) ?: PreparedEmbedding(waypoints[index + 2].embedding)
        val d02 = estimateHorizontalTurnOffset(emb0, emb2)
        val d12 = estimateHorizontalTurnOffset(emb1, emb2)

        return (0.50f * d01 + 0.32f * d02 + 0.18f * d12).coerceIn(-1.0f, 1.0f)
    }

    /**
     * Detects whether waypoint [index] is part of a "latched button" run (>= 4 consecutive
     * waypoints stamped with the exact same LEFT/RIGHT turn label during auto-recording).
     */
    fun isLatchedTurnRun(waypoints: List<RouteWaypoint>, index: Int): Boolean {
        if (index !in waypoints.indices) return false
        val dir = waypoints[index].direction
        if (dir != NavigationDirection.LEFT &&
            dir != NavigationDirection.SLIGHT_LEFT &&
            dir != NavigationDirection.RIGHT &&
            dir != NavigationDirection.SLIGHT_RIGHT
        ) {
            return false
        }
        var start = index
        while (start > 0 && waypoints[start - 1].direction == dir) {
            start--
        }
        var end = index
        while (end + 1 < waypoints.size && waypoints[end + 1].direction == dir) {
            end++
        }
        val runLength = end - start + 1
        return runLength >= 4
    }

    /**
     * Repairs routes where a turn direction button (Left/Right) was accidentally left latched
     * across many auto-recorded waypoints, replacing latched runs with directions inferred
     * directly from the visual trajectory of the acquired keyframes.
     */
    fun sanitizeLatchedRouteDirections(
        waypoints: MutableList<RouteWaypoint>,
        routeId: String
    ): Boolean {
        if (routeId == RouteRepository.DEMO_ROUTE_ID || waypoints.size < 4) return false
        val n = waypoints.size
        val latchedFlags = BooleanArray(n) { idx -> isLatchedTurnRun(waypoints, idx) }
        if (!latchedFlags.any { it }) return false

        var modified = false
        for (i in 0 until n) {
            if (!latchedFlags[i]) continue
            val inferred = if (i == n - 1) {
                NavigationDirection.DESTINATION
            } else {
                val pathOffset = estimatePathTurnOffsetAt(waypoints, i)
                inferDirectionFromOffset(pathOffset)
            }
            if (waypoints[i].direction != inferred) {
                waypoints[i] = waypoints[i].copy(
                    direction = inferred,
                    label = "WP ${i + 1}: ${inferred.shortLabel}"
                )
                modified = true
            }
        }
        return modified
    }

    private fun estimateLowerZoneAnomaly(gradMag: FloatArray, width: Int, height: Int): Float {
        var upperGrad = 0f
        var lowerCenterGrad = 0f
        var upperCount = 0
        var lowerCount = 0

        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                if (y < height / 2) {
                    upperGrad += gradMag[row + x]
                    upperCount++
                } else if (x in (width / 4)..(3 * width / 4)) {
                    lowerCenterGrad += gradMag[row + x]
                    lowerCount++
                }
            }
        }
        val meanUpper = if (upperCount > 0) upperGrad / upperCount else 1f
        val meanLower = if (lowerCount > 0) lowerCenterGrad / lowerCount else 0f
        val ratio = abs(meanLower - meanUpper) / max(meanUpper + meanLower, 0.1f)
        return ratio.coerceIn(0f, 1f)
    }

    private fun resampleToCanonical(pixels: IntArray, width: Int, height: Int): IntArray {
        val out = IntArray(CANONICAL_SIZE * CANONICAL_SIZE)
        for (ty in 0 until CANONICAL_SIZE) {
            val sy = (ty * height) / CANONICAL_SIZE
            val rowOffset = sy * width
            val outRow = ty * CANONICAL_SIZE
            for (tx in 0 until CANONICAL_SIZE) {
                val sx = (tx * width) / CANONICAL_SIZE
                out[outRow + tx] = pixels[rowOffset + sx]
            }
        }
        return out
    }

    /**
     * Applies controlled lighting, crowd occlusion, and stream quality perturbations to an ARGB image
     * for evaluating how localization accuracy changes across environmental conditions.
     */
    fun applyEnvironmentalPerturbations(
        sourcePixels: IntArray,
        width: Int,
        height: Int,
        lighting: LightingCondition,
        crowd: CrowdCondition,
        streamQuality: StreamQualityCondition,
        seed: Int = 42
    ): IntArray {
        var working = sourcePixels.copyOf()

        // 1. Lighting condition perturbation
        if (lighting != LightingCondition.NORMAL) {
            for (i in working.indices) {
                val c = working[i]
                var r = ((c ushr 16) and 0xFF).toFloat()
                var g = ((c ushr 8) and 0xFF).toFloat()
                var b = (c and 0xFF).toFloat()
                val x = i % width
                val y = i / width

                when (lighting) {
                    LightingCondition.DIM_LOW_LIGHT -> {
                        r = r * 0.38f + 4f
                        g = g * 0.36f + 4f
                        b = b * 0.42f + 6f
                    }
                    LightingCondition.BRIGHT_GLARE -> {
                        val glare = if (y < height / 2) 55f else 28f
                        r = r * 1.35f + glare
                        g = g * 1.35f + glare
                        b = b * 1.30f + glare
                    }
                    LightingCondition.CHANGED_LIGHTING -> {
                        val sideGrad = 0.65f + 0.70f * (x.toFloat() / max(1, width).toFloat())
                        r = r * sideGrad * 0.85f
                        g = g * sideGrad * 1.02f
                        b = b * sideGrad * 1.22f + 14f
                    }
                    LightingCondition.NORMAL -> Unit
                }

                val ri = r.toInt().coerceIn(0, 255)
                val gi = g.toInt().coerceIn(0, 255)
                val bi = b.toInt().coerceIn(0, 255)
                working[i] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }

        // 2. Crowd / pedestrian foreground occlusion perturbation
        val personCount = when (crowd) {
            CrowdCondition.EMPTY -> 0
            CrowdCondition.LOW -> 1
            CrowdCondition.MEDIUM -> 2
            CrowdCondition.HEAVY -> 3
        }
        if (personCount > 0) {
            for (p in 0 until personCount) {
                val hash = (seed * 31 + p * 97) and 0x7FFFFFFF
                val centerX = (width * (25 + (hash % 50))) / 100
                val bodyW = max(4, width / 6)
                val bodyH = max(8, (height * (28 + (hash % 12))) / 100)
                val topY = (height - bodyH).coerceAtLeast(height / 2)
                val headRadius = max(2, bodyW / 3)
                val headY = (topY - headRadius).coerceAtLeast(height / 2 - 4)

                val shirtR = 40 + ((hash ushr 3) % 140)
                val shirtG = 45 + ((hash ushr 7) % 130)
                val shirtB = 50 + ((hash ushr 11) % 140)
                val bodyColor = (0xFF shl 24) or (shirtR shl 16) or (shirtG shl 8) or shirtB
                val headColor = (0xFF shl 24) or (190 shl 16) or (155 shl 8) or 130

                // Draw torso silhouette in lower pedestrian corridor zone
                for (y in topY until height) {
                    val row = y * width
                    for (x in (centerX - bodyW / 2).coerceAtLeast(0) until (centerX + bodyW / 2).coerceAtMost(width)) {
                        working[row + x] = bodyColor
                    }
                }
                // Draw head silhouette
                for (y in (headY - headRadius).coerceAtLeast(0) until (headY + headRadius).coerceAtMost(height)) {
                    val row = y * width
                    for (x in (centerX - headRadius).coerceAtLeast(0) until (centerX + headRadius).coerceAtMost(width)) {
                        working[row + x] = headColor
                    }
                }
            }
        }

        // 3. Stream quality degradation (blocky downsampling + quantization simulating low bitrate/packet loss)
        val blockSize = when (streamQuality) {
            StreamQualityCondition.HIGH -> 1
            StreamQualityCondition.MEDIUM -> 2
            StreamQualityCondition.LOW_DEGRADED -> 4
        }
        if (blockSize > 1) {
            val degraded = IntArray(working.size)
            val quantStep = if (streamQuality == StreamQualityCondition.LOW_DEGRADED) 24 else 12
            var by = 0
            while (by < height) {
                var bx = 0
                while (bx < width) {
                    var sumR = 0
                    var sumG = 0
                    var sumB = 0
                    var cnt = 0
                    val yEnd = min(height, by + blockSize)
                    val xEnd = min(width, bx + blockSize)
                    for (y in by until yEnd) {
                        val row = y * width
                        for (x in bx until xEnd) {
                            val c = working[row + x]
                            sumR += (c ushr 16) and 0xFF
                            sumG += (c ushr 8) and 0xFF
                            sumB += c and 0xFF
                            cnt++
                        }
                    }
                    val avgR = (((sumR / max(1, cnt)) / quantStep) * quantStep).coerceIn(0, 255)
                    val avgG = (((sumG / max(1, cnt)) / quantStep) * quantStep).coerceIn(0, 255)
                    val avgB = (((sumB / max(1, cnt)) / quantStep) * quantStep).coerceIn(0, 255)
                    val blockColor = (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
                    for (y in by until yEnd) {
                        val row = y * width
                        for (x in bx until xEnd) {
                            degraded[row + x] = blockColor
                        }
                    }
                    bx += blockSize
                }
                by += blockSize
            }
            working = degraded
        }

        return working
    }
}
