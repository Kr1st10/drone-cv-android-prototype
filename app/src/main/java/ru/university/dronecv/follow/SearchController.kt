package ru.university.dronecv.follow

internal data class SearchRequest(val rightDeg: Double, val upDeg: Double)

internal const val SEARCH_SETTLE_MIN_NS = 300_000_000L
internal fun searchMinimumRouteSeconds(request: SearchRequest, maxSpeed: Double): Double {
    require(maxSpeed.isFinite() && maxSpeed > 0)
    return 9 * (SEARCH_SETTLE_MIN_NS / 1e9) + 47.0 / minOf(5.0, maxSpeed) +
        kotlin.math.hypot(request.rightDeg, request.upDeg) / minOf(10.0, maxSpeed)
}
internal data class SearchFrame(val source: Long, val generation: Long, val sequence: Long,
    val captureNs: Long, val publishedNs: Long, val geometry: String, val synchronizedClock: Boolean = true)
internal enum class SearchOutcomeKind { HIT, EMPTY, ERROR, DISCARDED }
internal data class SearchVisionOutcome(val source: Long, val generation: Long, val sequence: Long,
    val captureNs: Long, val completedNs: Long, val kind: SearchOutcomeKind, val geometry: String)
internal enum class SearchPhase { INITIALIZING, TRANSIT, SETTLING, DWELL, HANDOFF, COMPLETE, INCOMPLETE }
internal data class SearchStatus(val phase: SearchPhase, val pointsCompleted: Int = 0,
    val emptyFrames: Int = 0, val reason: String? = null)

/** Pure search state; all calls must be serialized by the session owner. */
internal class SearchController(private val request: SearchRequest, private val source: Long,
    private val profile: FollowProfile, private val startedNs: Long) {
    private val plane = requireNotNull(profile.plane)
    private val yawSign = -kotlin.math.sign(plane.xx)
    private val pitchSign = kotlin.math.sign(plane.yy)
    private var current = SearchStatus(SearchPhase.INITIALIZING)
    private var frame: SearchFrame? = null
    private var geometry: String? = null
    private var generation: Long? = null
    private var lastYoloNs = startedNs
    private var lastEmptySequence = 0L
    private var lastEmptyCaptureNs = 0L
    private var lastPoseNs = 0L
    private var rawYaw: Double? = null
    private var unwrappedYaw = 0.0
    private var pitch = 0.0
    private var points: List<Pair<Double,Double>> = emptyList()
    private var point = 0
    private var legStarted = startedNs
    private var legTimeoutNs = 8_000_000_000L
    private var lastTick = startedNs
    private var lastYawSpeed = 0.0
    private var lastPitchSpeed = 0.0
    private var settlingBoundaryNs = 0L
    private var arrivalTime = 0L
    private var settleFirstYaw: Double? = null
    private var settleFirstPitch = 0.0
    private var settleFirstNs = 0L
    private var settleReceipts = 0
    private var barrier = 0L
    private val empties = mutableSetOf<Long>()
    private var quiet = false
    var revision = 0L
        private set
    var zeroRequested = false
        private set
    var handoff = false
        private set

    init {
        require(startedNs > 0 && source > 0 && request.rightDeg.isFinite() && request.upDeg.isFinite() &&
            kotlin.math.abs(request.rightDeg) <= 180.0 && kotlin.math.abs(request.upDeg) <= 60.0)
        require(kotlin.math.abs(plane.xx) >= .001 && kotlin.math.abs(plane.yy) >= .001 &&
            kotlin.math.abs(plane.xx) >= .5*kotlin.math.hypot(plane.xx,plane.yx) &&
            kotlin.math.abs(plane.yy) >= .5*kotlin.math.hypot(plane.xy,plane.yy))
    }
    fun status() = current
    fun active() = current.phase !in setOf(SearchPhase.HANDOFF, SearchPhase.COMPLETE, SearchPhase.INCOMPLETE)
    fun latestFrame() = frame
    fun setQuiet(value: Boolean) { quiet = value }
    fun fail(reason: String) { if (active()) { revision++; current = current.copy(phase=SearchPhase.INCOMPLETE,reason=reason); zeroRequested=true } }
    fun acceptFrame(v: SearchFrame, now: Long) {
        if (!active()) return
        if (v.source != source || !v.synchronizedClock || v.sequence <= 0 || v.captureNs <= 0 ||
            v.publishedNs < v.captureNs || v.publishedNs > now || now < v.captureNs || now-v.captureNs >= 250_000_000L || v.geometry != profile.geometry) { fail("invalid_frame"); return }
        if (generation != null && (v.generation != generation || v.geometry != geometry)) { fail("source_changed"); return }
        val old=frame
        if (old != null && (v.sequence < old.sequence || v.captureNs < old.captureNs ||
                ((v.sequence == old.sequence) != (v.captureNs == old.captureNs)))) { fail("frame_order"); return }
        generation=v.generation; geometry=v.geometry; frame=v
    }
    fun acceptYolo(v: SearchVisionOutcome, now: Long) {
        val newest=frame
        if (!active() || generation == null || newest == null || v.source != source || v.generation != generation || v.geometry != geometry ||
            v.sequence <= 0 || v.sequence > newest.sequence || v.captureNs > newest.captureNs ||
            v.captureNs <= startedNs || v.completedNs < v.captureNs || v.completedNs > now || now < v.captureNs) return
        if (v.kind == SearchOutcomeKind.HIT && now-v.captureNs < 1_000_000_000L) {
            revision++; handoff=true; zeroRequested=true; current=current.copy(phase=SearchPhase.HANDOFF,reason="target_found"); return
        }
        if (v.kind == SearchOutcomeKind.ERROR) { fail("yolo_error"); return }
        if (v.kind != SearchOutcomeKind.EMPTY || now-v.captureNs >= 2_000_000_000L ||
            v.sequence <= lastEmptySequence || v.captureNs <= lastEmptyCaptureNs) return
        lastEmptySequence=v.sequence;lastEmptyCaptureNs=v.captureNs;lastYoloNs=now
        if (current.phase == SearchPhase.DWELL && v.captureNs > barrier && empties.add(v.sequence)) {
            current=current.copy(emptyFrames=current.emptyFrames+1)
        }
    }
    fun pose(yaw: Double, pitchDeg: Double, receivedNs: Long) {
        if (!active()) return
        if (!yaw.isFinite() || !pitchDeg.isFinite() || yaw !in -180.0..180.0 || kotlin.math.abs(pitchDeg)>=85 ||
            receivedNs <= lastPoseNs || receivedNs < startedNs) { fail("invalid_pose"); return }
        if (rawYaw == null) {
            unwrappedYaw=yaw
            val centerYaw=yaw+request.rightDeg*yawSign;val centerPitch=pitchDeg+request.upDeg*pitchSign
            val grid=listOf(-5.0 to -5.0,0.0 to -5.0,5.0 to -5.0,5.0 to 0.0,-5.0 to 0.0,-5.0 to 5.0,0.0 to 5.0,5.0 to 5.0)
            points=listOf(centerYaw to centerPitch)+grid.map { (x,y) -> centerYaw+x*yawSign to centerPitch+y*pitchSign }
            if (points.any { kotlin.math.abs(it.second)>=85.0 }) { fail("pitch_limit"); return }
            pitch=pitchDeg;rawYaw=yaw;lastPoseNs=receivedNs;current=current.copy(phase=SearchPhase.TRANSIT);beginLeg(receivedNs);return
        }
        val d=((yaw-checkNotNull(rawYaw)+540.0)%360.0)-180.0
        if (kotlin.math.abs(d)>=90.0) { fail("pose_jump"); return }
        unwrappedYaw+=d;rawYaw=yaw;pitch=pitchDeg;lastPoseNs=receivedNs
        if (current.phase == SearchPhase.DWELL && kotlin.math.hypot(points[point].first-unwrappedYaw,points[point].second-pitch) > .5) {
            fail("pose_changed_during_dwell"); return
        }
        if (current.phase == SearchPhase.SETTLING && settlingBoundaryNs > 0 && receivedNs > settlingBoundaryNs) {
            val target=points[point]
            if (kotlin.math.hypot(target.first-unwrappedYaw,target.second-pitch) <= .5) {
                val old=settleFirstYaw
                if(old != null && receivedNs-settleFirstNs<=500_000_000L && kotlin.math.hypot(unwrappedYaw-old,pitch-settleFirstPitch)<=.2) settleReceipts++
                else { settleFirstYaw=unwrappedYaw;settleFirstPitch=pitch;settleFirstNs=receivedNs;settleReceipts=1 }
            } else { settleFirstYaw=null;settleReceipts=0 }
        }
    }
    private fun beginLeg(now:Long) {
        legStarted=now;val t=points[point];val distance=kotlin.math.hypot(t.first-unwrappedYaw,t.second-pitch)
        val cap=minOf(if(point==0) 10.0 else 5.0,profile.maxSpeed)
        legTimeoutNs=(maxOf(8.0,distance/cap*2+5.0)*1e9).toLong()
        settlingBoundaryNs=0;settleReceipts=0;settleFirstYaw=null;barrier=0;lastYawSpeed=0.0;lastPitchSpeed=0.0;lastTick=now
    }
    fun zeroAcknowledged(now:Long) = beginSettling(now)
    fun beginSettlingWithoutMotion(now:Long) = beginSettling(now)
    private fun beginSettling(now:Long) {
        if (current.phase != SearchPhase.SETTLING || !zeroRequested || now < arrivalTime) return
        zeroRequested=false;lastYawSpeed=0.0;lastPitchSpeed=0.0;lastTick=now
        settlingBoundaryNs=now;settleFirstYaw=null;settleReceipts=0
    }
    fun pollPoseDue(now:Long) = active() && (lastPoseNs==0L || now-lastPoseNs>=200_000_000L)
    fun step(now:Long): Pair<Int,Int>? {
        if (!active()) return null
        if(now < startedNs || now-startedNs>120_000_000_000L || now-legStarted>legTimeoutNs) { fail("search_timeout");return null }
        val f=frame
        if(f == null) { if(now-startedNs>=2_000_000_000L) fail("frame_stale");return null }
        if(now<f.captureNs || now-f.captureNs>=250_000_000L) { fail("frame_stale");return null }
        if(now<lastYoloNs || now-lastYoloNs>=2_000_000_000L) { fail("yolo_stale");return null }
        if(lastPoseNs==0L) return null
        if(now<lastPoseNs || now-lastPoseNs>500_000_000L) { fail("pose_stale");return null }
        if (current.phase == SearchPhase.SETTLING) {
            if(settlingBoundaryNs>0 && now-settlingBoundaryNs>=SEARCH_SETTLE_MIN_NS && settleReceipts>=2 && now-settleFirstNs<=500_000_000L && quiet) { barrier=now;empties.clear();current=current.copy(phase=SearchPhase.DWELL) }
            return null
        }
        if(current.phase == SearchPhase.DWELL) {
            if(!quiet) { fail("dwell_not_quiet");return null }
            if(empties.size >= 2) {
                current=current.copy(pointsCompleted=current.pointsCompleted+1)
                point++
                if(point == points.size) { revision++;current=current.copy(phase=SearchPhase.COMPLETE,reason="route_complete");zeroRequested=false }
                else { empties.clear();current=current.copy(phase=SearchPhase.TRANSIT);beginLeg(now) }
            }
            return null
        }
        if(current.phase != SearchPhase.TRANSIT) return null
        val target=points[point];val dy=target.first-unwrappedYaw;val dp=target.second-pitch;val distance=kotlin.math.hypot(dy,dp)
        if(distance<=.5) { revision++;arrivalTime=now;zeroRequested=true;current=current.copy(phase=SearchPhase.SETTLING);return null }
        val cap=minOf(if(point==0)10.0 else 5.0,profile.maxSpeed)
        val scale=minOf(1.6,cap/distance);val ty=dy*scale;val tp=dp*scale
        val elapsed=(now-lastTick).coerceAtLeast(0)/1e9;lastTick=now
        val change=kotlin.math.hypot(ty-lastYawSpeed,tp-lastPitchSpeed);val allowed=profile.maxAcceleration*elapsed
        val factor=if(change>allowed) allowed/change else 1.0
        lastYawSpeed+=(ty-lastYawSpeed)*factor;lastPitchSpeed+=(tp-lastPitchSpeed)*factor
        var yaw=kotlin.math.round(lastYawSpeed*10).toInt();var pitchCommand=kotlin.math.round(lastPitchSpeed*10).toInt()
        val quantized=kotlin.math.hypot(yaw.toDouble(),pitchCommand.toDouble())
        if(quantized>cap*10) { val factor2=cap*10/quantized;yaw=(yaw*factor2).toInt();pitchCommand=(pitchCommand*factor2).toInt() }
        return yaw to pitchCommand
    }
}
