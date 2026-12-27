package app.schoolflow

import androidx.compose.ui.geometry.Offset
import app.schoolflow.ui.computeDynamicsLineBounds
import app.schoolflow.ui.computeMonotoneCubicControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Release247DynamicsTest {

    @Test
    fun versionIs247AlphaV81() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun emptyPointsProduceNoLineGeometry() {
        assertNull(computeDynamicsLineBounds(emptyList(), leftX = 10f, rightX = 310f))
        assertTrue(computeMonotoneCubicControls(emptyList(), minY = 10f, maxY = 150f).isEmpty())
    }

    @Test
    fun singlePointExtendsHorizontallyAcrossFullPlotWidthAtExactLevel() {
        val mid = Offset(160f, 64f)
        val bounds = computeDynamicsLineBounds(listOf(mid), leftX = 10f, rightX = 310f)
        assertNotNull(bounds)
        assertEquals(10f, bounds!!.leftX, 0.001f)
        assertEquals(310f, bounds.rightX, 0.001f)
        assertEquals(64f, bounds.startY, 0.001f)
        assertEquals(64f, bounds.endY, 0.001f)
        assertTrue(bounds.hasLeftExtension)
        assertTrue(bounds.hasRightExtension)
        assertTrue(computeMonotoneCubicControls(listOf(mid), minY = 10f, maxY = 150f).isEmpty())

        val onLeftEdge = computeDynamicsLineBounds(listOf(Offset(10f, 40f)), leftX = 10f, rightX = 310f)!!
        assertFalse(onLeftEdge.hasLeftExtension)
        assertTrue(onLeftEdge.hasRightExtension)

        val onRightEdge = computeDynamicsLineBounds(listOf(Offset(310f, 90f)), leftX = 10f, rightX = 310f)!!
        assertTrue(onRightEdge.hasLeftExtension)
        assertFalse(onRightEdge.hasRightExtension)
    }

    @Test
    fun twoPointsWithEdgeExtensionsUseSmoothHorizontalEndTangentsWithoutOvershoot() {
        val pts = listOf(Offset(80f, 110f), Offset(220f, 50f))
        val bounds = computeDynamicsLineBounds(pts, leftX = 10f, rightX = 310f)!!
        assertEquals(110f, bounds.startY, 0.001f)
        assertEquals(50f, bounds.endY, 0.001f)
        assertTrue(bounds.hasLeftExtension)
        assertTrue(bounds.hasRightExtension)

        val segments = computeMonotoneCubicControls(
            points = pts,
            minY = 10f,
            maxY = 150f,
            zeroStartTangent = bounds.hasLeftExtension,
            zeroEndTangent = bounds.hasRightExtension
        )
        assertEquals(1, segments.size)
        val seg = segments.single()
        assertFalse(seg.isLinear)
        assertEquals(110f, seg.c1.y, 0.001f)
        assertEquals(50f, seg.c2.y, 0.001f)
        assertTrue(seg.c1.x > pts[0].x && seg.c2.x < pts[1].x)
    }

    @Test
    fun manyPointsAndSameDayGapsNeverOvershootOrDivideByZero() {
        val pts = listOf(
            Offset(40f, 100f),
            Offset(40f, 40f),
            Offset(180f, 80f),
            Offset(240f, 30f),
            Offset(280f, 95f)
        )
        val bounds = computeDynamicsLineBounds(pts, leftX = 10f, rightX = 310f)!!
        assertEquals(100f, bounds.startY, 0.001f)
        assertEquals(95f, bounds.endY, 0.001f)

        val segments = computeMonotoneCubicControls(
            points = pts,
            minY = 10f,
            maxY = 150f,
            zeroStartTangent = bounds.hasLeftExtension,
            zeroEndTangent = bounds.hasRightExtension
        )
        assertEquals(pts.size - 1, segments.size)
        assertTrue(segments[0].isLinear)
        segments.forEach { seg ->
            val minSeg = minOf(seg.p0.y, seg.p1.y)
            val maxSeg = maxOf(seg.p0.y, seg.p1.y)
            assertTrue(seg.c1.y in (minSeg - 0.01f)..(maxSeg + 0.01f))
            assertTrue(seg.c2.y in (minSeg - 0.01f)..(maxSeg + 0.01f))
        }
    }
}
