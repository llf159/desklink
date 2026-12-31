package com.mingyuan.desklink

import android.app.Application
import android.util.Log
import ffi.FFI

class MainApplication : Application() {
    internal val documentStorage by lazy { DocumentStorage(this) }
    internal val localWebDavServer by lazy { LocalWebDavServer(this, documentStorage) }

    @androidx.annotation.Keep
    fun rustDocumentStorage(request: String): String = documentStorage.request(request)

    companion object {
        private const val TAG = "MainApplication"
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "App start")
        FFI.onAppStart(applicationContext)
        var davPort = 0
        try {
            davPort = localWebDavServer.start()
            FFI.setLocalDavPort(davPort)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start local WebDAV server", e)
        }
        ShizukuBridge.init(this, davPort)
    }
}
