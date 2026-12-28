package com.rimaturus.screenshare

import android.app.Application
import airplaylib.Airplaylib

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Cast.init(this)
        Airplaylib.setCredentialsPath(filesDir.resolve("airplay.json").path)
    }
}
