package com.marcaai.app.ai

import android.graphics.PointF
import android.graphics.RectF
import com.marcaai.app.court.CourtCalibration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShotCounterTest {

    private fun ballAt(cx: Float, cy: Float, size: Float = 42f): RectF {
        val half = size / 2f
        return RectF(cx - half, cy - half, cx + half, cy + half)
    }

    private fun newCounter(
        config: ShotCounter.ShotCounterConfig = ShotCounter.ShotCounterConfig.DEFAULT
    ): ShotCounter = ShotCounter(config = config, logger = {})

    /**
     * Reproduz fielmente a trajetória capturada no logcat real do dispositivo
     * (vídeo 720x1280, cesta com jitter de largura 84.67 -> 76.50, oclusão de 3 frames
     * na rede, frames duplicados VFR em t=899 e t=1599, saída inclinada com frenagem lateral).
     */
    @Test
    fun realDeviceLogcatAngledSwishWithOcclusion_countsAsMake() {
        val counter = newCounter()
        val hoopWide = RectF(48f, 413.33f, 48f + 84.67f, 480f)
        val hoopJitter = RectF(51.99f, 413.45f, 128.49f, 480f)

        val frames: List<Triple<Long, RectF?, RectF>> = listOf(
            Triple(166L, ballAt(600f, 334f), hoopWide),
            Triple(199L, ballAt(579f, 317f), hoopWide),
            Triple(233L, ballAt(556f, 301f), hoopWide),
            Triple(266L, ballAt(535f, 286f), hoopWide),
            Triple(299L, ballAt(515f, 272f), hoopWide),
            Triple(333L, ballAt(495f, 260f), hoopWide),
            Triple(366L, ballAt(476f, 251f), hoopWide),
            Triple(399L, ballAt(457f, 245f), hoopWide),
            Triple(433L, ballAt(438f, 238f), hoopWide),
            Triple(466L, ballAt(420f, 233f), hoopWide),
            Triple(499L, ballAt(402f, 231f), hoopWide),
            Triple(533L, ballAt(385f, 229f), hoopWide),
            Triple(566L, ballAt(369f, 229f), hoopWide),
            Triple(599L, ballAt(352f, 230f), hoopWide),
            Triple(633L, ballAt(336f, 232f), hoopWide),
            Triple(666L, ballAt(320f, 236f), hoopWide),
            Triple(699L, ballAt(303f, 240f), hoopWide),
            Triple(733L, ballAt(287f, 247f), hoopWide),
            Triple(766L, ballAt(271f, 254f), hoopWide),
            Triple(799L, ballAt(254f, 263f), hoopWide),
            Triple(833L, ballAt(240f, 272f), hoopWide),
            Triple(866L, ballAt(223f, 283f), hoopWide),
            Triple(899L, ballAt(223f, 283f), hoopWide), // frame duplicado VFR
            Triple(933L, ballAt(192f, 308f), hoopWide),
            Triple(966L, ballAt(176.21f, 322.56f), hoopWide),
            Triple(999L, ballAt(160f, 338f), hoopWide),
            Triple(1033L, ballAt(144f, 354f), hoopWide),
            Triple(1066L, ballAt(130f, 373f), hoopJitter),
            Triple(1099L, ballAt(117.50f, 387.78f), hoopJitter),
            Triple(1133L, null, hoopJitter), // oclusão no aro/rede
            Triple(1166L, null, hoopJitter),
            Triple(1199L, null, hoopJitter),
            Triple(1233L, ballAt(61f, 476f), hoopJitter),
            Triple(1266L, ballAt(58f, 491f), hoopJitter),
            Triple(1299L, ballAt(55f, 504f), hoopJitter),
            Triple(1333L, ballAt(51f, 520f), hoopJitter),
            Triple(1366L, ballAt(47f, 538f), hoopJitter),
            Triple(1399L, ballAt(43f, 558f), hoopJitter),
            Triple(1433L, ballAt(40f, 577f), hoopJitter),
            Triple(1466L, ballAt(36f, 601f), hoopJitter),
            Triple(1499L, ballAt(32f, 623f), hoopJitter),
            Triple(1533L, ballAt(27f, 649f), hoopJitter),
            Triple(1566L, ballAt(22f, 675f), hoopJitter),
            Triple(1599L, ballAt(22f, 675f), hoopJitter), // frame duplicado VFR
            Triple(1633L, ballAt(19f, 701f), hoopJitter),
            Triple(1666L, ballAt(17f, 730f), hoopJitter),
            Triple(1699L, ballAt(14f, 760f), hoopJitter)
        )

        var lastResult: ShotCounter.Result? = null
        for ((ts, ball, hoop) in frames) {
            val res = counter.update(ts, ball, hoop)
            if (res != null) lastResult = res
        }

        assertNotNull("Arremesso deveria ter sido contabilizado", lastResult)
        assertTrue("Arremesso real deveria ser MAKE", lastResult!!.made)
        assertEquals(1, counter.attempts)
        assertEquals(1, counter.makes)
    }

    /**
     * Simula a câmera ao vivo (RecordingActivity) a ~3.3 FPS (~300ms por frame),
     * inclusive com salto direto de IDLE -> abaixo do aro e 1 frame ocluído (600ms de gap).
     */
    @Test
    fun lowFpsLiveCamera_countsMakeEvenWithFrameJumpAndOcclusion() {
        val hoop = RectF(52f, 413f, 128f, 480f) // width=76, centerX=90

        // Fase 1: salto direto de acima do aro para saída da rede (dt=300ms)
        val c1 = newCounter()
        c1.update(100L, ballAt(385f, 229f), hoop)
        c1.update(400L, ballAt(240f, 272f), hoop)
        c1.update(700L, ballAt(144f, 354f), hoop)
        val r1 = c1.update(1000L, ballAt(58f, 495f), hoop)
        assertNotNull(r1)
        assertTrue(r1!!.made)
        assertEquals(1, c1.attempts)
        assertEquals(1, c1.makes)

        // Fase 2: bola sai de fora da armZone (IDLE) e cruza direto para baixo do aro (dt=300ms)
        val c2 = newCounter()
        c2.update(100L, ballAt(260f, 290f), hoop) // fora de armZone? centerX=90, halfW=136.8 -> 260 > 226.8 -> IDLE
        c2.update(400L, ballAt(88f, 455f), hoop)  // já dentro da rede
        val r2 = c2.update(700L, ballAt(84f, 520f), hoop)
        assertNotNull(r2)
        assertTrue(r2!!.made)
        assertEquals(1, c2.attempts)
        assertEquals(1, c2.makes)

        // Fase 3: 1 frame perdido/ocluído a 3.3 FPS (gap de 600ms)
        val c3 = newCounter()
        c3.update(100L, ballAt(385f, 229f), hoop)
        c3.update(400L, ballAt(240f, 272f), hoop)
        c3.update(700L, null, hoop) // oclusão no aro
        val r3 = c3.update(1000L, ballAt(62f, 535f), hoop)
        assertNotNull(r3)
        assertTrue(r3!!.made)
        assertEquals(1, c3.attempts)
        assertEquals(1, c3.makes)
    }

    @Test
    fun straightSwish_countsAsMake() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f) // width=80, centerX=340, rimY=300

        var result: ShotCounter.Result? = null
        val ys = listOf(180f, 210f, 245f, 280f, 315f, 350f, 390f, 430f)
        ys.forEachIndexed { idx, y ->
            val r = counter.update((idx + 1) * 33L, ballAt(340f, y), hoop)
            if (r != null) result = r
        }

        assertNotNull(result)
        assertTrue(result!!.made)
        assertEquals(1, counter.attempts)
        assertEquals(1, counter.makes)
    }

    /**
     * Bola bate no topo do aro (clank) e quica para cima/longe sem que o centro desça abaixo de hoop.top.
     * Deve contabilizar 1 tentativa (ERRO).
     */
    @Test
    fun rimTopBounceMiss_countsAsAttemptMiss() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f) // width=80, centerX=340, rimY=300

        val points = listOf(
            PointF(460f, 200f),
            PointF(420f, 220f),
            PointF(385f, 250f),
            PointF(355f, 282f), // encosta no topo do aro (centerY=282, rimY=300)
            PointF(375f, 255f), // quica para cima e para a direita
            PointF(410f, 230f),
            PointF(450f, 220f),
            PointF(495f, 230f)  // escapa para longe (> 1.65 * rimWidth)
        )

        var result: ShotCounter.Result? = null
        points.forEachIndexed { idx, pt ->
            val r = counter.update((idx + 1) * 40L, ballAt(pt.x, pt.y), hoop)
            if (r != null) result = r
        }

        assertNotNull("Rebote no topo do aro deve contabilizar tentativa", result)
        assertFalse("Rebote para fora deve ser ERRO", result!!.made)
        assertEquals(1, counter.attempts)
        assertEquals(0, counter.makes)
    }

    /**
     * Bola quica no topo do aro, sobe levemente e depois cai limpa dentro da cesta (shooter's bounce).
     */
    @Test
    fun shootersBounceMake_countsAsMake() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f)

        val points = listOf(
            PointF(440f, 210f),
            PointF(395f, 245f),
            PointF(360f, 282f), // toca no aro
            PointF(350f, 255f), // quica para cima sobre a cesta
            PointF(345f, 240f),
            PointF(342f, 265f), // volta a cair
            PointF(340f, 295f),
            PointF(340f, 330f), // entra no aro
            PointF(340f, 385f)  // sai pelo fundo do funil
        )

        var result: ShotCounter.Result? = null
        points.forEachIndexed { idx, pt ->
            val r = counter.update((idx + 1) * 40L, ballAt(pt.x, pt.y), hoop)
            if (r != null) result = r
        }

        assertNotNull(result)
        assertTrue("Shooter's bounce que cai na rede deve ser MAKE", result!!.made)
        assertEquals(1, counter.attempts)
        assertEquals(1, counter.makes)
    }

    @Test
    fun airballInsideShotCorridor_countsAsMiss() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f) // rimCenterX=340, rimWidth=80

        // Passa ~90px à direita do centro (fora de entryRight=397.6, dentro de shotCorridor=460)
        val points = listOf(
            PointF(430f, 210f),
            PointF(430f, 255f),
            PointF(430f, 295f),
            PointF(430f, 340f),
            PointF(430f, 395f),
            PointF(430f, 450f)
        )

        var result: ShotCounter.Result? = null
        points.forEachIndexed { idx, pt ->
            val r = counter.update((idx + 1) * 40L, ballAt(pt.x, pt.y), hoop)
            if (r != null) result = r
        }

        assertNotNull("Airball próximo ao aro deve contar como tentativa", result)
        assertFalse("Airball deve ser ERRO", result!!.made)
        assertEquals(1, counter.attempts)
        assertEquals(0, counter.makes)
    }

    @Test
    fun dribblingBelowHoopAndFarPass_doNotCountAttempts() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f)

        // Drible abaixo do aro
        for (i in 1..10) {
            val y = if (i % 2 == 0) 520f else 620f
            counter.update(i * 60L, ballAt(340f, y), hoop)
        }
        // Passe longe da cesta
        for (i in 11..18) {
            counter.update(i * 60L, ballAt(600f, 200f + (i - 11) * 40f), hoop)
        }

        assertEquals(0, counter.attempts)
        assertEquals(0, counter.makes)
    }

    @Test
    fun shortVideoEndingInAtRim_flushFinalizesAttempt() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f)

        counter.update(33L, ballAt(340f, 240f), hoop)
        counter.update(66L, ballAt(340f, 285f), hoop)
        counter.update(99L, ballAt(340f, 325f), hoop) // entrou em AT_RIM e o vídeo acabou!
        assertEquals("at_rim", counter.state)
        assertEquals(0, counter.attempts)

        val flushed = counter.flush(99L)
        assertNotNull(flushed)
        assertEquals(1, counter.attempts)
    }

    @Test
    fun promoteLastShotToMakeInTracker_doesNotDoubleCountAttempt() {
        val calibration = CourtCalibration(
            listOf(
                PointF(0.1f, 0.1f),
                PointF(0.9f, 0.1f),
                PointF(0.9f, 0.9f),
                PointF(0.1f, 0.9f)
            )
        )
        val tracker = ShotTracker(calibration)
        val (zone, pt) = calibration.mapNormalizedScreenToZone(0.5f, 0.7f)
        tracker.recordShot(made = false, zone = zone, courtX = pt.x, courtY = pt.y, timestampMs = 1000L)
        assertEquals(1, tracker.overallAttempted)
        assertEquals(0, tracker.overallMade)

        val promoted = tracker.promoteLastShotToMake(1200L)
        assertNotNull(promoted)
        assertTrue(promoted!!.made)
        assertEquals(1, tracker.overallAttempted)
        assertEquals(1, tracker.overallMade)
        assertEquals(1, tracker.currentOverallStreak)
    }

    @Test
    fun rimFrontKickbackMiss_countsAsAttemptMiss() {
        val counter = newCounter()
        val hoop = RectF(300f, 300f, 380f, 360f) // rimCenterX=340, rimWidth=80

        val points = listOf(
            PointF(460f, 220f),
            PointF(420f, 250f),
            PointF(380f, 285f), // bate no aro frontal vindo da direita
            PointF(415f, 290f), // quica para trás quase horizontalmente
            PointF(455f, 310f),
            PointF(500f, 345f)  // afasta-se além de 1.65 * rimWidth
        )

        var result: ShotCounter.Result? = null
        points.forEachIndexed { idx, pt ->
            val r = counter.update((idx + 1) * 40L, ballAt(pt.x, pt.y), hoop)
            if (r != null) result = r
        }

        assertNotNull("Rebote frontal no aro deve contabilizar tentativa", result)
        assertFalse("Rebote para fora deve ser ERRO", result!!.made)
        assertEquals(1, counter.attempts)
        assertEquals(0, counter.makes)
    }

    @Test
    fun consecutiveShotsWithHighShotSensitivity_countsBoth() {
        val config = ShotCounter.ShotCounterConfig.fromSettings(
            highShotSensitivity = true,
            highMakeSensitivity = false
        )
        val counter = newCounter(config)
        val hoop = RectF(300f, 300f, 380f, 360f)

        // Arremesso 1 (MAKE) em t=33..264
        listOf(180f, 220f, 260f, 295f, 330f, 370f, 410f).forEachIndexed { idx, y ->
            counter.update((idx + 1) * 33L, ballAt(340f, y), hoop)
        }
        assertEquals(1, counter.attempts)
        assertEquals(1, counter.makes)

        // Arremesso 2 (MISS) logo após cooldown curto (0.65s -> t=1100ms)
        listOf(210f, 255f, 295f, 340f, 395f, 450f).forEachIndexed { idx, y ->
            counter.update(1100L + idx * 40L, ballAt(430f, y), hoop)
        }
        assertEquals(2, counter.attempts)
        assertEquals(1, counter.makes)
    }
}
