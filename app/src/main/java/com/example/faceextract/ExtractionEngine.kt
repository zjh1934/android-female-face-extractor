package com.example.faceextract

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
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
    val noFace: Int,
    val skipped: Int,
    val badPose: Int,
    val badLight: Int,
    val blurred: Int,
    val occluded: Int,
    val maleRejected: Int,
    val uncertain: Int,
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

        var source: FrameSource = if (cfg.highQualityDecode) {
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
            .setLandmarkMode(
                if (cfg.qualityGate) FaceDetectorOptions.LANDMARK_MODE_ALL
                else FaceDetectorOptions.LANDMARK_MODE_NONE
            )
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
        val useTimeFallback = total == 0L && source is MetadataFrameSource

        var firstFrameLogged = false
        var diagnostic = ""
        var noFace = 0      // 没有人脸的帧，自动跳过
        var skipped = 0     // 取不到帧的抽帧，自动跳过
        var badPose = 0     // 侧脸过大，直接不判性别
        var badLight = 0    // 过暗 / 过曝
        var blurred = 0     // 运动模糊 / 失焦
        var occluded = 0    // 关键部位被遮挡
        var maleRejected = 0 // 明确判为男性
        var uncertain = 0   // 落在 abstain 区间，不猜

        suspend fun saveCheckpoint(next: Int, completed: Boolean = false) {
            CheckpointStore.save(app, TaskState(
                runId, uriStr, sig, cfg.mode.name, treeUri?.toString() ?: "",
                next, processed, faces, saved, completed, System.currentTimeMillis()
            ))
        }

        suspend fun handleFrame(bmp: Bitmap, frameNo: Int) {
            if (!firstFrameLogged) {
                firstFrameLogged = true
                diagnostic = source.diagnostic()
                log(diagnostic)
            }
            val detected = try {
                Tasks.await(detector.process(InputImage.fromBitmap(bmp, 0)))
            } catch (_: Throwable) { emptyList() }
            // 关键：这一帧没有脸，什么都不写、什么都不问，直接继续下一帧
            if (detected.isEmpty()) noFace++
            for ((faceIdx, face) in detected.withIndex()) {
                faces++
                val box = face.boundingBox
                if (box.width() < cfg.minFacePx || box.height() < cfg.minFacePx) continue

                // 1) 姿态门控：大侧脸是性别误判的主要来源之一，直接不判、不输出
                val yaw = kotlin.math.abs(face.headEulerAngleY)
                if (yaw > cfg.maxYawDeg) { badPose++; continue }

                // 2) 遮挡门控：ML Kit 不给遮挡信号，但关键 landmark 缺失可作代理
                if (cfg.qualityGate &&
                    (face.getLandmark(FaceLandmark.LEFT_EYE) == null ||
                     face.getLandmark(FaceLandmark.RIGHT_EYE) == null ||
                     face.getLandmark(FaceLandmark.NOSE_BASE) == null)
                ) { occluded++; continue }

                // 3) 性别判定用"宽松裁剪"：训练数据是含头发/下颌的对齐人脸，
                //    ML Kit boundingBox 是紧框，会把女性高置信度判成男性。
                //    这一步只影响判定，不影响最终输出图片。
                val genderRect = cropRect(box, bmp.width, bmp.height, cfg.genderPaddingRatio)
                val genderBmp = Bitmap.createBitmap(
                    bmp, genderRect.left, genderRect.top, genderRect.width(), genderRect.height()
                )

                // 4) 光照 / 清晰度门控：极端光照与模糊是误判的主要来源
                if (cfg.qualityGate) {
                    val q = try { FrameQuality.of(genderBmp) } catch (_: Throwable) { null }
                    if (q != null && (q.luma < cfg.minLuma || q.luma > cfg.maxLuma)) {
                        badLight++; genderBmp.recycle(); continue
                    }
                    if (q != null && q.sharpness < cfg.minSharpness) {
                        blurred++; genderBmp.recycle(); continue
                    }
                }
                val female = try {
                    classifier.probabilities(genderBmp)[cfg.femaleIndex]
                } catch (_: Throwable) { 0f }
                genderBmp.recycle()

                // 5) abstain：低置信度不猜，明确判男的直接丢
                if (female < cfg.femaleThreshold) {
                    val maleSide = 1f - cfg.femaleThreshold
                    if (female <= maleSide) maleRejected++ else uncertain++
                    continue
                }

                // 6) 输出仍按用户设定的裁剪比例，保持"只取人脸"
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
                val base = String.format(Locale.US, "f%06d_%d_f%.2f", frameNo, faceIdx, female)
                if (sink.write(base, faceBmp)) saved++
                faceBmp.recycle()
            }
            if (processed == 1) {
                log("首帧：性别判定外扩 ${cfg.genderPaddingRatio}，输出外扩 ${cfg.paddingRatio}；小于 ${cfg.minFacePx}px 的框已丢弃")
            }
            bmp.recycle()
        }

        suspend fun report() {
            if (processed == 1 || processed % 5 == 0) {
                withContext(Dispatchers.Main) {
                    onProgress(Progress(processed, planned, faces, saved))
                }
            }
        }

        var lastSample = startSample
        try {
            if (useTimeFallback) {
                val intervalUs = (1_000_000.0 / source.estimatedFps).toLong() * step
                val endUs = if (source.durationMs > 0) source.durationMs * 1000L else Long.MAX_VALUE / 4
                var sample = startSample
                while (sample < endSample) {
                    currentCoroutineContext().ensureActive()
                    val t = sample.toLong() * intervalUs
                    if (t >= endUs) break
                    processed++
                    val bmp = try { source.frameAtTime(t) } catch (_: Throwable) { null }
                    if (bmp == null) skipped++ else handleFrame(bmp, (t / intervalUs.coerceAtLeast(1)).toInt())
                    lastSample = sample + 1
                    saveCheckpoint(lastSample)
                    report()
                    sample++
                }
            } else {
                var sample = startSample
                var failures = 0
                while (sample < endSample) {
                    currentCoroutineContext().ensureActive()
                    val idx = sample.toLong() * step
                    if (total > 0 && idx >= total) break
                    processed++
                    // 解码层任何异常都按"这一帧跳过"处理，绝不让整条任务崩掉
                    val bmp = try { source.frameAt(idx) } catch (_: Throwable) { null }
                    if (bmp == null) {
                        skipped++
                        failures++
                        if (failures >= 5) {
                            if (source is CodecFrameSource) {
                                // 硬解码在这台机器上不靠谱：不中断、不重来，就地换引擎继续
                                try { source.close() } catch (_: Throwable) {}
                                source = MetadataFrameSource(app, videoUri)
                                failures = 0
                                log("MediaCodec 连续 5 帧取不到画面，自动切到 MediaMetadataRetriever 继续（任务不中断）")
                                continue
                            }
                            log("连续 5 个抽帧取不到画面，判定已到片尾，正常收尾")
                            break
                        }
                    } else {
                        failures = 0
                        try { handleFrame(bmp, idx.toInt()) } catch (t: Throwable) {
                            log("第 ${idx} 帧处理异常已跳过：${t.message}")
                        }
                    }
                    lastSample = sample + 1
                    saveCheckpoint(lastSample)
                    report()
                    sample++
                }
            }
            if (noFace > 0 || skipped > 0) {
                log("自动跳过：无人脸 $noFace 帧、取不到画面 $skipped 帧（未输出任何图片）")
            }
            log("性别判定：判男丢弃 $maleRejected、不确定丢弃 $uncertain；女性保存 $saved")
            log("门控丢弃：侧脸 $badPose、光照 $badLight、模糊 $blurred、遮挡 $occluded")
            saveCheckpoint(lastSample, completed = true)
        } finally {
            try { detector.close() } catch (_: Throwable) {}
            classifier.close()
            source.close()
        }

        return ExtractStats(
            processed, faces, saved, noFace, skipped, badPose, badLight, blurred,
            occluded, maleRejected, uncertain,
            System.currentTimeMillis() - start, sink.displayPath, diagnostic, runId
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
