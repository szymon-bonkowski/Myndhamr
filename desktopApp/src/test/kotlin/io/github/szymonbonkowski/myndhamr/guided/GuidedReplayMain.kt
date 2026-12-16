package io.github.szymonbonkowski.myndhamr.guided

import io.github.szymonbonkowski.myndhamr.domain.GuidedCapture
import io.github.szymonbonkowski.myndhamr.domain.GuideInput
import io.github.szymonbonkowski.myndhamr.domain.LumaStats
import io.github.szymonbonkowski.myndhamr.scan.v1.*
import io.github.szymonbonkowski.myndhamr.store.CaptureProject
import java.io.File
import kotlin.math.atan
import kotlin.math.min
import kotlin.math.PI

/** Offline replay of only persisted I420 keyframes. This tool never opens or changes source files. */
fun main(args: Array<String>) {
    require(args.size == 3 && args[0].isNotBlank() && args[1].isNotBlank()) {
        "Usage: :desktopApp:guidedReplay -Pscan=/absolute/source.scan3d -Psubset=/absolute/derived.scan3d [-Poutput=/absolute/replay.csv]"
    }
    val source = File(args[0]).canonicalFile
    val subset = File(args[1]).canonicalFile
    require(source.isDirectory && source != subset && !subset.toPath().startsWith(source.toPath()) && !subset.exists()) {
        "Source must exist and subset must be a new directory outside the source project"
    }
    val output = args[2].takeIf(String::isNotBlank)?.let { File(it).canonicalFile }
    require(output == null || !output.exists()) { "CSV output already exists" }
    require(output == null || !output.toPath().startsWith(source.toPath())) { "CSV output must be outside source project" }
    val validation = CaptureProject.validate(source)
    require(validation.valid) { "Invalid source project: ${validation.diagnostics.joinToString("; ")}" }

    val frames = mutableListOf<CaptureFrame>()
    CaptureProject.visitFrames(source) { if (it.keyframe) frames += it }
    val capture = GuidedCapture()
    val rows = mutableListOf<String>("frame_id,ar_time_ns,accepted,reason,percent,preflight,baseline_m,angle_deg,decision,gap")
    val selectedIds = mutableSetOf<Long>()
    var acceptedCount = 0
    var replayed = 0
    for (frame in frames) {
        require(frame.hasRgb() && frame.rgb.encoding.equals("i420", true)) {
            "Keyframe ${frame.frameId} is not stored as I420; replay only supports raw I420 keyframes"
        }
        val width = frame.imageWidth
        val height = frame.imageHeight
        val bytes = File(source, frame.rgb.path).readBytes()
        val ySize = width.toLong() * height
        val chromaSize = ((width + 1L) / 2L) * ((height + 1L) / 2L)
        require(width >= 12 && height >= 12 && bytes.size.toLong() == ySize + 2 * chromaSize) {
            "Keyframe ${frame.frameId} has invalid I420 dimensions/asset length"
        }
        val quality = LumaStats.measure(width, height) { x, y -> bytes[y * width + x].toInt() and 0xff }
        val intrinsics = frame.intrinsics
        val calibrated = frame.hasIntrinsics() && intrinsics.fx.isFinite() && intrinsics.fy.isFinite() &&
            intrinsics.fx > 0 && intrinsics.fy > 0 && intrinsics.width == width && intrinsics.height == height &&
            intrinsics.cx.isFinite() && intrinsics.cy.isFinite()
        val fov = if (calibrated) min(2 * atan(width / (2 * intrinsics.fx)), 2 * atan(height / (2 * intrinsics.fy))) * 180 / PI else 0.0
        val pose = if (frame.hasPose()) frame.pose.columnMajorList else emptyList()
        val result = capture.observe(GuideInput(frame.frameId, frame.arTimestamp.valueNs,
            frame.trackingState == TrackingState.TRACKING, pose, calibrated, fov, quality))
        replayed++
        if (result.accepted) { acceptedCount++; selectedIds += frame.frameId }
        rows += listOf(frame.frameId.toString(), frame.arTimestamp.valueNs.toString(), result.accepted.toString(), result.reason,
            result.snapshot.percent.toString(), result.snapshot.preflight, result.baseline.toString(), result.angle.toString(), result.decision, result.gap.toString())
            .joinToString(",") { csv(it) }
    }
    require(replayed > 0) { "Source contains no persisted I420 keyframes" }
    writeSubset(source, subset, validation.manifest!!, frames.filter { it.frameId in selectedIds })
    output?.writeText(rows.joinToString("\n", postfix = "\n"))
    println(rows.joinToString("\n"))
    println("summary: replayed=$replayed accepted=$acceptedCount subset_frames=${selectedIds.size} subset=${subset.absolutePath}")
}

private fun csv(value: String) = "\"${value.replace("\"", "\"\"")}\""

private fun writeSubset(source: File, target: File, original: CaptureManifest, frames: List<CaptureFrame>) {
    val derivedManifest = original.toBuilder().setProjectId(original.projectId + "-guided-" + System.currentTimeMillis())
        .setState(CaptureState.RECORDING).setEndedNs(0).clearStreams().build()
    val writer = CaptureProject.create(target, derivedManifest)
    writer.use {
        writer.appendEvent(SessionEvent.newBuilder().setType("GUIDED_REPLAY_SUBSET_SOURCE")
            .setTimestamp(Timestamp.newBuilder().setValueNs(frames.firstOrNull()?.arTimestamp?.valueNs ?: original.startedNs)
                .setClockDomain(frames.firstOrNull()?.arTimestamp?.clockDomain ?: "APPLICATION_ELAPSED"))
            .setDetail("sourceProjectId=${original.projectId}; selected persisted I420 keyframes only; raw source unchanged").build())
        for (frame in frames) {
            val builder = frame.toBuilder().setRgb(copyAsset(writer, source, "rgb/${frame.frameId}.i420", frame.rgb))
            frame.depthList.forEachIndexed { index, depth ->
                val copied = depth.toBuilder()
                if (depth.hasDepth()) copied.depth = copyAsset(writer, source, "depth/${frame.frameId}-$index.bin", depth.depth)
                if (depth.hasConfidence()) copied.confidence = copyAsset(writer, source, "confidence/${frame.frameId}-$index.bin", depth.confidence)
                builder.setDepth(index, copied)
            }
            writer.appendFrame(builder.build())
        }
        CaptureProject.visitCamera(source) { writer.appendCamera(it) }
        CaptureProject.visitImu(source) { writer.appendImu(it) }
        writer.finish(original.endedNs.coerceAtLeast(original.startedNs), original.state)
    }
    val result = CaptureProject.validate(target)
    require(result.valid) { "Derived subset invalid: ${result.diagnostics.joinToString("; ")}" }
}

private fun copyAsset(writer: io.github.szymonbonkowski.myndhamr.store.CaptureWriter, source: File, path: String, asset: Asset): Asset =
    writer.writeAsset("assets/$path", File(source, asset.path).readBytes(), asset.encoding)
