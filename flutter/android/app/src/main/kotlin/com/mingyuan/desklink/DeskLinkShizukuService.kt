package com.mingyuan.desklink

import android.content.ClipData
import android.content.ClipDescription
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.annotation.Keep
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Shizuku UserService running with shell (uid=2000) privileges.
 * Provides:
 * 1. Direct POSIX File WebDAV server over /storage/emulated/0 (no SAF overhead)
 * 2. Background system clipboard read/write & monitor via IClipboard
 * 3. Hardware-level InputEvent injection via InputManager / InputManagerGlobal (no AccessibilityService)
 * 4. One-shot AppOps / deviceidle grants (PROJECT_MEDIA, RUN_ANY_IN_BACKGROUND, deviceidle whitelist)
 * 5. Screen wake / sleep control
 */
@Keep
class DeskLinkShizukuService @Keep constructor() : IDeskLinkShizukuService.Stub() {
    companion object {
        private const val TAG = "DeskLinkShizukuSvc"
        private const val BUFFER_SIZE = 256 * 1024
        private const val SHELL_PKG = "com.android.shell"
        private const val CLIP_POLL_MS = 800L
    }

    @Volatile
    private var davSocket: ServerSocket? = null

    @Volatile
    private var davRoot: File = File("/storage/emulated/0")

    @Volatile
    private var clipboardCallback: IClipboardCallback? = null

    @Volatile
    private var clipMonitorRunning = false

    @Volatile
    private var lastClipText: String? = null

    private var leftDownTime = 0L
    private var leftPressed = false
    private var lastX = 0f
    private var lastY = 0f

    private val inputManagerObj: Any? by lazy { resolveInputManager() }
    private val injectMethod: Method? by lazy {
        inputManagerObj?.javaClass?.methods?.firstOrNull {
            it.name == "injectInputEvent" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == InputEvent::class.java &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType
        }
    }

    private val iClipboardObj: Any? by lazy { resolveIClipboard() }

    override fun destroy() {
        stopWebDav()
        clipMonitorRunning = false
        clipboardCallback = null
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun grantAppPermissions(packageName: String): Boolean {
        if (packageName.isBlank() || !packageName.matches(Regex("[a-zA-Z0-9._]+"))) {
            return false
        }
        var ok = true
        val commands = listOf(
            arrayOf("cmd", "appops", "set", packageName, "PROJECT_MEDIA", "allow"),
            arrayOf("cmd", "appops", "set", packageName, "RUN_ANY_IN_BACKGROUND", "allow"),
            arrayOf("cmd", "appops", "set", packageName, "RUN_IN_BACKGROUND", "allow"),
            arrayOf("cmd", "deviceidle", "whitelist", "+$packageName"),
        )
        for (cmd in commands) {
            try {
                val p = Runtime.getRuntime().exec(cmd)
                val code = p.waitFor()
                if (code != 0) {
                    Log.w(TAG, "Command ${cmd.joinToString(" ")} exited $code")
                    ok = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "Command ${cmd.joinToString(" ")} failed: ${e.message}")
                ok = false
            }
        }
        return ok
    }

    // ==================== Clipboard (IClipboard reflection) ====================

    private fun resolveIClipboard(): Any? {
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val getService = sm.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "clipboard") as? IBinder ?: return null
            val stub = Class.forName("android.content.IClipboard\$Stub")
            val asInterface = stub.getMethod("asInterface", IBinder::class.java)
            asInterface.invoke(null, binder)
        } catch (e: Exception) {
            Log.w(TAG, "resolveIClipboard failed: ${e.message}")
            null
        }
    }

    private fun buildReflectArgs(paramTypes: Array<Class<*>>, clip: ClipData?): Array<Any?>? {
        var firstString = true
        val args = arrayOfNulls<Any?>(paramTypes.size)
        for (i in paramTypes.indices) {
            val t = paramTypes[i]
            args[i] = when {
                t == ClipData::class.java -> {
                    if (clip == null) return null
                    clip
                }
                t == String::class.java -> {
                    if (firstString) {
                        firstString = false
                        SHELL_PKG
                    } else {
                        null // attributionTag
                    }
                }
                t == Int::class.javaPrimitiveType || t == Int::class.javaObjectType -> 0
                t == Boolean::class.javaPrimitiveType || t == Boolean::class.javaObjectType -> false
                else -> return null
            }
        }
        return args
    }

    override fun getClipboardText(): String? {
        val svc = iClipboardObj ?: return null
        val methods = svc.javaClass.methods.filter { it.name == "getPrimaryClip" }
        for (m in methods) {
            val args = buildReflectArgs(m.parameterTypes, null) ?: continue
            try {
                val clip = m.invoke(svc, *args) as? ClipData ?: return null
                if (clip.itemCount > 0) {
                    val txt = clip.getItemAt(0)?.text?.toString()
                    if (txt != null) return txt
                }
                return null
            } catch (_: Exception) {
            }
        }
        return null
    }

    override fun setClipboardText(text: String?): Boolean {
        if (text == null) return false
        val svc = iClipboardObj ?: return false
        val clip = ClipData(
            ClipDescription("desklink", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(text)
        )
        val methods = svc.javaClass.methods.filter { it.name == "setPrimaryClip" }
        for (m in methods) {
            val args = buildReflectArgs(m.parameterTypes, clip) ?: continue
            try {
                m.invoke(svc, *args)
                lastClipText = text
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    override fun setClipboardCallback(cb: IClipboardCallback?) {
        clipboardCallback = cb
        if (cb == null) {
            clipMonitorRunning = false
            return
        }
        if (clipMonitorRunning) return
        clipMonitorRunning = true
        lastClipText = getClipboardText()
        thread(isDaemon = true, name = "DeskLink-Shizuku-Clip") {
            while (clipMonitorRunning) {
                try {
                    Thread.sleep(CLIP_POLL_MS)
                    val activeCb = clipboardCallback ?: break
                    val current = getClipboardText()
                    if (!current.isNullOrEmpty() && current != lastClipText) {
                        lastClipText = current
                        try {
                            activeCb.onClipboardChanged(current)
                        } catch (_: Exception) {
                            // Client died
                            clipMonitorRunning = false
                            clipboardCallback = null
                            break
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                }
            }
        }
    }

    // ==================== Input Injection (InputManager reflection) ====================

    private fun resolveInputManager(): Any? {
        val candidates = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager",
        )
        for (clsName in candidates) {
            try {
                val cls = Class.forName(clsName)
                val getInst = cls.getMethod("getInstance")
                val inst = getInst.invoke(null)
                if (inst != null) return inst
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun injectEvent(event: InputEvent): Boolean {
        val mgr = inputManagerObj ?: return false
        val method = injectMethod ?: return false
        return try {
            method.invoke(mgr, event, 0) as? Boolean ?: true
        } catch (e: Exception) {
            Log.w(TAG, "injectInputEvent failed: ${e.message}")
            false
        }
    }

    override fun injectKeyEvent(action: Int, keyCode: Int, metaState: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val ev = KeyEvent(
            now,
            now,
            action,
            keyCode,
            0,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        return injectEvent(ev)
    }

    override fun injectText(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = kcm.getEvents(text.toCharArray())
        if (events != null && events.isNotEmpty()) {
            var ok = true
            for (ev in events) {
                if (!injectEvent(ev)) ok = false
            }
            return ok
        }
        // Non-ASCII (e.g. CJK): set clipboard via IClipboard and inject Ctrl+V
        if (setClipboardText(text)) {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
            val up = KeyEvent(
                now, now + 10, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, 0,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
            )
            return injectEvent(down) && injectEvent(up)
        }
        return false
    }

    override fun injectMouse(kind: Int, mask: Int, x: Int, y: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        if (mask == RIGHT_UP || mask == BACK_UP) {
            return injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0) &&
                injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
        }
        if (mask == WHEEL_BUTTON_UP) {
            return injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, 0) &&
                injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME, 0)
        }
        if (mask == MOUSE_TYPE_WHEEL || mask == WHEEL_UP || mask == WHEEL_DOWN) {
            val vScroll = when (mask) {
                WHEEL_UP -> 1.0f
                WHEEL_DOWN -> -1.0f
                else -> if (y > 0) 1.0f else -1.0f
            }
            return injectMotion(
                downTime = now,
                eventTime = now,
                action = MotionEvent.ACTION_SCROLL,
                x = lastX,
                y = lastY,
                vScroll = vScroll,
                source = InputDevice.SOURCE_MOUSE,
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            )
        }

        val fx = x.toFloat()
        val fy = y.toFloat()
        lastX = fx
        lastY = fy

        val source = if (kind == 0) InputDevice.SOURCE_TOUCHSCREEN else InputDevice.SOURCE_MOUSE
        val toolType = if (kind == 0) MotionEvent.TOOL_TYPE_FINGER else MotionEvent.TOOL_TYPE_MOUSE

        return when (mask) {
            LEFT_DOWN -> {
                leftDownTime = now
                leftPressed = true
                injectMotion(leftDownTime, now, MotionEvent.ACTION_DOWN, fx, fy, 0f, source, toolType)
            }
            LEFT_MOVE -> {
                if (leftPressed) {
                    injectMotion(leftDownTime, now, MotionEvent.ACTION_MOVE, fx, fy, 0f, source, toolType)
                } else {
                    injectMotion(now, now, MotionEvent.ACTION_HOVER_MOVE, fx, fy, 0f, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE)
                }
            }
            LEFT_UP -> {
                val dt = if (leftPressed) leftDownTime else now
                leftPressed = false
                injectMotion(dt, now, MotionEvent.ACTION_UP, fx, fy, 0f, source, toolType)
            }
            0 -> {
                injectMotion(now, now, MotionEvent.ACTION_HOVER_MOVE, fx, fy, 0f, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE)
            }
            else -> false
        }
    }

    private fun injectMotion(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        vScroll: Float,
        source: Int,
        toolType: Int,
    ): Boolean {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            this.toolType = toolType
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) 1.0f else 0.0f
            size = 1.0f
            if (action == MotionEvent.ACTION_SCROLL) {
                setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            }
        })
        val buttonState = if (action == MotionEvent.ACTION_DOWN || (action == MotionEvent.ACTION_MOVE && leftPressed)) {
            if (source == InputDevice.SOURCE_MOUSE) MotionEvent.BUTTON_PRIMARY else 0
        } else {
            0
        }
        val ev = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            props,
            coords,
            0,
            buttonState,
            1.0f,
            1.0f,
            0,
            0,
            source,
            0
        )
        return try {
            injectEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    override fun setScreenPower(on: Boolean): Boolean {
        val key = if (on) KeyEvent.KEYCODE_WAKEUP else KeyEvent.KEYCODE_SLEEP
        return injectKeyEvent(KeyEvent.ACTION_DOWN, key, 0) &&
            injectKeyEvent(KeyEvent.ACTION_UP, key, 0)
    }

    private fun isLoopbackPortOpen(port: Int): Boolean {
        if (port !in 1..65535) return false
        return try {
            Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", port), 120)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readPropInt(prop: String): Int {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("getprop", prop))
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor()
            out.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun findAdbPortFromProcNet(): Int {
        val myDavPort = davSocket?.localPort ?: -1
        val myUid = Process.myUid().toString()
        val files = listOf("/proc/net/tcp6", "/proc/net/tcp")
        for (path in files) {
            try {
                val lines = File(path).readLines()
                for (i in 1 until lines.size) {
                    val cols = lines[i].trim().split(Regex("\\s+"))
                    if (cols.size < 8) continue
                    val state = cols[3]
                    val uid = cols[7]
                    if (state != "0A" || uid != myUid) continue
                    val localAddr = cols[1]
                    val portHex = localAddr.substringAfter(':', "")
                    val port = portHex.toIntOrNull(16) ?: continue
                    if (port in 5555..65535 && port != myDavPort && port != 5037) {
                        if (isLoopbackPortOpen(port)) {
                            Log.i(TAG, "findAdbPortFromProcNet matched uid=$uid port=$port in $path")
                            return port
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "read $path failed: ${e.message}")
            }
        }
        return 0
    }

    private fun findAdbPortFromDumpsys(): Int {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("dumpsys", "adb"))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val regex = Regex("(?:tls_port|wifi_port|port)[=:\\s]+(\\d{4,5})")
            for (m in regex.findAll(out)) {
                val port = m.groupValues[1].toIntOrNull() ?: continue
                if (port in 5555..65535 && port != 5037 && isLoopbackPortOpen(port)) {
                    Log.i(TAG, "findAdbPortFromDumpsys matched port=$port")
                    return port
                }
            }
            0
        } catch (_: Exception) {
            0
        }
    }

    override fun findAdbPort(): Int {
        val tcpProp = readPropInt("service.adb.tcp.port")
        if (tcpProp > 0 && isLoopbackPortOpen(tcpProp)) return tcpProp
        if (isLoopbackPortOpen(5555)) return 5555
        val tlsProp = readPropInt("service.adb.tls.port")
        if (tlsProp > 0 && isLoopbackPortOpen(tlsProp)) return tlsProp

        val fromDumpsys = findAdbPortFromDumpsys()
        if (fromDumpsys > 0) return fromDumpsys

        val fromProc = findAdbPortFromProcNet()
        if (fromProc > 0) return fromProc

        return 0
    }

    // ==================== Direct POSIX File WebDAV Server ====================

    override fun startWebDav(rootPath: String?): Int {
        val targetRoot = File(if (rootPath.isNullOrBlank()) "/storage/emulated/0" else rootPath)
        davRoot = if (targetRoot.exists() && targetRoot.isDirectory) targetRoot else File("/storage/emulated/0")
        davSocket?.let { existing ->
            if (!existing.isClosed) return existing.localPort
        }
        val sock = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        davSocket = sock
        val boundPort = sock.localPort
        Log.i(TAG, "Started Shizuku POSIX WebDAV on 127.0.0.1:$boundPort root=${davRoot.absolutePath}")
        thread(isDaemon = true, name = "DeskLink-Shizuku-WebDAV") {
            while (!sock.isClosed) {
                try {
                    val client = sock.accept()
                    client.tcpNoDelay = true
                    thread(isDaemon = true, name = "DeskLink-Shizuku-WebDAV-Conn") {
                        handleDavClient(client)
                    }
                } catch (_: IOException) {
                    break
                }
            }
        }
        return boundPort
    }

    override fun stopWebDav() {
        try {
            davSocket?.close()
        } catch (_: Exception) {
        }
        davSocket = null
    }

    private fun resolveSafeFile(rawTarget: String): Pair<String, File> {
        val pathOnly = rawTarget.substringBefore('?')
        val decoded = try {
            URLDecoder.decode(pathOnly.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            pathOnly
        }
        val segments = decoded.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." || it.contains('\\') || it.contains('\u0000') }) {
            throw SecurityException("Invalid path")
        }
        val rel = segments.joinToString("/")
        val rootCanonical = davRoot.canonicalFile
        val target = if (rel.isEmpty()) rootCanonical else File(rootCanonical, rel)
        val targetCanonical = target.canonicalFile
        val rootPrefix = rootCanonical.path.trimEnd('/') + "/"
        if (targetCanonical.path != rootCanonical.path && !targetCanonical.path.startsWith(rootPrefix)) {
            throw SecurityException("Path escape")
        }
        return rel to targetCanonical
    }

    private fun handleDavClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream(), BUFFER_SIZE)
            val output = BufferedOutputStream(sock.getOutputStream(), BUFFER_SIZE)
            val reqLine = readAsciiLine(input) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                        line.substring(idx + 1).trim()
                }
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            }

            try {
                val (rel, file) = resolveSafeFile(rawTarget)
                when (method) {
                    "OPTIONS" -> writeSimpleResponse(
                        output, 200, "OK",
                        extraHeaders = mapOf(
                            "DAV" to "1",
                            "Allow" to "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, MKCOL, MOVE",
                            "MS-Author-Via" to "DAV",
                        ),
                    )
                    "PROPFIND" -> {
                        drainRequestBody(input, headers)
                        if (!file.exists()) {
                            writeSimpleResponse(output, 404, "Not Found")
                            return
                        }
                        val depth = headers["depth"]?.trim() ?: "1"
                        val xml = buildPropfindXml(rel, file, depth != "0")
                        writeSimpleResponse(
                            output, 207, "Multi-Status",
                            body = xml.toByteArray(Charsets.UTF_8),
                            contentType = "application/xml; charset=utf-8",
                        )
                    }
                    "GET", "HEAD" -> {
                        if (!file.exists() || file.isDirectory) {
                            writeSimpleResponse(output, if (!file.exists()) 404 else 405, "Not Found")
                            return
                        }
                        val total = file.length()
                        val rangeHeader = headers["range"]
                        var start = 0L
                        var end = if (total > 0) total - 1 else -1L
                        var isPartial = false
                        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0) {
                            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
                            val dash = spec.indexOf('-')
                            if (dash >= 0) {
                                val s = spec.substring(0, dash).toLongOrNull()
                                val e = spec.substring(dash + 1).toLongOrNull()
                                if (s != null) {
                                    start = s.coerceIn(0, total - 1)
                                    end = (e ?: (total - 1)).coerceIn(start, total - 1)
                                    isPartial = true
                                }
                            }
                        }
                        val len = if (total == 0L) 0L else (end - start + 1)
                        val sb = StringBuilder()
                        if (isPartial) {
                            sb.append("HTTP/1.1 206 Partial Content\r\n")
                            sb.append("Content-Range: bytes $start-$end/$total\r\n")
                        } else {
                            sb.append("HTTP/1.1 200 OK\r\n")
                        }
                        sb.append("Accept-Ranges: bytes\r\n")
                        sb.append("Content-Type: application/octet-stream\r\n")
                        sb.append("Content-Length: $len\r\n")
                        sb.append("Connection: close\r\n\r\n")
                        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
                        if (method == "GET" && len > 0) {
                            FileInputStream(file).use { fis ->
                                if (start > 0) skipFully(fis, start)
                                val buf = ByteArray(BUFFER_SIZE)
                                var remaining = len
                                while (remaining > 0) {
                                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                    val n = fis.read(buf, 0, toRead)
                                    if (n <= 0) break
                                    output.write(buf, 0, n)
                                    remaining -= n
                                }
                            }
                        }
                        output.flush()
                    }
                    "PUT" -> {
                        val existed = file.exists()
                        file.parentFile?.mkdirs()
                        FileOutputStream(file).use { fos ->
                            copyRequestBody(input, headers, fos)
                        }
                        if (existed) {
                            writeSimpleResponse(output, 204, "No Content")
                        } else {
                            writeSimpleResponse(output, 201, "Created")
                        }
                    }
                    "MKCOL" -> {
                        drainRequestBody(input, headers)
                        if (!file.exists() && !file.mkdirs()) {
                            throw IOException("Cannot mkdir ${file.path}")
                        }
                        writeSimpleResponse(output, 201, "Created")
                    }
                    "DELETE" -> {
                        drainRequestBody(input, headers)
                        if (file.exists() && !file.deleteRecursively()) {
                            throw IOException("Cannot delete ${file.path}")
                        }
                        writeSimpleResponse(output, 204, "No Content")
                    }
                    "MOVE" -> {
                        drainRequestBody(input, headers)
                        val destRaw = headers["destination"]
                        if (destRaw.isNullOrEmpty()) {
                            writeSimpleResponse(output, 400, "Bad Request")
                            return
                        }
                        val destPath = try {
                            android.net.Uri.parse(destRaw).encodedPath ?: destRaw
                        } catch (_: Exception) {
                            destRaw
                        }
                        val (_, dstFile) = resolveSafeFile(destPath)
                        dstFile.parentFile?.mkdirs()
                        if (!file.renameTo(dstFile)) {
                            if (file.isFile) {
                                FileInputStream(file).use { fin ->
                                    FileOutputStream(dstFile).use { fout ->
                                        fin.copyTo(fout, BUFFER_SIZE)
                                    }
                                }
                                file.delete()
                            } else {
                                throw IOException("Cannot move ${file.path} -> ${dstFile.path}")
                            }
                        }
                        writeSimpleResponse(output, 201, "Created")
                    }
                    else -> writeSimpleResponse(output, 405, "Method Not Allowed")
                }
            } catch (_: SecurityException) {
                writeSimpleResponse(output, 403, "Forbidden")
            } catch (e: Exception) {
                Log.w(TAG, "Shizuku WebDAV $method $rawTarget failed: ${e.message}")
                writeSimpleResponse(output, 500, "Internal Server Error")
            }
        }
    }

    private fun buildPropfindXml(rel: String, target: File, includeChildren: Boolean): String {
        val sb = StringBuilder(2048)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<D:multistatus xmlns:D=\"DAV:\">\n")
        appendDavResponse(sb, rel, target)
        if (includeChildren && target.isDirectory) {
            val children = target.listFiles()
            if (children != null) {
                for (child in children) {
                    val childRel = if (rel.isEmpty()) child.name else "$rel/${child.name}"
                    appendDavResponse(sb, childRel, child)
                }
            }
        }
        sb.append("</D:multistatus>\n")
        return sb.toString()
    }

    private fun appendDavResponse(sb: StringBuilder, rel: String, f: File) {
        val isDir = f.isDirectory
        val href = buildHref(rel, isDir)
        val modDate = formatHttpDate(f.lastModified())
        sb.append("<D:response><D:href>").append(href).append("</D:href><D:propstat><D:prop>")
        if (isDir) {
            sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
        } else {
            sb.append("<D:resourcetype/>")
            sb.append("<D:getcontentlength>").append(f.length().coerceAtLeast(0L)).append("</D:getcontentlength>")
            sb.append("<D:getcontenttype>application/octet-stream</D:getcontenttype>")
        }
        sb.append("<D:getlastmodified>").append(modDate).append("</D:getlastmodified>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>\n")
    }

    private fun buildHref(rel: String, isDir: Boolean): String {
        if (rel.isEmpty()) return "/"
        val encoded = rel.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return if (isDir) "/$encoded/" else "/$encoded"
    }

    private fun formatHttpDate(millis: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(if (millis > 0) millis else System.currentTimeMillis()))
    }

    private fun writeSimpleResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        body: ByteArray = ByteArray(0),
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        if (contentType != null) {
            sb.append("Content-Type: $contentType\r\n")
        }
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) break
                remaining -= n
            }
        }
    }

    private fun drainRequestBody(input: InputStream, headers: Map<String, String>) {
        val len = headers["content-length"]?.toLongOrNull() ?: 0L
        if (len > 0) skipFully(input, len)
    }

    private fun copyRequestBody(input: InputStream, headers: Map<String, String>, out: OutputStream) {
        val te = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
        val buf = ByteArray(BUFFER_SIZE)
        if (te != null && te.contains("chunked")) {
            while (true) {
                val sizeLine = readAsciiLine(input)?.trim() ?: break
                val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16) ?: break
                if (chunkSize <= 0L) {
                    readAsciiLine(input)
                    break
                }
                var rem = chunkSize
                while (rem > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n <= 0) throw IOException("Unexpected EOF in chunked body")
                    out.write(buf, 0, n)
                    rem -= n
                }
                readAsciiLine(input)
            }
            return
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        var rem = contentLength
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n <= 0) throw IOException("Unexpected EOF in PUT body")
            out.write(buf, 0, n)
            rem -= n
        }
    }
}
