package com.example.faceextract

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * TFLite gender classifier: input [1,128,128,3] float32 in [0,1],
 * output [1,2] probabilities. Upstream says [Male, Female] => index 1 is female,
 * but the index is user-switchable in the UI just in case.
 *
 * Model: model_gender_nonq.tflite from haturusinghe/cnn-age-gender-detection-android
 */
class GenderClassifier(context: Context) : AutoCloseable {

    companion object {
        private const val MODEL = "model_gender_nonq.tflite"
        private const val SIZE = 128
    }

    private val interpreter: Interpreter
    private val inputBuffer = ByteBuffer
        .allocateDirect(1 * SIZE * SIZE * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val output = Array(1) { FloatArray(2) }
    private val pixels = IntArray(SIZE * SIZE)

    init {
        val bytes = context.assets.open(MODEL).use { it.readBytes() }
        val modelBuffer = ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
            .apply { put(bytes); rewind() }
        interpreter = Interpreter(
            modelBuffer,
            Interpreter.Options().apply { setNumThreads(4) }
        )
    }

    /** @return floatArrayOf(p0, p1), values roughly in [0,1]. */
    fun probabilities(face: Bitmap): FloatArray {
        val scaled = if (face.width == SIZE && face.height == SIZE) {
            face
        } else {
            Bitmap.createScaledBitmap(face, SIZE, SIZE, true)
        }
        scaled.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        inputBuffer.rewind()
        for (p in pixels) {
            inputBuffer.putFloat(((p shr 16) and 0xFF) / 255f)
            inputBuffer.putFloat(((p shr 8) and 0xFF) / 255f)
            inputBuffer.putFloat((p and 0xFF) / 255f)
        }
        interpreter.run(inputBuffer, output)
        return output[0]
    }

    override fun close() {
        try { interpreter.close() } catch (_: Throwable) {}
    }
}
