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
    /** 女性概率 >= 该值才保存 */
    val femaleThreshold: Float = 0.50f,
    /** 模型输出 [Male, Female] => 女性下标 1 */
    val femaleIndex: Int = 1,
    /** 人脸框外扩比例；0 = 严格只取人脸矩形。默认带一点上下文，观感更清晰 */
    val paddingRatio: Float = 0.15f,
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
        require(paddingRatio in 0f..1f) { "外扩比例需在 0~1 之间" }
        require(minFacePx >= 10) { "最小人脸像素至少 10" }
        require(jpegQuality in 1..100) { "JPEG 质量需在 1~100" }
        require(targetFacePx == 0 || targetFacePx in 64..2048) { "输出人脸最小边需为 0 或 64~2048" }
    }

    /** 关键参数指纹：改了就不允许直接续跑旧任务 */
    fun signature(videoUri: String): String = listOf(
        videoUri, frameStep, maxFrames, femaleThreshold, femaleIndex,
        paddingRatio, minFacePx, jpegQuality, format.name, highQualityDecode,
        targetFacePx, mode.name
    ).joinToString("|").hashCode().toString()
}
