package com.example.faceextract

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.media.Image
import android.media.ImageReader
import android.graphics.PixelFormat

interface FrameSource : AutoCloseable {
    val totalFrames: Long
    val durationMs: Long
    val estimatedFps: Float
    val nativeWidth: Int
    val nativeHeight: Int
    /** 取第 frameIndex 帧（0-based）；null = 结束或解码失败 */
    fun frameAt(frameIndex: Long): Bitmap?
    /** 无帧数元数据的容器走时间戳路线；MediaCodec 路线不支持 */
    fun frameAtTime(timeUs: Long): Bitmap? = null
    fun diagnostic(): String
}

/** 读一次元数据，两种解码器共用 */
private fun readMetadata(context: Context, uri: Uri): LongArray {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        val frames = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            ?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.trim()?.toLongOrNull() ?: 0L
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.trim()?.toLongOrNull() ?: 0L
        longArrayOf(frames, dur, w, h)
    } catch (_: Throwable) {
        longArrayOf(0, 0, 0, 0)
    } finally {
        try { r.release() } catch (_: Throwable) {}
    }
}

private fun fps(frames: Long, dur: Long): Float =
    if (frames > 0 && dur > 0) (frames * 1000f / dur).coerceIn(1f, 120f) else 30f

/**
 * MediaMetadataRetriever 路线。
 * 1.1 起显式指定 ARGB_8888，避免部分厂商默认返回 RGB_565 / 缩放过的缩略图。
 */
class MetadataFrameSource(context: Context, uri: Uri) : FrameSource {
    private val retriever = MediaMetadataRetriever()
    private val meta = readMetadata(context, uri)
    override val totalFrames = meta[0]
    override val durationMs = meta[1]
    override val nativeWidth = meta[2].toInt()
    override val nativeHeight = meta[3].toInt()
    override val estimatedFps = fps(totalFrames, durationMs)
    private var lastW = 0
    private var lastH = 0
    private var lastConfig = ""

    private val params: MediaMetadataRetriever.BitmapParams? =
        if (Build.VERSION.SDK_INT >= 30) {
            MediaMetadataRetriever.BitmapParams().apply {
                setPreferredConfig(Bitmap.Config.ARGB_8888)
            }
        } else null

    init { retriever.setDataSource(context, uri) }

    override fun frameAt(frameIndex: Long): Bitmap? {
        val b = try {
            if (params != null) retriever.getFrameAtIndex(frameIndex.toInt(), params)
            else retriever.getFrameAtIndex(frameIndex.toInt())
        } catch (_: Throwable) {
            null
        }
        if (b != null) {
            lastW = b.width; lastH = b.height
            lastConfig = b.config?.toString() ?: "?"
        }
        return b
    }

    override fun frameAtTime(timeUs: Long): Bitmap? {
        val b = try {
            if (params != null) retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, params)
            else retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (_: Throwable) { null }
        if (b != null) {
            lastW = b.width; lastH = b.height
            lastConfig = b.config?.toString() ?: "?"
        }
        return b
    }

    override fun diagnostic(): String {
        val scaled = if (nativeWidth > 0 && lastW > 0 && lastW < nativeWidth) " ⚠帧被缩小了" else ""
        return "MMR 视频 ${nativeWidth}×${nativeHeight} → 实取 ${lastW}×${lastH} $lastConfig$scaled"
    }

    override fun close() {
        try { retriever.release() } catch (_: Throwable) {}
    }
}

/**
 * MediaCodec + ImageReader 路线：把解码器输出直接渲染到 Surface，
 * 拿到与视频编码尺寸一致的原始分辨率帧，不经过 MMR 的"代表帧/缩略图"路径。
 */
class CodecFrameSource(context: Context, uri: Uri) : FrameSource {
    companion object { private const val TIMEOUT_US = 10_000L }

    private val extractor = MediaExtractor()
    private val meta = readMetadata(context, uri)
    override val totalFrames = meta[0]
    override val durationMs = meta[1]
    override val estimatedFps = fps(totalFrames, durationMs)

    private val codec: MediaCodec
    private val reader: ImageReader
    override val nativeWidth: Int
    override val nativeHeight: Int

    private var nextIndex = 0L
    private var inputEos = false
    private var outputEos = false
    private var lastW = 0
    private var lastH = 0

    init {
        extractor.setDataSource(context, uri, null)
        var track = -1
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) { track = i; break }
        }
        require(track >= 0) { "视频里没有可用的视频轨道" }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        nativeWidth = if (format.containsKey(MediaFormat.KEY_WIDTH))
            format.getInteger(MediaFormat.KEY_WIDTH) else meta[2].toInt()
        nativeHeight = if (format.containsKey(MediaFormat.KEY_HEIGHT))
            format.getInteger(MediaFormat.KEY_HEIGHT) else meta[3].toInt()
        require(nativeWidth > 0 && nativeHeight > 0) { "读不到视频分辨率" }
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        // 给解码器多一点缓冲余量，避免 Surface 生产快于消费时立刻 stall
        reader = ImageReader.newInstance(nativeWidth, nativeHeight, PixelFormat.RGBA_8888, 6)
        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, reader.surface, null, 0)
        codec.start()
    }

    /** 线性解码；恢复时会把已完成的帧解码后直接丢弃，保证帧号与检查点一致 */
    override fun frameAt(frameIndex: Long): Bitmap? {
        if (outputEos || frameIndex < nextIndex) return null
        while (nextIndex <= frameIndex) {
            val bmp = decodeNext() ?: return null
            val idx = nextIndex
            nextIndex++
            if (idx == frameIndex) return bmp
            bmp.recycle()
        }
        return null
    }

    private fun feedInput() {
        if (inputEos) return
        val idx = codec.dequeueInputBuffer(TIMEOUT_US)
        if (idx < 0) return
        val buf = codec.getInputBuffer(idx) ?: return
        val size = extractor.readSampleData(buf, 0)
        if (size < 0) {
            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEos = true
        } else {
            codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, extractor.sampleFlags)
            extractor.advance()
        }
    }

    private fun decodeNext(): Bitmap? {
        repeat(64) {
            if (outputEos) return null
            feedInput()
            val info = MediaCodec.BufferInfo()
            val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> return@repeat
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> return@repeat
                out < 0 -> return@repeat
                else -> {
                    val render = info.size > 0
                    codec.releaseOutputBuffer(out, render)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputEos = true
                        return null
                    }
                    if (!render) return@repeat
                    var image: Image? = null
                    repeat(60) {
                        // acquireLatestImage 在队列被占满时会抛 IllegalStateException，必须吞掉
                        image = try { reader.acquireLatestImage() } catch (_: Throwable) { null }
                        if (image != null) return@repeat
                        try { Thread.sleep(2) } catch (_: Throwable) {}
                    }
                    val img = image
                    if (img == null) {
                        // Surface 这一帧没吐出来：把队列里残留的全部 close，绝不能留给下一轮累积
                        drainReader()
                        return@repeat
                    }
                    val bmp = (try { imageToBitmap(img) } finally {
                        try { img.close() } catch (_: Throwable) {}
                    }) ?: run { drainReader(); return@repeat }
                    lastW = bmp.width; lastH = bmp.height
                    return bmp
                }
            }
        }
        return null
    }

    /** 把 ImageReader 队列里所有已渲染但未取走的 Image 全部释放 */
    private fun drainReader() {
        repeat(16) {
            val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return
            try { img.close() } catch (_: Throwable) {}
        }
    }

    /** RGBA_8888 Image → ARGB_8888 Bitmap，兼容 rowStride / pixelStride 非紧凑的情况 */
    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val row = ByteArray(rowStride)
        val argb = IntArray(w * h)
        try {
            for (y in 0 until h) {
                buffer.position(y * rowStride)
                buffer.get(row, 0, rowStride)
                for (x in 0 until w) {
                    val o = x * pixelStride
                    val r = row[o].toInt() and 0xFF
                    val g = row[o + 1].toInt() and 0xFF
                    val b = row[o + 2].toInt() and 0xFF
                    val a = row[o + 3].toInt() and 0xFF
                    argb[y * w + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        } catch (_: Throwable) {
            return null
        }
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }

    override fun diagnostic(): String =
        "MediaCodec 视频 ${nativeWidth}×${nativeHeight} → 实取 ${lastW}×${lastH} ARGB_8888（原始分辨率）"

    override fun close() {
        try { codec.stop() } catch (_: Throwable) {}
        try { codec.release() } catch (_: Throwable) {}
        try { extractor.release() } catch (_: Throwable) {}
        drainReader()
        try { reader.close() } catch (_: Throwable) {}
    }
}
