package io.github.szymonbonkowski.myndhamr.capture

import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import io.github.szymonbonkowski.myndhamr.domain.GuideSnapshot
import io.github.szymonbonkowski.myndhamr.domain.GuidedCapture
import io.github.szymonbonkowski.myndhamr.domain.GuideInput
import io.github.szymonbonkowski.myndhamr.domain.LumaStats
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.SystemClock
import com.google.ar.core.Frame
import com.google.ar.core.exceptions.NotYetAvailableException
import io.github.szymonbonkowski.myndhamr.scan.v1.*
import io.github.szymonbonkowski.myndhamr.store.CaptureProject
import io.github.szymonbonkowski.myndhamr.store.CaptureWriter
import io.github.szymonbonkowski.myndhamr.store.CaptureValidation
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

internal fun sourceTime(value:Long,domain:String,arrival:Long=SystemClock.elapsedRealtimeNanos()):Timestamp = Timestamp.newBuilder()
    .setValueNs(value).setClockDomain(domain).setArrivalElapsedNs(arrival).build()

/** Coordinates bounded capture producers and one disk writer; no disk work on UI/sensor/camera/GL callbacks. */
class CaptureRecorder(private val context:Context, val view:GLSurfaceView, private val report:(String)->Unit) : GLSurfaceView.Renderer {
    private val preview=CameraPreview()
    @Volatile private var engine:SharedCameraEngine?=null
    private var generation=0L
    private val gate=Any()
    private val accepting=AtomicBoolean(false)
    private val stopping=AtomicBoolean(false)
    private val keyframe=AtomicBoolean(false)
    private val executor=CaptureWorkQueue(::fail)
    private val imu=ImuRecorder(context) { token,sample -> synchronized(gate) { if(token==generation) submit { writer!!.appendImu(sample) } } }
    private var writer:CaptureWriter?=null
    private var frameId=0L
    private var lastArTimestamp=0L
    private var admission=CameraFrameAdmission()
    private var width=1; private var height=1
    @Volatile var state="IDLE"; private set
    @Volatile var project:File?=null; private set
    @Volatile var failure:String?=null; private set
    @Volatile var frames=0L; private set
    @Volatile var keyframes=0L; private set
    @Volatile var queueHighWater=0; private set
    @Volatile var tracking="NONE"; private set
    @Volatile private var exportErrors=0L
    @Volatile private var reopenErrors=0L
    @Volatile private var lastOperationFailure:String?=null
    private var lastStatus=0L
    @Volatile private var destroyed=false
    private val stopCallbacks=mutableListOf<()->Unit>()

    init { view.setEGLContextClientVersion(2); view.preserveEGLContextOnPause=true; view.setRenderer(this) }
    override fun onSurfaceCreated(gl:GL10?,config:EGLConfig?) { preview.create() }
    override fun onSurfaceChanged(gl:GL10?,w:Int,h:Int) { width=w;height=h;GLES20.glViewport(0,0,w,h); engine?.geometry(rotation(),w,h) }
    override fun onDrawFrame(gl:GL10?) { GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); engine?.update() }
    private fun rotation():Int=context.getSystemService(android.view.WindowManager::class.java).defaultDisplay.rotation

    private var selector = GuidedCapture()
    private var automatic = true
    private var reviewing = false
    private var lastSample = 0L
    private val guidance = mutableStateOf(GuideSnapshot())
    val guide: State<GuideSnapshot> get() = guidance

    fun review(): GuideSnapshot = synchronized(gate) {
        reviewing = true
        guidance.value.also { event("GUIDE_REVIEW", it.diagnostics().toString()) }
    }

    fun resumeSelection() = synchronized(gate) {
        reviewing = false
        event("GUIDE_CONTINUE","selection resumed")
    }

    private fun GuideSnapshot.diagnostics() = JSONObject()
        .put("automatic",automatic).put("manual",manual).put("coverage",percent)
        .put("missing",org.json.JSONArray((0..23).filterNot(covered::contains)))
        .put("current",current).put("target",target).put("message",message)
        .put("preflight",preflight).put("details",details)

    fun start(guided:Boolean=true) {
        val sessionToken=synchronized(gate) {
            if(state=="STARTING" || accepting.get() || stopping.get() || destroyed) return
            selector = GuidedCapture()
            guidance.value = GuideSnapshot()
            automatic = guided
            reviewing = false
            lastSample = 0L
            generation++; project=null;state="STARTING"; failure=null; frames=0; keyframes=0; frameId=0; lastArTimestamp=0; admission=CameraFrameAdmission(); queueHighWater=0; tracking="NONE"; keyframe.set(false)
            generation
        }
        updateStatus()
        view.queueEvent {
            try {
                check(preview.texture!=0) { "GL preview not ready" }
                val e=synchronized(gate) {
                    if(state!="STARTING" || destroyed || generation!=sessionToken) return@queueEvent
                    val token=sessionToken
                    SharedCameraEngine(context,view,preview.texture,
                        { c -> synchronized(gate) { if(token==generation)submit { writer!!.appendCamera(c) } } }, ::captureFrame, ::fail).also { engine=it }
                }
                e.open(); e.geometry(rotation(),width,height)
                val id=UUID.randomUUID().toString()
                val root=File(context.filesDir,"scans/$id.scan3d")
                val manifest=CaptureManifest.newBuilder().setFormatVersion(1).setProjectId(id)
                    .setDevice("${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE}; API ${Build.VERSION.SDK_INT}")
                    .addAllCapabilities(e.capabilities+imu.capabilities+listOf("imu.axes=Android-device;accelerometer=m/s^2;gyroscope=rad/s;timestamp=elapsedRealtimeNanos;requestedPeriodUs=5000;maxReportLatencyUs=0"))
                    .setStartedNs(SystemClock.elapsedRealtimeNanos()).setState(CaptureState.RECORDING)
                    .setPoseConvention(CaptureValidation.POSE_CONVENTION)
                    .setImageConvention(CaptureValidation.IMAGE_CONVENTION)
                    .setAppVersion("0.4.0").build()
                synchronized(gate) {
                    if(state!="STARTING" || destroyed || generation!=sessionToken || engine!==e || e.isClosing || failure!=null || stopping.get()) return@queueEvent
                    check(executor.executeControl { try { writer=CaptureProject.create(root,manifest) } catch(t:Exception) { fail("PERSISTENCE_CREATE:${t.message}") } }) { "Writer initialization was not admitted" }
                    project=root
                    accepting.set(true); state="RECORDING"
                    imu.start(generation)
                }
                event("START","Camera2 SharedCamera; selected RGB assets; depth provenance retained;guided=$automatic;${selector.policy}"); updateStatus()
            } catch(e:Exception) { fail("START:${e.javaClass.simpleName}:${e.message}") }
        }
    }
    fun markKeyframe() {
        if(accepting.get()) { keyframe.set(true); event("MANUAL_KEYFRAME_REQUEST","Will capture next tracked frame with exact Camera2 metadata and current-frame CPU image") }
    }
    private fun intrinsics(camera:com.google.ar.core.Camera):Intrinsics {
        return intrinsics(camera.imageIntrinsics,"ARCORE_CPU_IMAGE_PINHOLE;unrotated-pixels")
    }
    private fun intrinsics(i:com.google.ar.core.CameraIntrinsics,model:String):Intrinsics {
        val f=i.focalLength; val p=i.principalPoint; val d=i.imageDimensions
        return Intrinsics.newBuilder().setFx(f[0].toDouble()).setFy(f[1].toDouble()).setCx(p[0].toDouble()).setCy(p[1].toDouble())
            .setWidth(d[0]).setHeight(d[1]).setModel(model).build()
    }
    private data class PendingAsset(val path:String,val bytes:ByteArray,val encoding:String,val depthIndex:Int=-1,val confidence:Boolean=false)
    private fun captureFrame(frame:Frame,observation:CameraObservation?) {
        preview.draw(frame)
        if(!accepting.get() || frame.timestamp==lastArTimestamp) return
        if(frame.timestamp<lastArTimestamp) { fail("ARCORE_TIMESTAMP_REGRESSION"); return }
        lastArTimestamp=frame.timestamp
        when(admission.observe(frame.androidCameraTimestamp)) {
            CameraFrameAdmission.Decision.ACCEPT -> Unit
            CameraFrameAdmission.Decision.REGRESSION -> { fail("CAMERA_TIMESTAMP_REGRESSION");return }
            else -> return
        }
        val e=engine ?: return
        val camera=frame.camera; tracking=camera.trackingState.name
        val i=intrinsics(camera)
        val b=CaptureFrame.newBuilder().setFrameId(++frameId).setArTimestamp(sourceTime(frame.timestamp,"ARCORE_FRAME"))
            .setCameraTimestamp(sourceTime(frame.androidCameraTimestamp,e.clockDomain))
            .setTrackingState(TrackingState.valueOf(tracking)).setIntrinsics(i)
            .setImageFormat("YUV_420_888;packed-I420-on-keyframe").setImageWidth(i.width).setImageHeight(i.height)
        if(camera.trackingState==com.google.ar.core.TrackingState.TRACKING) {
            val m=FloatArray(16);camera.pose.toMatrix(m,0)
            b.pose=Pose.newBuilder().addAllColumnMajor(m.map(Float::toDouble))
                .setConvention(CaptureValidation.POSE_CONVENTION).build()
        } else b.failureReason="TRACKING_${camera.trackingState}:${camera.trackingFailureReason}"
        if(observation!=null) b.camera=observation
        val projection=FloatArray(16); camera.getProjectionMatrix(projection,0,0.1f,100f)
        b.addAllProjectionColumnMajor(projection.map(Float::toDouble)).setProjectionNearMeters(0.1).setProjectionFarMeters(100.0)
            .setProjectionConvention("column-major;OpenGL-NDC;display-oriented-camera;meters").setDisplayRotation(rotation())
        val assets=mutableListOf<PendingAsset>()
        var selected=false
        var diagnostics: (() -> String)? = null
        val manual = keyframe.get()
        val candidate = synchronized(gate) {
            !reviewing && (manual || automatic) && frame.timestamp-lastSample >= selector.policy.sampleNs
        }
        if (candidate) {
            lastSample = frame.timestamp
            val busy = executor.queuedBytes > executor.byteBudget/2
            val calibrated = observation != null && observation.timestamp.valueNs == frame.androidCameraTimestamp &&
                observation.timestamp.clockDomain == e.clockDomain && i.fx > 0 && i.fy > 0 &&
                i.cx in 0.0..i.width.toDouble() && i.cy in 0.0..i.height.toDouble()
            val fov = Math.toDegrees(2*kotlin.math.atan(minOf(i.width/i.fx,i.height/i.fy)/2))
            val image = if (!busy && calibrated && b.hasPose()) try { frame.acquireCameraImage() }
                catch (_:NotYetAvailableException) { null } else null
            image.use {
                val qualityStart = System.nanoTime()
                val quality = image?.let {
                    check(it.width==i.width && it.height==i.height && it.format==android.graphics.ImageFormat.YUV_420_888 &&
                        it.cropRect==android.graphics.Rect(0,0,it.width,it.height)) { "CPU image/calibration or crop mismatch" }
                    val plane = it.planes[0]
                    val buffer = plane.buffer
                    val origin = buffer.position()
                    val row = plane.rowStride
                    val stride = plane.pixelStride
                    LumaStats.measure(i.width,i.height) { x,y -> buffer.get(origin+y*row+x*stride).toInt() and 255 }
                }
                val start = System.nanoTime()
                val input = GuideInput(b.frameId,frame.timestamp,b.trackingState==TrackingState.TRACKING,
                    b.pose.columnMajorList,calibrated,fov,quality,manual,busy)
                val result = synchronized(gate) {
                    if (reviewing || !accepting.get()) null
                    else selector.observe(input).also { guidance.value = it.snapshot }
                } ?: return@use
                val elapsed = System.nanoTime()-start
                diagnostics = {
                    result.snapshot.diagnostics().put("frame",input.id).put("arNs",input.timeNs)
                        .put("decision",result.decision).put("reason",result.reason)
                        .put("manualRequest",manual).put("busy",busy).put("fov",fov).put("calibrated",calibrated)
                        .put("baselineM",result.baseline).put("angleDeg",result.angle).put("gap",result.gap)
                        .put("mean",quality?.mean).put("contrast",quality?.contrast).put("dark",quality?.dark)
                        .put("bright",quality?.bright).put("sharpness",quality?.sharpness)
                        .put("qualityNs",start-qualityStart).put("selectorNs",elapsed).put("coverageNs",result.coverageNs).toString()
                }
                if (result.accepted) {
                    // Same current Frame acquisition and exact Camera2 association for both modes.
                    checkNotNull(image)
                    assets+=PendingAsset("assets/rgb/${b.frameId}.i420",ImagePacking.yuv(image),"i420")
                    b.imageTimestamp=sourceTime(image.timestamp,"ARCORE_CPU_IMAGE")
                    b.imageAssociation=CaptureValidation.ARCORE_CURRENT_FRAME_IMAGE
                    b.keyframe=true
                    selected=true
                    if (manual) keyframe.set(false)
                }
            }
        }
        for(raw in listOf(true,false)) {
            val supported=if(raw)e.rawDepth else e.smoothDepth
            val d=DepthRecord.newBuilder().setSource(if(raw)DepthSource.ARCORE_RAW else DepthSource.ARCORE_SMOOTHED)
                .setUnitMeters(0.001).setAlignment("ARCORE_DEPTH_TEXTURE_VIEW;CPU-image-may-be-cropped;texture-intrinsics-scaled;axial-Z-millimeters")
                .setConfidenceAvailability(if(raw && supported)DepthAvailability.TEMPORARILY_UNAVAILABLE else DepthAvailability.UNSUPPORTED)
            if(!supported) d.availability=DepthAvailability.UNSUPPORTED
            else try {
                val image=if(raw)frame.acquireRawDepthImage16Bits() else frame.acquireDepthImage16Bits()
                image.use {
                    d.availability=DepthAvailability.AVAILABLE; d.timestamp=sourceTime(it.timestamp,"ARCORE_DEPTH")
                    d.width=it.width;d.height=it.height
                    val textureCalibration=intrinsics(camera.textureIntrinsics,"ARCORE_TEXTURE_PINHOLE")
                    val sx=it.width.toDouble()/textureCalibration.width; val sy=it.height.toDouble()/textureCalibration.height
                    d.intrinsics=textureCalibration.toBuilder().setFx(textureCalibration.fx*sx).setFy(textureCalibration.fy*sy)
                        .setCx(textureCalibration.cx*sx).setCy(textureCalibration.cy*sy).setWidth(it.width).setHeight(it.height)
                        .setModel("ARCORE_DEPTH_SCALED_TEXTURE_PINHOLE").build()
                    val sample=FloatArray(8)
                    frame.transformCoordinates2d(com.google.ar.core.Coordinates2d.IMAGE_PIXELS,
                        floatArrayOf(0f,0f,i.width.toFloat(),0f,0f,i.height.toFloat(),i.width.toFloat(),i.height.toFloat()),
                        com.google.ar.core.Coordinates2d.TEXTURE_NORMALIZED,sample)
                    d.addAllCpuToDepthColumnMajor(DepthCalibration.mapping(i.width,i.height,it.width,it.height,sample))
                        .setMappingConvention("H_depthPixels_cpuImagePixels;column-vectors;column-major3x3;measured-ARCore-crop;outside-depth-bounds=no-correspondence")
                    d.detail="format=${it.format};planeLittleEndian16;zero=invalid;sourceTimestampMayRepeatForReprojection;assets=${if(selected)"stored" else "not-requested-metadata-only"}"
                    val index=b.depthCount
                    if(selected) assets+=PendingAsset("assets/depth/${b.frameId}-${if(raw)"raw" else "smooth"}.u16",ImagePacking.depth(it,2),"U16_LE;millimeters;axial-Z",index)
                    if(raw) try {
                        frame.acquireRawDepthConfidenceImage().use { confidence ->
                            check(confidence.width==it.width && confidence.height==it.height) { "Raw depth/confidence dimensions mismatch" }
                            d.confidenceTimestamp=sourceTime(confidence.timestamp,"ARCORE_DEPTH_CONFIDENCE")
                            d.confidenceAvailability=DepthAvailability.AVAILABLE
                            d.detail += ";confidence=available-U8;association=ARCore-same-frame-paired-API;original-confidence-timestamp-retained"
                            if(selected) assets+=PendingAsset("assets/confidence/${b.frameId}.u8",ImagePacking.depth(confidence,1),"U8;0-invalid;255-highest",index,true)
                        }
                    } catch(_:NotYetAvailableException) { d.detail += ";confidence=temporarily-unavailable" }
                }
            } catch(_:NotYetAvailableException) { d.availability=DepthAvailability.TEMPORARILY_UNAVAILABLE;d.detail="ARCore NotYetAvailable" }
            d.assetOmittedByPolicy = !selected && d.availability == DepthAvailability.AVAILABLE
            b.addDepth(d)
        }
        val record=b.build()
        val bytes=assets.sumOf { it.bytes.size.toLong() }
        submit(bytes) {
            val saved=record.toBuilder()
            for(a in assets) {
                val reference=writer!!.writeAsset(a.path,a.bytes,a.encoding)
                if(a.depthIndex<0) saved.rgb=reference
                else {
                    val d=saved.getDepth(a.depthIndex).toBuilder()
                    if(a.confidence)d.confidence=reference else d.depth=reference
                    saved.setDepth(a.depthIndex,d)
                }
            }
            diagnostics?.let { detail ->
                writer!!.appendEvent(SessionEvent.newBuilder().setType("GUIDE_V1")
                    .setTimestamp(record.arTimestamp).setDetail(detail()).build())
            }
            writer!!.appendFrame(saved.build()); frames++; if(saved.keyframe)keyframes++
            if(frames % 30L == 0L) writer!!.sync()
        }
        if(SystemClock.elapsedRealtimeNanos()-lastStatus>1_000_000_000L) { lastStatus=SystemClock.elapsedRealtimeNanos();updateStatus() }
    }
    private fun submit(bytes:Long=0,task:()->Unit) {
        synchronized(gate) {
            if(!accepting.get()) return
            executor.offer(bytes,task)
            queueHighWater=maxOf(queueHighWater,executor.queueSize)
        }
    }
    private fun event(type:String,detail:String) {
        val v=SessionEvent.newBuilder().setType(type).setTimestamp(sourceTime(SystemClock.elapsedRealtimeNanos(),"APPLICATION_ELAPSED")).setDetail(detail).build()
        submit { writer!!.appendEvent(v) }
    }
    private fun fail(message:String) {
        if(failure==null) { failure=message; android.util.Log.e("MyndhamrCapture",message); try { report(message) } finally { stop(CaptureState.FAILED) } }
    }
    fun stop(finalState:CaptureState=CaptureState.COMPLETED,afterStop:(()->Unit)?=null) {
        synchronized(gate) {
            if(afterStop!=null)stopCallbacks.add(afterStop)
            if(stopping.get()) return
            if(state=="IDLE" || state=="COMPLETED" || state=="INTERRUPTED" || state=="FAILED") {
                val callbacks=stopCallbacks.toList();stopCallbacks.clear();callbacks.forEach { it() };return
            }
            event("GUIDE_FINAL",guidance.value.diagnostics().toString())
            event("STOP","final=$finalState;queueHighWater=$queueHighWater;failure=$failure;pendingKeyframe=${keyframe.get()};repeatedArUpdates=${admission.repeated};cameraTimestampUnavailable=${admission.unavailable}")
            stopping.set(true); accepting.set(false); state="STOPPING"
            imu.stop()
        }
        updateStatus()
        Thread({
            val done={
                check(executor.finalize {
                    try {
                        writer?.appendEvent(SessionEvent.newBuilder().setType("FINAL_DIAGNOSTICS")
                            .setTimestamp(sourceTime(SystemClock.elapsedRealtimeNanos(),"APPLICATION_ELAPSED"))
                            .setDetail("frames=$frames;keyframes=$keyframes;queueHighWater=$queueHighWater;repeatedArUpdates=${admission.repeated};cameraTimestampUnavailable=${admission.unavailable};failure=$failure;failureCallbackErrors=${executor.failureCallbackErrors}").build())
                        writer?.finish(SystemClock.elapsedRealtimeNanos(),if(failure==null)finalState else CaptureState.FAILED)
                    }
                    catch(e:Exception) { failure="FINALIZE:${e.message}" }
                    finally {
                        try { writer?.close() }
                        catch(e:Exception) { failure="CLOSE:${e.message};previous=$failure" }
                        finally { writer=null }
                    }
                    // Publish completion on the next FIFO task, after the queue releases its terminal reservation.
                    check(executor.executeControl {
                        synchronized(gate) { engine=null; stopping.set(false); state=if(failure==null)finalState.name else "FAILED" }
                        updateStatus()
                        val callbacks=synchronized(gate) { stopCallbacks.toList().also { stopCallbacks.clear() } };callbacks.forEach { it() }
                        if(destroyed)executor.shutdown()
                    }) { "Capture completion was not admitted" }
                }) { "Capture finalization was not admitted" }
            }
            engine?.close(done) ?: done()
        },"capture-stop").start()
    }
    fun export(destination:android.net.Uri?=null) {
        if(state=="STARTING" || accepting.get() || stopping.get()) { report("Stop scanning before export");return }
        val p=project ?: return report("No project selected")
        executor.executeControl {
            try {
                val output=File(context.filesDir,"exports/${p.name}-${UUID.randomUUID()}.zip");output.parentFile!!.mkdirs()
                CaptureProject.export(p,output)
                if(destination!=null) {
                    val stream=context.contentResolver.openOutputStream(destination,"w") ?: error("Cannot open selected export document")
                    stream.use { target -> output.inputStream().use { source -> source.copyTo(target,64*1024) } }
                    report("Scan exported to selected document")
                } else report("Export saved: ${output.name}")
            } catch(e:Exception) {
                exportErrors++;lastOperationFailure="EXPORT:${e.message}";updateStatus()
                report("Export failed: ${e.message}"); android.util.Log.e("MyndhamrCapture","EXPORT_FAILED",e)
            }
        }
    }
    fun reopenLatest() {
        if(state=="STARTING" || accepting.get() || stopping.get()) return
        val token=synchronized(gate) { generation }
        executor.executeControl {
            try {
                val p=File(context.filesDir,"scans").listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.lastModified() }
                if(p==null)report("No saved project") else {
                    if(CaptureProject.readManifest(p).state==CaptureState.RECORDING) {
                        CaptureProject.recover(p).use { it.finish(SystemClock.elapsedRealtimeNanos(),CaptureState.INTERRUPTED) }
                    }
                    val result=CaptureProject.validate(p)
                    require(result.valid) { "Invalid saved project: ${result.diagnostics.joinToString()}" }
                    val savedState=requireNotNull(result.manifest).state.name
                    synchronized(gate) {
                        if(token!=generation || destroyed) return@executeControl
                        project=p;frames=result.frames;keyframes=result.keyframes
                        state=savedState;tracking="NONE";failure=null
                    }
                    updateStatus();report("Saved project: ${p.name} | $savedState | frames=${result.frames} | keyframes=${result.keyframes}")
                }
            } catch(e:Exception) { reopenErrors++;lastOperationFailure="REOPEN:${e.message}";updateStatus();report("Reopen failed: ${e.message}") }
        }
    }
    fun destroy() { destroyed=true;if(accepting.get() || state=="STARTING" || stopping.get())stop(CaptureState.INTERRUPTED) else executor.shutdown() }
    private fun updateStatus() {
        val value=JSONObject().put("guide",guidance.value.diagnostics()).put("state",state).put("project",project?.name).put("frames",frames).put("keyframes",keyframes)
            .put("tracking",tracking).put("queue",executor.queueSize).put("queueHighWater",queueHighWater).put("queuedBytes",executor.queuedBytes).put("failure",failure).put("failureCallbackErrors",executor.failureCallbackErrors).put("queueLifetimeLastFailure",executor.lastFailure)
            .put("pendingKeyframe",keyframe.get()).put("exportErrors",exportErrors).put("reopenErrors",reopenErrors).put("lastOperationFailure",lastOperationFailure)
        // Small operational status is derived, outside immutable project. Avoid disk on capture threads.
        android.os.Handler(android.os.Looper.getMainLooper()).post { report("$state | $tracking | frames=$frames | keyframes=$keyframes${failure?.let { " | $it" } ?: ""}") }
        executor.offerOptional { File(context.filesDir,"capture-status.json").writeText(value.toString()) }
    }
}
