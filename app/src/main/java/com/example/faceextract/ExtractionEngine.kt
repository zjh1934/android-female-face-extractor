package com.example.faceextract

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Progress(val processed: Int, val total: Int, val faces: Int, val saved: Int)

data class ExtractStats(
    val processed: Int,
    val faces: Int,
    val saved: Int,
    val elapsedMs: Long,
    val outputPath: String,
    val diagnostic: String,
    val runId: String
)

/**
 * video -> frame (sampled, full resolution) -> ML Kit face boxes -> tight/expanded face crop
 * -> TFLite gender prob -> keep only female -> one PNG/JPEG per face.
 * Every completed frame advances an atomic checkpoint so a cancelled/crashed run can resume.
 */
object ExtractionEngine {

    suspend fun run(
        context: Context,
        videoUri: Uri,
        cfg: ExtractConfig,
        treeUri: Uri?,
        resume: Boolean,
        onProgress: suspend (Progress) -> Unit,
        onLog: suspend (String) -> Unit
    ): ExtractStats {
        cfg.validate()
        val app = context.applicationContext
        val uriStr = videoUri.toString()
        val sig = cfg.signature(uriStr)

        val old = CheckpointStore.latestUnfinished(app)
        val usableState = if (resume) old?.takeIf { st ->
            st.configSig == sig && st.mode == cfg.mode.name &&
                (cfg.mode != OutputMode.CUSTOM || st.treeUri == (treeUri?.toString() ?: ""))
        } else null
        val usable = usableState != null
        val runId = usableState?.runId
            ?: "faces_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

        val sink = OutputSink(app, cfg, treeUri, runId)
        if (!sink.ensure()) error("输出目录不可用：${sink.displayPath}")

        suspend fun log(s: String) { withContext(Dispatchers.Main) { onLog(s) } }

        var processed = usableState?.processed ?: 0
        var faces = usableState?.faces ?: 0
        var saved = usableState?.saved ?: 0
        val startSample = usableState?.nextSample ?: 0
        val start = System.currentTimeMillis()

        log(if (usable) "断点续跑：从第 $startSample 个抽样继续（已完成 $processed 帧）" else "新建任务：$runId")

        val source: FrameSource = if (cfg.highQualityDecode) {
            try {
                CodecFrameSource(app, videoUri).also { log("解码：MediaCodec 原始分辨率") }
            } catch (t: Throwable) {
                log("MediaCodec 不可用（${t.message}），回退 MediaMetadataRetriever")
                MetadataFrameSource(app, videoUri)
            }
        } else {
            MetadataFrameSource(app, videoUri).also { log("解码：MediaMetadataRetriever / ARGB_8888") }
        }

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.06f)
            .build()
        val detector = FaceDetection.getClient(options)
        val classifier = GenderClassifier(app)

        val step = cfg.frameStep.coerceAtLeast(1)
        val limit = if (cfg.maxFrames > 0) cfg.maxFrames else Int.MAX_VALUE
        val total = source.totalFrames
        val estimated = if (total > 0) total
            else (source.durationMs / 1000f * source.estimatedFps).toLong().coerceAtLeast(0)
        val plannedSamples = if (estimated > 0) ((estimated + step - 1) / step).toInt() else limit
        val planned = if (limit != Int.MAX_VALUE) minOf(plannedSamples, limit) else plannedSamples
        val endSample = if (planned > 0) planned else Int.MAX_VALUE
        val timeFallback = total == 0L && !cfg.highQualityDecode

        var firstFrameLogged = false
        var diagnostic = ""

        suspend fun saveCheckpoint(next: Int, completed: Boolean = false) {
            CheckpointStore.save(app, TaskState(
                runId, uriStr, sig, cfg.mode.name, treeUri?.toString() ?: "",
                next, processed, faces, saved, completed, System.currentTimeMillis()
            ))
        }

        suspend fun handleFrame(bmp: Bitmap, frameNo: Int) {
            processed++
            if (!firstFrameLogged) {
                firstFrameLogged = true
                diagnostic = source.diagnostic()
                log(diagnostic)
            }
            val detected = try {
                Tasks.await(detector.process(InputImage.fromBitmap(bmp, 0)))
            } catch (_: Throwable) { emptyList() }
            for ((faceIdx, face) in detected.withIndex()) {
                val box = face.boundingBox
                if (box.width() < cfg.minFacePx || box.height() < cfg.minFacePx) continue
                val rect = cropRect(box, bmp.width, bmp.height, cfg.paddingRatio)
                var faceBmp = Bitmap.createBitmap(bmp, rect.left, rect.top, rect.width(), rect.height())
                if (cfg.targetFacePx > 0) {
                    val short = minOf(faceBmp.width, faceBmp.height)
                    if (short > 0 && short != cfg.targetFacePx) {
                        val k = cfg.targetFacePx.toFloat() / short
                        val nw = (faceBmp.width * k).toInt().coerceAtLeast(1)
                        val nh = (faceBmp.height * k).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(faceBmp, nw, nh, true)
                        if (scaled !== faceBmp) { faceBmp.recycle(); faceBmp = scaled }
                    }
                }
                val female = try {
                    classifier.probabilities(faceBmp)[cfg.femaleIndex]
                } catch (_: Throwable) { 0f }
                if (female >= cfg.femaleThreshold) {
                    val base = String.format(Locale.US, "f%06d_%d_f%.2f", frameNo, faceIdx, female)
                    if (sink.write(base, faceBmp)) saved++
                }
                faceBmp.recycle()
            }
            if (processed == 1) log("首帧人脸裁切尺寸示例见输出文件；小于 ${cfg.minFacePx}px 的框已丢弃")
            bmp.recycle()
            if (processed == 1 || processed % 5 == 0) {
                withContext(Dispatchers.Main) {
                    onProgress(Progress(processed, planned, faces, saved))
                }
            }
        }

        var lastSample = startSample
        try {
            if (timeFallback) {
                val intervalUs = (1_000_000.0 / source.estimatedFps).toLong() * step
                val endUs = if (source.durationMs > 0) source.durationMs * 1000L else Long.MAX_VALUE / 4
                var sample = startSample
                while (sample < endSample) {
                    currentCoroutineContext().ensureActive()
                    val t = sample.toLong() * intervalUs
                    if (t >= endUs) break
                    val bmp = source.frameAtTime(t) ?: break
                    handleFrame(bmp, (t / intervalUs.coerceAtLeast(1)).toInt())
                    lastSample = sample + 1
                    saveCheckpoint(lastSample)
                    sample++
                }
            } else {
                var sample = startSample
                var failures = 0
                while (sample < endSample) {
                    currentCoroutineContext().ensureActive()
                    val idx = sample.toLong() * step
                    if (total > 0 && idx >= total) break
                    val bmp = source.frameAt(idx)
                    if (bmp == null) {
                        failures++
                        if (failures >= 5) {
                            log("连续取帧失败，提前结束（容器不支持或已到片尾）")
                            break
                        }
                    } else {
                        failures = 0
                        handleFrame(bmp, idx.toInt())
                    }
                    lastSample = sample + 1
                    saveCheckpoint(lastSample)
                    sample++
                }
            }
            saveCheckpoint(lastSample, completed = true)
        } finally {
            try { detector.close() } catch (_: Throwable) {}
            classifier.close()
            source.close()
        }

        return ExtractStats(
            processed, faces, saved, System.currentTimeMillis() - start,
            sink.displayPath, diagnostic, runId
        )
    }

    private fun cropRect(box: Rect, w: Int, h: Int, pad: Float): Rect {
        val px = (box.width() * pad).toInt()
        val py = (box.height() * pad).toInt()
        val l = (box.left - px).coerceAtLeast(0)
        val t = (box.top - py).coerceAtLeast(0)
        val r = (box.right + px).coerceAtMost(w).coerceAtLeast(l + 1)
        val b = (box.bottom + py).coerceAtMost(h).coerceAtLeast(t + 1)
        return Rect(l, t, r, b)
    }
}
