package dev.p2pbeam.app

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.system.Os
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object NodeRuntimeBridge {
    private val started = AtomicBoolean(false)

    @Volatile
    private var lastError: String? = null

    private var libsLoaded = false

    init {
        try {
            System.loadLibrary("c++_shared")
            System.loadLibrary("node")
            System.loadLibrary("native-lib")
            libsLoaded = true
        } catch (t: Throwable) {
            lastError = "Native lib load failed: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private external fun startNodeWithArguments(arguments: Array<String>, dataDir: String): Int

    fun getLastError(context: Context): String? {
        if (lastError != null) return lastError
        val errFile = File(context.filesDir, ".p2pbeam/android-runtime-error.txt")
        if (errFile.exists()) {
            return try {
                errFile.readText().trim().ifBlank { null }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    fun ensureStarted(context: Context) {
        if (!libsLoaded) return
        if (!started.compareAndSet(false, true)) return

        val appCtx = context.applicationContext
        Thread({
            try {
                try {
                    Os.setenv("TMPDIR", appCtx.cacheDir.absolutePath, true)
                    Os.setenv("P2PBEAM_NATIVE_LIB_DIR", appCtx.applicationInfo.nativeLibraryDir, true)
                } catch (_: Throwable) {
                }

                val errFile = File(appCtx.filesDir, ".p2pbeam/android-runtime-error.txt")
                if (errFile.exists()) errFile.delete()

                val (versionCode, lastUpdateTime) = try {
                    val pInfo = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
                    val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        pInfo.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        pInfo.versionCode.toLong()
                    }
                    vc to pInfo.lastUpdateTime
                } catch (_: Exception) {
                    0L to 0L
                }
                val projDir = File(appCtx.filesDir, "nodejs-project")
                val marker = File(projDir, ".extracted-vc-$versionCode-$lastUpdateTime")
                if (!marker.exists()) {
                    if (projDir.exists()) projDir.deleteRecursively()
                    copyAssetFolder(appCtx.assets, "nodejs-project", projDir)
                    marker.writeText(versionCode.toString())
                }

                val entry = File(projDir, "main.js").absolutePath
                val dataDir = appCtx.filesDir.absolutePath
                val code = startNodeWithArguments(arrayOf("node", entry), dataDir)
                if (code != 0 && getLastError(appCtx) == null) {
                    lastError = "Embedded node exited with code $code"
                }
            } catch (t: Throwable) {
                lastError = "Embedded runtime error: ${t.javaClass.simpleName}: ${t.message}"
            }
        }, "p2pbeam-node").start()
    }

    private fun copyAssetFolder(assets: AssetManager, srcPath: String, destDir: File) {
        val list = assets.list(srcPath) ?: return
        if (list.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(srcPath).use { input ->
                destDir.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        destDir.mkdirs()
        for (child in list) {
            copyAssetFolder(assets, "$srcPath/$child", File(destDir, child))
        }
    }
}
