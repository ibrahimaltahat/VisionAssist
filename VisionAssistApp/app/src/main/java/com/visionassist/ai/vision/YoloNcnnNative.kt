package com.visionassist.ai.vision

import android.content.res.AssetManager
import java.nio.ByteBuffer

/**
 * Low-level JNI bridge to libvisionassist_yolo.so (C++17 + Tencent NCNN static library).
 */
internal object YoloNcnnNative {
    private const val NATIVE_LIBRARY_NAME = "visionassist_yolo"

    @Volatile
    private var libraryLoaded = false

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (libraryLoaded) {
            return true
        }
        return try {
            System.loadLibrary(NATIVE_LIBRARY_NAME)
            libraryLoaded = true
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    external fun nativeInit(
        assetManager: AssetManager,
        paramAssetPath: String,
        binAssetPath: String
    ): Long

    external fun nativeDetectRgba(
        handle: Long,
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        confThreshold: Float,
        iouThreshold: Float
    ): FloatArray?

    external fun nativeRelease(handle: Long)
}
