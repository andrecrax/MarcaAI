package com.marcaai.app.ai

import android.graphics.RectF

/**
 * Bounding box detection in normalized image coordinates [0f..1f].
 */
data class Detection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val box: RectF
) {
    val centerX: Float get() = box.centerX()
    val centerY: Float get() = box.centerY()
}
