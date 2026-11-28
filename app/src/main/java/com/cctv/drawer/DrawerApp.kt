package com.cctv.drawer

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.PrintWriter
import java.io.StringWriter

class DrawerApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Global Crash Handler: Saves stack trace so crashes are never mystery
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stackTrace = sw.toString()

                Log.e("DrawerApp", "CRASH DETECTED: $stackTrace")

                val prefs = getSharedPreferences("drawer_cctv_prefs", Context.MODE_PRIVATE)
                prefs.edit().putString("last_crash_trace", stackTrace).commit()
            } catch (e: Exception) {
                e.printStackTrace()
            }

            defaultHandler?.uncaughtException(thread, throwable)
        }
    }
}
