package com.marcaai.app.ai

import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import com.marcaai.app.court.CourtCalibration
import com.marcaai.app.model.CourtZone
import com.marcaai.app.model.SessionSummary
import com.marcaai.app.model.ShotEvent
import com.marcaai.app.model.ShotType
import com.marcaai.app.model.ZoneStats
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Tracks ball trajectory relative to the hoop rim in normalized screen space [0..1]
 * using a 4-state machine (IDLE, ARMED, AT_RIM, COOLDOWN):
 * - Aspect-ratio-aware zones normalized by rimWidth (works in landscape & portrait)
 * - Segment-edge funnel check (BOTTOM / LEFT / RIGHT / TOP) + evidence scoring
 * - Depth scale filter (ballWidth / rimWidth) + flattened-box guard during occlusion
 * - Dual clock (pauses timeout while rolling on rim) + regret window promotion
 */
class ShotTracker(
    private val calibration: CourtCalibration,
    private val cooldownMs: Long = 1500L,
    private val highMakeSensitivity: Boolean = false,
    private val config: ShotTrackerConfig = if (highMakeSensitivity) {
        ShotTrackerConfig.TOLERANT
    } else {
        ShotTrackerConfig.DEFAULT
    },
    frameAspectRatio: Float = 16f / 9f,
    private val logger: (String) -> Unit = { msg -> Log.d(TAG, msg) }
) {
    enum class State {
        IDLE,
        ARMED,
        AT_RIM,
        COOLDOWN
    }

    enum class ExitEdge {
        NONE,
        BOTTOM,
        LEFT,
        RIGHT,
        TOP
    }

    enum class VerdictColor {
        NONE,
        PENDING,
        MAKE,
        MISS
    }

    data class ShotTrackerConfig(
        val name: String,
        val entryMarginRatio: Float = 0.22f,
        val armZoneWidthRatio: Float = 3.6f,
        val armZoneHeightRatio: Float = 2.2f,
        val funnelTopWidthRatio: Float = 1.20f,
        val funnelBottomWidthRatio: Float = 1.10f,
        val funnelHeightRatio: Float = 0.95f,
        val funnelOffsetXRatio: Float = 0.0f,
        val maxBallToRimRatio: Float = 1.15f,
        val minBallBoxRatio: Float = 0.45f,
        val vxDropRatioThreshold: Float = 0.60f,
        val minVxInRatioPerSec: Float = 0.35f,
        val rimProximityRadiusRatio: Float = 0.85f,
        val lowVyRatioPerSec: Float = 1.0f,
        val fastEscapeVxRatioPerSec: Float = 1.4f,
        val fastEscapeVyRatioPerSec: Float = 1.2f,
        val armTimeoutMs: Long = 3_000L,
        val timeoutSeconds: Float = 0.9f,
        val maxAtRimSeconds: Float = 3.5f,
        val regretWindowSeconds: Float = 0.5f,
        val maxSegmentGapMs: Long = 900L,
        val makeScoreThreshold: Int = 60,
        val scoreEntryAligned: Int = 30,
        val scoreBottomExit: Int = 45,
        val scoreLateralBrake: Int = 25,
        val scoreCoherentOcclusion: Int = 20,
        val penaltyFastEscape: Int = -50
    ) {
        companion object {
            val DEFAULT = ShotTrackerConfig(name = "DEFAULT")

            val STRICT = ShotTrackerConfig(
                name = "STRICT",
                entryMarginRatio = 0.12f,
                funnelBottomWidthRatio = 0.95f,
                maxBallToRimRatio = 0.95f,
                makeScoreThreshold = 70
            )

            val TOLERANT = ShotTrackerConfig(
                name = "TOLERANT",
                entryMarginRatio = 0.32f,
                funnelBottomWidthRatio = 1.25f,
                maxBallToRimRatio = 1.30f,
                makeScoreThreshold = 45
            )
        }
    }

    data class HudStats(
        val overallMade: Int,
        val overallAttempted: Int,
        val currentOverallStreak: Int
    )

    data class DebugSnapshot(
        val state: State,
        val armZone: RectF,
        val hoopLeft: Float,
        val hoopRight: Float,
        val entryLeft: Float,
        val entryRight: Float,
        val rimY: Float,
        val funnelTopLeft: PointF,
        val funnelTopRight: PointF,
        val funnelBottomLeft: PointF,
        val funnelBottomRight: PointF,
        val lastCrossingPoint: PointF?,
        val verdictColor: VerdictColor,
        val score: Int,
        val threshold: Int,
        val ballRatio: Float?,
        val lastReason: String
    )

    private data class BallSample(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val vx: Float,
        val vy: Float,
        val timestampMs: Long
    ) {
        fun toPoint(): PointF = PointF(x, y)
    }

    private data class Geometry(
        val hoopLeft: Float,
        val hoopRight: Float,
        val rimY: Float,
        val rimWidth: Float,
        val rimUnitY: Float,
        val rimCenterX: Float,
        val entryLeft: Float,
        val entryRight: Float,
        val armZone: RectF,
        val funnelTopLeft: PointF,
        val funnelTopRight: PointF,
        val funnelBottomLeft: PointF,
        val funnelBottomRight: PointF
    )

    /**
     * Optional callback fired when a MISS is promoted to MAKE during the regret window
     * (HUD counters, shots list, and streaks are already updated in-place before firing).
     */
    var onShotPromoted: ((oldMiss: ShotEvent, newMake: ShotEvent) -> Unit)? = null

    var debugOverlayEnabled: Boolean = true

    private var activeAspectRatio: Float = frameAspectRatio.coerceAtLeast(0.2f)
    private var smoothedHoop: RectF? = null
    private val ballHistory = ArrayDeque<BallSample>()
    private val reliableHistory = ArrayDeque<BallSample>()
    private val refWidths = ArrayDeque<Float>()
    private val refHeights = ArrayDeque<Float>()

    private var currentState: State = State.IDLE
    private var lastUpdateMs: Long? = null
    private var armedAtMs = 0L
    private var atRimElapsedMs = 0L
    private var atRimTotalMs = 0L
    private var cooldownUntilMs = 0L
    private var regretDeadlineMs = 0L
    private var lastShotWasMiss = false
    private var shotOriginCandidate: PointF? = null

    private var lastCrossingX = 0f
    private var lastCrossingPoint: PointF? = null
    private var lastVerdictColor = VerdictColor.NONE
    private var lastBallRatio: Float? = null
    private var lastExitEdge = ExitEdge.NONE
    private var lastReason = ""
    private var lastScore = 0
    private var vxIn = 0f

    private var entryAlignedScored = false
    private var bottomExitScored = false
    private var lateralBrakeScored = false
    private var occlusionScored = false
    private var fastEscapePenalized = false

    private val shots = mutableListOf<ShotEvent>()

    var overallMade: Int = 0
        private set
    var overallAttempted: Int = 0
        private set
    var ftMade: Int = 0
        private set
    var ftAttempted: Int = 0
        private set
    var twoPtMade: Int = 0
        private set
    var twoPtAttempted: Int = 0
        private set
    var threePtMade: Int = 0
        private set
    var threePtAttempted: Int = 0
        private set

    var currentOverallStreak: Int = 0
        private set
    var longestOverallStreak: Int = 0
        private set
    var currentFtStreak: Int = 0
        private set
    var longestFtStreak: Int = 0
        private set
    var currentThreePtStreak: Int = 0
        private set
    var longestThreePtStreak: Int = 0
        private set

    private val zoneMade = mutableMapOf<CourtZone, Int>()
    private val zoneAttempted = mutableMapOf<CourtZone, Int>()

    private var debugSnapshot: DebugSnapshot? = null

    var lastHoopBox: RectF?
        @Synchronized get() = smoothedHoop?.let { RectF(it) }
        private set(value) {
            smoothedHoop = value
        }

    /**
     * Updates the video/frame aspect ratio (width / height) so vertical zones and speeds
     * stay proportional in normalized [0..1] coordinates for both landscape and portrait.
     */
    @Synchronized
    fun setFrameDimensions(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            activeAspectRatio = (width.toFloat() / height.toFloat()).coerceAtLeast(0.2f)
        }
    }

    @Synchronized
    fun getDebugSnapshot(): DebugSnapshot? = debugSnapshot

    /**
     * Thread-safe snapshot of counters shown in the live HUD.
     */
    @Synchronized
    fun getHudStats(): HudStats {
        return HudStats(
            overallMade = overallMade,
            overallAttempted = overallAttempted,
            currentOverallStreak = currentOverallStreak
        )
    }

    /**
     * Processes a single frame's detections. Returns a ShotEvent when a new attempt
     * (MAKE or MISS) is finalized.
     */
    @Synchronized
    fun update(detections: List<Detection>, timestampMs: Long): ShotEvent? {
        val prevUpdateMs = lastUpdateMs
        if (prevUpdateMs != null && timestampMs < prevUpdateMs) {
            log("ts=$timestampMs video_loop_detected prevTs=$prevUpdateMs -> resetTracking")
            resetTracking()
        }
        val dtFrameMs = if (prevUpdateMs != null && timestampMs >= prevUpdateMs) {
            (timestampMs - prevUpdateMs).coerceIn(0L, 250L)
        } else {
            0L
        }
        lastUpdateMs = timestampMs

        val hoopDet = detections
            .filter { it.label == "hoop" }
            .maxByOrNull { it.confidence }
        if (hoopDet != null) {
            updateSmoothedHoop(hoopDet.box)
        }

        val hoop = smoothedHoop ?: return null
        val rimWidth = hoop.width()
        if (rimWidth <= 0.001f) return null

        val g = buildGeometry(hoop, rimWidth)
        val rawBallDet = detections
            .filter { it.label == "ball" }
            .maxByOrNull { it.confidence }

        val rawBallWidth = rawBallDet?.box?.width() ?: 0f
        val ballRatio = if (rawBallDet != null) rawBallWidth / g.rimWidth else null
        lastBallRatio = ballRatio

        // 1) Depth scale filter (ignore airball passing closer to the camera)
        var validBallDet = rawBallDet
        if (rawBallDet != null && ballRatio != null && ballRatio > config.maxBallToRimRatio) {
            val nearEntryOrBelow = rawBallDet.centerY >= g.rimY - 0.5f * g.rimUnitY
            if (nearEntryOrBelow) {
                log(
                    "ts=$timestampMs state=${currentState.name} discard=depth_filter " +
                            "ballRatio=${fmt(ballRatio)} max=${fmt(config.maxBallToRimRatio)} " +
                            "ball=(${fmt(rawBallDet.centerX)},${fmt(rawBallDet.centerY)}) rimY=${fmt(g.rimY)}"
                )
                validBallDet = null
            }
        }

        // Remember earliest plausible launch point before the ball approached the hoop
        if (validBallDet != null &&
            currentState != State.AT_RIM &&
            currentState != State.COOLDOWN
        ) {
            val rimProxLeft = hoop.left - g.rimWidth * 1.4f
            val rimProxRight = hoop.right + g.rimWidth * 1.4f
            val rimProxTop = hoop.top - g.rimUnitY * 1.5f
            val rimProxBottom = hoop.bottom + g.rimUnitY * 1.0f
            val insideProximity =
                validBallDet.centerX in rimProxLeft..rimProxRight &&
                        validBallDet.centerY in rimProxTop..rimProxBottom
            if (!insideProximity) {
                shotOriginCandidate = PointF(validBallDet.centerX, validBallDet.centerY)
            }
        }

        // 2) Flattened-box guard near the rim/net (prevents occluded boxes from skewing crossingX)
        val refW = medianOf(refWidths)
        val refH = medianOf(refHeights)
        val nearRimOrNet = validBallDet != null && validBallDet.centerY >= g.rimY - 0.6f * g.rimUnitY
        val isLowConfidence = validBallDet != null && nearRimOrNet && (
                (refW != null && validBallDet.box.width() < config.minBallBoxRatio * refW) ||
                        (refH != null && validBallDet.box.height() < config.minBallBoxRatio * refH)
                )

        if (isLowConfidence && validBallDet != null) {
            log(
                "ts=$timestampMs state=${currentState.name} lowConfidence=true " +
                        "w=${fmt(validBallDet.box.width())} refW=${fmt(refW ?: 0f)} " +
                        "h=${fmt(validBallDet.box.height())} refH=${fmt(refH ?: 0f)}"
            )
        }

        val prevReliable = reliableHistory.lastOrNull()
        val usablePrev = prevReliable?.takeIf {
            timestampMs - it.timestampMs in 1L..config.maxSegmentGapMs
        }

        val currentReliable: BallSample? = if (validBallDet != null && !isLowConfidence) {
            val cx = validBallDet.centerX
            val cy = validBallDet.centerY
            val (vx, vy) = if (usablePrev != null) {
                val dtSec = (timestampMs - usablePrev.timestampMs) / 1000f
                if (dtSec >= 0.005f) {
                    ((cx - usablePrev.x) / dtSec) to ((cy - usablePrev.y) / dtSec)
                } else {
                    0f to 0f
                }
            } else {
                0f to 0f
            }
            val sample = BallSample(
                x = cx,
                y = cy,
                width = validBallDet.box.width(),
                height = validBallDet.box.height(),
                vx = vx,
                vy = vy,
                timestampMs = timestampMs
            )
            pushBallHistory(sample)
            pushReliable(sample)

            // Update median free-ball size when clearly above the rim
            if (cy < g.rimY && (ballRatio ?: 1f) <= config.maxBallToRimRatio) {
                updateSizeReference(sample.width, sample.height)
            }
            sample
        } else {
            null
        }

        // 3) State machine
        var finalizedEvent: ShotEvent? = null
        when (currentState) {
            State.IDLE -> {
                if (currentReliable != null &&
                    currentReliable.y < g.rimY &&
                    abs(currentReliable.x - g.rimCenterX) <= g.armZone.width() / 2f
                ) {
                    startArmed(timestampMs, g, currentReliable)
                }
            }

            State.ARMED -> {
                if (timestampMs - armedAtMs > config.armTimeoutMs) {
                    log("ts=$timestampMs state=ARMED->IDLE reason=arm_timeout")
                    resetAttemptAndGoIdle()
                } else if (currentReliable != null) {
                    // Bank shot: sudden vx flip above rim keeps ARMED
                    if (usablePrev != null &&
                        currentReliable.y < g.rimY &&
                        usablePrev.vx * currentReliable.vx < 0f &&
                        abs(currentReliable.vx - usablePrev.vx) > 0.8f * g.rimWidth
                    ) {
                        log(
                            "ts=$timestampMs state=ARMED bank_shot_vx_flip " +
                                    "prevVx=${fmt(usablePrev.vx)} currVx=${fmt(currentReliable.vx)}"
                        )
                    }

                    // Downward crossing across rimY (uses interpolated crossingX)
                    if (usablePrev != null &&
                        usablePrev.y <= g.rimY &&
                        currentReliable.y > g.rimY
                    ) {
                        val fraction = ((g.rimY - usablePrev.y) / (currentReliable.y - usablePrev.y))
                            .coerceIn(0f, 1f)
                        val crossingX = usablePrev.x + (currentReliable.x - usablePrev.x) * fraction
                        val withinCorridor = abs(crossingX - g.rimCenterX) <= g.armZone.width() / 2f

                        if (!withinCorridor) {
                            log(
                                "ts=$timestampMs state=ARMED->IDLE reason=outside_shot_corridor " +
                                        "xInterp=${fmt(crossingX)} rimCenterX=${fmt(g.rimCenterX)}"
                            )
                            resetAttemptAndGoIdle()
                        } else {
                            enterAtRim(
                                timestampMs = timestampMs,
                                crossingX = crossingX,
                                alignedEntry = crossingX in g.entryLeft..g.entryRight,
                                entryVx = estimateEntryVx(currentReliable.vx),
                                g = g,
                                prevSample = usablePrev,
                                currSample = currentReliable,
                                reasonTag = "rim_crossing"
                            )
                            // Check if a fast ball also cleared the funnel in this same frame jump
                            finalizedEvent = evaluateFunnelSegment(
                                timestampMs = timestampMs,
                                prev = usablePrev,
                                curr = currentReliable,
                                g = g
                            )
                        }
                    } else if (abs(currentReliable.x - g.rimCenterX) > g.armZone.width() * 0.7f) {
                        log("ts=$timestampMs state=ARMED->IDLE reason=left_arm_corridor")
                        resetAttemptAndGoIdle()
                    }
                } else if (validBallDet == null && usablePrev != null) {
                    // Ball vanished right above the rim while descending -> enter observation
                    val closeAboveRim = usablePrev.y in (g.rimY - 0.8f * g.rimUnitY)..g.rimY
                    val movingDown = usablePrev.vy > 0.5f * g.rimUnitY
                    if (closeAboveRim && movingDown) {
                        val dtProj = (g.rimY - usablePrev.y) / usablePrev.vy
                        val projX = usablePrev.x + usablePrev.vx * dtProj
                        val nearEntry = projX in (g.entryLeft - 0.25f * g.rimWidth)..(g.entryRight + 0.25f * g.rimWidth)
                        if (nearEntry) {
                            enterAtRim(
                                timestampMs = timestampMs,
                                crossingX = projX,
                                alignedEntry = projX in g.entryLeft..g.entryRight,
                                entryVx = estimateEntryVx(usablePrev.vx),
                                g = g,
                                prevSample = usablePrev,
                                currSample = null,
                                reasonTag = "occlusion_above_rim"
                            )
                            checkOcclusionProjection(timestampMs, usablePrev, g)
                        }
                    }
                }
            }

            State.AT_RIM -> {
                atRimTotalMs += dtFrameMs

                if (currentReliable != null) {
                    val dxRim = (currentReliable.x - g.rimCenterX) / g.rimWidth
                    val dyRim = (currentReliable.y - g.rimY) / g.rimUnitY
                    val distInRimWidths = hypot(dxRim, dyRim)
                    val pausedOnRim = distInRimWidths <= config.rimProximityRadiusRatio &&
                            abs(currentReliable.vy) <= config.lowVyRatioPerSec * g.rimUnitY

                    if (!pausedOnRim) {
                        atRimElapsedMs += dtFrameMs
                    }

                    if (usablePrev != null) {
                        finalizedEvent = evaluateFunnelSegment(
                            timestampMs = timestampMs,
                            prev = usablePrev,
                            curr = currentReliable,
                            g = g
                        )
                    }
                } else {
                    atRimElapsedMs += dtFrameMs
                    val anchorSample = usablePrev ?: reliableHistory.lastOrNull()
                    if (anchorSample != null) {
                        checkOcclusionProjection(timestampMs, anchorSample, g)
                    }
                }

                if (finalizedEvent == null) {
                    val timeoutMs = (config.timeoutSeconds * 1000f).toLong()
                    val maxAtRimMs = (config.maxAtRimSeconds * 1000f).toLong()
                    if (atRimElapsedMs >= timeoutMs || atRimTotalMs >= maxAtRimMs) {
                        val trigger = if (atRimElapsedMs >= timeoutMs) "timeout" else "max_at_rim_safety"
                        finalizedEvent = finalizeShot(timestampMs, g, trigger)
                    }
                }
            }

            State.COOLDOWN -> {
                // Regret window: promote a just-closed MISS if the ball exits the funnel bottom
                if (lastShotWasMiss &&
                    timestampMs <= regretDeadlineMs &&
                    currentReliable != null &&
                    usablePrev != null
                ) {
                    val exitEdge = detectExitEdge(usablePrev.toPoint(), currentReliable.toPoint(), g)
                    if (exitEdge == ExitEdge.BOTTOM) {
                        promoteLastMissToMake(timestampMs)
                    }
                }

                if (timestampMs >= cooldownUntilMs) {
                    log("ts=$timestampMs state=COOLDOWN->IDLE")
                    currentState = State.IDLE
                    lastShotWasMiss = false
                    reliableHistory.clear()
                }
            }
        }

        if (debugOverlayEnabled) {
            debugSnapshot = DebugSnapshot(
                state = currentState,
                armZone = g.armZone,
                hoopLeft = g.hoopLeft,
                hoopRight = g.hoopRight,
                entryLeft = g.entryLeft,
                entryRight = g.entryRight,
                rimY = g.rimY,
                funnelTopLeft = g.funnelTopLeft,
                funnelTopRight = g.funnelTopRight,
                funnelBottomLeft = g.funnelBottomLeft,
                funnelBottomRight = g.funnelBottomRight,
                lastCrossingPoint = lastCrossingPoint,
                verdictColor = lastVerdictColor,
                score = if (currentState == State.AT_RIM) computeScore() else lastScore,
                threshold = config.makeScoreThreshold,
                ballRatio = ballRatio,
                lastReason = lastReason
            )
        }

        return finalizedEvent
    }

    private fun startArmed(timestampMs: Long, g: Geometry, sample: BallSample) {
        currentState = State.ARMED
        armedAtMs = timestampMs
        clearAttemptFlags()
        lastVerdictColor = VerdictColor.NONE
        lastScore = 0
        lastReason = "armed"
        log(
            "ts=$timestampMs state=IDLE->ARMED ball=(${fmt(sample.x)},${fmt(sample.y)}) " +
                    "rimY=${fmt(g.rimY)} rimW=${fmt(g.rimWidth)} aspect=${fmt(activeAspectRatio)} preset=${config.name}"
        )
    }

    private fun enterAtRim(
        timestampMs: Long,
        crossingX: Float,
        alignedEntry: Boolean,
        entryVx: Float,
        g: Geometry,
        prevSample: BallSample,
        currSample: BallSample?,
        reasonTag: String
    ) {
        currentState = State.AT_RIM
        atRimElapsedMs = 0L
        atRimTotalMs = 0L
        clearAttemptFlags()
        vxIn = entryVx
        lastCrossingX = crossingX
        lastCrossingPoint = PointF(crossingX, g.rimY)
        lastVerdictColor = VerdictColor.PENDING

        if (alignedEntry) {
            entryAlignedScored = true
        }
        lastScore = computeScore()
        lastReason = "$reasonTag(aligned=$alignedEntry)"

        log(
            "ts=$timestampMs state=ARMED->AT_RIM reason=$reasonTag " +
                    "prevBall=(${fmt(prevSample.x)},${fmt(prevSample.y)}) " +
                    "ball=${currSample?.let { "(${fmt(it.x)},${fmt(it.y)})" } ?: "null"} " +
                    "rimY=${fmt(g.rimY)} hoop=[${fmt(g.hoopLeft)},${fmt(g.hoopRight)}] " +
                    "entry=[${fmt(g.entryLeft)},${fmt(g.entryRight)}] xInterp=${fmt(crossingX)} " +
                    "vxIn=${fmt(vxIn)} score=$lastScore/${config.makeScoreThreshold}"
        )
    }

    private fun evaluateFunnelSegment(
        timestampMs: Long,
        prev: BallSample,
        curr: BallSample,
        g: Geometry
    ): ShotEvent? {
        val edge = detectExitEdge(prev.toPoint(), curr.toPoint(), g)
        if (edge != ExitEdge.NONE) {
            lastExitEdge = edge
        }

        if (edge == ExitEdge.BOTTOM) {
            bottomExitScored = true
            val minVxIn = config.minVxInRatioPerSec * g.rimWidth
            if (abs(vxIn) >= minVxIn && abs(curr.vx) <= config.vxDropRatioThreshold * abs(vxIn)) {
                lateralBrakeScored = true
            }
            return finalizeShot(timestampMs, g, "bottom_exit")
        }

        // Fast rim-out / bounce escape penalty within first 0.4s
        if (!fastEscapePenalized && atRimTotalMs <= 400L) {
            val fastSideEscape = (edge == ExitEdge.LEFT || edge == ExitEdge.RIGHT) &&
                    abs(curr.vx) > config.fastEscapeVxRatioPerSec * g.rimWidth &&
                    abs(curr.x - g.rimCenterX) > g.rimWidth * 0.65f
            val fastUpEscape = curr.y < g.rimY - 0.2f * g.rimUnitY &&
                    curr.vy < -config.fastEscapeVyRatioPerSec * g.rimUnitY

            if (fastSideEscape || fastUpEscape) {
                fastEscapePenalized = true
                lastScore = computeScore()
                log(
                    "ts=$timestampMs state=AT_RIM penalty=fast_escape edge=$edge " +
                            "vx=${fmt(curr.vx)} vy=${fmt(curr.vy)} score=$lastScore/${config.makeScoreThreshold}"
                )
            }
        }

        return null
    }

    private fun checkOcclusionProjection(timestampMs: Long, anchor: BallSample, g: Geometry) {
        if (occlusionScored || anchor.vy <= 0f) return
        val projected = PointF(anchor.x + anchor.vx * 0.8f, anchor.y + anchor.vy * 0.8f)
        val hitsBottom = segmentIntersectionT(
            anchor.toPoint(),
            projected,
            g.funnelBottomLeft,
            g.funnelBottomRight
        ) != null
        if (hitsBottom) {
            occlusionScored = true
            lastScore = computeScore()
            log(
                "ts=$timestampMs state=AT_RIM evidence=coherent_occlusion " +
                        "anchor=(${fmt(anchor.x)},${fmt(anchor.y)}) " +
                        "v=(${fmt(anchor.vx)},${fmt(anchor.vy)}) score=$lastScore/${config.makeScoreThreshold}"
            )
        }
    }

    private fun finalizeShot(timestampMs: Long, g: Geometry, trigger: String): ShotEvent {
        val total = computeScore()
        val made = total >= config.makeScoreThreshold

        lastScore = total
        lastVerdictColor = if (made) VerdictColor.MAKE else VerdictColor.MISS
        val breakdown = buildScoreBreakdown(total, trigger)
        lastReason = breakdown

        log(
            "ts=$timestampMs state=AT_RIM->COOLDOWN result=${if (made) "MAKE" else "MISS"} " +
                    "xInterp=${fmt(lastCrossingX)} hoop=[${fmt(g.hoopLeft)},${fmt(g.hoopRight)}] " +
                    "rimY=${fmt(g.rimY)} rimW=${fmt(g.rimWidth)} " +
                    "ballRatio=${lastBallRatio?.let { fmt(it) } ?: "null"} " +
                    "vxIn=${fmt(vxIn)} exitEdge=$lastExitEdge $breakdown"
        )

        currentState = State.COOLDOWN
        cooldownUntilMs = timestampMs + cooldownMs
        if (!made) {
            lastShotWasMiss = true
            regretDeadlineMs = timestampMs + (config.regretWindowSeconds * 1000f).toLong()
        } else {
            lastShotWasMiss = false
        }

        val origin = shotOriginCandidate
            ?: ballHistory.firstOrNull()?.let { PointF(it.x, it.y) }
            ?: PointF(0.5f, 0.5f)
        shotOriginCandidate = null

        val (zone, courtPt) = calibration.mapNormalizedScreenToZone(origin.x, origin.y)
        return recordShot(
            made = made,
            zone = zone,
            courtX = courtPt.x,
            courtY = courtPt.y,
            timestampMs = timestampMs
        )
    }

    private fun promoteLastMissToMake(timestampMs: Long) {
        if (shots.isEmpty()) return
        val lastIndex = shots.lastIndex
        val oldMiss = shots[lastIndex]
        if (oldMiss.made) return

        val promoted = ShotEvent(
            timestampMs = oldMiss.timestampMs,
            made = true,
            zone = oldMiss.zone,
            courtX = oldMiss.courtX,
            courtY = oldMiss.courtY
        )
        shots[lastIndex] = promoted
        recomputeAllStats()

        lastShotWasMiss = false
        lastExitEdge = ExitEdge.BOTTOM
        lastVerdictColor = VerdictColor.MAKE
        lastScore = maxOf(lastScore, config.makeScoreThreshold)
        lastReason = "PROMOTED_TO_MAKE(bottom_exit_in_regret_window)"

        log(
            "ts=$timestampMs state=COOLDOWN result=PROMOTED_TO_MAKE " +
                    "xInterp=${fmt(lastCrossingX)} exitEdge=BOTTOM reason=$lastReason"
        )
        onShotPromoted?.invoke(oldMiss, promoted)
    }

    /**
     * Promotes the most recently recorded MISS shot to MAKE in-place (used when
     * an external ShotCounter promotes a shot during the regret window).
     */
    @Synchronized
    fun promoteLastShotToMake(timestampMs: Long = System.currentTimeMillis()): ShotEvent? {
        if (shots.isEmpty()) return null
        val lastIndex = shots.lastIndex
        val oldShot = shots[lastIndex]
        if (oldShot.made) return oldShot

        val promoted = ShotEvent(
            timestampMs = oldShot.timestampMs,
            made = true,
            zone = oldShot.zone,
            courtX = oldShot.courtX,
            courtY = oldShot.courtY
        )
        shots[lastIndex] = promoted
        recomputeAllStats()
        log("ts=$timestampMs external_promote_last_miss_to_make zone=${promoted.zone}")
        onShotPromoted?.invoke(oldShot, promoted)
        return promoted
    }

    /**
     * Records a finalized shot directly.
     */
    @Synchronized
    fun recordShot(
        made: Boolean,
        zone: CourtZone,
        courtX: Float,
        courtY: Float,
        timestampMs: Long = System.currentTimeMillis()
    ): ShotEvent {
        val event = ShotEvent(
            timestampMs = timestampMs,
            made = made,
            zone = zone,
            courtX = courtX,
            courtY = courtY
        )
        shots.add(event)
        applyStatsForEvent(event)
        return event
    }

    private fun recomputeAllStats() {
        overallMade = 0
        overallAttempted = 0
        ftMade = 0
        ftAttempted = 0
        twoPtMade = 0
        twoPtAttempted = 0
        threePtMade = 0
        threePtAttempted = 0
        currentOverallStreak = 0
        longestOverallStreak = 0
        currentFtStreak = 0
        longestFtStreak = 0
        currentThreePtStreak = 0
        longestThreePtStreak = 0
        zoneMade.clear()
        zoneAttempted.clear()

        for (event in shots) {
            applyStatsForEvent(event)
        }
    }

    private fun applyStatsForEvent(event: ShotEvent) {
        overallAttempted++
        if (event.made) {
            overallMade++
            currentOverallStreak++
            if (currentOverallStreak > longestOverallStreak) {
                longestOverallStreak = currentOverallStreak
            }
        } else {
            currentOverallStreak = 0
        }

        when (event.zone.shotType) {
            ShotType.FT -> {
                ftAttempted++
                if (event.made) {
                    ftMade++
                    currentFtStreak++
                    if (currentFtStreak > longestFtStreak) {
                        longestFtStreak = currentFtStreak
                    }
                } else {
                    currentFtStreak = 0
                }
            }
            ShotType.TWO_PT -> {
                twoPtAttempted++
                if (event.made) twoPtMade++
            }
            ShotType.THREE_PT -> {
                threePtAttempted++
                if (event.made) {
                    threePtMade++
                    currentThreePtStreak++
                    if (currentThreePtStreak > longestThreePtStreak) {
                        longestThreePtStreak = currentThreePtStreak
                    }
                } else {
                    currentThreePtStreak = 0
                }
            }
        }

        zoneAttempted[event.zone] = (zoneAttempted[event.zone] ?: 0) + 1
        if (event.made) {
            zoneMade[event.zone] = (zoneMade[event.zone] ?: 0) + 1
        }
    }

    @Synchronized
    fun buildSummary(
        durationMs: Long,
        videoUri: String? = null
    ): SessionSummary {
        val statsMap = CourtZone.entries.associateWith { zone ->
            ZoneStats(
                zone = zone,
                made = zoneMade[zone] ?: 0,
                attempted = zoneAttempted[zone] ?: 0
            )
        }
        return SessionSummary(
            overallMade = overallMade,
            overallAttempted = overallAttempted,
            ftMade = ftMade,
            ftAttempted = ftAttempted,
            twoPtMade = twoPtMade,
            twoPtAttempted = twoPtAttempted,
            threePtMade = threePtMade,
            threePtAttempted = threePtAttempted,
            longestOverallStreak = longestOverallStreak,
            longestFtStreak = longestFtStreak,
            longestThreePtStreak = longestThreePtStreak,
            zoneStats = statsMap,
            shots = shots.toList(),
            durationMs = durationMs,
            videoUri = videoUri
        )
    }

    private fun buildGeometry(hoop: RectF, rimWidth: Float): Geometry {
        val rimY = hoop.top
        val rimUnitY = rimWidth * activeAspectRatio
        val rimCenterX = (hoop.left + hoop.right) / 2f
        val entryMargin = config.entryMarginRatio * rimWidth
        val entryLeft = hoop.left - entryMargin
        val entryRight = hoop.right + entryMargin

        val armHalfW = (config.armZoneWidthRatio * rimWidth) / 2f
        val armZone = RectF(
            rimCenterX - armHalfW,
            rimY - config.armZoneHeightRatio * rimUnitY,
            rimCenterX + armHalfW,
            rimY
        )

        val funnelCenterX = rimCenterX + config.funnelOffsetXRatio * rimWidth
        val topHalfW = (config.funnelTopWidthRatio * rimWidth) / 2f
        val bottomHalfW = (config.funnelBottomWidthRatio * rimWidth) / 2f
        val bottomY = rimY + config.funnelHeightRatio * rimUnitY

        return Geometry(
            hoopLeft = hoop.left,
            hoopRight = hoop.right,
            rimY = rimY,
            rimWidth = rimWidth,
            rimUnitY = rimUnitY,
            rimCenterX = rimCenterX,
            entryLeft = entryLeft,
            entryRight = entryRight,
            armZone = armZone,
            funnelTopLeft = PointF(funnelCenterX - topHalfW, rimY),
            funnelTopRight = PointF(funnelCenterX + topHalfW, rimY),
            funnelBottomLeft = PointF(funnelCenterX - bottomHalfW, bottomY),
            funnelBottomRight = PointF(funnelCenterX + bottomHalfW, bottomY)
        )
    }

    private fun detectExitEdge(p1: PointF, p2: PointF, g: Geometry): ExitEdge {
        var bestEdge = ExitEdge.NONE
        var bestT = -1f

        if (p2.y > p1.y) {
            segmentIntersectionT(p1, p2, g.funnelBottomLeft, g.funnelBottomRight)?.let { t ->
                if (t >= bestT) {
                    bestT = t
                    bestEdge = ExitEdge.BOTTOM
                }
            }
        }
        if (p2.y < p1.y) {
            segmentIntersectionT(p1, p2, g.funnelTopLeft, g.funnelTopRight)?.let { t ->
                if (t >= bestT) {
                    bestT = t
                    bestEdge = ExitEdge.TOP
                }
            }
        }
        if (p2.x < p1.x) {
            segmentIntersectionT(p1, p2, g.funnelTopLeft, g.funnelBottomLeft)?.let { t ->
                if (t >= bestT) {
                    bestT = t
                    bestEdge = ExitEdge.LEFT
                }
            }
        }
        if (p2.x > p1.x) {
            segmentIntersectionT(p1, p2, g.funnelTopRight, g.funnelBottomRight)?.let { t ->
                if (t >= bestT) {
                    bestT = t
                    bestEdge = ExitEdge.RIGHT
                }
            }
        }

        return bestEdge
    }

    private fun segmentIntersectionT(p1: PointF, p2: PointF, p3: PointF, p4: PointF): Float? {
        val dx1 = p2.x - p1.x
        val dy1 = p2.y - p1.y
        val dx2 = p4.x - p3.x
        val dy2 = p4.y - p3.y
        val denom = dx1 * dy2 - dy1 * dx2
        if (abs(denom) < 1e-6f) return null

        val qpx = p3.x - p1.x
        val qpy = p3.y - p1.y
        val t = (qpx * dy2 - qpy * dx2) / denom
        val u = (qpx * dy1 - qpy * dx1) / denom
        return if (t in 0f..1f && u in 0f..1f) t else null
    }

    private fun estimateEntryVx(fallbackVx: Float): Float {
        val recent = reliableHistory.toList().takeLast(2).map { it.vx }.filter { it != 0f }
        if (recent.size == 2 && recent[0] * recent[1] > 0f) {
            return (recent[0] + recent[1]) / 2f
        }
        return fallbackVx
    }

    private fun pushBallHistory(sample: BallSample) {
        ballHistory.addLast(sample)
        while (ballHistory.size > MAX_HISTORY_SAMPLES) {
            ballHistory.removeFirst()
        }
    }

    private fun pushReliable(sample: BallSample) {
        reliableHistory.addLast(sample)
        while (reliableHistory.size > MAX_RELIABLE_SAMPLES) {
            reliableHistory.removeFirst()
        }
    }

    private fun updateSizeReference(w: Float, h: Float) {
        val curW = medianOf(refWidths)
        val curH = medianOf(refHeights)
        if (refWidths.size >= 3 && curW != null && w < 0.5f * curW) return
        if (refHeights.size >= 3 && curH != null && h < 0.5f * curH) return

        refWidths.addLast(w)
        refHeights.addLast(h)
        while (refWidths.size > MAX_SIZE_REF_SAMPLES) refWidths.removeFirst()
        while (refHeights.size > MAX_SIZE_REF_SAMPLES) refHeights.removeFirst()
    }

    private fun medianOf(values: ArrayDeque<Float>): Float? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    private fun computeScore(): Int {
        var total = 0
        if (entryAlignedScored) total += config.scoreEntryAligned
        if (bottomExitScored) total += config.scoreBottomExit
        if (lateralBrakeScored) total += config.scoreLateralBrake
        if (occlusionScored) total += config.scoreCoherentOcclusion
        if (fastEscapePenalized) total += config.penaltyFastEscape
        return total
    }

    private fun buildScoreBreakdown(total: Int, trigger: String): String {
        val e = if (entryAlignedScored) config.scoreEntryAligned else 0
        val b = if (bottomExitScored) config.scoreBottomExit else 0
        val k = if (lateralBrakeScored) config.scoreLateralBrake else 0
        val o = if (occlusionScored) config.scoreCoherentOcclusion else 0
        val p = if (fastEscapePenalized) config.penaltyFastEscape else 0
        return "trigger=$trigger,entry=$e,bottom=$b,brake=$k,occ=$o,esc=$p,total=$total/${config.makeScoreThreshold},edge=$lastExitEdge"
    }

    private fun clearAttemptFlags() {
        entryAlignedScored = false
        bottomExitScored = false
        lateralBrakeScored = false
        occlusionScored = false
        fastEscapePenalized = false
        vxIn = 0f
        lastExitEdge = ExitEdge.NONE
    }

    private fun resetAttemptAndGoIdle() {
        currentState = State.IDLE
        clearAttemptFlags()
        lastVerdictColor = VerdictColor.NONE
        reliableHistory.clear()
    }

    private fun resetTracking() {
        resetAttemptAndGoIdle()
        ballHistory.clear()
        lastShotWasMiss = false
        atRimElapsedMs = 0L
        atRimTotalMs = 0L
        cooldownUntilMs = 0L
        regretDeadlineMs = 0L
        shotOriginCandidate = null
    }

    private fun updateSmoothedHoop(newBox: RectF) {
        val current = smoothedHoop
        if (current == null) {
            smoothedHoop = RectF(newBox)
            return
        }
        val alpha = 0.25f
        smoothedHoop = RectF(
            current.left + (newBox.left - current.left) * alpha,
            current.top + (newBox.top - current.top) * alpha,
            current.right + (newBox.right - current.right) * alpha,
            current.bottom + (newBox.bottom - current.bottom) * alpha
        )
    }

    private fun log(message: String) {
        logger(message)
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.3f", value)

    companion object {
        const val TAG = "MarcaAI"
        private const val MAX_HISTORY_SAMPLES = 45
        private const val MAX_RELIABLE_SAMPLES = 8
        private const val MAX_SIZE_REF_SAMPLES = 10
    }
}