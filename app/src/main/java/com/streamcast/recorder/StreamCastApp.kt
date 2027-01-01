package com.streamcast.recorder

import android.app.Application
import android.content.Context
import android.util.Log
import com.streamcast.recorder.record.RecorderStateHolder
import com.streamcast.recorder.record.RecorderStatus
import java.io.File

class StreamCastApp : Application() {

    override fun attachBaseContext(base: Context) {
        val cleared = cleanStaleShaderCacheFiles(base.codeCacheDir)
        if (cleared > 0) {
            Log.i(TAG, "Cleared $cleared stale shader cache file(s) on startup")
        }
        super.attachBaseContext(base)
    }

    override fun onCreate() {
        super.onCreate()
        RecorderStateHolder.update { RecorderStatus() }
    }

    companion object {
        private const val TAG = "StreamCastApp"

        /**
         * Removes cached OpenGL ES / driver shader binaries in [codeCacheDir] before HWUI or
         * EglCore initializes so stale driver shader binaries from prior runs cannot wedge
         * SurfaceTexture / GL_TEXTURE_EXTERNAL_OES frames on subsequent launches.
         */
        internal fun cleanStaleShaderCacheFiles(codeCacheDir: File?): Int {
            if (codeCacheDir == null || !codeCacheDir.exists() || !codeCacheDir.isDirectory) {
                return 0
            }
            var removed = 0
            codeCacheDir.listFiles()?.forEach { file ->
                val name = file.name
                val isShaderCache = name.contains("shader_cache", ignoreCase = true) ||
                    name.contains("shaders_cache", ignoreCase = true)
                if (isShaderCache && file.isFile && runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
            return removed
        }
    }
}
