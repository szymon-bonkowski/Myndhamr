package io.github.szymonbonkowski.myndhamr.domain

import kotlin.math.*

data class GuidePolicy(
    val minMean: Double = 26.0, val maxMean: Double = 229.0,
    val maxClip: Double = .60, val minContrast: Double = 8.0, val minSharpness: Double = 3.2,
    val minIntervalNs: Long = 220_000_000, val minMeters: Double = .025,
    val stepMeters: Double = .065, val stepDegrees: Double = 5.0,
    val maxSpeed: Double = 1.1, val maxDegreesPerSecond: Double = 85.0,
    val minRayDegrees: Double = 24.0, val maxRayMissFraction: Double = .20,
    val minRadius: Double = .18, val maxRadius: Double = 4.0,
    val maxAimFraction: Double = .45, val highDegrees: Double = 30.0,
    val minPerRing: Int = 10, val minUseful: Int = 36, val warningFraction: Double = .35,
    val maxGapFraction: Double = .35, val sampleNs: Long = 100_000_000,
)

/** Central two thirds of unrotated Y. Mean absolute 4-neighbour Laplacian in 8-bit levels. */
data class LumaStats(val mean: Double, val contrast: Double, val dark: Double, val bright: Double, val sharpness: Double) {
    companion object {
        inline fun measure(width: Int, height: Int, pixel: (Int, Int) -> Int): LumaStats {
            require(width >= 12 && height >= 12)
            var sum = 0.0
            var squares = 0.0
            var dark = 0
            var bright = 0
            var lap = 0.0
            var count = 0
            for (y in height/6 until height-height/6 step max(1, height/60)) {
                for (x in width/6 until width-width/6 step max(1, width/80)) {
                    val v = pixel(x,y)
                    sum += v
                    squares += v*v
                    if (v <= 20) dark++
                    if (v >= 234) bright++
                    lap += abs(4*v - pixel(x-1,y) - pixel(x+1,y) - pixel(x,y-1) - pixel(x,y+1))
                    count++
                }
            }
            val mean = sum/count
            return LumaStats(mean, sqrt(max(0.0, squares/count-mean*mean)), dark.toDouble()/count,
                bright.toDouble()/count, lap/count)
        }
    }

    fun issue(p: GuidePolicy): String? = when {
        !mean.isFinite() || !contrast.isFinite() || !sharpness.isFinite() ||
            dark !in 0.0..1.0 || bright !in 0.0..1.0 -> "INVALID_IMAGE"
        dark >= p.maxClip || mean < p.minMean -> "DARK"
        bright >= p.maxClip || mean > p.maxMean -> "BRIGHT"
        contrast < p.minContrast -> "FLAT"
        sharpness < p.minSharpness -> "BLUR"
        else -> null
    }
}

data class GuideInput(val id: Long, val timeNs: Long, val tracking: Boolean, val pose: List<Double>,
    val calibrated: Boolean, val fovDegrees: Double, val quality: LumaStats?, val manual: Boolean = false,
    val busy: Boolean = false)

data class GuideSnapshot(val covered: Set<Int> = emptySet(), val current: Int? = null, val target: Int? = null,
    val percent: Int = 0, val message: String = "Center the object and move slowly sideways",
    val preflight: String = "BLOCK", val details: String = "No usable keyframes", val automatic: Int = 0, val manual: Int = 0)

data class GuideResult(val accepted: Boolean, val reason: String, val snapshot: GuideSnapshot,
    val baseline: Double, val angle: Double, val decision: String, val gap: Boolean, val coverageNs: Long)

private fun Vector3.dot(b: Vector3) = x*b.x+y*b.y+z*b.z
private fun Vector3.length() = sqrt(dot(this))
private fun Vector3.angle(b: Vector3) = acos(dot(b).coerceIn(-1.0,1.0))*180/PI
private data class Ray(val origin: Vector3, val forward: Vector3, val ns: Long, val fov: Double)

/** ARCore T_world_camera, metres. Camera looks along -Z. No world-origin or assumed depth fallback. */
private class Orbit(private val p: GuidePolicy) {
    private val seeds = ArrayDeque<Ray>()
    private var center: Vector3? = null
    private var start = 0.0
    val covered = mutableSetOf<Int>()
    var current: Int? = null
    var target: Int? = null
    private var lastBearing: Double? = null
    private var high = false

    private fun intersect(a: Ray, b: Ray): Vector3? {
        val c = a.forward.dot(b.forward)
        if (abs(c) >= cos(p.minRayDegrees*PI/180)) return null
        val delta = b.origin-a.origin
        val t = (delta.dot(a.forward)-c*delta.dot(b.forward))/(1-c*c)
        val u = c*t-delta.dot(b.forward)
        if (t !in p.minRadius..p.maxRadius || u !in p.minRadius..p.maxRadius) return null
        val x = a.origin+a.forward*t
        val y = b.origin+b.forward*u
        return if ((x-y).length() <= min(t,u)*p.maxRayMissFraction) (x+y)*.5 else null
    }

    private fun bearing(v: Vector3) = atan2(-v.x,v.z)*180/PI
    private fun coordinates(r: Ray): Pair<Double,Double>? {
        val v = r.origin-(center ?: return null)
        val d = v.length()
        if (d !in p.minRadius..p.maxRadius || hypot(v.x,v.z) < .15*d ||
            r.forward.angle(v*(-1/d)) > r.fov*p.maxAimFraction) return null
        return (bearing(v)-start+720)%360 to asin(v.y/d)*180/PI
    }

    fun update(r: Ray, earn: Boolean) {
        if (center == null && earn) {
            // Require multiple ray pairs. Keep bounded history even on an indefinitely straight path.
            val candidates = seeds.mapNotNull { intersect(it,r) }
            if (candidates.size >= 3) {
                fun median(f: (Vector3)->Double) = candidates.map(f).sorted()[candidates.size/2]
                val estimate = Vector3(median { it.x },median { it.y },median { it.z })
                val first = seeds.first().origin-estimate
                if (hypot(first.x,first.z) > .15*first.length()) {
                    center = estimate
                    start = bearing(first)
                    seeds.forEach { mark(it) }
                    seeds.clear()
                }
            }
            if (center == null) {
                if (seeds.size == 48) seeds.removeFirst()
                seeds.addLast(r)
            }
        }
        val coords = coordinates(r)
        if (coords == null) { current = null; return }
        val (az,el) = coords
        // Schmitt thresholds affect the pointer only. A 3 degree deadband rejects handheld jitter.
        val old = lastBearing
        if (old == null || abs((az-old+540)%360-180) > 18) lastBearing = floor((az+15)/30)*30
        if (old == null || abs(el-p.highDegrees) > 3) high = el >= p.highDegrees
        current = (lastBearing!!.toInt()/30)%12 + if (high) 12 else 0
        if (earn) mark(r)
        if (target == null || target in covered) {
            val here = current!!
            target = (0..23).map { ((here+it)%12) + (if ((here>=12) xor (it>=12)) 12 else 0) }
                .firstOrNull { it !in covered }
        }
    }

    private fun mark(r: Ray) {
        val (az,el) = coordinates(r) ?: return
        covered += ((az+15)/30).toInt()%12 + if (el >= p.highDegrees) 12 else 0
    }

    fun direction(): String {
        if (center == null) return "Keep centered • arc slowly sideways"
        val here = current ?: return "Recenter the object in the frame"
        val next = target ?: return "Both rings covered"
        val turn = (next-here+12)%12
        return when {
            next/12 != here/12 -> if (next>=12) "Raise the camera and aim down" else "Lower the camera toward object level"
            turn == 0 -> "Hold steady on this missing view"
            turn <= 6 -> "Orbit clockwise toward the marked view"
            else -> "Orbit counterclockwise toward the marked view"
        }
    }
}

/** Single owner. Replay uses AR frame timestamps only. Durations never participate in decisions. */
class GuidedCapture(val policy: GuidePolicy = GuidePolicy()) {
    private val orbit = Orbit(policy)
    private var previous: Ray? = null
    private var last: Ray? = null
    private var lastNs = 0L
    private var automatic = 0
    private var manual = 0
    private var useful = 0
    private var gaps = 0
    private var total = 0
    private val counts = mutableMapOf<String,Int>()
    private var shown = ""
    private var pending = ""
    private var repeats = 0

    fun observe(input: GuideInput): GuideResult {
        val p = policy
        val m = input.pose
        val valid = input.calibrated && input.fovDegrees in 1.0..179.0 &&
            runCatching { RigidTransform.fromColumnMajor(m,1e-4) }.isSuccess
        val ray = if (valid && input.tracking && input.timeNs > lastNs)
            Ray(Vector3(m[12],m[13],m[14]), Vector3(-m[8],-m[9],-m[10]),input.timeNs,input.fovDegrees) else null
        lastNs = max(lastNs,input.timeNs)
        val anchor = last
        val before = previous
        val distance = if (ray != null && anchor != null) (ray.origin-anchor.origin).length() else 0.0
        val angle = if (ray != null && anchor != null) ray.forward.angle(anchor.forward) else 0.0
        val elapsed = if (before == null) 0.0 else (input.timeNs-before.ns)*1e-9
        val issue = input.quality?.issue(p)
        val reason = when {
            !input.tracking -> "TRACKING"
            ray == null -> "METADATA"
            input.busy -> "BUSY"
            input.quality == null -> "IMAGE"
            input.manual -> if (issue == null) "MANUAL" else "MANUAL_$issue"
            issue != null -> issue
            before != null && ((ray.origin-before.origin).length() > p.maxSpeed*elapsed ||
                ray.forward.angle(before.forward) > p.maxDegreesPerSecond*elapsed) -> "MOTION"
            anchor == null -> "FIRST"
            ray.ns-anchor.ns < p.minIntervalNs -> "INTERVAL"
            distance < p.minMeters || (distance < p.stepMeters && angle < min(p.stepDegrees,ray.fov/10)) -> "REDUNDANT"
            else -> "NOVEL"
        }
        if (ray != null) previous = ray
        val decision = when (reason) {
            "FIRST","NOVEL" -> "ACCEPT"
            "IMAGE","BUSY","INTERVAL","METADATA" -> "DEFER"
            else -> if (reason.startsWith("MANUAL")) "ACCEPT" else "REJECT"
        }
        total++
        counts[reason] = (counts[reason] ?: 0)+1
        val accepted = decision == "ACCEPT"
        val earn = accepted && issue == null
        val gap = earn && anchor != null && angle > min(input.fovDegrees,anchor.fov)*p.maxGapFraction
        if (accepted) { if (input.manual) manual++ else automatic++ }
        if (earn) { last = ray; useful++; if (gap) gaps++ }
        val begin = kotlin.time.TimeSource.Monotonic.markNow()
        if (ray != null) orbit.update(ray,earn)
        val ns = begin.elapsedNow().inWholeNanoseconds
        return GuideResult(accepted,reason,summary(reason),distance,angle,decision,gap,ns)
    }

    private fun summary(reason: String): GuideSnapshot {
        val covered = orbit.covered.toSet()
        val low = covered.count { it<12 }
        val upper = covered.size-low
        val warnings = mutableListOf<String>()
        if (useful < policy.minUseful) warnings += "Collect more overlapping views ($useful useful)"
        if (low < policy.minPerRing) warnings += "Lower ring $low/12"
        if (upper < policy.minPerRing) warnings += "Upper ring $upper/12"
        if (gaps > 0) warnings += "$gaps large view jumps"
        if (manual+automatic > useful) warnings += "Check manual image quality"
        fun count(vararg keys: String) = keys.sumOf { counts[it] ?: 0 }
        if (count("TRACKING") > total*policy.warningFraction) warnings += "Frequent tracking loss"
        if (count("METADATA","IMAGE","BUSY") > total*policy.warningFraction) warnings += "Camera data often missing"
        if (count("BLUR","DARK","BRIGHT","FLAT","MOTION") > total*policy.warningFraction) warnings += "Many poor images"
        val status = when {
            useful < 3 -> "BLOCK"
            warnings.isNotEmpty() -> "WARN"
            else -> "READY"
        }
        val cue = when (reason) {
            "TRACKING" -> "Tracking lost • hold steady on texture"
            "MOTION","BUSY" -> "Move more slowly"
            "BLUR" -> "Blur • hold steady to focus"
            "DARK" -> "Too dark • add light"
            "BRIGHT" -> "Too bright • avoid glare"
            "FLAT" -> "Aim at textured detail"
            "IMAGE","METADATA","INVALID_IMAGE" -> "Waiting for camera data"
            else -> ""
        }
        if (pending == cue) repeats++ else { pending = cue; repeats = 1 }
        if (repeats >= 2 || reason == "TRACKING") shown = cue
        val message = shown.ifEmpty {
            when {
                status=="READY" -> "View coverage sufficient"
                orbit.target==null && covered.size==24 -> "Both rings covered • review quality"
                else -> orbit.direction()
            }
        }
        val details = (warnings + "$automatic auto • $manual manual • ${total-automatic-manual} skipped of $total").joinToString("\n")
        return GuideSnapshot(covered,orbit.current,orbit.target,covered.size*100/24,message,status,details,automatic,manual)
    }
}
