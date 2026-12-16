package com.example.faceextract

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream

/**
 * 输出目标。1.1 起彻底不写 MediaStore，所以产出的图片不会出现在系统相册/Google 照片里。
 *  - PRIVATE: /Android/data/<pkg>/files/Pictures/FaceOnlyExtractor/<runId>/  （卸载即删，无需权限）
 *  - CUSTOM : SAF 目录树里用户指定的文件夹，同样不进媒体库
 * 两者都会写 .nomedia 作为双保险。
 */
class OutputSink(
    private val context: Context,
    private val cfg: ExtractConfig,
    treeUri: Uri?,
    val runId: String
) {
    private val privateDir: File? =
        if (cfg.mode == OutputMode.PRIVATE) resolvePrivateDir() else null
    private val treeDoc: DocumentFile? =
        if (cfg.mode == OutputMode.CUSTOM && treeUri != null)
            DocumentFile.fromTreeUri(context, treeUri)
        else null

    val displayPath: String = when (cfg.mode) {
        OutputMode.PRIVATE -> privateDir?.absolutePath ?: "(私有目录不可用)"
        OutputMode.CUSTOM -> (treeDoc?.name ?: "所选文件夹") + "/$runId"
    }

    private fun resolvePrivateDir(): File? {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: return null
        val root = File(base, "FaceOnlyExtractor")
        val dir = File(root, runId)
        return if (dir.mkdirs() || dir.isDirectory) {
            try { File(root, ".nomedia").createNewFile() } catch (_: Throwable) {}
            try { File(dir, ".nomedia").createNewFile() } catch (_: Throwable) {}
            dir
        } else null
    }

    private var customDir: DocumentFile? = null

    fun ensure(): Boolean {
        if (cfg.mode == OutputMode.PRIVATE) return privateDir?.isDirectory == true
        val t = treeDoc ?: return false
        val existing = t.findFile(runId)
        customDir = if (existing != null && existing.isDirectory) existing else t.createDirectory(runId)
        val d = customDir ?: return false
        if (d.findFile(".nomedia") == null) {
            try {
                d.createFile("application/octet-stream", ".nomedia")
                    ?.uri?.let { context.contentResolver.openOutputStream(it)?.close() }
            } catch (_: Throwable) {}
        }
        return true
    }

    fun displayName(base: String): String = "$base.${cfg.format.ext}"

    fun exists(name: String): Boolean = try {
        if (cfg.mode == OutputMode.PRIVATE) File(privateDir, name).exists()
        else customDir?.findFile(name) != null
    } catch (_: Throwable) { false }

    fun write(baseName: String, bmp: Bitmap): Boolean {
        val name = displayName(baseName)
        if (exists(name)) return true // 幂等：续跑时不重复写、不覆盖
        return try {
            if (cfg.mode == OutputMode.PRIVATE) {
                val tmp = File(privateDir, "$name.tmp")
                val ok = FileOutputStream(tmp).use {
                    when (cfg.format) {
                        OutputFormat.PNG -> bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                        OutputFormat.JPEG -> bmp.compress(Bitmap.CompressFormat.JPEG, cfg.jpegQuality, it)
                    }
                }
                if (ok) tmp.renameTo(File(privateDir, name)) else { tmp.delete(); false }
            } else {
                val doc = customDir?.createFile(cfg.format.mime, name) ?: return false
                context.contentResolver.openOutputStream(doc.uri)?.use {
                    when (cfg.format) {
                        OutputFormat.PNG -> bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                        OutputFormat.JPEG -> bmp.compress(Bitmap.CompressFormat.JPEG, cfg.jpegQuality, it)
                    }
                } ?: false
            }
        } catch (_: Throwable) {
            false
        }
    }
}
