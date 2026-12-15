package com.example.faceextract

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private var selectedUri: Uri? = null
    private var job: Job? = null

    private lateinit var tvUri: TextView
    private lateinit var etFrameStep: EditText
    private lateinit var etMaxFrames: EditText
    private lateinit var etThreshold: EditText
    private lateinit var etPadding: EditText
    private lateinit var etMinFace: EditText
    private lateinit var etQuality: EditText
    private lateinit var chkFemaleIndex1: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var progress: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {}
            selectedUri = uri
            prefs.edit().putString(KEY_URI, uri.toString()).apply()
            tvUri.text = uri.toString()
            log("已选择视频: ${uri.lastPathSegment}")
        }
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
        etMinFace = findViewById(R.id.etMinFace)
        etQuality = findViewById(R.id.etQuality)
        chkFemaleIndex1 = findViewById(R.id.chkFemaleIndex1)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        progress = findViewById(R.id.progress)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        logScroll = findViewById(R.id.logScroll)

        restoreConfig()
        selectedUri = prefs.getString(KEY_URI, null)?.let { Uri.parse(it) }
        tvUri.text = selectedUri?.toString() ?: "还没选视频"

        // A VIEW intent from a file manager can pre-fill the video.
        intent?.data?.takeIf { it.scheme != null }?.let {
            selectedUri = it
            tvUri.text = it.toString()
        }

        findViewById<Button>(R.id.btnPick).setOnClickListener {
            pickVideo.launch(arrayOf("video/*"))
        }
        btnStart.setOnClickListener { startExtraction() }
        btnStop.setOnClickListener {
            lifecycleScope.launch { job?.cancelAndJoin(); job = null; setRunning(false) }
            log("已停止")
        }

        if (Build.VERSION.SDK_INT == 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 100
            )
        }
    }

    private fun restoreConfig() {
        val d = ExtractConfig()
        etFrameStep.setText(prefs.getInt(KEY_STEP, d.frameStep).toString())
        etMaxFrames.setText(prefs.getInt(KEY_MAX, d.maxFrames).toString())
        etThreshold.setText(prefs.getFloat(KEY_TH, d.femaleThreshold).toString())
        etPadding.setText(prefs.getFloat(KEY_PAD, d.paddingRatio).toString())
        etMinFace.setText(prefs.getInt(KEY_MIN, d.minFacePx).toString())
        etQuality.setText(prefs.getInt(KEY_Q, d.jpegQuality).toString())
        chkFemaleIndex1.isChecked = prefs.getInt(KEY_IDX, 1) == 1
    }

    private fun readConfig(): ExtractConfig {
        val cfg = ExtractConfig(
            frameStep = etFrameStep.text.toString().toIntOrNull() ?: 10,
            maxFrames = etMaxFrames.text.toString().toIntOrNull() ?: 0,
            femaleThreshold = etThreshold.text.toString().toFloatOrNull() ?: 0.5f,
            femaleIndex = if (chkFemaleIndex1.isChecked) 1 else 0,
            paddingRatio = etPadding.text.toString().toFloatOrNull() ?: 0f,
            minFacePx = etMinFace.text.toString().toIntOrNull() ?: 40,
            jpegQuality = etQuality.text.toString().toIntOrNull() ?: 90
        )
        cfg.validate()
        prefs.edit()
            .putInt(KEY_STEP, cfg.frameStep)
            .putInt(KEY_MAX, cfg.maxFrames)
            .putFloat(KEY_TH, cfg.femaleThreshold)
            .putFloat(KEY_PAD, cfg.paddingRatio)
            .putInt(KEY_MIN, cfg.minFacePx)
            .putInt(KEY_Q, cfg.jpegQuality)
            .putInt(KEY_IDX, cfg.femaleIndex)
            .apply()
        return cfg
    }

    private fun startExtraction() {
        val uri = selectedUri
        if (uri == null) {
            Toast.makeText(this, "先选一个视频", Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = try {
            readConfig()
        } catch (e: IllegalArgumentException) {
            Toast.makeText(this, e.message ?: "参数不合法", Toast.LENGTH_LONG).show()
            return
        }
        setRunning(true)
        progress.progress = 0
        progress.isIndeterminate = true
        log("开始: 抽帧步长=${cfg.frameStep}, 女性阈值=${cfg.femaleThreshold}, 外扩=${cfg.paddingRatio}, 女性下标=${cfg.femaleIndex}")

        job = lifecycleScope.launch(Dispatchers.Default) {
            try {
                val stats = ExtractionEngine.run(this@MainActivity, uri, cfg) { p ->
                    withContext(Dispatchers.Main) {
                        if (p.total > 0) {
                            progress.isIndeterminate = false
                            progress.max = p.total
                            progress.progress = p.processed
                        }
                        tvStatus.text = String.format(
                            Locale.US,
                            "抽帧 %d/%d · 人脸 %d · 已存 %d",
                            p.processed, p.total, p.faces, p.saved
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    log("完成: 处理 ${stats.processed} 帧, 检出 ${stats.faces} 张脸, 保存女性 ${stats.saved} 张")
                    log("耗时 %.1f 秒".format(Locale.US, stats.elapsedMs / 1000.0))
                    log("输出位置: ${stats.outputPath}")
                    tvStatus.text = "完成 · 女性人脸 ${stats.saved} 张"
                    setRunning(false)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    log("中断: ${e.message}")
                    setRunning(false)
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

    companion object {
        private const val KEY_URI = "uri"
        private const val KEY_STEP = "step"
        private const val KEY_MAX = "max"
        private const val KEY_TH = "threshold"
        private const val KEY_PAD = "padding"
        private const val KEY_MIN = "minface"
        private const val KEY_Q = "quality"
        private const val KEY_IDX = "femaleIndex"
    }
}
