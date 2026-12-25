package com.example.liveballspeed

import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class BallColorPreset(val label: String) {
    TENNIS("Tennis"),
    RED("Red"),
    WHITE("White")
}

data class NormalizedPoint(val x: Float, val y: Float)

data class SpeedReading(
    val speedKmh: Double,
    val speedMph: Double,
    val transitTimeMs: Double,
    val distanceMeters: Double,
    val timestampMs: Long
)

data class SpeedTrackingResult(
    val ballPosition: NormalizedPoint?,
    val trail: List<NormalizedPoint>,
    val isTimingActive: Boolean,
    val newSpeedReading: SpeedReading?
)

class SpeedBallTracker {
    @Volatile var colorPreset: BallColorPreset = BallColorPreset.TENNIS
    @Volatile var gateLeftX: Float = 0.18f
    @Volatile var gateRightX: Float = 0.82f
    @Volatile var gateDistanceMeters: Double = 7.0

    private var prevLuma: ByteArray? = null
    private var prevWidth: Int = 0
    private var prevHeight: Int = 0

    // Pre-allocated buffers for fast zero-GC blob detection at 60 FPS
    private var matchMask = BooleanArray(0)
    private var visited = BooleanArray(0)
    private var bfsQueue = IntArray(0)

    private var lastPoint: NormalizedPoint? = null
    private var lastFrameTsNs: Long = 0L
    private val trailPoints = ArrayDeque<NormalizedPoint>()

    // 2-Gate Speed Trap state (works left-to-right or right-to-left)
    private var startGateId: Int = 0 // 0 = idle, 1 = crossed Left first, 2 = crossed Right first
    private var startCrossTsNs: Long = 0L
    private var lastReadingTimeMs: Long = 0L

    private val cooldownMs = 1800L
    private val maxTransitNs = 2_000_000_000L // 2.0s timeout if ball never reaches 2nd gate
    private val motionThreshold = 22

    // Ball-shaped object filters (in downsampled grid pixels, step = 3)
    private val minBlobPixels = 8
    private val maxBlobPixels = 420
    private val minAspectRatio = 0.52f
    private val minFillRatio = 0.42f
    private val maxFillRatio = 0.95f

    fun analyzeFrame(image: ImageProxy): SpeedTrackingResult {
        val nowMs = System.currentTimeMillis()
        val frameTsNs = image.imageInfo.timestamp
        val width = image.width
        val height = image.height
        val rotation = image.imageInfo.rotationDegrees

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        val step = 3
        val gridW = width / step
        val gridH = height / step
        val gridSize = gridW * gridH

        if (matchMask.size != gridSize) {
            matchMask = BooleanArray(gridSize)
            visited = BooleanArray(gridSize)
            bfsQueue = IntArray(gridSize)
        } else {
            matchMask.fill(false)
            visited.fill(false)
        }

        val currentLuma = ByteArray(gridSize)
        val previous = prevLuma
        val hasPrev = previous != null && prevWidth == gridW && prevHeight == gridH
        val preset = colorPreset

        var anyMatch = false
        var gy = 0
        var y = 0
        while (y < height && gy < gridH) {
            val yRowOffset = y * yRowStride
            val uvRowOffset = (y / 2) * uvRowStride

            var gx = 0
            var x = 0
            while (x < width && gx < gridW) {
                val yIdx = yRowOffset + x
                val luma = yBuffer.get(yIdx).toInt() and 0xFF
                val gridIdx = gy * gridW + gx
                currentLuma[gridIdx] = luma.toByte()

                if (hasPrev) {
                    val prevVal = previous!![gridIdx].toInt() and 0xFF
                    if (abs(luma - prevVal) > motionThreshold) {
                        val uvIdx = uvRowOffset + (x / 2) * uvPixelStride
                        val u = (uBuffer.get(uvIdx).toInt() and 0xFF) - 128
                        val v = (vBuffer.get(uvIdx).toInt() and 0xFF) - 128

                        if (matchesBallColor(luma, u, v, preset)) {
                            matchMask[gridIdx] = true
                            anyMatch = true
                        }
                    }
                }
                x += step
                gx++
            }
            y += step
            gy++
        }

        prevLuma = currentLuma
        prevWidth = gridW
        prevHeight = gridH

        // Expire stale timing gate if ball disappeared
        if (startGateId != 0 && (frameTsNs - startCrossTsNs) > maxTransitNs) {
            startGateId = 0
        }

        val recentPoint = if (lastPoint != null && (frameTsNs - lastFrameTsNs) < 180_000_000L) {
            lastPoint
        } else {
            null
        }

        if (!anyMatch) {
            if (recentPoint == null) {
                trailPoints.clear()
                lastPoint = null
            }
            return SpeedTrackingResult(
                ballPosition = null,
                trail = trailPoints.toList(),
                isTimingActive = startGateId != 0,
                newSpeedReading = null
            )
        }

        val currentBall = findBestBallBlob(gridW, gridH, rotation, recentPoint)
        if (currentBall == null) {
            if (recentPoint == null) {
                trailPoints.clear()
                lastPoint = null
            }
            return SpeedTrackingResult(
                ballPosition = null,
                trail = trailPoints.toList(),
                isTimingActive = startGateId != 0,
                newSpeedReading = null
            )
        }

        var speedReading: SpeedReading? = null

        val prev = recentPoint
        val prevTs = lastFrameTsNs
        if (prev != null && prevTs > 0L && frameTsNs > prevTs && (nowMs - lastReadingTimeMs) > cooldownMs) {
            val leftX = min(gateLeftX, gateRightX)
            val rightX = max(gateLeftX, gateRightX)

            val crossedLeft = interpolateCrossingNs(prev.x, prevTs, currentBall.x, frameTsNs, leftX)
            val crossedRight = interpolateCrossingNs(prev.x, prevTs, currentBall.x, frameTsNs, rightX)

            if (startGateId == 0) {
                // Start timing when ball enters the zone through either gate
                if (crossedLeft != null && currentBall.x > prev.x) {
                    startGateId = 1
                    startCrossTsNs = crossedLeft
                } else if (crossedRight != null && currentBall.x < prev.x) {
                    startGateId = 2
                    startCrossTsNs = crossedRight
                }
            } else if (startGateId == 1 && crossedRight != null) {
                // Moving Left -> Right and just exited Right gate
                speedReading = computeReading(startCrossTsNs, crossedRight, nowMs)
                startGateId = 0
            } else if (startGateId == 2 && crossedLeft != null) {
                // Moving Right -> Left and just exited Left gate
                speedReading = computeReading(startCrossTsNs, crossedLeft, nowMs)
                startGateId = 0
            }
        }

        lastPoint = currentBall
        lastFrameTsNs = frameTsNs
        trailPoints.addLast(currentBall)
        if (trailPoints.size > 12) trailPoints.removeFirst()

        return SpeedTrackingResult(
            ballPosition = currentBall,
            trail = trailPoints.toList(),
            isTimingActive = startGateId != 0,
            newSpeedReading = speedReading
        )
    }

    private fun interpolateCrossingNs(
        x1: Float,
        t1Ns: Long,
        x2: Float,
        t2Ns: Long,
        gateX: Float
    ): Long? {
        val dx = x2 - x1
        if (abs(dx) < 1e-5f) return null
        val crossedForward = x1 <= gateX && x2 >= gateX
        val crossedBackward = x1 >= gateX && x2 <= gateX
        if (!crossedForward && !crossedBackward) return null

        val fraction = ((gateX - x1) / dx).coerceIn(0f, 1f)
        return t1Ns + ((t2Ns - t1Ns) * fraction).toLong()
    }

    private fun computeReading(tStartNs: Long, tEndNs: Long, nowMs: Long): SpeedReading? {
        val dtNs = abs(tEndNs - tStartNs)
        if (dtNs <= 0L) return null

        val dtSeconds = dtNs / 1_000_000_000.0
        val dist = gateDistanceMeters
        if (dist <= 0.5) return null

        val mps = dist / dtSeconds
        val kmh = mps * 3.6
        val mph = mps * 2.23694

        // Filter impossible noise glitches (< 12 km/h or > 180 km/h)
        if (kmh < 12.0 || kmh > 180.0) return null

        lastReadingTimeMs = nowMs
        return SpeedReading(
            speedKmh = kmh,
            speedMph = mph,
            transitTimeMs = dtSeconds * 1000.0,
            distanceMeters = dist,
            timestampMs = nowMs
        )
    }

    private fun findBestBallBlob(
        gridW: Int,
        gridH: Int,
        rotation: Int,
        prevBall: NormalizedPoint?
    ): NormalizedPoint? {
        var bestPoint: NormalizedPoint? = null
        var bestScore = Float.NEGATIVE_INFINITY

        val gridSize = gridW * gridH
        for (idx in 0 until gridSize) {
            if (!matchMask[idx] || visited[idx]) continue

            var head = 0
            var tail = 0
            bfsQueue[tail++] = idx
            visited[idx] = true

            var count = 0
            var sumX = 0L
            var sumY = 0L
            var minX = gridW
            var maxX = 0
            var minY = gridH
            var maxY = 0

            while (head < tail) {
                val curr = bfsQueue[head++]
                val cx = curr % gridW
                val cy = curr / gridW

                count++
                sumX += cx
                sumY += cy
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                if (cx > 0) {
                    val n = curr - 1
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
                if (cx + 1 < gridW) {
                    val n = curr + 1
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
                if (cy > 0) {
                    val n = curr - gridW
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
                if (cy + 1 < gridH) {
                    val n = curr + gridW
                    if (matchMask[n] && !visited[n]) {
                        visited[n] = true
                        bfsQueue[tail++] = n
                    }
                }
            }

            if (count < minBlobPixels || count > maxBlobPixels) continue

            val bw = (maxX - minX + 1)
            val bh = (maxY - minY + 1)

            val aspectRatio = min(bw, bh).toFloat() / max(bw, bh).toFloat()
            if (aspectRatio < minAspectRatio) continue

            val fillRatio = count.toFloat() / (bw * bh).toFloat()
            if (fillRatio < minFillRatio || fillRatio > maxFillRatio) continue

            val normX = (sumX.toFloat() / count) / gridW.toFloat()
            val normY = (sumY.toFloat() / count) / gridH.toFloat()
            val candidate = mapToScreenCoordinates(normX, normY, rotation)

            val circularityScore = 1f - abs(fillRatio - 0.785f)
            val shapeScore = aspectRatio + circularityScore
            val proximityBonus = if (prevBall != null) {
                val dist = hypot(candidate.x - prevBall.x, candidate.y - prevBall.y)
                (1f - dist).coerceAtLeast(0f) * 1.5f
            } else {
                0f
            }

            val totalScore = shapeScore + proximityBonus
            if (totalScore > bestScore) {
                bestScore = totalScore
                bestPoint = candidate
            }
        }

        return bestPoint
    }

    private fun mapToScreenCoordinates(x: Float, y: Float, rotationDegrees: Int): NormalizedPoint {
        return when (rotationDegrees) {
            90 -> NormalizedPoint(1f - y, x)
            180 -> NormalizedPoint(1f - x, 1f - y)
            270 -> NormalizedPoint(y, 1f - x)
            else -> NormalizedPoint(x, y)
        }
    }

    private fun matchesBallColor(y: Int, u: Int, v: Int, preset: BallColorPreset): Boolean {
        val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
        val g = (y - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)
        val b = (y + 1.772f * u).toInt().coerceIn(0, 255)

        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f

        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC

        val value = maxC
        val saturation = if (maxC == 0f) 0f else delta / maxC

        val hue = when {
            delta == 0f -> 0f
            maxC == rf -> 60f * (((gf - bf) / delta) % 6f)
            maxC == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        return when (preset) {
            BallColorPreset.TENNIS -> hue in 35f..100f && saturation >= 0.30f && value >= 0.35f
            BallColorPreset.RED -> (hue <= 25f || hue >= 335f) && saturation >= 0.40f && value >= 0.28f
            BallColorPreset.WHITE -> saturation <= 0.22f && value >= 0.72f
        }
    }
}
