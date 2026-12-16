# 女性人脸抽帧器 / Female Face Frame Extractor · v1.2

一个纯离线、**手机上跑**的 Android demo：

> 丢一个视频进来 → 按可调步长抽帧 → 检测人脸 → 只裁人脸（可外扩）→ 判定是不是女人 → 只把女性人脸输出成一堆图片。

不需要服务器、不需要 FFmpeg/NDK、不需要存储权限，检测和性别分类都在设备端跑。

## 拿 APK

CI 已配好（`.github/workflows/build-apk.yml`）：push 到 `main`、提 PR、或手动 `workflow_dispatch` → 构建并上传 Artifact；打 `v*` 标签 → 自动建 Release 并挂 APK。本地构建：`./gradlew assembleDebug`（JDK 17，Android SDK 35）。

## v1.2 修了什么（「遇到没人脸的画面就崩、还要手动搞」）

v1.1 在部分机型上会报 `maxImages (3) has already been acquired, call #close before acquiring more` 然后整个任务中断。根因不是"没人脸不跳过"，而是：

1. `ImageReader.acquireLatestImage()` 在队列占满时会抛 `IllegalStateException`，v1.1 没捕获；
2. 渲染了一帧但 30 次轮询没取到 Image 时，直接 `return null`，**那一帧留在队列里没 close**，下一轮又渲染，累积到 3 个就抛异常；
3. 异常冒泡到最外层 → 任务中断 → 留下"未完成断点" → 每次点开始都弹「发现未完成任务」要用户手动选，且检查点在失败时仍往前推，于是显示"已处理 0 帧、从第 6 个抽样继续"。

v1.2 对应处理：

- `ImageReader` 缓冲 3 → 6；所有 `acquireLatestImage()` 包 try-catch；取到后可靠 `close()`；取不到或转换失败时 `drainReader()` 把队列里残留的 Image 全部释放；`close()` 前也先排空。
- **没人脸的帧安静跳过**：`detected.isEmpty()` 时不写文件、不报错、不弹窗，只累计计数，完成时汇总「自动跳过无人脸 N 帧」。
- **引擎异常不再中断任务**：解码层任何异常按"这一帧跳过"处理；单个抽帧处理异常也只记一行日志继续跑。
- **自动降级**：MediaCodec 连续 5 帧取不到画面时，就地关掉并切到 `MediaMetadataRetriever` 继续，任务不中断、断点不重来。
- **自动续跑（默认开）**：发现未完成断点直接继续，不再弹确认框；关掉该开关才恢复弹窗。启动时会 `cleanStale()` 自动清掉旧版留下的"抽样推了但一帧没处理"的坏断点，不用手动按清除按钮。
- 进度计数改为"已扫描抽样数"，无人脸/取不到画面时也照常推进，进度条不会卡住；断点只在抽样被消费后写入。

## v1.1 改了什么

### 1. 抽帧更清晰（原来为什么会糊）

四个叠加原因，逐个处理了：

| 原因 | v1.1 做法 |
|---|---|
| `MediaMetadataRetriever` 默认 `BitmapParams` 在部分厂商实现里返回 **RGB_565** 或缩放过的缩略图 | 显式 `setPreferredConfig(ARGB_8888)`；日志打印「视频原始 WxH → 实取 WxH」，被缩小会告警 |
| MMR 走的是「代表帧 / sync 帧」路径，非精确帧，容易拿到运动模糊帧 | 新增 **MediaCodec + ImageReader 原始分辨率硬解码**（默认开），解码器直接渲染到 Surface，拿与编码尺寸一致的帧 |
| 裁的是 ML Kit `boundingBox`，脸框本身常常只有 100~200px；再存 JPEG 90 二次有损 | 默认 **无损 PNG**；外扩默认 0.15 保留更多上下文；`minFacePx` 默认 96 丢掉糊的小脸；可选 `targetFacePx` 等比缩放到统一尺寸 |
| 视频源本身 H.264/H.265 有压缩块效应 | 这个没法凭空补细节；可选 GFPGAN 类增强后处理（本项目未内置） |

想更省时间就关掉「MediaCodec 原始分辨率解码」回到 MMR 路线；关掉「无损 PNG」用 JPEG 95（体积约为 PNG 的 1/5）。首帧日志会给出实际分辨率诊断，方便自己判断是不是片源问题。

> 注意：`targetFacePx` 只是等比放大到统一输入尺寸，方便后续喂模型，**不会增加真实细节**。

### 2. 不再混进相册，输出可指定文件夹

**彻底移除 MediaStore 写入路径，也不再声明 `WRITE_EXTERNAL_STORAGE`**，所以图片不会出现在系统相册 / Google 照片 / 其他 App 的媒体库里。两种方式：

- **私有目录（默认）**：`context.getExternalFilesDir(PICTURES)/FaceOnlyExtractor/faces_时间戳/`，
  即 `/storage/emulated/0/Android/data/com.example.faceextract/files/Pictures/FaceOnlyExtractor/…`。
  Android 10+ 对该目录强制沙箱隔离，其他 App 即使有存储权限也读不到；无权限、卸载自动清理、不占内部存储配额。
- **指定文件夹（SAF）**：勾上「指定文件夹」→ 点「选择输出文件夹」，用 `ACTION_OPEN_DOCUMENT_TREE` 自己挑一个目录，
  `takePersistableUriPermission` 持久化授权，通过 `DocumentFile` 写入；这类文件在应用专属目录和媒体库之外，卸载后仍保留。

两种模式都会在目录里写 `.nomedia` 作双保险。⚠️ SAF 模式下请**不要选 DCIM / Pictures / Camera 这类相册目录**，否则媒体扫描器照样会收录；想要"绝对不进相册"就用默认私有目录。私有目录可用系统「文件」App 或电脑 MTP 查看/取出。

### 3. 断点续传

输出目录里不再放状态文件；检查点放在 App 内部私有目录 `filesDir/checkpoints/<runId>.json`，用 `android.util.AtomicFile`（临时文件 → fsync → 原子重命名），写一半被杀也不会留下坏状态。

- 每处理完一个抽样就原子写一次 `state.json`：记录 `nextSample`、已处理帧数、人脸数、已存数、`configSig`、输出模式/目录 URI。
- 停止、崩溃、被系统杀掉后重新打开 App，主界面会提示「⏸ 有未完成任务」；点开始弹窗选 **继续 / 重新开始**。
- 参数指纹 `configSig` 涵盖视频 URI、步长、阈值、外扩、最小脸、格式、高清解码、输出模式等；**改了任何关键参数就不允许直接续跑**（避免半截结果口径不一致）。
- 写文件是**幂等**的：文件名含帧号+脸序号，已存在就跳过，不覆盖不重复；私有模式先写 `.tmp` 再 rename，SAF 模式先 `findFile`。
- MediaCodec 路线恢复时会从 0 线性解码到断点序号（跳过处理只解码），保证帧号与检查点一致；MMR 路线可直接跳到断点帧。
- 「清除未完成任务断点」按钮可手动丢弃检查点。

## 怎么用

1. 装 APK → **选择视频**（系统文件选择器）。
2. 选输出位置（默认私有目录，别动就是最省事的"不进相册"）。
3. 调参数（自动记住）：抽帧步长 / 最多处理帧数 / 女性阈值 / 外扩比例 / 最小人脸像素 / 人脸最小边 / JPEG 质量 / 无损 PNG / 高清解码 / 女性下标。
4. 点 **开始抽帧**（有断点会先问继续还是重开），随时可 **停止**。
5. 文件名 `f帧号_第几张脸_f女性概率.png`（例如 `f000120_0_f0.93.png`），概率写进文件名方便事后二次筛。

## 实现链路

```
MediaCodec(ImageReader/RGBA_8888) 或 MMR(ARGB_8888)  按步长取原始分辨率帧
        ↓
ML Kit Face Detection  →  face.boundingBox（Rect）
        ↓
Bitmap.createBitmap()  →  外扩裁剪（可选等比缩放）
        ↓
TFLite 性别分类（128×128 RGB，float [0,1]）→ [p_male, p_female]
        ↓
p_female >= 阈值 → OutputSink 写 PNG/JPEG（私有目录或 SAF 目录，绝不写 MediaStore）
        ↓
AtomicFile 写断点 state.json
```

主要文件：`FrameSource.kt`（两种解码器）、`ExtractionEngine.kt`（编排+检查点）、`OutputSink.kt`（输出目标）、`Checkpoint.kt`（状态）、`FrameExtractor` 已并入 `FrameSource`、`GenderClassifier.kt`（性别模型）、`MainActivity.kt`（UI/SAF/续跑弹窗）。

## 模型出处与许可

性别模型 `model_gender_nonq.tflite` 来自 [haturusinghe/cnn-age-gender-detection-android](https://github.com/haturusinghe/cnn-age-gender-detection-android)，上游训练代码在 [haturusinghe/cnn-age-gender](https://github.com/haturusinghe/cnn-age-gender)，用 UTKFace 训练，上游 README 标注输出为 `[Male, Female]`。该仓库未见明确模型权重许可证，**若要对外分发 APK，请先核查上游授权与 UTKFace 数据使用条款**。本仓库代码为 MIT（见 LICENSE）。

## 已知限制

- 性别分类是轻量 CNN 的概率判断，侧脸/暗光/妆容/遮挡会翻车，阈值要自己试；界面给了下标开关和概率文件名方便校准。
- 真逐帧（步长 1）+ MediaCodec 全分辨率 + PNG 在手机上很吃时间、内存和存储，先用「最多处理帧数 100」摸参数。
- MediaCodec 路线要求设备解码器能把视频渲染成 RGBA_8888；少数机型不支持时会回退 MMR 并在日志提示。
- 无 `METADATA_KEY_VIDEO_FRAME_COUNT` 的容器：MMR 模式按时间戳抽帧，MediaCodec 模式按估算帧数线性解码。
- minSdk 28（Android 9）。
