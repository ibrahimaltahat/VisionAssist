package com.visionassist.ai.vision

import android.content.res.AssetManager
import com.visionassist.ai.core.BoundingBox
import java.nio.ByteBuffer
import kotlin.math.roundToInt

data class NativeInferenceOutput(
    val ncnnInferenceMs: Double,
    val detections: List<RawDetection>
)

interface YoloDetector {
    val isInitialized: Boolean
    fun initialize(assetManager: AssetManager): Boolean
    fun detectRgba(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        confThreshold: Float = ObstacleAnalyzer.CONFIDENCE_THRESHOLD,
        iouThreshold: Float = ObstacleAnalyzer.NMS_IOU_THRESHOLD
    ): NativeInferenceOutput?
    fun release()
}

/**
 * Thread-safe Kotlin wrapper around YoloNcnnNative managing the native YOLO11s NCNN handle.
 */
class YoloNcnnDetector(
    private val paramAssetPath: String = DEFAULT_PARAM_ASSET_PATH,
    private val binAssetPath: String = DEFAULT_BIN_ASSET_PATH
) : YoloDetector {

    private val lock = Any()

    @Volatile
    private var nativeHandle: Long = 0L

    override val isInitialized: Boolean
        get() = nativeHandle != 0L

    override fun initialize(assetManager: AssetManager): Boolean = synchronized(lock) {
        if (nativeHandle != 0L) {
            return true
        }
        if (!YoloNcnnNative.ensureLoaded()) {
            return false
        }
        val handle = YoloNcnnNative.nativeInit(assetManager, paramAssetPath, binAssetPath)
        nativeHandle = handle
        handle != 0L
    }

    override fun detectRgba(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        confThreshold: Float,
        iouThreshold: Float
    ): NativeInferenceOutput? = synchronized(lock) {
        val handle = nativeHandle
        if (handle == 0L) {
            return null
        }
        val packed = YoloNcnnNative.nativeDetectRgba(
            handle = handle,
            rgbaBuffer = rgbaBuffer,
            width = width,
            height = height,
            rowStride = rowStride,
            rotationDegrees = rotationDegrees,
            confThreshold = confThreshold,
            iouThreshold = iouThreshold
        ) ?: return null

        parsePackedOutput(packed)
    }

    override fun release() = synchronized(lock) {
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) {
            YoloNcnnNative.nativeRelease(handle)
        }
    }

    companion object {
        const val DEFAULT_PARAM_ASSET_PATH = "yolo11s/model.ncnn.param"
        const val DEFAULT_BIN_ASSET_PATH = "yolo11s/model.ncnn.bin"
        private const val FIELDS_PER_DETECTION = 6

        internal fun parsePackedOutput(packed: FloatArray): NativeInferenceOutput? {
            if (packed.isEmpty()) {
                return null
            }
            val inferenceMs = packed[0].toDouble()
            val payloadLength = packed.size - 1
            val detectionCount = payloadLength / FIELDS_PER_DETECTION
            val detections = ArrayList<RawDetection>(detectionCount)
            for (i in 0 until detectionCount) {
                val base = 1 + i * FIELDS_PER_DETECTION
                val classId = packed[base].roundToInt()
                val confidence = packed[base + 1]
                val xMin = packed[base + 2]
                val yMin = packed[base + 3]
                val xMax = packed[base + 4]
                val yMax = packed[base + 5]
                detections.add(
                    RawDetection(
                        classId = classId,
                        confidence = confidence,
                        boundingBox = BoundingBox(
                            xMin = xMin,
                            yMin = yMin,
                            xMax = xMax,
                            yMax = yMax
                        )
                    )
                )
            }
            return NativeInferenceOutput(
                ncnnInferenceMs = inferenceMs,
                detections = detections
            )
        }
    }
}
