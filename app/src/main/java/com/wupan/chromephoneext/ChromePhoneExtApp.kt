package com.wupan.chromephoneext

import android.app.Application
import com.wupan.chromephoneext.service.XposedServiceBridge

class ChromePhoneExtApp : Application() {
    override fun onCreate() {
        super.onCreate()
        XposedServiceBridge.register()
    }
}
