package com.example.visiondetection.vision

import android.graphics.RectF
import android.media.Image
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

object DepthDistanceEstimator {

    fun estimate(
        frame: Frame,
        depthImage: Image,
        box: RectF,
        imageWidth: Int,
        imageHeight: Int
    ): Float? {

        val plane = depthImage.planes[0]

        val buffer = plane.buffer
            .duplicate()
            .order(ByteOrder.LITTLE_ENDIAN)

        val distances = mutableListOf<Float>()

        val input = ByteBuffer
            .allocateDirect(8)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        val output = ByteBuffer
            .allocateDirect(8)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        for (row in 0..4) {
            for (col in 0..4) {

                val x = box.left +
                        box.width() *
                        (0.25f + col * 0.125f)

                val y = box.top +
                        box.height() *
                        (0.25f + row * 0.125f)

                input.clear()
                input.put(x * imageWidth)
                input.put(y * imageHeight)
                input.rewind()

                output.clear()

                frame.transformCoordinates2d(
                    Coordinates2d.IMAGE_PIXELS,
                    input,
                    Coordinates2d.TEXTURE_NORMALIZED,
                    output
                )

                val u = output.get(0)
                val v = output.get(1)

                if (!u.isFinite() || !v.isFinite())
                    continue

                if (u < 0f || u >= 1f ||
                    v < 0f || v >= 1f
                ) continue

                val dx =
                    (u * depthImage.width).toInt()

                val dy =
                    (v * depthImage.height).toInt()

                val index =
                    dy * plane.rowStride +
                            dx * plane.pixelStride

                if (index < 0 ||
                    index + 1 >= buffer.limit()
                ) continue

                val millimeters =
                    buffer.getShort(index)
                        .toInt() and 0xFFFF

                if (millimeters > 0) {
                    distances.add(
                        millimeters / 1000f
                    )
                }
            }
        }

        if (distances.size < 5) return null

        distances.sort()

        return distances[distances.size / 2]
    }
}