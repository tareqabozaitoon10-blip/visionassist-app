package com.example.visiondetection.vision

import android.graphics.RectF

data class ObstacleData(
    val objectClass: String,
    val confidence: Float,
    val zone: String,
    val proximity: Float?,
    val areaRatio: Float,
    val box: RectF
)