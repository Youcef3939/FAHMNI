package com.example.fahimni

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/** The view and the photo as it is fitted inside it, in pixels. */
class ZoomArea(val width: Float, val height: Float, val photoWidth: Float, val photoHeight: Float) {
    companion object {
        /** A [imageWidth] x [imageHeight] photo fitted whole inside a [width] x [height] view. */
        fun fit(width: Float, height: Float, imageWidth: Int, imageHeight: Int): ZoomArea {
            val scale = if (imageWidth <= 0 || imageHeight <= 0) 0f else
                minOf(width / imageWidth, height / imageHeight)
            return ZoomArea(width, height, imageWidth * scale, imageHeight * scale)
        }
    }
}

/** [scale] around the middle of the view, then moved by ([x], [y]) pixels. */
data class Zoom(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {

    /**
     * A pinch by [factor] around ([atX], [atY]) with a drag of ([panX], [panY]): what was under the fingers
     * stays there. The photo cannot be dragged off the screen.
     */
    fun transform(atX: Float, atY: Float, panX: Float, panY: Float, factor: Float, area: ZoomArea): Zoom {
        val next = (scale * factor).coerceIn(1f, MAX_SCALE)
        val ratio = next / scale
        val fromMiddleX = atX - area.width / 2
        val fromMiddleY = atY - area.height / 2
        val maxX = ((area.photoWidth * next - area.width) / 2).coerceAtLeast(0f)
        val maxY = ((area.photoHeight * next - area.height) / 2).coerceAtLeast(0f)
        return Zoom(
            next,
            (fromMiddleX - (fromMiddleX - x) * ratio + panX).coerceIn(-maxX, maxX),
            (fromMiddleY - (fromMiddleY - y) * ratio + panY).coerceIn(-maxY, maxY),
        )
    }

    /** Zoomed in: back to the whole photo. Otherwise closer, where the finger is. */
    fun doubleTap(atX: Float, atY: Float, area: ZoomArea): Zoom =
        if (scale > 1f) Zoom() else transform(atX, atY, 0f, 0f, DOUBLE_TAP_SCALE, area)

    companion object {
        const val MAX_SCALE = 5f
        const val DOUBLE_TAP_SCALE = 2.5f
    }
}

/**
 * The masked photo, full screen: pinch to zoom, double tap to zoom, and the [close] button. Nothing here
 * saves, copies or sends the photo.
 */
@Composable
fun PhotoViewer(image: ImageBitmap, description: String, close: @Composable (Modifier) -> Unit) {
    var zoom by remember(image) { mutableStateOf(Zoom()) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun area() = ZoomArea.fit(size.width.toFloat(), size.height.toFloat(), image.width, image.height)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(
            bitmap = image,
            contentDescription = description,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .onSizeChanged { size = it }
                .pointerInput(image) {
                    detectTransformGestures { centroid, pan, factor, _ ->
                        zoom = zoom.transform(centroid.x, centroid.y, pan.x, pan.y, factor, area())
                    }
                }
                .pointerInput(image) {
                    detectTapGestures(onDoubleTap = { zoom = zoom.doubleTap(it.x, it.y, area()) })
                }
                // After the gestures: they keep the coordinates of the view, not of the enlarged photo.
                .graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.x
                    translationY = zoom.y
                },
        )
        close(Modifier.fillMaxWidth())
    }
}
