package com.example.network

import android.content.Context
import com.example.model.SelectedFileItem
import com.example.model.formatByteSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

class BrowserShareServer(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        const val HTTP_PORT = 8080
        private const val BUFFER_SIZE = 256 * 1024
    }

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private var currentFiles: List<SelectedFileItem> = emptyList()
    private var serverJob: Job? = null
    private var serverSocket: ServerSocket? = null

    fun updateSharedFiles(files: List<SelectedFileItem>) {
        currentFiles = files
    }

    fun start(files: List<SelectedFileItem>) {
        currentFiles = files
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(HTTP_PORT))
                }
                serverSocket = ss
                _isRunning.value = true

                while (isActive) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) {
                        handleHttpClient(client)
                    }
                }
            } catch (_: Exception) {
                _isRunning.value = false
            }
        }
    }

    fun stop() {
        serverJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        _isRunning.value = false
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            // Drain remaining headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) break
            }

            val parts = requestLine.split(" ")
            val path = if (parts.size >= 2) parts[1] else "/"

            val out = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)

            if (path.startsWith("/download/")) {
                val indexStr = path.removePrefix("/download/").substringBefore("?")
                val index = indexStr.toIntOrNull()
                val files = currentFiles
                if (index != null && index in files.indices) {
                    serveFile(files[index], out)
                    return
                }
            }

            serveIndexPage(out)
        } catch (_: Exception) {
            // Client disconnected
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveIndexPage(out: BufferedOutputStream) {
        val files = currentFiles
        val listHtml = if (files.isEmpty()) {
            "<p style='color:#94a3b8'>No files selected on sender device yet.</p>"
        } else {
            files.mapIndexed { idx, f ->
                val safeName = escapeHtml(f.name)
                val size = formatByteSize(f.sizeBytes)
                """
                <div class='card'>
                  <div class='meta'>
                    <div class='name'>$safeName</div>
                    <div class='size'>$size</div>
                  </div>
                  <a class='btn' href='/download/$idx'>Download</a>
                </div>
                """.trimIndent()
            }.joinToString("\n")
        }

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>DirectBeam Share</title>
              <style>
                body { font-family: sans-serif; background:#08101d; color:#f1f5f9; margin:0; padding:20px; }
                h1 { font-size:22px; margin:0 0 6px 0; color:#38bdf8; }
                p.sub { color:#94a3b8; font-size:14px; margin:0 0 20px 0; }
                .card { background:#101a2c; border:1px solid #2b3b58; border-radius:12px; padding:14px; margin-bottom:12px; display:flex; justify-content:space-between; align-items:center; }
                .meta { overflow:hidden; padding-right:12px; }
                .name { font-weight:bold; font-size:15px; word-break:break-all; }
                .size { color:#94a3b8; font-size:13px; margin-top:4px; }
                .btn { background:#0057ff; color:#ffffff; text-decoration:none; padding:10px 16px; border-radius:8px; font-weight:bold; font-size:14px; white-space:nowrap; }
              </style>
            </head>
            <body>
              <h1>DirectBeam Wi-Fi Share</h1>
              <p class='sub'>Tap Download to save files directly over Wi-Fi Direct.</p>
              $listHtml
            </body>
            </html>
        """.trimIndent()

        val body = html.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)

        out.write(headers)
        out.write(body)
        out.flush()
    }

    private fun serveFile(file: SelectedFileItem, out: BufferedOutputStream) {
        val stream = context.contentResolver.openInputStream(file.uri)
        if (stream == null) {
            val notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(notFound.toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }

        val contentLength = if (file.sizeBytes > 0L) file.sizeBytes else {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(file.uri, "r")?.use { it.length }
            }.getOrNull() ?: -1L
        }

        val safeFileName = file.name.replace("\"", "_")
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${file.mimeType.ifBlank { "application/octet-stream" }}\r\n")
            if (contentLength > 0L) {
                append("Content-Length: $contentLength\r\n")
            }
            append("Content-Disposition: attachment; filename=\"$safeFileName\"\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)

        out.write(headers)
        stream.use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                out.write(buf, 0, read)
            }
        }
        out.flush()
    }

    private fun escapeHtml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
