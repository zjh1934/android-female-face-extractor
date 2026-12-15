# 女性人脸抽帧器 / Female Face Frame Extractor

一个纯离线、**手机上跑**的 Android demo：

> 丢一个视频进去 → 按可调步长抽帧 → 检测人脸 → **只裁人脸矩形，不取其他** → 判定是不是女人 → 只把女性人脸一帧帧输出成一堆 JPG。

不需要服务器、不需要 FFmpeg/NDK，检测和性别分类都在设备端跑。

## 拿 APK

CI 已经配好（`.github/workflows/build-apk.yml`）：

- push 到 `main`、提 PR、或手动 `workflow_dispatch` → 跑构建，产物在 Actions 的 **Artifacts** 里（`female-face-extractor-debug`，`app-debug.apk`）。
- 打 `v*` 标签 → 自动建 Release 并把 APK 挂上去，直接下载安装。

本地构建：`./gradlew assembleDebug`（JDK 17，Android SDK 35），APK 在 `app/build/outputs/apk/debug/`。

## 怎么用

1. 装 APK → **选择视频**（系统文件选择器）。
2. 调参数（会自动记住上次的值）：

| 参数 | 默认 | 说明 |
|---|---|---|
| 抽帧步长 | 10 | 每隔 N 帧取 1 帧。`1` = 真·一帧帧过；30fps 视频设 `30` ≈ 每秒 1 帧 |
| 最多处理帧数 | 0 | 0 = 不限制；建议先用 100 试跑一段 |
| 女性概率阈值 | 0.50 | 调高更严格（误判男的更少，但会漏），调低更宽松 |
| 人脸框外扩比例 | 0.0 | **0 = 严格只取人脸矩形**；想带点头发/下巴可设 0.1~0.2 |
| 最小人脸像素 | 40 | 太小的框直接丢 |
| JPEG 质量 | 90 | 1~100 |
| 女性下标 | 1 | 模型输出 `[Male, Female]`；若发现筛出来全是男的，取消勾选即可反转 |

3. 点 **开始抽帧**，随时可 **停止**。进度显示 `抽帧 x/y · 人脸 N · 已存 M`。
4. 输出：相册 `Pictures/FaceOnlyExtractor/faces_时间戳/`，文件名 `f帧号_第几张脸_f女性概率.jpg`（例如 `f000120_0_f0.93.jpg`），概率写进文件名方便事后二次筛。若 MediaStore 写入失败，自动回退到 `Android/data/com.example.faceextract/files/Pictures/FaceOnlyExtractor/`，界面日志会打印实际路径。

## 实现链路

```
MediaMetadataRetriever.getFrameAtIndex()  按步长取帧（无帧数元数据则按时间戳走）
        ↓
ML Kit Face Detection  →  face.boundingBox（Rect）
        ↓
Bitmap.createBitmap()   →  严格矩形裁剪
        ↓
TFLite 性别分类（128×128 RGB，float [0,1]）→ [p_male, p_female]
        ↓
p_female >= 阈值 → MediaStore 写 JPEG
```

- 抽帧：`FrameExtractor.kt`，`METADATA_KEY_VIDEO_FRAME_COUNT` + `getFrameAtIndex()`，API 28+，无需任何第三方解码库。
- 人脸框：`com.google.mlkit:face-detection:16.1.5`，`PERFORMANCE_MODE_FAST`。
- 性别：`GenderClassifier.kt` + `app/src/main/assets/model_gender_nonq.tflite`（输入 `[1,128,128,3]` float32，输出 `[1,2]` 概率）。
- 编排：`ExtractionEngine.kt`，协程 + `Tasks.await`，逐帧 `ensureActive()` 可随时停。

## 模型出处与许可

性别模型 `model_gender_nonq.tflite` 来自 [haturusinghe/cnn-age-gender-detection-android](https://github.com/haturusinghe/cnn-age-gender-detection-android)，上游训练代码在 [haturusinghe/cnn-age-gender](https://github.com/haturusinghe/cnn-age-gender)，用 UTKFace 训练，上游 README 标注输出为 `[Male, Female]`。该仓库未见明确模型权重许可证，**若要对外分发 APK，请先核查上游授权与 UTKFace 数据使用条款**。本仓库代码为 MIT（见 LICENSE）。

## 已知限制

- 性别分类是轻量 CNN 的概率判断，不是身份识别；妆容、侧脸、暗光、遮挡都会翻车，阈值要自己试。界面上给了下标开关和概率文件名，方便校准。
- 真逐帧（步长 1）在手机上很吃时间和内存：1 分钟 30fps 就是 1800 帧，每帧都要跑检测 + 若干次分类。先用「最多处理帧数 100」摸参数。
- `getFrameAtIndex()` 在少数容器/机型上可能取不到帧，连续 5 次失败会提前结束；无帧数元数据的视频会退化为按时间戳抽帧。
- minSdk 28（Android 9）。Android 9 写相册需要 `WRITE_EXTERNAL_STORAGE`（已声明 maxSdkVersion=28），Android 10+ 走 MediaStore 分区存储，无需权限。
