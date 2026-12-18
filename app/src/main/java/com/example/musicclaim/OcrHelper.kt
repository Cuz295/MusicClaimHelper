package com.example.musicclaim

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.tasks.await

data class OcrLine(
    val text: String,
    val bounds: Rect
) {
    val normalized: String = TextNormalization.normalize(text)
}

data class OcrPage(
    val width: Int,
    val height: Int,
    val lines: List<OcrLine>
) {
    val fullText: String = lines.joinToString("\n") { it.text }

    fun has(text: String): Boolean {
        val target = TextNormalization.normalize(text)
        return lines.any { it.normalized.contains(target) }
    }

    fun find(text: String, exactFirst: Boolean = true): OcrLine? {
        val target = TextNormalization.normalize(text)
        if (exactFirst) {
            lines.firstOrNull { it.normalized == target }?.let { return it }
        }
        return lines.filter { it.normalized.contains(target) }
            .minByOrNull { it.bounds.top }
    }
}

class OcrHelper {
    private val recognizer = TextRecognition.getClient(
        ChineseTextRecognizerOptions.Builder().build()
    )

    suspend fun recognize(bitmap: Bitmap): OcrPage {
        val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        val lines = result.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                val text = line.text.trim()
                if (text.isEmpty()) null else OcrLine(text, Rect(box))
            }
        }
        return OcrPage(bitmap.width, bitmap.height, lines)
    }

    fun close() = recognizer.close()
}
