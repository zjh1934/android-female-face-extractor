package com.example.faceextract

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private var selectedUri: Uri? = null
    private var treeUri: Uri? = null
    private var job: Job? = null

    private lateinit var tvUri: TextView
    private lateinit var etFrameStep: EditText
    private lateinit var etMaxFrames: EditText
    private lateinit var etThreshold: EditText
    private lateinit var etPadding: EditText
    private lateinit var etGenderPadding: EditText
    private lateinit var etMaxYaw: EditText
    private lateinit var etMinFace: EditText
    private lateinit var etQuality: EditText
    private lateinit var etTargetFacePx: EditText
    private lateinit var chkFemaleIndex1: CheckBox
    private lateinit var chkPng: CheckBox
    private lateinit var chkHQ: CheckBox
    private lateinit var chkQualityGate: CheckBox
    private lateinit var chkCustomDir: CheckBox
    private lateinit var chkAutoResume: CheckBox
    private lateinit var tvOutputPath: TextView
    private lateinit var tvResumeHint: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var progress: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        catch (_: Throwable) {}
        selectedUri = uri
        prefs.edit().putString(KEY_URI, uri.toString()).apply()
        tvUri.text = uri.toString()
        log("已选择视频: ${uri.lastPathSegment}")
        refreshResumeHint()
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: Throwable) {}
        treeUri = uri
        prefs.edit().putString(KEY_TREE, uri.toString()).apply()
        updateOutputPath()
        log("输出文件夹: ${uri.lastPathSegment}")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)

        tvUri = findViewById(R.id.tvUri)
        etFrameStep = findViewById(R.id.etFrameStep)
        etMaxFrames = findViewById(R.id.etMaxFrames)
        etThreshold = findViewById(R.id.etThreshold)
        etPadding = findViewById(R.id.etPadding)
        etGenderPadding = findViewById(R.id.etGenderPadding)
        etMaxYaw = findViewById(R.id.etMaxYaw)
        etMinFace = findViewById(R.id.etMinFace)
        etQuality = findViewById(R.id.etQuality)
        etTargetFacePx = findViewById(R.id.etTargetFacePx)
        chkFemaleIndex1 = findViewById(R.id.chkFemaleIndex1)
        chkPng = findViewById(R.id.chkPng)
        chkHQ = findViewById(R.id.chkHQ)
        chkQualityGate = findViewById(R.id.chkQualityGate)
        chkCustomDir = findViewById(R.id.chkCustomDir)
        chkAutoResume = findViewById(R.id.chkAutoResume)
        tvOutputPath = findViewById(R.id.tvOutputPath)
        tvResumeHint = findViewById(R.id.tvResumeHint)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        progress = findViewById(R.id.progress)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        logScroll = findViewById(R.id.logScroll)

        restoreConfig()
        selectedUri = prefs.getString(KEY_URI, null)?.let { Uri.parse(it) }
        treeUri = prefs.getString(KEY_TREE, null)?.let { Uri.parse(it) }
        tvUri.text = selectedUri?.toString() ?: "还没选视频"
        intent?.data?.takeIf { it.scheme != null }?.let { selectedUri = it; tvUri.text = it.toString() }
        updateOutputPath()

        findViewById<Button>(R.id.btnPick).setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        findViewById<Button>(R.id.btnPickFolder).setOnClickListener {
            pickFolder.launch(null)
        }
        chkCustomDir.setOnCheckedChangeListener { _, _ -> updateOutputPath(); refreshResumeHint() }
        btnStart.setOnClickListener { onStartClicked() }
        btnStop.setOnClickListener {
            lifecycleScope.launch { job?.cancelAndJoin(); job = null; setRunning(false) }
            log("已停止（进度已保存，下次可继续）")
            refreshResumeHint()
        }
        findViewById<Button>(R.id.btnClearCheckpoint).setOnClickListener {
            val st = CheckpointStore.latestUnfinished(this)
            if (st == null) { toast("没有未完成任务"); return@setOnClickListener }
            CheckpointStore.clear(this, st.runId)
            log("已清除断点：${st.runId}")
            refreshResumeHint()
        }
        val cleaned = CheckpointStore.cleanStale(this)
        if (cleaned > 0) log("已自动清理 $cleaned 个旧版异常断点")
        refreshResumeHint()
    }

    private fun updateOutputPath() {
        tvOutputPath.text = if (chkCustomDir.isChecked) {
            "输出（SAF）：" + (treeUri?.lastPathSegment ?: "未选择，点下面的按钮选文件夹")
        } else {
            val base = getExternalFilesDir(Environment.DIRECTORY_PICTURES)
            "输出（私有）：" + (base?.let { File(it, "FaceOnlyExtractor").absolutePath } ?: "不可用")
        }
        findViewById<Button>(R.id.btnPickFolder).isEnabled = chkCustomDir.isChecked
    }

    private fun restoreConfig() {
        val d = ExtractConfig()
        etFrameStep.setText(prefs.getInt(KEY_STEP, d.frameStep).toString())
        etMaxFrames.setText(prefs.getInt(KEY_MAX, d.maxFrames).toString())
        etThreshold.setText(prefs.getFloat(KEY_TH, d.femaleThreshold).toString())
        etPadding.setText(prefs.getFloat(KEY_PAD, d.paddingRatio).toString())
        etGenderPadding.setText(prefs.getFloat(KEY_GPAD, d.genderPaddingRatio).toString())
        etMaxYaw.setText(prefs.getFloat(KEY_YAW, d.maxYawDeg).toString())
        etMinFace.setText(prefs.getInt(KEY_MIN, d.minFacePx).toString())
        etQuality.setText(prefs.getInt(KEY_Q, d.jpegQuality).toString())
        etTargetFacePx.setText(prefs.getInt(KEY_TPX, d.targetFacePx).toString())
        chkFemaleIndex1.isChecked = prefs.getInt(KEY_IDX, 1) == 1
        chkPng.isChecked = prefs.getBoolean(KEY_PNG, true)
        chkHQ.isChecked = prefs.getBoolean(KEY_HQ, true)
        chkQualityGate.isChecked = prefs.getBoolean(KEY_GATE, true)
        chkCustomDir.isChecked = prefs.getBoolean(KEY_CUSTOM, false)
        chkAutoResume.isChecked = prefs.getBoolean(KEY_AUTO_RESUME, true)
    }

    private fun readConfig(): ExtractConfig {
        val cfg = ExtractConfig(
            frameStep = etFrameStep.text.toString().toIntOrNull() ?: 10,
            maxFrames = etMaxFrames.text.toString().toIntOrNull() ?: 0,
            femaleThreshold = etThreshold.text.toString().toFloatOrNull() ?: 0.5f,
            femaleIndex = if (chkFemaleIndex1.isChecked) 1 else 0,
            paddingRatio = etPadding.text.toString().toFloatOrNull() ?: 0.15f,
            genderPaddingRatio = etGenderPadding.text.toString().toFloatOrNull() ?: 0.20f,
            maxYawDeg = etMaxYaw.text.toString().toFloatOrNull() ?: 30f,
            minFacePx = etMinFace.text.toString().toIntOrNull() ?: 96,
            jpegQuality = etQuality.text.toString().toIntOrNull() ?: 95,
            format = if (chkPng.isChecked) OutputFormat.PNG else OutputFormat.JPEG,
            highQualityDecode = chkHQ.isChecked,
            qualityGate = chkQualityGate.isChecked,
            targetFacePx = etTargetFacePx.text.toString().toIntOrNull() ?: 0,
            mode = if (chkCustomDir.isChecked) OutputMode.CUSTOM else OutputMode.PRIVATE
        )
        cfg.validate()
        prefs.edit()
            .putInt(KEY_STEP, cfg.frameStep).putInt(KEY_MAX, cfg.maxFrames)
            .putFloat(KEY_TH, cfg.femaleThreshold).putFloat(KEY_PAD, cfg.paddingRatio)
            .putFloat(KEY_GPAD, cfg.genderPaddingRatio).putFloat(KEY_YAW, cfg.maxYawDeg)
            .putInt(KEY_MIN, cfg.minFacePx).putInt(KEY_Q, cfg.jpegQuality)
            .putInt(KEY_TPX, cfg.targetFacePx).putInt(KEY_IDX, cfg.femaleIndex)
            .putBoolean(KEY_PNG, chkPng.isChecked).putBoolean(KEY_HQ, chkHQ.isChecked)
            .putBoolean(KEY_GATE, chkQualityGate.isChecked)
            .putBoolean(KEY_CUSTOM, chkCustomDir.isChecked)
            .putBoolean(KEY_AUTO_RESUME, chkAutoResume.isChecked).apply()
        return cfg
    }

    private fun resumableState(cfg: ExtractConfig, uri: Uri): TaskState? {
        val st = CheckpointStore.latestUnfinished(this) ?: return null
        if (st.configSig != cfg.signature(uri.toString())) return null
        if (st.mode != cfg.mode.name) return null
        if (cfg.mode == OutputMode.CUSTOM && st.treeUri != (treeUri?.toString() ?: "")) return null
        return st
    }

    private fun refreshResumeHint() {
        val cfg = try { readConfig() } catch (_: Throwable) { return }
        val uri = selectedUri ?: run { tvResumeHint.text = ""; return }
        val st = resumableState(cfg, uri)
        tvResumeHint.text = if (st != null)
            "⏸ 有未完成任务：${st.runId}，已处理 ${st.processed} 帧 / 已存 ${st.saved} 张，点开始可选继续"
        else ""
    }

    private fun onStartClicked() {
        val uri = selectedUri ?: run { toast("先选一个视频"); return }
        val cfg = try { readConfig() } catch (e: IllegalArgumentException) {
            toast(e.message ?: "参数不合法"); return
        }
        if (cfg.mode == OutputMode.CUSTOM && treeUri == null) {
            toast("先点「选择输出文件夹」"); return
        }
        val st = resumableState(cfg, uri)
        if (st != null && chkAutoResume.isChecked) {
            log("自动续跑：${st.runId}，从第 ${st.nextSample} 个抽样继续（无需手动确认）")
            startExtraction(uri, cfg, true)
        } else if (st != null) {
            AlertDialog.Builder(this)
                .setTitle("发现未完成任务")
                .setMessage("${st.runId}\n已处理 ${st.processed} 帧、保存 ${st.saved} 张，从第 ${st.nextSample} 个抽样继续？\n\n参数没变时才可续跑。")
                .setPositiveButton("继续") { _, _ -> startExtraction(uri, cfg, true) }
                .setNeutralButton("重新开始") { _, _ ->
                    CheckpointStore.clear(this, st.runId)
                    startExtraction(uri, cfg, false)
                }
                .setNegativeButton("取消", null)
                .show()
        } else {
            startExtraction(uri, cfg, false)
        }
    }

    private fun startExtraction(uri: Uri, cfg: ExtractConfig, resume: Boolean) {
        setRunning(true)
        progress.progress = 0
        progress.isIndeterminate = true
        log("开始：步长=${cfg.frameStep} 女性阈值=${cfg.femaleThreshold} 外扩=${cfg.paddingRatio} 最小脸=${cfg.minFacePx}px 格式=${cfg.format.name} 高清解码=${cfg.highQualityDecode} 续跑=$resume")

        job = lifecycleScope.launch(Dispatchers.Default) {
            try {
                val stats = ExtractionEngine.run(
                    this@MainActivity, uri, cfg, treeUri, resume,
                    onProgress = { p ->
                        withContext(Dispatchers.Main) {
                            if (p.total > 0) {
                                progress.isIndeterminate = false
                                progress.max = p.total
                                progress.progress = p.processed
                            }
                            tvStatus.text = String.format(
                                Locale.US, "抽帧 %d/%d · 人脸 %d · 已存 %d",
                                p.processed, p.total, p.faces, p.saved
                            )
                        }
                    },
                    onLog = { s -> log(s) }
                )
                withContext(Dispatchers.Main) {
                    log("完成：扫描 ${stats.processed} 帧，检出 ${stats.faces} 张脸，保存女性 ${stats.saved} 张；自动跳过无人脸 ${stats.noFace} 帧")
                    log("判定明细：判男 ${stats.maleRejected}、不确定 ${stats.uncertain}")
                    log("门控：侧脸 ${stats.badPose}、光照 ${stats.badLight}、模糊 ${stats.blurred}、遮挡 ${stats.occluded}")
                    log("耗时 %.1f 秒".format(Locale.US, stats.elapsedMs / 1000.0))
                    log("输出：${stats.outputPath}")
                    if (stats.diagnostic.isNotEmpty()) log(stats.diagnostic)
                    tvStatus.text = "完成 · 女性人脸 ${stats.saved} 张"
                    setRunning(false)
                    refreshResumeHint()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    log("中断：${e.message}（进度已保存）")
                    setRunning(false)
                    refreshResumeHint()
                }
            }
        }
    }

    private fun setRunning(running: Boolean) {
        btnStart.isEnabled = !running
        btnStop.isEnabled = running
        if (!running) progress.isIndeterminate = false
    }

    private fun log(s: String) {
        tvLog.append("$s\n")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        private const val KEY_URI = "uri"
        private const val KEY_TREE = "tree"
        private const val KEY_STEP = "step"
        private const val KEY_MAX = "max"
        private const val KEY_TH = "threshold"
        private const val KEY_PAD = "padding"
        private const val KEY_GPAD = "genderPadding"
        private const val KEY_YAW = "maxYaw"
        private const val KEY_MIN = "minface"
        private const val KEY_Q = "quality"
        private const val KEY_IDX = "femaleIndex"
        private const val KEY_PNG = "png"
        private const val KEY_HQ = "hq"
        private const val KEY_GATE = "qualityGate"
        private const val KEY_CUSTOM = "custom"
        private const val KEY_TPX = "targetFacePx"
        private const val KEY_AUTO_RESUME = "autoResume"
    }
}
