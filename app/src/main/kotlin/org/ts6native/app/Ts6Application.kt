package org.ts6native.app

import android.app.Application
import org.ts6native.app.core.DiagLog
import org.ts6native.app.core.RustCore

class Ts6Application : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        DiagLog.info("App", "TS6 Native v${BuildConfig.VERSION_NAME} 启动")
        DiagLog.info("RustCore", "核心状态：${RustCore.version()}")
    }
}
