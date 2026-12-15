package com.example.faceextract

/**
 * Every knob the user can turn from the UI. Defaults are safe for a first run.
 */
data class ExtractConfig(
    /** 1 =真逐帧；10 = 每隔 10 帧取一帧；30 = 约每秒 1 帧(30fps 视频) */
    val frameStep: Int = 10,
    /** 最多处理多少帧, 0 = 不限制 */
    val maxFrames: Int = 0,
    /** 女性概率 >= 该值才保存 */
    val femaleThreshold: Float = 0.50f,
    /** 模型输出 [Male, Female] => 女性下标 1；若你的模型相反, 在界面上取消勾选即可 */
    val femaleIndex: Int = 1,
    /** 人脸框外扩比例, 0.0 = 严格只取人脸矩形(不取其他) */
    val paddingRatio: Float = 0.0f,
    /** 小于该像素的人脸框丢弃 */
    val minFacePx: Int = 40,
    /** 输出 JPEG 质量 */
    val jpegQuality: Int = 90
) {
    fun validate() {
        require(frameStep >= 1) { "抽帧步长至少为 1" }
        require(maxFrames >= 0) { "最大帧数不能为负" }
        require(femaleThreshold in 0f..1f) { "女性阈值需在 0~1 之间" }
        require(femaleIndex == 0 || femaleIndex == 1) { "女性下标只能是 0 或 1" }
        require(paddingRatio in 0f..1f) { "外扩比例需在 0~1 之间" }
        require(minFacePx >= 10) { "最小人脸像素至少 10" }
        require(jpegQuality in 1..100) { "JPEG 质量需在 1~100" }
    }
}
