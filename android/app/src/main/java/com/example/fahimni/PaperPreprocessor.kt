package com.example.fahimni

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------------------------
// Pure-Kotlin geometry helpers (no Android/native types), so they can be unit-tested on JVM.
// ---------------------------------------------------------------------------------------------

data class Corner(val x: Double, val y: Double)

data class Dimensions(val width: Int, val height: Int)

object PaperGeometry {

    /**
     * Orders 4 quadrilateral corners as [top-left, top-right, bottom-right, bottom-left].
     * Picks TL (min x+y) and BR (max x+y) first, then partitions the remaining two into
     * TR (min y-x) and BL (max y-x) so all 4 corners are guaranteed distinct.
     */
    fun orderCorners(corners: List<Corner>): List<Corner> {
        require(corners.size == 4) { "Expected 4 corners, got ${corners.size}" }
        val sortedBySum = corners.sortedBy { it.x + it.y }
        val topLeft = sortedBySum.first()
        val bottomRight = sortedBySum.last()
        val remaining = sortedBySum.subList(1, 3)
        val topRight = remaining.minBy { it.y - it.x }
        val bottomLeft = remaining.maxBy { it.y - it.x }
        return listOf(topLeft, topRight, bottomRight, bottomLeft)
    }

    /**
     * Computes rectified rectangle dimensions from ordered corners
     * [topLeft, topRight, bottomRight, bottomLeft], preserving the paper's aspect ratio.
     */
    fun targetDimensions(ordered: List<Corner>, maxDim: Int = 4096): Dimensions {
        require(ordered.size == 4) { "Expected 4 ordered corners, got ${ordered.size}" }
        val (tl, tr, br, bl) = ordered
        val widthTop = hypot(tr.x - tl.x, tr.y - tl.y)
        val widthBottom = hypot(br.x - bl.x, br.y - bl.y)
        val heightLeft = hypot(bl.x - tl.x, bl.y - tl.y)
        val heightRight = hypot(br.x - tr.x, br.y - tr.y)

        val rawW = max(widthTop, widthBottom)
        val rawH = max(heightLeft, heightRight)
        if (rawW < 1.0 || rawH < 1.0) return Dimensions(0, 0)

        val longest = max(rawW, rawH)
        val scale = if (longest > maxDim) maxDim.toDouble() / longest else 1.0
        return Dimensions(
            width = (rawW * scale).roundToInt().coerceAtLeast(1),
            height = (rawH * scale).roundToInt().coerceAtLeast(1),
        )
    }

    /** Downscale dimensions for detection only, capping width at [maxWidth]. */
    fun detectionDimensions(srcWidth: Int, srcHeight: Int, maxWidth: Int = 1024): Dimensions {
        if (srcWidth <= 0 || srcHeight <= 0) return Dimensions(0, 0)
        if (srcWidth <= maxWidth) return Dimensions(srcWidth, srcHeight)
        val scale = maxWidth.toDouble() / srcWidth
        return Dimensions(
            width = maxWidth,
            height = (srcHeight * scale).roundToInt().coerceAtLeast(1),
        )
    }

    /** Caps the long edge at [maxLongEdge] while preserving aspect ratio. */
    fun cappedDimensions(width: Int, height: Int, maxLongEdge: Int = 1600): Dimensions {
        if (width <= 0 || height <= 0) return Dimensions(0, 0)
        val longEdge = max(width, height)
        if (longEdge <= maxLongEdge) return Dimensions(width, height)
        val scale = maxLongEdge.toDouble() / longEdge
        return Dimensions(
            width = (width * scale).roundToInt().coerceAtLeast(1),
            height = (height * scale).roundToInt().coerceAtLeast(1),
        )
    }
}

// ---------------------------------------------------------------------------------------------
// On-device OpenCV paper preprocessor.
// ---------------------------------------------------------------------------------------------

/**
 * Straightens, crops, and enhances a captured document photo fully on-device (no network).
 *
 * Privacy feature: cropping strictly to the detected paper boundary ensures other papers on
 * the table, hands, and background surfaces are never included in the uploaded image.
 *
 * Never throws or blocks a scan: any missing detection or error returns the original [Bitmap].
 */
class PaperPreprocessor(
    private val debugSaveImages: Boolean = DEBUG_SAVE_IMAGES,
    private val debugDir: File? = null,
) {

    /**
     * Preprocesses [bitmap] and returns either a cropped, straightened, contrast-boosted
     * [Bitmap] (long edge <= [MAX_OUTPUT_LONG_EDGE]) or the original [bitmap] unchanged on
     * fallback. Never recycles the input [bitmap].
     */
    fun process(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return bitmap
        if (!initOpenCv()) return bitmap

        val startMs = SystemClock.elapsedRealtime()
        val debugTag = if (debugSaveImages) System.currentTimeMillis() else 0L
        if (debugSaveImages) saveDebugBitmap(bitmap, "${debugTag}_before.jpg")

        val mats = mutableListOf<Mat>()
        val contours = mutableListOf<MatOfPoint>()
        var argbCopy: Bitmap? = null

        try {
            val srcInput = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { argbCopy = it }
            }

            val srcMat = track(mats, Mat())
            Utils.bitmapToMat(srcInput, srcMat)
            if (srcMat.empty()) return bitmap

            // 1. Paper detection on a <= 1024px wide copy for speed (<300ms target).
            val detectCorners = detectPaperCorners(srcMat, mats, contours) ?: run {
                Log.d(TAG, "No paper quad >= 25%; using original (${SystemClock.elapsedRealtime() - startMs}ms)")
                return bitmap
            }

            // Map corners back to the full-resolution original before warping.
            val ordered = PaperGeometry.orderCorners(detectCorners)
            val targetSize = PaperGeometry.targetDimensions(ordered)
            if (targetSize.width <= 0 || targetSize.height <= 0) return bitmap

            // 2. Perspective warp from the full-res original.
            // Privacy: auto-crops everything outside the paper (other papers, table, hands).
            val warped = warpPaper(srcMat, ordered, targetSize, mats)
            if (warped.empty()) return bitmap

            // 3. Orientation fix: if landscape (height < width), rotate 90° so text is upright.
            val oriented = fixOrientation(warped, mats)

            // 4. Contrast boost: CLAHE on L channel (LAB), clip limit 2.0 (natural photo, no binarization).
            val enhanced = boostContrastClahe(oriented, mats)

            // 5. Resize: cap the long edge at 1600px.
            val finalMat = capLongEdge(enhanced, mats)

            val output = Bitmap.createBitmap(finalMat.cols(), finalMat.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(finalMat, output)

            if (debugSaveImages) saveDebugBitmap(output, "${debugTag}_after.jpg")
            Log.d(
                TAG,
                "Preprocessed ${bitmap.width}x${bitmap.height} -> ${output.width}x${output.height} " +
                    "in ${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return output
        } catch (t: Throwable) {
            // 6. Fallback safety: never crash or block a scan.
            Log.w(TAG, "Preprocessing failed (${t.javaClass.simpleName}); using original")
            return bitmap
        } finally {
            contours.forEach { it.release() }
            mats.forEach { it.release() }
            argbCopy?.recycle()
        }
    }

    private fun detectPaperCorners(
        srcMat: Mat,
        mats: MutableList<Mat>,
        contours: MutableList<MatOfPoint>,
    ): List<Corner>? {
        val detectDims = PaperGeometry.detectionDimensions(srcMat.cols(), srcMat.rows(), MAX_DETECTION_WIDTH)
        if (detectDims.width <= 0 || detectDims.height <= 0) return null

        val detectMat = if (detectDims.width == srcMat.cols() && detectDims.height == srcMat.rows()) {
            srcMat
        } else {
            track(mats, Mat()).also {
                Imgproc.resize(
                    srcMat,
                    it,
                    Size(detectDims.width.toDouble(), detectDims.height.toDouble()),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA,
                )
            }
        }

        val gray = track(mats, Mat())
        val blurred = track(mats, Mat())
        val edges = track(mats, Mat())
        val kernel = track(mats, Mat.ones(3, 3, CvType.CV_8U))
        val hierarchy = track(mats, Mat())

        Imgproc.cvtColor(detectMat, gray, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
        Imgproc.Canny(blurred, edges, CANNY_LOW, CANNY_HIGH)
        Imgproc.dilate(edges, edges, kernel)
        Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)

        if (contours.isEmpty()) return null

        val minArea = detectMat.cols().toDouble() * detectMat.rows().toDouble() * MIN_PAPER_AREA_FRACTION
        val sortedContours = contours.sortedByDescending { Imgproc.contourArea(it) }

        val scaleX = srcMat.cols().toDouble() / detectMat.cols().toDouble()
        val scaleY = srcMat.rows().toDouble() / detectMat.rows().toDouble()

        for (contour in sortedContours) {
            val contourArea = Imgproc.contourArea(contour)
            if (contourArea < minArea) break  // sorted descending, so no remaining contour can qualify

            val contour2f = track(mats, MatOfPoint2f())
            contour.convertTo(contour2f, CvType.CV_32F)
            val peri = Imgproc.arcLength(contour2f, true)
            val approx = track(mats, MatOfPoint2f())
            Imgproc.approxPolyDP(contour2f, approx, APPROX_EPSILON_FRACTION * peri, true)

            if (approx.total() != 4L) continue

            val approxPoints = approx.toArray()
            val approxInt = track(mats, MatOfPoint(*approxPoints))
            if (!Imgproc.isContourConvex(approxInt)) continue
            if (Imgproc.contourArea(approx) < minArea) continue

            return approxPoints.map { pt ->
                Corner(
                    x = (pt.x * scaleX).coerceIn(0.0, srcMat.cols().toDouble()),
                    y = (pt.y * scaleY).coerceIn(0.0, srcMat.rows().toDouble()),
                )
            }
        }
        return null
    }

    private fun warpPaper(
        srcMat: Mat,
        ordered: List<Corner>,
        targetSize: Dimensions,
        mats: MutableList<Mat>,
    ): Mat {
        val srcPoints = track(
            mats,
            MatOfPoint2f(*ordered.map { Point(it.x, it.y) }.toTypedArray()),
        )
        val w = targetSize.width.toDouble()
        val h = targetSize.height.toDouble()
        val dstPoints = track(
            mats,
            MatOfPoint2f(
                Point(0.0, 0.0),
                Point(w - 1.0, 0.0),
                Point(w - 1.0, h - 1.0),
                Point(0.0, h - 1.0),
            ),
        )
        val transform = track(mats, Imgproc.getPerspectiveTransform(srcPoints, dstPoints))
        val warped = track(mats, Mat())
        Imgproc.warpPerspective(srcMat, warped, transform, Size(w, h), Imgproc.INTER_LINEAR)
        return warped
    }

    private fun fixOrientation(warped: Mat, mats: MutableList<Mat>): Mat {
        if (warped.rows() >= warped.cols()) return warped
        return track(mats, Mat()).also { rotated ->
            Core.rotate(warped, rotated, Core.ROTATE_90_CLOCKWISE)
        }
    }

    private fun boostContrastClahe(srcRgba: Mat, mats: MutableList<Mat>): Mat {
        val rgb = track(mats, Mat())
        val lab = track(mats, Mat())
        val mergedLab = track(mats, Mat())
        val rgbOut = track(mats, Mat())
        val rgbaOut = track(mats, Mat())
        val channels = ArrayList<Mat>(3)
        val enhancedL = track(mats, Mat())
        var originalL: Mat? = null

        try {
            Imgproc.cvtColor(srcRgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, lab, Imgproc.COLOR_RGB2Lab)
            Core.split(lab, channels)
            originalL = channels[0]

            val clahe = Imgproc.createCLAHE(CLAHE_CLIP_LIMIT, Size(CLAHE_TILE_SIZE, CLAHE_TILE_SIZE))
            clahe.apply(originalL, enhancedL)

            channels[0] = enhancedL
            Core.merge(channels, mergedLab)

            Imgproc.cvtColor(mergedLab, rgbOut, Imgproc.COLOR_Lab2RGB)
            Imgproc.cvtColor(rgbOut, rgbaOut, Imgproc.COLOR_RGB2RGBA)
            return rgbaOut
        } finally {
            originalL?.release()
            for (i in 1 until channels.size) channels[i].release()
        }
    }

    private fun capLongEdge(src: Mat, mats: MutableList<Mat>): Mat {
        val capped = PaperGeometry.cappedDimensions(src.cols(), src.rows(), MAX_OUTPUT_LONG_EDGE)
        if (capped.width == src.cols() && capped.height == src.rows()) return src
        return track(mats, Mat()).also { resized ->
            Imgproc.resize(
                src,
                resized,
                Size(capped.width.toDouble(), capped.height.toDouble()),
                0.0,
                0.0,
                Imgproc.INTER_AREA,
            )
        }
    }

    private fun <T : Mat> track(mats: MutableList<Mat>, mat: T): T {
        mats += mat
        return mat
    }

    private fun saveDebugBitmap(bitmap: Bitmap, filename: String) {
        val dir = debugDir ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "debug_preprocess_$filename")
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            Log.d(TAG, "Saved debug image: ${file.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "Debug image save failed: ${t.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "PaperPreprocessor"

        /** Off by default; set true locally only when inspecting before/after preprocessing images. */
        const val DEBUG_SAVE_IMAGES = false

        const val MAX_DETECTION_WIDTH = 1024
        const val MAX_OUTPUT_LONG_EDGE = 1600
        const val JPEG_QUALITY = 85
        private const val MIN_PAPER_AREA_FRACTION = 0.25
        private const val APPROX_EPSILON_FRACTION = 0.02
        private const val CANNY_LOW = 50.0
        private const val CANNY_HIGH = 150.0
        private const val CLAHE_CLIP_LIMIT = 2.0
        private const val CLAHE_TILE_SIZE = 8.0

        @Volatile
        private var openCvInitialized = false

        /** Loads the bundled OpenCV native library once per process. Safe on any thread. */
        fun initOpenCv(): Boolean {
            if (openCvInitialized) return true
            return synchronized(this) {
                if (openCvInitialized) return true
                try {
                    val ok = OpenCVLoader.initLocal()
                    openCvInitialized = ok
                    if (!ok) Log.w(TAG, "OpenCVLoader.initLocal() returned false")
                    ok
                } catch (t: Throwable) {
                    Log.w(TAG, "OpenCV init failed: ${t.javaClass.simpleName}")
                    false
                }
            }
        }
    }
}
