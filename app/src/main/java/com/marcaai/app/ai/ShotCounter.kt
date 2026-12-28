package com.marcaai.app.ai

import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Máquina de estados (IDLE, ARMED, AT_RIM, COOLDOWN) com:
 * - Zonas normalizadas pela largura do aro suavizado (rimWidth), congelado durante AT_RIM
 * - Suporte robusto a vídeos 30 FPS (inclusive com frames duplicados VFR) e câmera ao vivo 3-5 FPS
 * - Filtro de profundidade (ballWidth / rimWidth) e proteção contra caixa severamente achatada
 * - Funil de saída alinhado à altura real da rede (~0.95 * rimWidth) e tolerante ao balanço da rede
 * - Detecção de rebote no aro (clank) mesmo quando o centro da bola não cruza abaixo de hoop.top
 * - Score de evidências + dois relógios + finalização antecipada + janela de arrependimento + flush()
 */
class ShotCounter(
    var config: ShotCounterConfig = ShotCounterConfig.DEFAULT,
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

    data class ShotCounterConfig(
        val name: String,
        val entryMarginRatio: Float = 0.22f,
        val armZoneWidthRatio: Float = 3.6f,
        val shotCorridorWidthRatio: Float = 3.0f,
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
        val cooldownSeconds: Float = 1.2f,
        val maxSegmentGapMs: Long = 900L,
        val makeScoreThreshold: Int = 60,
        val scoreEntryAligned: Int = 30,
        val scoreBottomExit: Int = 45,
        val scoreLateralBrake: Int = 25,
        val scoreCoherentOcclusion: Int = 20,
        val penaltyFastEscape: Int = -50
    ) {
        companion object {
            val DEFAULT = ShotCounterConfig(name = "DEFAULT")

            val STRICT = ShotCounterConfig(
                name = "STRICT",
                entryMarginRatio = 0.12f,
                funnelBottomWidthRatio = 0.95f,
                maxBallToRimRatio = 0.95f,
                makeScoreThreshold = 70
            )

            val TOLERANT = ShotCounterConfig(
                name = "TOLERANT",
                entryMarginRatio = 0.32f,
                funnelBottomWidthRatio = 1.25f,
                maxBallToRimRatio = 1.30f,
                makeScoreThreshold = 45
            )

            fun fromSettings(
                highShotSensitivity: Boolean,
                highMakeSensitivity: Boolean
            ): ShotCounterConfig {
                val base = if (highMakeSensitivity) TOLERANT else DEFAULT
                return if (highShotSensitivity) {
                    base.copy(
                        name = "${base.name}_FAST",
                        shotCorridorWidthRatio = (base.shotCorridorWidthRatio + 0.6f),
                        cooldownSeconds = 0.65f
                    )
                } else {
                    base
                }
            }
        }
    }

    data class Result(
        val attempted: Boolean,
        val made: Boolean,
        val crossingX: Float,
        val state: String,
        val score: Int = 0,
        val exitEdge: ExitEdge = ExitEdge.NONE,
        val promotedFromMiss: Boolean = false,
        val reason: String = "",
        val originX: Float = crossingX,
        val originY: Float = 0f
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
        val timestampMs: Long,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val vx: Float,
        val vy: Float
    ) {
        fun toPoint(): PointF = PointF(x, y)
    }

    private data class Geometry(
        val hoopLeft: Float,
        val hoopRight: Float,
        val rimY: Float,
        val rimWidth: Float,
        val rimCenterX: Float,
        val entryLeft: Float,
        val entryRight: Float,
        val shotCorridorHalfW: Float,
        val armZone: RectF,
        val funnelTopLeft: PointF,
        val funnelTopRight: PointF,
        val funnelBottomLeft: PointF,
        val funnelBottomRight: PointF,
        val funnelBottomY: Float
    )

    var attempts: Int = 0
        private set

    var makes: Int = 0
        private set

    var debugSnapshot: DebugSnapshot? = null
        private set

    var debugOverlayEnabled: Boolean = true

    val state: String
        get() = currentState.name.lowercase(Locale.US)

    private var currentState: State = State.IDLE
    private var smoothedHoop: RectF? = null
    private var lastUpdateMs: Long? = null

    private val reliableHistory = ArrayDeque<BallSample>()
    private val refWidths = ArrayDeque<Float>()
    private val refHeights = ArrayDeque<Float>()

    private var armedAtMs: Long = 0L
    private var atRimEnteredMs: Long = 0L
    private var atRimElapsedMs: Long = 0L
    private var atRimTotalMs: Long = 0L
    private var cooldownUntilMs: Long = 0L
    private var regretDeadlineMs: Long = 0L
    private var lastShotWasMiss: Boolean = false

    // Rastreio para detectar rebote no topo do aro (clank) sem cruzar abaixo de hoop.top
    private var rimTouchCandidate: BallSample? = null
    // Posição estimada de origem do arremesso (para mapeamento de zona na quadra)
    private var shotOriginCandidate: PointF? = null
    private var lastFinalizedOrigin: PointF? = null

    private var lastCrossingX: Float = 0f
    private var lastCrossingPoint: PointF? = null
    private var lastVerdictColor: VerdictColor = VerdictColor.NONE
    private var lastBallRatio: Float? = null
    private var lastExitEdge: ExitEdge = ExitEdge.NONE
    private var lastReason: String = ""
    private var lastScore: Int = 0
    private var vxIn: Float = 0f

    private var entryAlignedScored: Boolean = false
    private var bottomExitScored: Boolean = false
    private var lateralBrakeScored: Boolean = false
    private var occlusionScored: Boolean = false
    private var fastEscapePenalized: Boolean = false

    /**
     * Reinicia placar e máquina de estados.
     */
    fun reset() {
        attempts = 0
        makes = 0
        refWidths.clear()
        refHeights.clear()
        resetTracking()
        smoothedHoop = null
        lastUpdateMs = null
        lastVerdictColor = VerdictColor.NONE
        lastCrossingPoint = null
        lastFinalizedOrigin = null
        lastReason = ""
        lastScore = 0
        debugSnapshot = null
    }

    /**
     * Finaliza imediatamente um arremesso em andamento (AT_RIM), útil ao encerrar
     * a gravação ou atingir o último frame de um vídeo curto de teste.
     */
    fun flush(timestampMs: Long? = null): Result? {
        if (currentState != State.AT_RIM) return null
        val hoop = smoothedHoop ?: return null
        val rimWidth = hoop.width()
        if (rimWidth <= 1f) return null

        val ts = timestampMs ?: lastUpdateMs ?: 0L
        val g = buildGeometry(hoop, rimWidth)
        val result = finalizeShot(ts, g, "flush_end_of_stream")
        updateDebugSnapshot(g, lastBallRatio)
        return result
    }

    fun update(
        timestampMs: Long,
        ballBox: RectF?,
        hoopBox: RectF?
    ): Result? {
        // Se um vídeo de teste reiniciou do frame 0, evita timestamps negativos/travados
        val prevUpdateMs = lastUpdateMs
        if (prevUpdateMs != null && timestampMs < prevUpdateMs) {
            log("ts=$timestampMs video_loop_detected prevTs=$prevUpdateMs -> resetTracking")
            resetTracking()
        }
        val dtFrameMs = if (prevUpdateMs != null && timestampMs >= prevUpdateMs) {
            (timestampMs - prevUpdateMs).coerceIn(0L, 450L)
        } else {
            0L
        }
        lastUpdateMs = timestampMs

        // Atualiza aro suavizado (congelado durante AT_RIM ou quando a bola sobrepõe o aro,
        // evitando jitter do detector YOLO enquanto a bola atravessa a rede)
        if (hoopBox != null && hoopBox.width() > 1f && hoopBox.height() > 1f) {
            val ballOverlapsHoop = ballBox != null && smoothedHoop != null &&
                    RectF.intersects(ballBox, smoothedHoop!!)
            if (smoothedHoop == null || (currentState != State.AT_RIM && !ballOverlapsHoop)) {
                updateSmoothedHoop(hoopBox)
            }
        }

        val hoop = smoothedHoop ?: return null
        val rimWidth = hoop.width()
        if (rimWidth <= 1f) return null

        val g = buildGeometry(hoop, rimWidth)
        val ballCenter = ballBox?.let { PointF(it.centerX(), it.centerY()) }
        val ballWidth = ballBox?.width() ?: 0f
        val ballRatio = if (ballBox != null) ballWidth / rimWidth else null
        lastBallRatio = ballRatio

        // 1) Filtro de escala (descarta bola muito próxima da lente / primeiro plano)
        var validBallBox = ballBox
        if (ballBox != null && ballRatio != null && ballRatio > config.maxBallToRimRatio) {
            val nearEntryOrBelow = ballCenter!!.y >= g.rimY - rimWidth * 0.5f
            if (nearEntryOrBelow) {
                log(
                    "ts=$timestampMs state=$state discard=depth_filter " +
                            "ballRatio=${fmt(ballRatio)} max=${fmt(config.maxBallToRimRatio)} " +
                            "ball=${fmtPt(ballCenter)} rimY=${fmt(g.rimY)}"
                )
                validBallBox = null
            }
        }

        // Registra possível origem do arremesso enquanto a bola ainda está longe do aro
        if (validBallBox != null && currentState != State.AT_RIM && currentState != State.COOLDOWN) {
            val cx = validBallBox.centerX()
            val cy = validBallBox.centerY()
            val nearHoop = abs(cx - g.rimCenterX) <= g.rimWidth * 1.5f &&
                    cy in (g.rimY - g.rimWidth * 1.8f)..(g.rimY + g.rimWidth * 1.2f)
            if (!nearHoop) {
                shotOriginCandidate = PointF(cx, cy)
            }
        }

        // 2) Proteção contra caixa severamente achatada/cortada perto do aro/rede
        val refW = medianOf(refWidths)
        val refH = medianOf(refHeights)
        val nearRimOrNet = validBallBox != null && validBallBox.centerY() >= g.rimY - 0.6f * g.rimWidth
        val aspect = if (validBallBox != null && validBallBox.height() > 0.5f) {
            validBallBox.width() / validBallBox.height()
        } else {
            1f
        }
        val severelyDistorted = aspect < 0.40f || aspect > 2.50f
        val isLowConfidence = validBallBox != null && nearRimOrNet && (
                severelyDistorted ||
                        (refW != null && validBallBox.width() < config.minBallBoxRatio * refW) ||
                        (refH != null && validBallBox.height() < config.minBallBoxRatio * refH)
                )

        if (isLowConfidence && validBallBox != null) {
            log(
                "ts=$timestampMs state=$state lowConfidence=true " +
                        "w=${fmt(validBallBox.width())} refW=${fmt(refW ?: 0f)} " +
                        "h=${fmt(validBallBox.height())} refH=${fmt(refH ?: 0f)}"
            )
        }

        val prevReliable = reliableHistory.lastOrNull()
        val usablePrev = prevReliable?.takeIf {
            timestampMs - it.timestampMs in 1L..config.maxSegmentGapMs
        }

        // Detecta frame duplicado (comum em vídeos VFR decodificados a passo fixo de 33ms):
        // evita zerar vx/vy artificialmente no meio da trajetória
        val isDuplicateFrame = validBallBox != null && !isLowConfidence && usablePrev != null &&
                abs(validBallBox.centerX() - usablePrev.x) < 0.25f &&
                abs(validBallBox.centerY() - usablePrev.y) < 0.25f &&
                abs(validBallBox.width() - usablePrev.width) < 0.5f &&
                abs(validBallBox.height() - usablePrev.height) < 0.5f

        val currentReliable: BallSample? = if (validBallBox != null && !isLowConfidence) {
            val cx = validBallBox.centerX()
            val cy = validBallBox.centerY()
            if (isDuplicateFrame && usablePrev != null) {
                // Preserva a velocidade do frame anterior sem poluir o histórico com (0, 0)
                usablePrev.copy(timestampMs = timestampMs)
            } else {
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
                    timestampMs = timestampMs,
                    x = cx,
                    y = cy,
                    width = validBallBox.width(),
                    height = validBallBox.height(),
                    vx = vx,
                    vy = vy
                )
                pushReliable(sample)
                // Calibra a mediana de tamanho apenas no plano de profundidade próximo ao aro
                val inArmHoriz = abs(cx - g.rimCenterX) <= g.armZone.width() / 2f
                if (cy < g.rimY && inArmHoriz && (ballRatio ?: 1f) <= config.maxBallToRimRatio) {
                    updateSizeReference(validBallBox.width(), validBallBox.height())
                }
                sample
            }
        } else {
            null
        }

        // 3) Executa a máquina de estados
        var output: Result? = null
        var effectivePrev = usablePrev

        // Permite sair de COOLDOWN e já processar o mesmo frame caso o cooldown tenha expirado
        if (currentState == State.COOLDOWN) {
            if (lastShotWasMiss &&
                timestampMs <= regretDeadlineMs &&
                currentReliable != null
            ) {
                val anchor = effectivePrev?.toPoint() ?: lastCrossingPoint
                if (anchor != null) {
                    val exitEdge = detectExitEdge(anchor, currentReliable.toPoint(), g)
                    if (exitEdge == ExitEdge.BOTTOM) {
                        makes++
                        lastShotWasMiss = false
                        lastExitEdge = ExitEdge.BOTTOM
                        lastVerdictColor = VerdictColor.MAKE
                        lastScore = maxOf(lastScore, config.makeScoreThreshold)
                        lastReason = "PROMOTED_TO_MAKE(bottom_exit_in_regret_window)"
                        log(
                            "ts=$timestampMs state=COOLDOWN result=PROMOTED_TO_MAKE " +
                                    "xInterp=${fmt(lastCrossingX)} exitEdge=BOTTOM reason=$lastReason"
                        )
                        val origin = lastFinalizedOrigin
                        output = Result(
                            attempted = false,
                            made = true,
                            crossingX = lastCrossingX,
                            state = state,
                            score = lastScore,
                            exitEdge = ExitEdge.BOTTOM,
                            promotedFromMiss = true,
                            reason = lastReason,
                            originX = origin?.x ?: lastCrossingX,
                            originY = origin?.y ?: g.rimY
                        )
                    }
                }
            }

            if (output == null && timestampMs >= cooldownUntilMs) {
                log("ts=$timestampMs state=COOLDOWN->IDLE")
                currentState = State.IDLE
                lastShotWasMiss = false
                rimTouchCandidate = null
                effectivePrev = null
                reliableHistory.clear()
                if (currentReliable != null) {
                    pushReliable(currentReliable)
                }
            }
        }

        if (output == null) {
            when (currentState) {
                State.IDLE -> {
                    if (currentReliable != null) {
                        // Caso 1 (baixo FPS / salto entre frames): cruzou rimY direto vindo de cima
                        if (effectivePrev != null &&
                            effectivePrev.y <= g.rimY &&
                            currentReliable.y > g.rimY
                        ) {
                            output = handleDownwardRimCrossing(
                                timestampMs = timestampMs,
                                prev = effectivePrev,
                                curr = currentReliable,
                                g = g,
                                fromState = "IDLE"
                            )
                        } else if (currentReliable.y < g.rimY &&
                            abs(currentReliable.x - g.rimCenterX) <= g.armZone.width() / 2f
                        ) {
                            startArmed(timestampMs, g, currentReliable)
                        }
                    }
                }

                State.ARMED -> {
                    if (timestampMs - armedAtMs > config.armTimeoutMs) {
                        log("ts=$timestampMs state=ARMED->IDLE reason=arm_timeout")
                        resetAttemptAndGoIdle()
                    } else if (currentReliable != null) {
                        // Bola de tabela (bank shot): inversão brusca de vx acima do aro mantém ARMED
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

                        // Cruzamento descendente na linha superior do aro
                        if (usablePrev != null &&
                            usablePrev.y <= g.rimY &&
                            currentReliable.y > g.rimY
                        ) {
                            output = handleDownwardRimCrossing(
                                timestampMs = timestampMs,
                                prev = usablePrev,
                                curr = currentReliable,
                                g = g,
                                fromState = "ARMED"
                            )
                        } else {
                            // Detecta rebote no topo do aro (clank) sem o centro da bola descer abaixo de rimY
                            val bounceTriggered = checkRimTopBounce(timestampMs, usablePrev, currentReliable, g)
                            if (!bounceTriggered &&
                                abs(currentReliable.x - g.rimCenterX) > g.armZone.width() * 0.75f
                            ) {
                                log("ts=$timestampMs state=ARMED->IDLE reason=left_arm_corridor")
                                resetAttemptAndGoIdle()
                            }
                        }
                    } else if (validBallBox == null && usablePrev != null) {
                        // Sumiço súbito logo acima da boca do aro vindo em queda -> entra em observação
                        val closeAboveRim = usablePrev.y in (g.rimY - 1.1f * g.rimWidth)..g.rimY
                        val movingDown = usablePrev.vy > 0.35f * g.rimWidth
                        if (closeAboveRim && movingDown) {
                            val dtProj = (g.rimY - usablePrev.y) / usablePrev.vy
                            val projX = usablePrev.x + usablePrev.vx * dtProj
                            val nearEntry = projX in (g.entryLeft - 0.35f * g.rimWidth)..(g.entryRight + 0.35f * g.rimWidth)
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
                        val distToRim = hypot(
                            currentReliable.x - g.rimCenterX,
                            currentReliable.y - g.rimY
                        )
                        val pausedOnRim = !isDuplicateFrame &&
                                distToRim <= config.rimProximityRadiusRatio * g.rimWidth &&
                                abs(currentReliable.vy) <= config.lowVyRatioPerSec * g.rimWidth

                        if (!pausedOnRim) {
                            atRimElapsedMs += dtFrameMs
                        }

                        // Se a bola quicou no aro e voltou a entrar limpo pela boca do aro (shooter's bounce)
                        if (usablePrev != null &&
                            usablePrev.y <= g.rimY &&
                            currentReliable.y > g.rimY
                        ) {
                            val frac = ((g.rimY - usablePrev.y) / (currentReliable.y - usablePrev.y))
                                .coerceIn(0f, 1f)
                            val reEntryX = usablePrev.x + (currentReliable.x - usablePrev.x) * frac
                            if (reEntryX in g.entryLeft..g.entryRight) {
                                entryAlignedScored = true
                                fastEscapePenalized = false
                                lastCrossingX = reEntryX
                                lastCrossingPoint = PointF(reEntryX, g.rimY)
                                lastScore = computeScore()
                                log(
                                    "ts=$timestampMs state=AT_RIM re_entry_aligned " +
                                            "xInterp=${fmt(reEntryX)} score=$lastScore/${config.makeScoreThreshold}"
                                )
                            }
                        }

                        // Checa frenagem lateral pela rede enquanto cai dentro da coluna do aro
                        checkLateralBrake(currentReliable, isDuplicateFrame, g)

                        // Avalia segmento de saída do funil (usa último confiável ou ponto de cruzamento se houve oclusão)
                        val segStart = usablePrev?.toPoint() ?: lastCrossingPoint
                        if (segStart != null) {
                            output = evaluateFunnelSegment(
                                timestampMs = timestampMs,
                                prevPt = segStart,
                                curr = currentReliable,
                                isDuplicate = isDuplicateFrame,
                                g = g
                            )
                        }

                        // Finalização antecipada quando a bola já deixou claramente a área do aro/rede
                        if (output == null) {
                            output = checkEarlyAtRimFinalization(timestampMs, currentReliable, g)
                        }
                    } else {
                        // Sem detecção ou caixa achatada: relógio corre e checa projeção na rede
                        atRimElapsedMs += dtFrameMs
                        val anchor = usablePrev ?: reliableHistory.lastOrNull()
                        if (anchor != null) {
                            checkOcclusionProjection(timestampMs, anchor, g)
                        }
                    }

                    if (output == null) {
                        val timeoutMs = (config.timeoutSeconds * 1000f).toLong()
                        val maxAtRimMs = (config.maxAtRimSeconds * 1000f).toLong()
                        if (atRimElapsedMs >= timeoutMs || atRimTotalMs >= maxAtRimMs) {
                            val timeoutReason = if (atRimElapsedMs >= timeoutMs) "timeout" else "max_at_rim_safety"
                            output = finalizeShot(timestampMs, g, timeoutReason)
                        }
                    }
                }

                State.COOLDOWN -> {
                    // Já tratado acima
                }
            }
        }

        updateDebugSnapshot(g, ballRatio)
        return output
    }

    private fun handleDownwardRimCrossing(
        timestampMs: Long,
        prev: BallSample,
        curr: BallSample,
        g: Geometry,
        fromState: String
    ): Result? {
        val fraction = ((g.rimY - prev.y) / (curr.y - prev.y)).coerceIn(0f, 1f)
        val crossingX = prev.x + (curr.x - prev.x) * fraction
        val withinCorridor = abs(crossingX - g.rimCenterX) <= g.shotCorridorHalfW

        if (!withinCorridor) {
            if (fromState == "ARMED") {
                log(
                    "ts=$timestampMs state=ARMED->IDLE reason=outside_shot_corridor " +
                            "xInterp=${fmt(crossingX)} rimCenterX=${fmt(g.rimCenterX)}"
                )
                resetAttemptAndGoIdle()
            }
            return null
        }

        val dtMs = timestampMs - prev.timestampMs
        // Em baixos FPS (ou salto com oclusão), a curvatura parabólica da gravidade pode deslocar
        // a interpolação linear; se a bola já pousou dentro da rede, considera entrada alinhada
        val currInsideNetColumn = curr.x in g.entryLeft..g.entryRight &&
                curr.y in g.rimY..(g.funnelBottomY + 0.5f * g.rimWidth)
        val linearAligned = crossingX in g.entryLeft..g.entryRight
        val lowFpsParabolicAligned = dtMs >= 100L && currInsideNetColumn &&
                abs(crossingX - g.rimCenterX) <= g.rimWidth * 1.15f
        val longGapCrossesCenterBottom = dtMs >= 300L &&
                detectExitEdge(prev.toPoint(), curr.toPoint(), g) == ExitEdge.BOTTOM &&
                abs(crossingX - g.rimCenterX) <= g.rimWidth * 0.95f

        val alignedEntry = linearAligned || lowFpsParabolicAligned || longGapCrossesCenterBottom

        enterAtRim(
            timestampMs = timestampMs,
            crossingX = crossingX,
            alignedEntry = alignedEntry,
            entryVx = estimateEntryVx(curr.vx),
            g = g,
            prevSample = prev,
            currSample = curr,
            reasonTag = if (fromState == "IDLE") "direct_rim_crossing" else "rim_crossing"
        )

        checkLateralBrake(curr, isDuplicate = false, g = g)

        // Testa já neste frame caso a bola rápida (ou em baixo FPS) tenha cruzado o funil inteiro de uma vez
        val funnelOut = evaluateFunnelSegment(
            timestampMs = timestampMs,
            prevPt = prev.toPoint(),
            curr = curr,
            isDuplicate = false,
            g = g
        )
        return funnelOut ?: checkEarlyAtRimFinalization(timestampMs, curr, g)
    }

    /**
     * Detecta um rebote no topo do aro (clank) quando a bola desce encostando no aro
     * e inverte bruscamente para cima sem que seu centro desça abaixo de hoop.top.
     */
    private fun checkRimTopBounce(
        timestampMs: Long,
        prev: BallSample?,
        curr: BallSample,
        g: Geometry
    ): Boolean {
        val candidate = rimTouchCandidate
        if (candidate != null) {
            if (timestampMs - candidate.timestampMs > 450L) {
                rimTouchCandidate = null
            } else {
                // Bola inverteu para cima ou quicou lateralmente para trás após descer até o topo do aro
                // -> entra em AT_RIM para decidir MAKE (shooter's bounce / tabela) ou MISS (clank)
                val bouncedUp = curr.vy < -0.35f * g.rimWidth && curr.y < candidate.y - 0.05f * g.rimWidth
                val bouncedBackSideways = candidate.vx * curr.vx < 0f &&
                        abs(curr.vx - candidate.vx) > 0.9f * g.rimWidth &&
                        curr.y <= g.rimY + 0.15f * g.rimWidth
                if (bouncedUp || bouncedBackSideways) {
                    rimTouchCandidate = null
                    enterAtRim(
                        timestampMs = timestampMs,
                        crossingX = candidate.x,
                        alignedEntry = false,
                        entryVx = estimateEntryVx(candidate.vx),
                        g = g,
                        prevSample = candidate,
                        currSample = curr,
                        reasonTag = if (bouncedUp) "rim_top_bounce" else "rim_side_deflection"
                    )
                    return true
                }
            }
        }

        val nearRimHoriz = abs(curr.x - g.rimCenterX) <= g.rimWidth * 0.85f
        val touchingRimTop = curr.y in (g.rimY - 0.55f * g.rimWidth)..g.rimY
        val descending = curr.vy > 0.30f * g.rimWidth || (prev != null && curr.y > prev.y)

        if (nearRimHoriz && touchingRimTop && descending) {
            val existing = rimTouchCandidate
            if (existing == null || curr.y >= existing.y) {
                rimTouchCandidate = curr
            }
        }
        return false
    }

    private fun startArmed(timestampMs: Long, g: Geometry, sample: BallSample) {
        currentState = State.ARMED
        armedAtMs = timestampMs
        rimTouchCandidate = null
        clearAttemptFlags()
        lastVerdictColor = VerdictColor.NONE
        lastExitEdge = ExitEdge.NONE
        lastScore = 0
        lastReason = "armed"
        log(
            "ts=$timestampMs state=IDLE->ARMED ball=(${fmt(sample.x)},${fmt(sample.y)}) " +
                    "rimY=${fmt(g.rimY)} rimWidth=${fmt(g.rimWidth)} preset=${config.name}"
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
        atRimEnteredMs = timestampMs
        atRimElapsedMs = 0L
        atRimTotalMs = 0L
        rimTouchCandidate = null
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
                    "xInterp=${fmt(crossingX)} entry=[${fmt(g.entryLeft)},${fmt(g.entryRight)}] " +
                    "vxIn=${fmt(vxIn)} score=$lastScore/${config.makeScoreThreshold}"
        )
    }

    private fun checkLateralBrake(curr: BallSample, isDuplicate: Boolean, g: Geometry) {
        if (lateralBrakeScored || isDuplicate) return
        val minVxIn = config.minVxInRatioPerSec * g.rimWidth
        if (abs(vxIn) < minVxIn) return

        val belowRimInNet = curr.y >= g.rimY + 0.35f * g.rimWidth &&
                curr.y <= g.funnelBottomY + 0.6f * g.rimWidth &&
                curr.x in (g.hoopLeft - 0.30f * g.rimWidth)..(g.hoopRight + 0.30f * g.rimWidth) &&
                curr.vy > 0.25f * g.rimWidth

        if (belowRimInNet && abs(curr.vx) <= config.vxDropRatioThreshold * abs(vxIn)) {
            lateralBrakeScored = true
            lastScore = computeScore()
            log(
                "ts=${curr.timestampMs} state=AT_RIM evidence=lateral_brake " +
                        "vxIn=${fmt(vxIn)} vxNow=${fmt(curr.vx)} score=$lastScore/${config.makeScoreThreshold}"
            )
        }
    }

    private fun evaluateFunnelSegment(
        timestampMs: Long,
        prevPt: PointF,
        curr: BallSample,
        isDuplicate: Boolean,
        g: Geometry
    ): Result? {
        val edge = detectExitEdge(prevPt, curr.toPoint(), g)
        if (edge != ExitEdge.NONE) {
            lastExitEdge = edge
        }

        if (edge == ExitEdge.BOTTOM) {
            bottomExitScored = true
            if (!isDuplicate) {
                val minVxIn = config.minVxInRatioPerSec * g.rimWidth
                if (abs(vxIn) >= minVxIn && abs(curr.vx) <= config.vxDropRatioThreshold * abs(vxIn)) {
                    lateralBrakeScored = true
                }
            }
            return finalizeShot(timestampMs, g, "bottom_exit")
        }

        // Escape rápido nos primeiros 0.4s (rim-out lateral forte ou rebote alto para fora)
        if (!fastEscapePenalized && !isDuplicate && atRimTotalMs <= 400L) {
            val fastSideEscape = (edge == ExitEdge.LEFT || edge == ExitEdge.RIGHT) &&
                    abs(curr.vx) > config.fastEscapeVxRatioPerSec * g.rimWidth &&
                    abs(curr.x - g.rimCenterX) > g.rimWidth * 0.75f
            val fastUpEscape = curr.y < g.rimY - 0.35f * g.rimWidth &&
                    curr.vy < -config.fastEscapeVyRatioPerSec * g.rimWidth &&
                    abs(curr.x - g.rimCenterX) > g.rimWidth * 0.70f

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

    /**
     * Evita travar em AT_RIM esperando timeout quando a bola já caiu muito abaixo da rede
     * ou quicou para longe do aro.
     */
    private fun checkEarlyAtRimFinalization(
        timestampMs: Long,
        curr: BallSample,
        g: Geometry
    ): Result? {
        // Caso 1: bola já caiu bem abaixo da base do funil
        val clearlyBelowFunnel = curr.y > g.funnelBottomY + 0.65f * g.rimWidth &&
                curr.vy >= -0.2f * g.rimWidth
        if (clearlyBelowFunnel) {
            // Proteção para oclusão longa: se entrou alinhada, não escapou rápido e reapareceu
            // diretamente abaixo da rede com frenagem/alinhamento, reconhece passagem pelo fundo
            if (!bottomExitScored &&
                entryAlignedScored &&
                !fastEscapePenalized &&
                curr.x in (g.funnelBottomLeft.x - 0.15f * g.rimWidth)..(g.funnelBottomRight.x + 0.15f * g.rimWidth)
            ) {
                bottomExitScored = true
                lastExitEdge = ExitEdge.BOTTOM
                return finalizeShot(timestampMs, g, "below_net_aligned")
            }
            return finalizeShot(timestampMs, g, "below_funnel_exit")
        }

        // Caso 2: bola escapou horizontalmente para longe do aro e está se afastando
        val distX = curr.x - g.rimCenterX
        val movingAwayHoriz = distX * curr.vx > 0f
        if (abs(distX) > g.rimWidth * 1.65f && movingAwayHoriz) {
            return finalizeShot(timestampMs, g, "escaped_away")
        }

        return null
    }

    private fun checkOcclusionProjection(timestampMs: Long, anchor: BallSample, g: Geometry) {
        if (occlusionScored || anchor.vy <= 0f) return
        val hitsBottom = if (anchor.y >= g.rimY) {
            val projected = PointF(anchor.x + anchor.vx * 0.8f, anchor.y + anchor.vy * 0.8f)
            segmentIntersectionT(
                anchor.toPoint(),
                projected,
                g.funnelBottomLeft,
                g.funnelBottomRight
            ) != null
        } else {
            // Antes de tocar a rede, a bola inclinada vai frear lateralmente dentro da rede:
            // basta que a projeção até a boca do aro caia dentro do aro
            val dtToRim = (g.rimY - anchor.y) / anchor.vy
            val xAtRim = anchor.x + anchor.vx * dtToRim
            dtToRim in 0f..0.45f && xAtRim in g.hoopLeft..g.hoopRight
        }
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

    private fun finalizeShot(timestampMs: Long, g: Geometry, trigger: String): Result {
        val total = computeScore()
        val made = total >= config.makeScoreThreshold
        attempts++
        if (made) makes++

        lastScore = total
        lastVerdictColor = if (made) VerdictColor.MAKE else VerdictColor.MISS
        val breakdown = buildScoreBreakdown(total, trigger)
        lastReason = breakdown

        val origin = shotOriginCandidate ?: PointF(lastCrossingX, g.rimY)
        lastFinalizedOrigin = PointF(origin.x, origin.y)
        shotOriginCandidate = null

        val resultLabel = if (made) "MAKE" else "MISS"
        log(
            "ts=$timestampMs state=AT_RIM->COOLDOWN result=$resultLabel " +
                    "xInterp=${fmt(lastCrossingX)} hoop=[${fmt(g.hoopLeft)},${fmt(g.hoopRight)}] " +
                    "rimY=${fmt(g.rimY)} rimWidth=${fmt(g.rimWidth)} " +
                    "ballRatio=${lastBallRatio?.let { fmt(it) } ?: "null"} " +
                    "vxIn=${fmt(vxIn)} exitEdge=$lastExitEdge $breakdown"
        )

        currentState = State.COOLDOWN
        cooldownUntilMs = timestampMs + (config.cooldownSeconds * 1000f).toLong()
        if (!made) {
            lastShotWasMiss = true
            regretDeadlineMs = timestampMs + (config.regretWindowSeconds * 1000f).toLong()
        } else {
            lastShotWasMiss = false
        }

        return Result(
            attempted = true,
            made = made,
            crossingX = lastCrossingX,
            state = state,
            score = total,
            exitEdge = lastExitEdge,
            promotedFromMiss = false,
            reason = breakdown,
            originX = origin.x,
            originY = origin.y
        )
    }

    private fun updateDebugSnapshot(g: Geometry, ballRatio: Float?) {
        if (!debugOverlayEnabled) return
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

    private fun updateSmoothedHoop(newBox: RectF) {
        val current = smoothedHoop
        if (current == null) {
            smoothedHoop = RectF(newBox)
            return
        }
        val jumpDist = hypot(
            newBox.centerX() - current.centerX(),
            newBox.centerY() - current.centerY()
        )
        val alpha = if (jumpDist > current.width() * 0.5f) 0.60f else 0.25f
        smoothedHoop = RectF(
            current.left + (newBox.left - current.left) * alpha,
            current.top + (newBox.top - current.top) * alpha,
            current.right + (newBox.right - current.right) * alpha,
            current.bottom + (newBox.bottom - current.bottom) * alpha
        )
    }

    private fun buildGeometry(hoop: RectF, rimWidth: Float): Geometry {
        val rimY = hoop.top
        val rimCenterX = (hoop.left + hoop.right) / 2f
        val entryMargin = config.entryMarginRatio * rimWidth
        val entryLeft = hoop.left - entryMargin
        val entryRight = hoop.right + entryMargin

        val armHalfW = (config.armZoneWidthRatio * rimWidth) / 2f
        val armZone = RectF(
            rimCenterX - armHalfW,
            rimY - config.armZoneHeightRatio * rimWidth,
            rimCenterX + armHalfW,
            rimY
        )

        val funnelCenterX = rimCenterX + config.funnelOffsetXRatio * rimWidth
        val topHalfW = (config.funnelTopWidthRatio * rimWidth) / 2f
        val bottomHalfW = (config.funnelBottomWidthRatio * rimWidth) / 2f
        val bottomY = rimY + config.funnelHeightRatio * rimWidth

        return Geometry(
            hoopLeft = hoop.left,
            hoopRight = hoop.right,
            rimY = rimY,
            rimWidth = rimWidth,
            rimCenterX = rimCenterX,
            entryLeft = entryLeft,
            entryRight = entryRight,
            shotCorridorHalfW = (config.shotCorridorWidthRatio * rimWidth) / 2f,
            armZone = armZone,
            funnelTopLeft = PointF(funnelCenterX - topHalfW, rimY),
            funnelTopRight = PointF(funnelCenterX + topHalfW, rimY),
            funnelBottomLeft = PointF(funnelCenterX - bottomHalfW, bottomY),
            funnelBottomRight = PointF(funnelCenterX + bottomHalfW, bottomY),
            funnelBottomY = bottomY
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
                if (t > bestT) {
                    bestT = t
                    bestEdge = ExitEdge.TOP
                }
            }
        }
        if (p2.x < p1.x) {
            segmentIntersectionT(p1, p2, g.funnelTopLeft, g.funnelBottomLeft)?.let { t ->
                if (t > bestT) {
                    bestT = t
                    bestEdge = ExitEdge.LEFT
                }
            }
        }
        if (p2.x > p1.x) {
            segmentIntersectionT(p1, p2, g.funnelTopRight, g.funnelBottomRight)?.let { t ->
                if (t > bestT) {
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
        if (abs(denom) < 1e-5f) return null

        val qpx = p3.x - p1.x
        val qpy = p3.y - p1.y
        val t = (qpx * dy2 - qpy * dx2) / denom
        val u = (qpx * dy1 - qpy * dx1) / denom
        return if (t in 0f..1f && u in 0f..1f) t else null
    }

    private fun estimateEntryVx(fallbackVx: Float): Float {
        val recent = reliableHistory.toList().takeLast(3).map { it.vx }.filter { it != 0f }
        return if (recent.isNotEmpty()) recent.average().toFloat() else fallbackVx
    }

    private fun pushReliable(sample: BallSample) {
        reliableHistory.addLast(sample)
        while (reliableHistory.size > MAX_HISTORY_SIZE) {
            reliableHistory.removeFirst()
        }
    }

    private fun updateSizeReference(w: Float, h: Float) {
        val curW = medianOf(refWidths)
        val curH = medianOf(refHeights)
        if (refWidths.size >= 3 && curW != null && w < 0.45f * curW) return
        if (refHeights.size >= 3 && curH != null && h < 0.45f * curH) return

        refWidths.addLast(w)
        refHeights.addLast(h)
        while (refWidths.size > MAX_SIZE_REF_SAMPLES) refWidths.removeFirst()
        while (refHeights.size > MAX_SIZE_REF_SAMPLES) refHeights.removeFirst()
    }

    private fun medianOf(values: ArrayDeque<Float>): Float? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2f
        }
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
        rimTouchCandidate = null
        clearAttemptFlags()
        lastVerdictColor = VerdictColor.NONE
        reliableHistory.clear()
    }

    private fun resetTracking() {
        resetAttemptAndGoIdle()
        lastShotWasMiss = false
        shotOriginCandidate = null
        atRimElapsedMs = 0L
        atRimTotalMs = 0L
        cooldownUntilMs = 0L
        regretDeadlineMs = 0L
    }

    private fun log(message: String) {
        logger(message)
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)
    private fun fmtPt(point: PointF): String = "(${fmt(point.x)},${fmt(point.y)})"

    companion object {
        const val TAG = "MarcaAI"
        private const val MAX_HISTORY_SIZE = 6
        private const val MAX_SIZE_REF_SAMPLES = 10
    }
}
