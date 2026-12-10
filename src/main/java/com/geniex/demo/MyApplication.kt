// ---------------------------------------------------------------------
// Copyright (c) 2026 Qualcomm Technologies, Inc. and/or its subsidiaries.
// SPDX-License-Identifier: BSD-3-Clause
// ---------------------------------------------------------------------
package com.geniex.demo

import android.app.Application
import android.util.Log
import java.io.File

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        runCatching {
            val dark = getSharedPreferences("geniex_ui", MODE_PRIVATE).getBoolean("dark", true)
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                if (dark) androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
            )
        }
        clearLegacyModelsDir()
        runCatching { GenConfig.migrateContextSize(this) }
    }

    /** Writes the last uncaught exception to files/crash_last.txt for in-app display. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val text = buildString {
                    append("time=").append(System.currentTimeMillis()).append('\n')
                    append("thread=").append(thread.name).append('\n')
                    append(Log.getStackTraceString(error))
                }
                File(filesDir, "crash_last.txt").writeText(text)
                runCatching {
                    getExternalFilesDir(null)?.mkdirs()
                    File(getExternalFilesDir(null), "crash_last.txt").writeText(text)
                }
                runCatching {
                    val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                    File(dir, "geniex_crash.txt").writeText(text)
                }
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Old builds downloaded models into `filesDir/models/{id}/...` with a
     * hand-rolled manifest. The Rust model manager owns its own layout
     * under `filesDir/geniex/models/{org}/{repo}/...` and cannot read the
     * old files. Wipe the legacy dir on first launch so users don't keep
     * paying for stranded gigabytes.
     */
    private fun clearLegacyModelsDir() {
        val legacy = File(filesDir, "models")
        if (!legacy.exists()) return
        val ok = runCatching { legacy.deleteRecursively() }.getOrElse { false }
        Log.i(TAG, "legacy models dir cleanup: ok=$ok path=${legacy.absolutePath}")
    }

    companion object {
        private const val TAG = "GenieXDemo"
    }
}
