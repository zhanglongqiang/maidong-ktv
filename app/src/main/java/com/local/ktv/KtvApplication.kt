package com.local.ktv

import android.app.Application
import com.liulishuo.okdownload.OkDownload

class KtvApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        instanceRef = this
        OkDownload.setSingletonInstance(OkDownload.Builder(this).build())
        installCrashLogger()
        RuntimeLog.i(TAG, "KTV application initialized without native services")
    }

    /** 记录未捕获异常后交回系统默认处理器，不改变原有崩溃行为。 */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { RuntimeLog.writeCrashLog(thread, error) }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    companion object {
        private const val TAG = "KtvApplication"

        lateinit var instanceRef: KtvApplication
            private set

        @JvmStatic
        fun getInstance(): KtvApplication = instanceRef
    }
}
