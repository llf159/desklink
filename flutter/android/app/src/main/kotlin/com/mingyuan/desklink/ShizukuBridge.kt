package com.mingyuan.desklink

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.KeyEvent as AndroidKeyEvent
import ffi.FFI
import hbb.KeyEventConverter
import hbb.MessageOuterClass.KeyEvent
import hbb.MessageOuterClass.KeyboardMode
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/**
 * Manages Shizuku permission, UserService binding, and routes enhanced capabilities
 * (POSIX /sdcard WebDAV, background clipboard sync, hardware InputEvent injection,
 * automatic PROJECT_MEDIA / deviceidle AppOps grants, screen power control).
 * Falls back cleanly to standard SAF / Accessibility / foreground clipboard when unavailable.
 */
object ShizukuBridge {
    private const val TAG = "ShizukuBridge"
    private const val REQ_CODE_SHIZUKU = 20001
    private const val DEFAULT_ROOT = "/storage/emulated/0"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var fallbackDavPort: Int = 0

    @Volatile
    private var service: IDeskLinkShizukuService? = null

    @Volatile
    private var shizukuDavPort: Int = 0

    @Volatile
    private var localAdbPort: Int = 0

    @Volatile
    private var serviceUid: Int = -1

    @Volatile
    private var bindingInProgress = false

    @Volatile
    private var initialized = false

    val isBound: Boolean
        get() = service != null

    val isWebDavActive: Boolean
        get() = service != null && shizukuDavPort > 0

    private val mainHandler = Handler(Looper.getMainLooper())

    private val clipboardCallback = object : IClipboardCallback.Stub() {
        override fun onClipboardChanged(text: String?) {
            if (text.isNullOrEmpty()) return
            MainActivity.rdClipboardManager?.onShizukuClipboardText(text)
        }
    }

    private val serviceArgs by lazy {
        val ctx = appContext!!
        Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, DeskLinkShizukuService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku")
            .debuggable(false)
            .version(1)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bindingInProgress = false
            if (binder == null || !binder.pingBinder()) {
                Log.w(TAG, "Shizuku UserService binder dead on connect")
                return
            }
            val svc = IDeskLinkShizukuService.Stub.asInterface(binder)
            service = svc
            thread(isDaemon = true, name = "DeskLink-Shizuku-Init") {
                try {
                    serviceUid = svc.uid
                    val pkg = appContext?.packageName ?: "com.mingyuan.desklink"
                    svc.grantAppPermissions(pkg)
                    val port = svc.startWebDav(DEFAULT_ROOT)
                    if (port > 0) {
                        shizukuDavPort = port
                        FFI.setLocalDavPort(port)
                        Log.i(TAG, "Switched WebDAV to Shizuku POSIX server on 127.0.0.1:$port (uid=$serviceUid)")
                    }
                    refreshAdbPortLocked(svc)
                    svc.setClipboardCallback(clipboardCallback)
                    notifyInputReady(true)
                    notifyStatusChanged()
                } catch (e: Exception) {
                    Log.e(TAG, "Shizuku post-bind setup failed", e)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku UserService disconnected")
            onServiceLost()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        tryBindIfPermitted()
        notifyStatusChanged()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder dead")
        onServiceLost()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQ_CODE_SHIZUKU) {
                Log.i(TAG, "Shizuku permission result: $grantResult")
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    tryBindIfPermitted()
                }
                notifyStatusChanged()
            }
        }

    fun init(context: Context, localFallbackDavPort: Int) {
        appContext = context.applicationContext
        fallbackDavPort = localFallbackDavPort
        if (initialized) return
        initialized = true
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku listener init failed: ${e.message}")
        }
        tryBindIfPermitted()
        refreshAdbPortAsync()
    }

    private fun refreshAdbPortLocked(svc: IDeskLinkShizukuService?) {
        val detected = try {
            svc?.findAdbPort() ?: 0
        } catch (_: Exception) {
            0
        }
        val finalPort = if (detected > 0) {
            detected
        } else {
            try {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress("127.0.0.1", 5555), 100)
                    5555
                }
            } catch (_: Exception) {
                0
            }
        }
        if (finalPort != localAdbPort) {
            localAdbPort = finalPort
            FFI.setLocalAdbPort(finalPort)
            Log.i(TAG, "Detected local ADB port: $finalPort")
        }
    }

    fun refreshAdbPortAsync() {
        thread(isDaemon = true, name = "DeskLink-ADB-Probe") {
            refreshAdbPortLocked(service)
        }
    }

    fun tryBindIfPermitted() {
        if (service != null || bindingInProgress) return
        if (!isShizukuAlive()) return
        if (!hasPermission()) return
        bindingInProgress = true
        try {
            Shizuku.bindUserService(serviceArgs, connection)
        } catch (e: Exception) {
            bindingInProgress = false
            Log.w(TAG, "bindUserService failed: ${e.message}")
        }
    }

    fun requestPermission(): String {
        if (!isShizukuAlive()) {
            return if (isShizukuInstalled()) "not_running" else "not_installed"
        }
        if (hasPermission()) {
            tryBindIfPermitted()
            return if (isBound) "bound" else "binding"
        }
        return try {
            Shizuku.requestPermission(REQ_CODE_SHIZUKU)
            "requested"
        } catch (e: Exception) {
            Log.w(TAG, "requestPermission failed: ${e.message}")
            "error"
        }
    }

    fun getStatus(): Map<String, Any> {
        val state = when {
            isBound -> "bound"
            !isShizukuAlive() -> if (isShizukuInstalled()) "not_running" else "not_installed"
            !hasPermission() -> "unauthorized"
            else -> "ready"
        }
        return mapOf(
            "state" to state,
            "bound" to isBound,
            "uid" to serviceUid,
            "davPort" to shizukuDavPort,
            "adbPort" to localAdbPort,
            "davMode" to if (isWebDavActive) "shizuku_sdcard" else "saf",
            "davRoot" to if (isWebDavActive) DEFAULT_ROOT else "",
        )
    }

    fun grantPermissionsNow(): Boolean {
        val svc = service ?: return false
        val pkg = appContext?.packageName ?: return false
        return try {
            svc.grantAppPermissions(pkg)
        } catch (e: Exception) {
            Log.w(TAG, "grantPermissionsNow failed: ${e.message}")
            false
        }
    }

    fun setClipboardText(text: String): Boolean {
        val svc = service ?: return false
        return try {
            svc.setClipboardText(text)
        } catch (_: Exception) {
            false
        }
    }

    fun getClipboardText(): String? {
        val svc = service ?: return null
        return try {
            svc.clipboardText
        } catch (_: Exception) {
            null
        }
    }

    fun injectMouse(kind: Int, mask: Int, x: Int, y: Int): Boolean {
        val svc = service ?: return false
        return try {
            svc.injectMouse(kind, mask, x, y)
        } catch (e: Exception) {
            Log.w(TAG, "injectMouse failed: ${e.message}")
            false
        }
    }

    fun injectRustKeyEvent(data: ByteArray): Boolean {
        val svc = service ?: return false
        return try {
            val keyEvent = KeyEvent.parseFrom(data)
            val mode = keyEvent.mode
            var textToCommit: String? = null
            if (keyEvent.hasSeq()) {
                textToCommit = keyEvent.seq
            } else if (mode == KeyboardMode.Legacy && keyEvent.hasChr() && (keyEvent.down || keyEvent.press)) {
                textToCommit = String(Character.toChars(keyEvent.chr))
            }
            if (textToCommit != null) {
                return svc.injectText(textToCommit)
            }
            val ke = KeyEventConverter.toAndroidKeyEvent(keyEvent) ?: return false
            val ok = svc.injectKeyEvent(ke.action, ke.keyCode, ke.metaState)
            if (keyEvent.press) {
                svc.injectKeyEvent(AndroidKeyEvent.ACTION_UP, ke.keyCode, ke.metaState)
            }
            ok
        } catch (e: Exception) {
            Log.w(TAG, "injectRustKeyEvent failed: ${e.message}")
            false
        }
    }

    fun setScreenPower(on: Boolean): Boolean {
        val svc = service ?: return false
        return try {
            svc.setScreenPower(on)
        } catch (e: Exception) {
            Log.w(TAG, "setScreenPower failed: ${e.message}")
            false
        }
    }

    private fun onServiceLost() {
        bindingInProgress = false
        service = null
        shizukuDavPort = 0
        serviceUid = -1
        if (fallbackDavPort > 0) {
            FFI.setLocalDavPort(fallbackDavPort)
        }
        notifyInputReady(InputService.isOpen)
        notifyStatusChanged()
    }

    private fun notifyInputReady(ready: Boolean) {
        FFI.setInputServiceOpen(ready)
        mainHandler.post {
            MainActivity.flutterMethodChannel?.invokeMethod(
                "on_state_changed",
                mapOf("name" to "input", "value" to ready.toString())
            )
        }
    }

    private fun notifyStatusChanged() {
        val status = getStatus()
        mainHandler.post {
            MainActivity.flutterMethodChannel?.invokeMethod("on_shizuku_status", status)
        }
    }

    private fun isShizukuAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    private fun hasPermission(): Boolean {
        return try {
            if (Shizuku.isPreV11()) false
            else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    private fun isShizukuInstalled(): Boolean {
        val ctx = appContext ?: return false
        return try {
            ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Exception) {
            false
        }
    }
}
