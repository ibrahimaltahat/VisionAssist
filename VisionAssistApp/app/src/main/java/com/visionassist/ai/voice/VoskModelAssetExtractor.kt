package com.visionassist.ai.voice

import android.content.Context
import android.content.res.AssetManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Idempotently extracts the read-only static bundled Vosk model from APK assets into
 * context.cacheDir on Dispatchers.IO so org.vosk.Model(path) can mmap/read it natively.
 *
 * Privacy guarantee (NFR-05): ONLY static read-only model binaries bundled inside the APK are
 * unpacked; ZERO user audio, transcripts, camera frames, or location data are ever written.
 */
object VoskModelAssetExtractor {

    const val MODEL_ASSET_DIR: String = "vosk-model-small-en-us-0.15"
    private const val COMPLETION_MARKER_NAME: String = ".visionassist_vosk_v1_ready"
    private val extractionMutex = Mutex()

    private val REQUIRED_RELATIVE_FILES: List<String> = listOf(
        "am/final.mdl",
        "conf/model.conf",
        "graph/Gr.fst",
        "graph/HCLr.fst",
        "ivector/final.ie"
    )

    suspend fun ensureExtracted(
        context: Context,
        assetDirName: String = MODEL_ASSET_DIR
    ): File = withContext(Dispatchers.IO) {
        extractionMutex.withLock {
            val targetDir = File(context.cacheDir, assetDirName)
            if (isExtractionComplete(targetDir)) {
                return@withLock targetDir
            }

            val stagingDir = File(context.cacheDir, "${assetDirName}_staging")
            if (stagingDir.exists()) {
                stagingDir.deleteRecursively()
            }
            if (!stagingDir.mkdirs()) {
                throw IOException("Failed to create Vosk staging directory: ${stagingDir.absolutePath}")
            }

            copyAssetTree(context.assets, assetDirName, stagingDir)
            File(stagingDir, COMPLETION_MARKER_NAME).writeText("ok")

            if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }
            if (!stagingDir.renameTo(targetDir)) {
                // Fallback copy if rename across paths fails on some filesystems.
                stagingDir.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            if (!isExtractionComplete(targetDir)) {
                throw IOException("Vosk model extraction incomplete at ${targetDir.absolutePath}")
            }
            targetDir
        }
    }

    internal fun isExtractionComplete(targetDir: File): Boolean {
        if (!targetDir.isDirectory) return false
        val marker = File(targetDir, COMPLETION_MARKER_NAME)
        if (!marker.isFile) return false
        return REQUIRED_RELATIVE_FILES.all { rel ->
            val file = File(targetDir, rel)
            file.isFile && file.length() > 0L
        }
    }

    private fun copyAssetTree(
        assetManager: AssetManager,
        assetPath: String,
        destinationDir: File
    ) {
        val children = assetManager.list(assetPath)
            ?: throw IOException("Unable to list assets at $assetPath")

        if (children.isEmpty()) {
            // Leaf asset file
            destinationDir.parentFile?.mkdirs()
            assetManager.open(assetPath).use { input ->
                FileOutputStream(destinationDir).use { output ->
                    input.copyTo(output, bufferSize = COPY_BUFFER_BYTES)
                }
            }
            return
        }

        if (!destinationDir.exists() && !destinationDir.mkdirs()) {
            throw IOException("Failed to create directory: ${destinationDir.absolutePath}")
        }

        for (child in children) {
            val childAssetPath = "$assetPath/$child"
            val childTarget = File(destinationDir, child)
            val grandChildren = assetManager.list(childAssetPath)
            if (!grandChildren.isNullOrEmpty()) {
                copyAssetTree(assetManager, childAssetPath, childTarget)
            } else {
                assetManager.open(childAssetPath).use { input ->
                    FileOutputStream(childTarget).use { output ->
                        input.copyTo(output, bufferSize = COPY_BUFFER_BYTES)
                    }
                }
            }
        }
    }

    private const val COPY_BUFFER_BYTES: Int = 32 * 1024
}
