package com.example.faceextract

/** Where the JPEG/PNG crops go. ALBUM is intentionally NOT an option in 1.1. */
enum class OutputMode { PRIVATE, CUSTOM }

enum class OutputFormat(val ext: String, val mime: String) {
    PNG("png", "image/png"),
    JPEG("jpg", "image/jpeg")
}

data class ExtractConfig(
    /** 1 =真逐帧；10 = 每隔 10 帧取 1 帧；30 = 约每秒 1 帧(30fps 视频) */
    val frameStep: Int = 10,
    /** 最多处理多少帧, 0 = 不限制 */
    val maxFrames: Int = 0,
    /** 女性概率 >= 该值才保存；0.70 = 低置信度一律不猜（abstain） */
    val femaleThreshold: Float = 0.70f,
    /** 模型输出 [Male, Female] => 女性下标 1。上游训练 notebook 已确认 0=男 1=女 */
    val femaleIndex: Int = 1,
    /** 输出图片的人脸框外扩比例；0 = 严格只取人脸矩形 */
    val paddingRatio: Float = 0.15f,
    /** 性别判定用的宽松裁剪外扩比例（独立于输出裁剪）。
     *  训练数据是含头发/下颌的对齐人脸，紧框会把女性判成男性；0.20 有实测依据 */
    val genderPaddingRatio: Float = 0.20f,
    /** 允许的左右转头角度上限（度）；侧脸是主要误判来源 */
    val maxYawDeg: Float = 30f,
    /** 帧质量门控：过暗/过曝、模糊、关键部位被遮挡时不判性别（有论文依据） */
    val qualityGate: Boolean = true,
    /** 平均灰度低于此值视为过暗 */
    val minLuma: Int = 40,
    /** 平均灰度高于此值视为过曝 */
    val maxLuma: Int = 220,
    /** 64×64 灰度梯度能量下限，低于此值视为运动模糊/失焦 */
    val minSharpness: Float = 6f,
    /** 小于该像素的人脸框丢弃。调高可避免保存糊的小脸 */
    val minFacePx: Int = 96,
    /** 输出 JPEG 质量；PNG 模式忽略 */
    val jpegQuality: Int = 95,
    /** 无损输出，默认开 */
    val format: OutputFormat = OutputFormat.PNG,
    /** MediaCodec 原始分辨率硬解码；关掉则用 MediaMetadataRetriever(ARGB_8888) */
    val highQualityDecode: Boolean = true,
    /** 把裁出的人脸最小边等比缩放到该值，0 = 保留原始像素（不放大） */
    val targetFacePx: Int = 0,
    val mode: OutputMode = OutputMode.PRIVATE
) {
    fun validate() {
        require(frameStep >= 1) { "抽帧步长至少为 1" }
        require(maxFrames >= 0) { "最大帧数不能为负" }
        require(femaleThreshold in 0f..1f) { "女性阈值需在 0~1 之间" }
        require(femaleIndex == 0 || femaleIndex == 1) { "女性下标只能是 0 或 1" }
        require(paddingRatio in 0f..1f) { "输出外扩比例需在 0~1 之间" }
        require(genderPaddingRatio in 0f..1f) { "性别判定外扩比例需在 0~1 之间" }
        require(maxYawDeg in 0f..90f) { "最大转头角度需在 0~90 之间" }
        require(minLuma in 0..255 && maxLuma in 0..255 && minLuma < maxLuma) { "亮度区间不合法" }
        require(minSharpness >= 0f) { "清晰度下限不能为负" }
        require(minFacePx >= 10) { "最小人脸像素至少 10" }
        require(jpegQuality in 1..100) { "JPEG 质量需在 1~100" }
        require(targetFacePx == 0 || targetFacePx in 64..2048) { "输出人脸最小边需为 0 或 64~2048" }
    }

    /** 关键参数指纹：改了就不允许直接续跑旧任务 */
    fun signature(videoUri: String): String = listOf(
        videoUri, frameStep, maxFrames, femaleThreshold, femaleIndex,
        paddingRatio, genderPaddingRatio, maxYawDeg, qualityGate,
        minLuma, maxLuma, minSharpness,
        minFacePx, jpegQuality, format.name, highQualityDecode,
        targetFacePx, mode.name
    ).joinToString("|").hashCode().toString()
}
