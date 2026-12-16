# 女性人脸抽帧器 / Female Face Frame Extractor · v1.4

一个纯离线、**手机上跑**的 Android demo：

> 丢一个视频进来 → 按可调步长抽帧 → 检测人脸 → 只裁人脸（可外扩）→ 判定是不是女人 → 只把女性人脸输出成一堆图片。

不需要服务器、不需要 FFmpeg/NDK、不需要存储权限，检测和性别分类都在设备端跑。

## 拿 APK

**固定直链（永不变动，每次 CI 覆盖同名文件）**：
https://github.com/zjh1934/android-female-face-extractor/releases/download/latest/female-face-extractor.apk

CI 已配好（`.github/workflows/build-apk.yml`）：push 到 `main`、提 PR、或手动 `workflow_dispatch` → 构建并上传 Artifact；同时刷新固定 `latest` Release；打 `v*` 标签 → 另挂一份带版本名的 `female-face-extractor-vX.Y.apk` 归档。

本地构建：`./gradlew assembleRelease`（JDK 17，Android SDK 35）。**包名与签名固定**，新版可直接覆盖安装，应用数据/断点/配置不丢。

> ⚠️ 一次性提醒：v1.3 及更早版本用的是每个 CI runner 临时生成的 debug 签名，与 v1.4 起的固定签名不同，所以**从旧版升到 v1.4 这一次需要先卸载旧版**；之后所有版本都能直接覆盖。

## v1.4：补齐能修的 + 跟其他仓库一致

### 1. 包名、签名、下载直链全部固定（照其他仓库的做法）

翻了同账号下 `lancast-phone` / `lancast-tv` / `kandeqing` / `avatar-dressup-android-demo` 的 workflow，做法是统一的：

| 做法 | 出处 |
|---|---|
| 固定 `latest` tag + 同名 APK 覆盖上传（`gh release upload latest ... --clobber`），直链永久不变 | lancast-phone / lancast-tv |
| 固定签名密钥（`secrets.KEYSTORE_B64` 或仓库内置 `android/debug.keystore`），发布说明写明"包名与签名固定，可直接覆盖安装" | kandeqing / avatar-dressup / lancast |
| `PACKAGE_NAME`、`KEYSTORE_*` 写进 workflow env，每次构建强制校验，漂移直接失败 | avatar-dressup-android-demo |
| 每次 Release 同时给带版本名归档 + 固定的 `xxx-latest.apk` | kandeqing |

之前这个仓库的问题是 **CI 跑 `assembleDebug`，每个全新 runner 都会新生成一把 debug keystore**：包名虽然没变，但签名每次都不同，装新版会被 Android 判为签名冲突，必须卸载重装，断点、配置、输出目录全丢。v1.4 起：

- `android/debug.keystore` 随仓库固定，Gradle `signingConfigs.fixed` 让 debug/release 都用它；
- 改出 `assembleRelease`，输出统一复制成 `female-face-extractor.apk`；
- workflow 用 `aapt dump badging` 校验 `package: name='com.example.faceextract'`，用 `apksigner verify --print-certs` 校验证书 SHA-256，**任一漂移直接 fail**；
- 固定 `latest` Release 每次 `--clobber` 覆盖；版本 tag 另挂 `female-face-extractor-v1.4.apk`。

包名**保持 `com.example.faceextract` 不变**——改包名反而会装成两个应用、丢掉断点。

### 2. 把调研里"能修但没修"的补上：帧质量门控

v1.3 的调研列了误判归因：**极端光照 35%、遮挡 28%、非正脸 22%**。非正脸已用姿态门控挡掉，剩下两项这版补上，思路是视频人口属性估计里"先按属性做质量选帧再分类"(ICPR 2021)，不引入任何新模型/依赖：

- **光照**：性别判定裁片缩到 64×64 灰度算平均亮度，低于 `minLuma=40` 或高于 `maxLuma=220` 不判；
- **模糊**：同一张小图算相邻像素梯度能量（近似拉普拉斯方差），低于 `minSharpness=6` 不判；
- **遮挡**：门控开启时 ML Kit 改用 `LANDMARK_MODE_ALL`，双眼/鼻尖任一 landmark 缺失即视为遮挡跳过（ML Kit 本身不给遮挡信号，这是可解释的代理）；
- 完成日志新增「门控丢弃：侧脸 / 光照 / 模糊 / 遮挡」明细，界面有总开关「帧质量门控」（默认开）。

依旧**没做**的：不换模型（FairFace int8 无手机端实测）、不做跨帧投票（官方明写非连续帧不应开 tracking）、不自己发明 TTA——"不靠谱就保持现状"。

## v1.3：关于「男女不分」的调研结论

先排除一个误解：**代码里的标签顺序和归一化没错**。查了上游训练 notebook（`haturusinghe/cnn-age-gender`，`gender_class_model(UTK_Crop).ipynb`）：`gender = tf.strings.to_number(parts[1])`（UTKFace 文件名 0=男 / 1=女）、`sparse_categorical_crossentropy` + `Dense(2, softmax)`、`classification_report(target_names=['male','female'])`、`classes=['Male','Female']`，预处理是 `decode_jpeg(channels=3)` → `resize` → `/255`（RGB [0,1]）。App 里 `femaleIndex=1` 和 `RGB/255` 与训练一致。**所以别去取消勾选"女性=下标 1"，那只会更糟。**

### 采用了（有实测/论文依据）

1. **性别判定改用宽松裁剪（默认外扩 0.20），输出裁剪保持不变** ← 最关键
   一个 2026-11-21 的 age-gender demo 记录了同款根因：Levi & Hassner 系性别网络在 Adience 上训练，训练 crop 是**含头发、肩部背景的松框**；用 YuNet/紧框喂进去，视频里唯一那位女性被 **100% 以 0.99 置信度判成 Male**。把框每边放宽 20% 后，她 30 秒里约 24 秒被正确判为 Female，且年龄分支逐字节不变——证明是**裁剪分布不匹配，不是模型坏了**。我们上游用的是 UTKFace aligned/cropped 人脸，同样属于含完整头部的松框，而 ML Kit 的 `boundingBox` 是贴脸紧框，情形完全对应。
   实现上把 `genderPaddingRatio`（判定用，默认 0.20）和 `paddingRatio`（输出用，默认 0.15）拆开，**不改变"只取人脸"的输出语义**。

2. **姿态门控**：`|headEulerAngleY| > 30°` 直接不判性别、不输出。
   一篇 2026 年 UTKFace 轻量 CNN 评估（全局 93%）做了误判归因：**极端光照 35%、遮挡 28%、非正脸 22%**。侧脸是可用官方 `Face.headEulerAngleY` 零成本挡掉的一项。

3. **默认阈值 0.50 → 0.70 + abstain**：低于阈值一律不猜，`female <= 0.30` 记为"判男丢弃"，中间带记为"不确定丢弃"。FairFace ViT 的部署文档同样把 **置信度 < 0.7 显示为"不确定"**；多个模型卡建议清晰、正脸、光照良好才采信置信度。

4. **可观测**：完成时打印「判男 N、不确定 N、侧脸 N、女性保存 N」，不再是个黑盒，方便自己调阈值。顺手修了 `faces` 计数一直为 0 的统计 bug。

### 没采用（按"不靠谱就保持现状"排除）

- **不换模型**。找到的更好权重都不满足"手机端可直接落地且已验证"：
  - SOTA（FairNVT 97.7、VOLO-D1 98.87、ViT-Base 86.8M 参数）都是服务端大模型，无移动端权重；
  - `onnx-community/fairface_gender_image_detection-ONNX` 的 **int8 ViT（87MB，Apache-2.0，FairFace 93.4%）** 是最像样的候选——FairFace 是种族均衡数据集（WACV 2021，7 个种族组含 East/Southeast Asian），CVPR 2025 一篇用 FairFace 微调能把亚洲数据 gender gap 从 30 降到 6 个百分点。但其文档自己写明 **int8 版准确率未单独测量**、仅浏览器 WASM 验证、无手机端实测，ViT-base 在手机上开销未知，还要引入 `onnxruntime-android`。**证据不够，不换。**
  - `gender_miniXception_quant.tflite`（Adience，64×64 灰度，输出 0=female/1=male）就是上面那个会 crop mismatch 的模型族，分辨率更低、标签顺序还相反。不换。
  - 现有模型本身是 InsightFace Non-Commercial 许可，换模型并不能解决许可问题。
- **不做跨帧投票 / tracking**。ICPR 2021 确有"视频场景用质量选帧 + 多数投票"的做法，那个 demo 也用了 9-read vote；但 ML Kit 官方文档对 `enableTracking()` 明确写着 **"Tracking should be disabled for handling a series of non-consecutive still images"**，我们按步长抽帧正是非连续静态图序列，tracking 不可靠（且 fast + 无 landmark 配置下可能被忽略）。**没有可靠的轨迹就不做投票**，保持逐帧独立判定。
- **不用 ML Kit 补性别**。官方文档确认 ML Kit 人脸检测只有 smiling / 眼睛开合概率、landmark、contour、tracking id，**没有性别属性**，classification 模式也加不出来。
- **不做自己发明的多 crop TTA、质量打分网络**：无对应实测资料支撑，属于"不靠谱"范畴。

### 还要知道的系统性局限

IEEE 2025 一篇审计（5 个常用人脸数据集）指出：**UTKFace 与 FairFace 训练的模型都更常把女性误判为男性**，且存在种族偏斜；一份 MobileNetV2/UTKFace 的分种族结果里 Asian 组性别准确率 0.904，低于 White 的 0.941。也就是说"女性更容易被漏/被判成男"是这类数据集的结构性偏差，**工程手段能缓解但不能消除**。如果调完参数仍不满意，正确做法是换用更均衡数据训练并做端侧验证的模型，而不是继续调阈值——目前没有找到满足这个条件的现成权重，所以保持现状。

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

主要文件：`FrameSource.kt`（两种解码器）、`FrameQuality.kt`（亮度/清晰度门控）、`ExtractionEngine.kt`（编排+检查点）、`OutputSink.kt`（输出目标）、`Checkpoint.kt`（状态）、`GenderClassifier.kt`（性别模型）、`MainActivity.kt`（UI/SAF/续跑弹窗）。

## 模型出处与许可

性别模型 `model_gender_nonq.tflite` 来自 [haturusinghe/cnn-age-gender-detection-android](https://github.com/haturusinghe/cnn-age-gender-detection-android)，上游训练代码在 [haturusinghe/cnn-age-gender](https://github.com/haturusinghe/cnn-age-gender)，用 UTKFace 训练，上游 README 标注输出为 `[Male, Female]`。该仓库未见明确模型权重许可证，**若要对外分发 APK，请先核查上游授权与 UTKFace 数据使用条款**。本仓库代码为 MIT（见 LICENSE）。

## 已知限制

- 性别分类是轻量 CNN 的概率判断，侧脸/暗光/妆容/遮挡会翻车，阈值要自己试；界面给了下标开关和概率文件名方便校准。
- 真逐帧（步长 1）+ MediaCodec 全分辨率 + PNG 在手机上很吃时间、内存和存储，先用「最多处理帧数 100」摸参数。
- MediaCodec 路线要求设备解码器能把视频渲染成 RGBA_8888；少数机型不支持时会回退 MMR 并在日志提示。
- 无 `METADATA_KEY_VIDEO_FRAME_COUNT` 的容器：MMR 模式按时间戳抽帧，MediaCodec 模式按估算帧数线性解码。
- minSdk 28（Android 9）。
