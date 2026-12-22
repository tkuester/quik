/*
 * Copyright (C) 2026
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.common.util

import android.content.Context
import android.os.Build
import android.util.Log
import dev.octoshrimpy.quik.BuildConfig
import io.reactivex.exceptions.OnErrorNotImplementedException
import io.reactivex.exceptions.UndeliverableException
import io.reactivex.plugins.RxJavaPlugins
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Keeps a record on the device of each crash, and of each error an Rx stream had nowhere to send,
 * so ones that happen away from a computer can be looked at later. Each is a text file in the
 * app's external files folder, which needs no permission to write and no root to read:
 *
 *   adb pull /sdcard/Android/data/<package>/files/crashes
 *
 * The files are written before the process dies, so they're there even when logging is off
 */
object CrashDumps {

    private const val TAG = "CrashDumps"
    private const val MAX_DUMPS = 20

    private lateinit var dir: File

    fun install(context: Context) {
        dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "crashes")

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            write("crash", thread, error)
            previous?.uncaughtException(thread, error)
        }

        // An error reaches here when its stream has no error handler, or when it came after the
        // stream had already ended. RxJava's default is to crash the app, which loses more than it
        // saves: the stream the error came from has stopped either way, and the rest of the app
        // still works. So keep a record and carry on
        RxJavaPlugins.setErrorHandler { error ->
            val cause = when (error) {
                is UndeliverableException, is OnErrorNotImplementedException -> error.cause ?: error
                else -> error
            }
            Timber.e(cause, "Rx error with nowhere to go")

            // these arrive routinely after a stream is disposed, e.g. a request cut off midway
            val routine = error is UndeliverableException
                    && (cause is IOException || cause is InterruptedException)
            if (!routine) {
                write("rx", Thread.currentThread(), error)
            }
        }
    }

    private fun write(kind: String, thread: Thread, error: Throwable) {
        try {
            dir.mkdirs()

            val now = System.currentTimeMillis()
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(now)
            val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }

            File(dir, "$kind-$stamp.txt").writeText(buildString {
                appendLine("${if (kind == "crash") "Crash" else "Unhandled Rx error (app kept running)"} at $stamp")
                appendLine("QUIK ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("Thread: ${thread.name}")
                appendLine()
                append(trace)
            })

            dir.listFiles()
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_DUMPS)
                ?.forEach { it.delete() }
        } catch (e: Exception) {
            // never let recording a crash cause another one
            Log.e(TAG, "Couldn't write crash dump", e)
        }
    }

}
