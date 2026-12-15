package com.example.faceextract

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Progress(
    val processed: Int,
    val total: Int,
    val faces: Int,
    val saved: Int
)

data class ExtractStats(
    val processed: Int,
    val faces: Int,
    val saved: Int,
    val elapsedMs: Long,
    val outputPath: String
)

/**
 * The whole pipeline, on-device and offline:
 * video -> frame (sampled) -> ML Kit face boxes -> tight face crop
 * -> TFLite gender prob -> keep only female -> one JPEG per face.
 */
object ExtractionEngine {

    suspend fun run(
        context: Context,
        videoUri: Uri,
        cfg: ExtractConfig,
        onProgress: suspend (Progress) -> Unit
    ): ExtractStats {
        cfg.validate()
        val app = context.applicationContext
        val dirName = "faces_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val albumPath = "${Environment.DIRECTORY_PICTURES}/FaceOnlyExtractor/$dirName"
        val fallbackDir = File(
            app.getExternalFilesDir(Environment.DIRECTORY_PICTURES),
            "FaceOnlyExtractor/$dirName"
        ).apply { mkdirs() }

        var processed = 0
        var faces = 0
        var saved = 0
        var usedFallback = false
        var planned = 0
        val start = System.currentTimeMillis()

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.08f)
            .build()
        val detector = FaceDetection.getClient(options)
        val classifier = GenderClassifier(app)
        val extractor = FrameExtractor(app, videoUri)

        suspend fun handleFrame(bmp: Bitmap, frameNo: Int) {
            processed++
            val detected = try {
                Tasks.await(detector.process(InputImage.fromBitmap(bmp, 0)))
            } catch (_: Throwable) {
                emptyList()
            }
            for ((faceIdx, face) in detected.withIndex()) {
                faces++
                val box = face.boundingBox
                if (box.width() < cfg.minFacePx || box.height() < cfg.minFacePx) continue
                val rect = cropRect(box, bmp.width, bmp.height, cfg.paddingRatio)
                val faceBmp = Bitmap.createBitmap(bmp, rect.left, rect.top, rect.width(), rect.height())
                val female = try {
                    classifier.probabilities(faceBmp)[cfg.femaleIndex]
                } catch (_: Throwable) {
                    0f
                }
                if (female >= cfg.femaleThreshold) {
                    val name = String.format(
                        Locale.US, "f%06d_%d_f%.2f.jpg", frameNo, faceIdx, female
                    )
                    val ok = saveToMediaStore(app, faceBmp, name, albumPath, cfg.jpegQuality)
                    if (ok) {
                        saved++
                    } else if (saveToFallback(fallbackDir, name, faceBmp, cfg.jpegQuality)) {
                        saved++
                        usedFallback = true
                    }
                }
                faceBmp.recycle()
            }
            bmp.recycle()
            if (processed == 1 || processed % 5 == 0) {
                withContext(Dispatchers.Main) {
                    onProgress(Progress(processed, planned, faces, saved))
                }
            }
        }

        try {
            val step = cfg.frameStep.coerceAtLeast(1)
            val limit = if (cfg.maxFrames > 0) cfg.maxFrames else Int.MAX_VALUE
            val total = extractor.totalFrames
            planned = if (total > 0) {
                val p = ((total + step - 1) / step).toInt()
                if (limit != Int.MAX_VALUE) minOf(p, limit) else p
            } else {
                if (limit != Int.MAX_VALUE) limit else 0
            }

            if (total > 0) {
                var idx = 0L
                var failures = 0
                while (idx < total && processed < limit) {
                    currentCoroutineContext().ensureActive()
                    val bmp = extractor.frameAtIndex(idx.toInt())
                    if (bmp == null) {
                        failures++
                        if (failures >= 5) break   // unsupported container / end of decodable frames
                    } else {
                        failures = 0
                        handleFrame(bmp, idx.toInt())
                    }
                    idx += step
                }
            } else {
                // No frame count in metadata: walk by timestamp instead.
                val intervalUs = (1_000_000.0 / extractor.estimatedFps).toLong() * step
                val endUs = if (extractor.durationMs > 0) {
                    extractor.durationMs * 1000L
                } else {
                    Long.MAX_VALUE / 4
                }
                var t = 0L
                var failures = 0
                while (t < endUs && processed < limit) {
                    currentCoroutineContext().ensureActive()
                    val bmp = extractor.frameAtTime(t)
                    if (bmp == null) {
                        failures++
                        if (failures >= 5) break
                    } else {
                        failures = 0
                        handleFrame(bmp, (t / intervalUs.coerceAtLeast(1)).toInt())
                    }
                    t += intervalUs.coerceAtLeast(1)
                }
            }
        } finally {
            try { detector.close() } catch (_: Throwable) {}
            classifier.close()
            extractor.close()
        }

        val outputPath = if (usedFallback) fallbackDir.absolutePath else albumPath
        return ExtractStats(
            processed, faces, saved, System.currentTimeMillis() - start, outputPath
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

    private fun saveToMediaStore(
        context: Context,
        bmp: Bitmap,
        name: String,
        albumPath: String,
        quality: Int
    ): Boolean {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, albumPath)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                } else {
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                        "FaceOnlyExtractor/${albumPath.substringAfterLast('/')}"
                    )
                    dir.mkdirs()
                    put(MediaStore.Images.Media.DATA, File(dir, name).absolutePath)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            val ok = resolver.openOutputStream(uri)?.use {
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, it)
            } ?: false
            if (Build.VERSION.SDK_INT >= 29) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    private fun saveToFallback(dir: File, name: String, bmp: Bitmap, quality: Int): Boolean = try {
        File(dir, name).outputStream().use {
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, it)
        }
        true
    } catch (_: Throwable) {
        false
    }
}
