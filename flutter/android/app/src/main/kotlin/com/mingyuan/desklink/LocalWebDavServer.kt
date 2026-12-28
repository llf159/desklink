package com.mingyuan.desklink

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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

/**
 * Lightweight loopback-only WebDAV server backed by Android SAF (DocumentStorage.home())
 * with automatic fallback to `<externalFilesDir>/Share` when no SAF folder is selected yet.
 */
internal class LocalWebDavServer(
    private val context: Context,
    private val documentStorage: DocumentStorage,
) {
    companion object {
        private const val TAG = "LocalWebDavServer"
        private const val BUFFER_SIZE = 256 * 1024
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    val port: Int
        get() = serverSocket?.localPort ?: 0

    fun start(): Int {
        if (serverSocket != null) return port
        val sock = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = sock
        val boundPort = sock.localPort
        Log.i(TAG, "Started loopback WebDAV server on 127.0.0.1:$boundPort")
        thread(isDaemon = true, name = "DeskLink-WebDAV-Accept") {
            while (!sock.isClosed) {
                try {
                    val client = sock.accept()
                    client.tcpNoDelay = true
                    thread(isDaemon = true, name = "DeskLink-WebDAV-Conn") {
                        handleClient(client)
                    }
                } catch (e: IOException) {
                    if (!sock.isClosed) {
                        Log.w(TAG, "Accept error", e)
                    }
                    break
                }
            }
        }
        return boundPort
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private data class DavItem(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val lastModifiedSec: Long,
        val safUri: Uri? = null,
        val file: File? = null,
    )

    private fun fallbackRoot(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "Share")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun normalizeRelPath(rawTarget: String): String {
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
        return segments.joinToString("/")
    }

    private fun safHome(): Pair<String, DocumentTree>? {
        val home = documentStorage.home() ?: return null
        return try {
            home to documentStorage.backend(home)
        } catch (e: Exception) {
            Log.w(TAG, "SAF home unavailable, falling back to local Share dir: ${e.message}")
            null
        }
    }

    private fun safFullPath(home: String, rel: String): String =
        if (rel.isEmpty()) home else "$home/$rel"

    private fun statItem(rel: String): DavItem? {
        val saf = safHome()
        if (saf != null) {
            val (home, tree) = saf
            val json = tree.stat(safFullPath(home, rel)) ?: return null
            return DavItem(
                name = json.optString("name", ""),
                isDir = json.optBoolean("directory", false),
                size = json.optLong("size", 0L).coerceAtLeast(0L),
                lastModifiedSec = json.optLong("modified", 0L),
                safUri = Uri.parse(json.getString("uri")),
            )
        }
        val root = fallbackRoot()
        val f = if (rel.isEmpty()) root else File(root, rel)
        if (!f.exists()) return null
        return DavItem(
            name = if (rel.isEmpty()) "Share" else f.name,
            isDir = f.isDirectory,
            size = if (f.isDirectory) 0L else f.length(),
            lastModifiedSec = f.lastModified() / 1000L,
            file = f,
        )
    }

    private fun listChildren(rel: String): List<DavItem> {
        val saf = safHome()
        if (saf != null) {
            val (home, tree) = saf
            val arr = tree.list(safFullPath(home, rel))
            val out = ArrayList<DavItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                out.add(
                    DavItem(
                        name = obj.optString("name", ""),
                        isDir = obj.optBoolean("directory", false),
                        size = obj.optLong("size", 0L).coerceAtLeast(0L),
                        lastModifiedSec = obj.optLong("modified", 0L),
                        safUri = Uri.parse(obj.getString("uri")),
                    )
                )
            }
            return out
        }
        val root = fallbackRoot()
        val dir = if (rel.isEmpty()) root else File(root, rel)
        val files = dir.listFiles() ?: return emptyList()
        return files.map { f ->
            DavItem(
                name = f.name,
                isDir = f.isDirectory,
                size = if (f.isDirectory) 0L else f.length(),
                lastModifiedSec = f.lastModified() / 1000L,
                file = f,
            )
        }
    }

    private fun openReadStream(item: DavItem): InputStream {
        if (item.safUri != null) {
            return context.contentResolver.openInputStream(item.safUri)
                ?: throw IOException("Cannot open SAF input stream")
        }
        return FileInputStream(item.file!!)
    }

    private fun openWriteStream(rel: String): OutputStream {
        val saf = safHome()
        if (saf != null) {
            val (home, tree) = saf
            val full = safFullPath(home, rel)
            val existing = tree.stat(full)
            val targetUri = if (existing != null) {
                Uri.parse(existing.getString("uri"))
            } else {
                val parentRel = rel.substringBeforeLast('/', "")
                val fileName = rel.substringAfterLast('/')
                val parentUri = tree.uri(safFullPath(home, parentRel))
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val mime = if (ext.isNotEmpty()) {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                } else {
                    null
                } ?: "application/octet-stream"
                DocumentsContract.createDocument(context.contentResolver, parentUri, mime, fileName)
                    ?: throw IOException("Cannot create SAF document: $fileName")
            }
            return context.contentResolver.openOutputStream(targetUri, "wt")
                ?: throw IOException("Cannot open SAF output stream")
        }
        val f = File(fallbackRoot(), rel)
        f.parentFile?.mkdirs()
        return FileOutputStream(f)
    }

    private fun makeDir(rel: String) {
        val saf = safHome()
        if (saf != null) {
            val (home, tree) = saf
            tree.mkdir(safFullPath(home, rel))
            return
        }
        val f = File(fallbackRoot(), rel)
        if (!f.exists() && !f.mkdirs()) {
            throw IOException("Cannot create directory: $rel")
        }
    }

    private fun deleteItem(rel: String) {
        val saf = safHome()
        if (saf != null) {
            val (home, tree) = saf
            tree.delete(safFullPath(home, rel))
            return
        }
        val f = File(fallbackRoot(), rel)
        if (f.exists() && !f.deleteRecursively()) {
            throw IOException("Cannot delete: $rel")
        }
    }

    private fun moveItem(srcRel: String, dstRel: String) {
        val saf = safHome()
        if (saf != null) {
            val (home, tree) = saf
            val srcParent = srcRel.substringBeforeLast('/', "")
            val dstParent = dstRel.substringBeforeLast('/', "")
            val dstName = dstRel.substringAfterLast('/')
            if (srcParent == dstParent) {
                tree.rename(safFullPath(home, srcRel), dstName)
            } else {
                // Cross-directory SAF move: copy stream then delete source (files only).
                val srcItem = statItem(srcRel) ?: throw IOException("Source not found")
                if (srcItem.isDir) throw IOException("Cross-folder SAF dir move not supported")
                openReadStream(srcItem).use { input ->
                    openWriteStream(dstRel).use { output ->
                        input.copyTo(output, BUFFER_SIZE)
                    }
                }
                tree.delete(safFullPath(home, srcRel))
            }
            return
        }
        val src = File(fallbackRoot(), srcRel)
        val dst = File(fallbackRoot(), dstRel)
        dst.parentFile?.mkdirs()
        if (!src.renameTo(dst)) {
            throw IOException("Cannot move $srcRel -> $dstRel")
        }
    }

    private fun handleClient(socket: Socket) {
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
                val rel = normalizeRelPath(rawTarget)
                when (method) {
                    "OPTIONS" -> {
                        writeSimpleResponse(
                            output,
                            200,
                            "OK",
                            extraHeaders = mapOf(
                                "DAV" to "1",
                                "Allow" to "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, MKCOL, MOVE",
                                "MS-Author-Via" to "DAV",
                            ),
                        )
                    }
                    "PROPFIND" -> {
                        drainRequestBody(input, headers)
                        val depth = headers["depth"]?.trim() ?: "1"
                        val target = statItem(rel)
                        if (target == null) {
                            writeSimpleResponse(output, 404, "Not Found")
                            return
                        }
                        val xml = buildPropfindXml(rel, target, depth != "0")
                        writeSimpleResponse(
                            output,
                            207,
                            "Multi-Status",
                            body = xml.toByteArray(Charsets.UTF_8),
                            contentType = "application/xml; charset=utf-8",
                        )
                    }
                    "GET", "HEAD" -> {
                        val item = statItem(rel)
                        if (item == null || item.isDir) {
                            writeSimpleResponse(output, if (item == null) 404 else 405, "Not Found")
                            return
                        }
                        val total = item.size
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
                            openReadStream(item).use { stream ->
                                if (start > 0) skipFully(stream, start)
                                val buf = ByteArray(BUFFER_SIZE)
                                var remaining = len
                                while (remaining > 0) {
                                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                    val n = stream.read(buf, 0, toRead)
                                    if (n <= 0) break
                                    output.write(buf, 0, n)
                                    remaining -= n
                                }
                            }
                        }
                        output.flush()
                    }
                    "PUT" -> {
                        val existed = statItem(rel) != null
                        openWriteStream(rel).use { out ->
                            copyRequestBody(input, headers, out)
                        }
                        if (existed) {
                            writeSimpleResponse(output, 204, "No Content")
                        } else {
                            writeSimpleResponse(output, 201, "Created")
                        }
                    }
                    "MKCOL" -> {
                        drainRequestBody(input, headers)
                        makeDir(rel)
                        writeSimpleResponse(output, 201, "Created")
                    }
                    "DELETE" -> {
                        drainRequestBody(input, headers)
                        deleteItem(rel)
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
                            Uri.parse(destRaw).encodedPath ?: destRaw
                        } catch (_: Exception) {
                            destRaw
                        }
                        val dstRel = normalizeRelPath(destPath)
                        moveItem(rel, dstRel)
                        writeSimpleResponse(output, 201, "Created")
                    }
                    else -> {
                        writeSimpleResponse(output, 405, "Method Not Allowed")
                    }
                }
            } catch (e: SecurityException) {
                writeSimpleResponse(output, 403, "Forbidden")
            } catch (e: Exception) {
                Log.w(TAG, "WebDAV $method $rawTarget failed: ${e.message}")
                writeSimpleResponse(output, 500, "Internal Server Error")
            }
        }
    }

    private fun buildPropfindXml(rel: String, target: DavItem, includeChildren: Boolean): String {
        val sb = StringBuilder(1024)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<D:multistatus xmlns:D=\"DAV:\">\n")
        appendDavResponse(sb, rel, target)
        if (includeChildren && target.isDir) {
            for (child in listChildren(rel)) {
                val childRel = if (rel.isEmpty()) child.name else "$rel/${child.name}"
                appendDavResponse(sb, childRel, child)
            }
        }
        sb.append("</D:multistatus>\n")
        return sb.toString()
    }

    private fun appendDavResponse(sb: StringBuilder, rel: String, item: DavItem) {
        val href = buildHref(rel, item.isDir)
        val modDate = formatHttpDate(item.lastModifiedSec * 1000L)
        sb.append("<D:response><D:href>").append(href).append("</D:href><D:propstat><D:prop>")
        if (item.isDir) {
            sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
        } else {
            sb.append("<D:resourcetype/>")
            sb.append("<D:getcontentlength>").append(item.size).append("</D:getcontentlength>")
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
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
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
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
        val buf = ByteArray(BUFFER_SIZE)
        if (transferEncoding != null && transferEncoding.contains("chunked")) {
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
                readAsciiLine(input) // trailing CRLF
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
