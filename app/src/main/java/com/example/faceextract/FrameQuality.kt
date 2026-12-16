package com.example.faceextract

import android.graphics.Bitmap

/** 一帧人脸裁片的质量诊断结果 */
data class Quality(val luma: Float, val sharpness: Float)

/**
 * 极轻量的帧质量评估：64×64 灰度上的平均亮度 + 相邻像素梯度能量。
 * 思路来自视频人口属性估计里的「先按属性做质量选帧再分类」(ICPR 2021)，
 * 不引入任何新模型/依赖，纯本地算术。
 */
object FrameQuality {

    fun of(face: Bitmap): Quality {
        val small = Bitmap.createScaledBitmap(face, 64, 64, true)
        val n = 64 * 64
        val px = IntArray(n)
        small.getPixels(px, 0, 64, 0, 0, 64, 64)
        if (small !== face) small.recycle()

        val gray = FloatArray(n)
        var sum = 0f
        for (i in 0 until n) {
            val c = px[i]
            // Rec.601 亮度，和训练时的 RGB 输入同一色彩空间方向
            val y = 0.299f * ((c shr 16) and 0xFF) +
                    0.587f * ((c shr 8) and 0xFF) +
                    0.114f * (c and 0xFF)
            gray[i] = y
            sum += y
        }
        val luma = sum / n

        // 水平 + 垂直相邻差绝对值的平均，近似拉普拉斯能量，越低越糊
        var grad = 0f
        var cnt = 0
        for (y in 0 until 64) {
            val row = y * 64
            for (x in 0 until 64) {
                val v = gray[row + x]
                if (x + 1 < 64) { grad += kotlin.math.abs(v - gray[row + x + 1]); cnt++ }
                if (y + 1 < 64) { grad += kotlin.math.abs(v - gray[row + 64 + x]); cnt++ }
            }
        }
        return Quality(luma, if (cnt > 0) grad / cnt else 0f)
    }
}
