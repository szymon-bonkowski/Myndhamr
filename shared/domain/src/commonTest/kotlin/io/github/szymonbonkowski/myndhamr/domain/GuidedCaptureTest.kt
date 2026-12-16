package io.github.szymonbonkowski.myndhamr.domain

import kotlin.math.*
import kotlin.test.*

class GuidedCaptureTest {
    private val sharp = LumaStats.measure(320,240) { x,y -> if ((x/7+y/7)%2==0) 48 else 190 }
    private fun view(index:Int, degree:Double, elevation:Double=10.0, radius:Double=.8): GuideInput {
        val a = -degree*PI/180
        val e = elevation*PI/180
        val x = sin(a)*cos(e)
        val y = sin(e)
        val z = cos(a)*cos(e)
        return GuideInput(index.toLong(),index*500_000_000L,true,listOf(
            cos(a),0.0,-sin(a),0.0, -sin(a)*sin(e),cos(e),-cos(a)*sin(e),0.0,
            x,y,z,0.0, 4+radius*x,1+radius*y,-7+radius*z,1.0),true,56.0,sharp)
    }

    @Test fun sharpAndDefocusedAndSevereExposure() {
        val p = GuidePolicy()
        assertNull(sharp.issue(p))
        val soft = LumaStats.measure(320,240) { x,_ -> (110+60*sin(x*.08)).roundToInt() }
        assertEquals("BLUR",soft.issue(p))
        for ((y,expected) in listOf(16 to "DARK",235 to "BRIGHT",100 to "FLAT"))
            assertEquals(expected,LumaStats.measure(64,48) { _,_->y }.issue(p))
        assertEquals("BRIGHT", sharp.copy(bright=p.maxClip).issue(p))
        assertNull(sharp.copy(sharpness=p.minSharpness).issue(p))
        assertEquals("BLUR",sharp.copy(sharpness=p.minSharpness-.001).issue(p))
    }

    @Test fun lostTrackingMetadataRecoveryAndOverride() {
        val g = GuidedCapture()
        assertEquals("TRACKING",g.observe(view(1,0.0).copy(tracking=false,manual=true)).reason)
        assertEquals("METADATA",g.observe(view(2,0.0).copy(pose=listOf(Double.NaN))).reason)
        assertEquals("METADATA",g.observe(view(3,0.0).copy(calibrated=false)).reason)
        assertEquals("FIRST",g.observe(view(4,0.0)).reason)
        assertEquals("REDUNDANT",g.observe(view(5,.1)).reason)
        assertEquals("NOVEL",g.observe(view(6,7.0)).reason)
        val manual = g.observe(view(7,7.0).copy(manual=true,quality=sharp.copy(sharpness=0.0)))
        assertEquals("MANUAL_BLUR",manual.reason)
        assertEquals(1,manual.snapshot.manual)
        assertEquals(2,manual.snapshot.automatic)
        assertEquals("MOTION",g.observe(view(8,80.0)).reason)
        assertEquals("BUSY",g.observe(view(9,81.0).copy(busy=true)).reason)
    }

    @Test fun partialThenCompleteThenSecondRing() {
        val g = GuidedCapture()
        var i=0
        fun arc(start:Int,end:Int,e:Double) = (start..end step 6).map { g.observe(view(++i,it.toDouble(),e)).snapshot }.last()
        val partial=arc(0,90,10.0)
        assertEquals(setOf(0,1,2,3),partial.covered)
        assertEquals("WARN",partial.preflight)
        assertEquals(4,partial.target)
        val lower=arc(96,360,10.0)
        assertEquals(50,lower.percent)
        assertTrue(lower.details.contains("Upper ring 0"))
        for (el in 16..40 step 6) g.observe(view(++i,360.0,el.toDouble()))
        val both=arc(0,360,40.0)
        assertEquals(100,both.percent)
        assertEquals("READY",both.preflight)
        assertNull(both.target)
    }

    @Test fun upperOnlyIrregularAndTranslatedScale() {
        for (r in listOf(.4,.8,1.6)) {
            val g=GuidedCapture()
            val shots=(1..60).map { g.observe(view(it,(it-1)*6.0+sin(it.toDouble()),40.0,r)) }
            assertEquals((12..23).toSet(),shots.last().snapshot.covered)
            assertEquals("WARN",shots.last().snapshot.preflight)
        }
    }

    @Test fun noiseDoesNotChatterOrGenerateFrames() {
        val g=GuidedCapture()
        val fixed=(1..100).map { g.observe(view(it,sin(it.toDouble())*.25)) }
        assertEquals(1,fixed.count { it.accepted })
        assertEquals("BLOCK",fixed.last().snapshot.preflight)
        assertEquals(0,fixed.last().snapshot.percent)
        for (i in 0..12) g.observe(view(101+i,i*6.0))
        val noise=(114..200).map { g.observe(view(it,75+sin(it.toDouble())*.5)).snapshot }
        assertEquals(1,noise.map { it.target to it.message }.distinct().size)
    }

    @Test fun deterministicReplayAndCadence() {
        fun run():List<String> {
            val g=GuidedCapture()
            return (1..360).map { g.observe(view(it,it.toDouble()).copy(timeNs=it*100_000_000L)).reason }
        }
        val replay=run()
        assertEquals(replay,run())
        assertTrue(replay.count { it=="NOVEL" } in 55..75)
        assertTrue("INTERVAL" in replay && "REDUNDANT" in replay)
    }
}
