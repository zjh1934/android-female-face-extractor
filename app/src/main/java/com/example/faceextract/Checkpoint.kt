package com.example.faceextract

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/**
 * 断点续传：把"下一个该处理的抽帧序号"写进状态文件。
 * 用 AtomicFile（临时文件 + fsync + 原子重命名），写一半被杀也不会留下坏状态。
 * 状态文件放在 App 内部私有目录，不会污染输出文件夹，也不会进相册。
 */
data class TaskState(
    val runId: String,
    val videoUri: String,
    val configSig: String,
    val mode: String,
    val treeUri: String,
    val nextSample: Int,
    val processed: Int,
    val faces: Int,
    val saved: Int,
    val completed: Boolean,
    val updatedAt: Long
) {
    fun toJson(): String = JSONObject().apply {
        put("runId", runId)
        put("videoUri", videoUri)
        put("configSig", configSig)
        put("mode", mode)
        put("treeUri", treeUri)
        put("nextSample", nextSample)
        put("processed", processed)
        put("faces", faces)
        put("saved", saved)
        put("completed", completed)
        put("updatedAt", updatedAt)
    }.toString()

    companion object {
        fun from(json: String): TaskState? = try {
            val o = JSONObject(json)
            TaskState(
                o.getString("runId"), o.getString("videoUri"), o.getString("configSig"),
                o.getString("mode"), o.optString("treeUri", ""),
                o.getInt("nextSample"), o.getInt("processed"), o.getInt("faces"),
                o.getInt("saved"), o.getBoolean("completed"), o.getLong("updatedAt")
            )
        } catch (_: Throwable) { null }
    }
}

object CheckpointStore {
    private fun dir(context: Context): File =
        File(context.filesDir, "checkpoints").apply { mkdirs() }

    private fun file(context: Context, runId: String) =
        AtomicFile(File(dir(context), "$runId.json"))

    /** 最近一个未完成的任务（没有就 null） */
    fun latestUnfinished(context: Context): TaskState? = try {
        dir(context).listFiles { _, n -> n.endsWith(".json") }
            ?.mapNotNull { f ->
                try { TaskState.from(AtomicFile(f).readFully().toString(Charsets.UTF_8)) }
                catch (_: Throwable) { null }
            }
            ?.filter { !it.completed }
            ?.maxByOrNull { it.updatedAt }
    } catch (_: Throwable) { null }

    fun save(context: Context, s: TaskState) {
        val a = file(context, s.runId)
        val out = a.startWrite()
        try {
            out.write(s.toJson().toByteArray(Charsets.UTF_8))
            a.finishWrite(out)
        } catch (t: Throwable) {
            a.failWrite(out)
        }
    }

    fun clear(context: Context, runId: String) {
        try { file(context, runId).delete() } catch (_: Throwable) {}
    }
}
