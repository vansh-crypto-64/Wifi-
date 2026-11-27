package com.example.network

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.model.ReceivedFileItem
import com.example.model.SelectedFileItem
import com.example.model.TransferDirection
import com.example.model.TransferProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class FastFileTransferEngine(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        const val TRANSFER_PORT = 8988
        private const val PROTOCOL_MAGIC = "DBEM"
        private const val PROTOCOL_VERSION: Short = 1
        private const val BUFFER_SIZE = 256 * 1024 // 256 KB high-throughput buffer
        private const val SOCKET_BUFFER_SIZE = 512 * 1024
        private const val ACK_BYTE = 0x06
    }

    private val _progress = MutableStateFlow(TransferProgress())
    val progress: StateFlow<TransferProgress> = _progress.asStateFlow()

    private val _receivedFiles = MutableStateFlow<List<ReceivedFileItem>>(emptyList())
    val receivedFiles: StateFlow<List<ReceivedFileItem>> = _receivedFiles.asStateFlow()

    private val _isReceiverListening = MutableStateFlow(false)
    val isReceiverListening: StateFlow<Boolean> = _isReceiverListening.asStateFlow()

    private var serverJob: Job? = null
    private var serverSocket: ServerSocket? = null
    private var activeSendJob: Job? = null
    private var activeSendSocket: Socket? = null

    init {
        loadExistingReceivedFiles()
    }

    fun startReceiverServer() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = SOCKET_BUFFER_SIZE
                    bind(InetSocketAddress(TRANSFER_PORT))
                }
                serverSocket = ss
                _isReceiverListening.value = true

                while (isActive) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) {
                        handleIncomingConnection(client)
                    }
                }
            } catch (_: Exception) {
                _isReceiverListening.value = false
            }
        }
    }

    fun stopReceiverServer() {
        serverJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        _isReceiverListening.value = false
    }

    fun sendFiles(
        targetIp: String,
        targetPort: Int = TRANSFER_PORT,
        peerName: String,
        localDeviceName: String,
        files: List<SelectedFileItem>
    ) {
        if (files.isEmpty()) return
        activeSendJob?.cancel()
        activeSendJob = scope.launch(Dispatchers.IO) {
            val totalBatchBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val startTime = System.currentTimeMillis()
            var lastUiUpdate = startTime
            var totalSent = 0L

            _progress.value = TransferProgress(
                isActive = true,
                direction = TransferDirection.SENDING,
                peerName = peerName,
                currentFileName = files.first().name,
                currentFileIndex = 1,
                totalFiles = files.size,
                bytesTransferred = 0L,
                totalBytes = totalBatchBytes,
                speedBytesPerSec = 0L
            )

            var socket: Socket? = null
            try {
                socket = Socket().apply {
                    tcpNoDelay = true
                    sendBufferSize = SOCKET_BUFFER_SIZE
                    receiveBufferSize = SOCKET_BUFFER_SIZE
                    connect(InetSocketAddress(targetIp, targetPort), 8000)
                }
                activeSendSocket = socket

                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE))
                val inputAck = DataInputStream(socket.getInputStream())

                // Protocol header
                out.writeBytes(PROTOCOL_MAGIC)
                out.writeShort(PROTOCOL_VERSION.toInt())
                val senderBytes = localDeviceName.toByteArray(Charsets.UTF_8)
                out.writeInt(senderBytes.size)
                out.write(senderBytes)
                out.writeInt(files.size)
                out.writeLong(totalBatchBytes)

                val buffer = ByteArray(BUFFER_SIZE)

                files.forEachIndexed { idx, file ->
                    if (!isActive) throw CancellationException("Transfer cancelled")

                    val actualSize = resolveExactFileSize(file)
                    val nameBytes = file.name.toByteArray(Charsets.UTF_8)
                    val mimeBytes = file.mimeType.toByteArray(Charsets.UTF_8)

                    out.writeInt(nameBytes.size)
                    out.write(nameBytes)
                    out.writeInt(mimeBytes.size)
                    out.write(mimeBytes)
                    out.writeLong(actualSize)

                    _progress.update {
                        it.copy(
                            currentFileName = file.name,
                            currentFileIndex = idx + 1
                        )
                    }

                    val stream = context.contentResolver.openInputStream(file.uri)
                        ?: throw IllegalStateException("Cannot open ${file.name}")

                    stream.use { fileIn ->
                        var remaining = actualSize
                        while (remaining > 0L && isActive) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = fileIn.read(buffer, 0, toRead)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                            remaining -= read
                            totalSent += read

                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate >= 120L) {
                                val elapsedSec = ((now - startTime).coerceAtLeast(1L)) / 1000.0
                                val speed = (totalSent / elapsedSec).toLong()
                                _progress.update {
                                    it.copy(
                                        bytesTransferred = totalSent,
                                        speedBytesPerSec = speed,
                                        elapsedMillis = now - startTime
                                    )
                                }
                                lastUiUpdate = now
                            }
                        }
                    }
                    out.flush()
                }

                // Wait for receiver final ACK
                val ack = inputAck.read()
                if (ack != ACK_BYTE) {
                    throw IllegalStateException("Receiver disconnected before finishing")
                }

                val totalElapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
                val avgSpeed = (totalSent / (totalElapsed / 1000.0)).toLong()
                _progress.update {
                    it.copy(
                        isActive = false,
                        isCompleted = true,
                        bytesTransferred = totalBatchBytes.coerceAtLeast(totalSent),
                        totalBytes = totalBatchBytes.coerceAtLeast(totalSent),
                        speedBytesPerSec = avgSpeed,
                        elapsedMillis = totalElapsed
                    )
                }
            } catch (ce: CancellationException) {
                _progress.update {
                    it.copy(isActive = false, errorMessage = "Transfer cancelled")
                }
            } catch (e: Exception) {
                _progress.update {
                    it.copy(
                        isActive = false,
                        errorMessage = e.localizedMessage ?: "Failed to connect to $peerName ($targetIp)"
                    )
                }
            } finally {
                runCatching { socket?.close() }
                activeSendSocket = null
            }
        }
    }

    fun cancelActiveTransfer() {
        activeSendJob?.cancel()
        runCatching { activeSendSocket?.close() }
        activeSendSocket = null
        _progress.update { TransferProgress() }
    }

    fun dismissProgress() {
        _progress.value = TransferProgress()
    }

    private suspend fun handleIncomingConnection(socket: Socket) {
        withContext(Dispatchers.IO) {
            val startTime = System.currentTimeMillis()
            var lastUiUpdate = startTime
            var totalReceived = 0L

            try {
                socket.tcpNoDelay = true
                socket.receiveBufferSize = SOCKET_BUFFER_SIZE

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), BUFFER_SIZE))
                val outAck = socket.getOutputStream()

                val magicBytes = ByteArray(4)
                input.readFully(magicBytes)
                if (String(magicBytes, Charsets.US_ASCII) != PROTOCOL_MAGIC) {
                    return@withContext
                }
                val version = input.readShort()
                if (version != PROTOCOL_VERSION) return@withContext

                val senderLen = input.readInt().coerceIn(0, 1024)
                val senderBytes = ByteArray(senderLen)
                input.readFully(senderBytes)
                val senderName = String(senderBytes, Charsets.UTF_8).ifBlank { "Android Device" }

                val fileCount = input.readInt().coerceAtLeast(0)
                val totalBatchBytes = input.readLong().coerceAtLeast(0L)

                _progress.value = TransferProgress(
                    isActive = true,
                    direction = TransferDirection.RECEIVING,
                    peerName = senderName,
                    currentFileName = "Receiving...",
                    currentFileIndex = 1,
                    totalFiles = fileCount,
                    bytesTransferred = 0L,
                    totalBytes = totalBatchBytes
                )

                val buffer = ByteArray(BUFFER_SIZE)
                val newlyReceived = mutableListOf<ReceivedFileItem>()

                for (i in 0 until fileCount) {
                    val nameLen = input.readInt().coerceIn(1, 2048)
                    val nameBytes = ByteArray(nameLen)
                    input.readFully(nameBytes)
                    val fileName = sanitizeFileName(String(nameBytes, Charsets.UTF_8))

                    val mimeLen = input.readInt().coerceIn(0, 512)
                    val mimeBytes = ByteArray(mimeLen)
                    input.readFully(mimeBytes)
                    val mimeType = String(mimeBytes, Charsets.UTF_8).ifBlank { "application/octet-stream" }

                    val fileSize = input.readLong().coerceAtLeast(0L)

                    _progress.update {
                        it.copy(
                            currentFileName = fileName,
                            currentFileIndex = i + 1
                        )
                    }

                    val target = createDestinationOutput(fileName, mimeType)
                    try {
                        BufferedOutputStream(target.outputStream, BUFFER_SIZE).use { fileOut ->
                            var remaining = fileSize
                            while (remaining > 0L) {
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val read = input.read(buffer, 0, toRead)
                                if (read == -1) throw EOFException("Unexpected stream end")
                                fileOut.write(buffer, 0, read)
                                remaining -= read
                                totalReceived += read

                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdate >= 120L) {
                                    val elapsedSec = ((now - startTime).coerceAtLeast(1L)) / 1000.0
                                    val speed = (totalReceived / elapsedSec).toLong()
                                    _progress.update {
                                        it.copy(
                                            bytesTransferred = totalReceived,
                                            speedBytesPerSec = speed,
                                            elapsedMillis = now - startTime
                                        )
                                    }
                                    lastUiUpdate = now
                                }
                            }
                            fileOut.flush()
                        }
                        target.finalizeDestination()
                        newlyReceived.add(
                            ReceivedFileItem(
                                id = "${System.currentTimeMillis()}_${i}_$fileName",
                                name = fileName,
                                sizeBytes = fileSize,
                                mimeType = mimeType,
                                uri = target.uri,
                                receivedAtMillis = System.currentTimeMillis(),
                                senderName = senderName
                            )
                        )
                    } catch (e: Exception) {
                        target.abortDestination()
                        throw e
                    }
                }

                outAck.write(ACK_BYTE)
                outAck.flush()

                if (newlyReceived.isNotEmpty()) {
                    _receivedFiles.update { current -> newlyReceived.reversed() + current }
                }

                val totalElapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
                val avgSpeed = (totalReceived / (totalElapsed / 1000.0)).toLong()
                _progress.update {
                    it.copy(
                        isActive = false,
                        isCompleted = true,
                        bytesTransferred = totalBatchBytes.coerceAtLeast(totalReceived),
                        totalBytes = totalBatchBytes.coerceAtLeast(totalReceived),
                        speedBytesPerSec = avgSpeed,
                        elapsedMillis = totalElapsed
                    )
                }
            } catch (e: Exception) {
                _progress.update {
                    it.copy(
                        isActive = false,
                        errorMessage = e.localizedMessage ?: "Incoming transfer interrupted"
                    )
                }
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private data class DestinationTarget(
        val uri: Uri,
        val outputStream: OutputStream,
        val finalizeDestination: () -> Unit,
        val abortDestination: () -> Unit
    )

    private fun createDestinationOutput(fileName: String, mimeType: String): DestinationTarget {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DirectBeam")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create Download entry")
            val stream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Failed to open Download stream")

            return DestinationTarget(
                uri = uri,
                outputStream = stream,
                finalizeDestination = {
                    val done = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, done, null, null)
                },
                abortDestination = {
                    runCatching { resolver.delete(uri, null, null) }
                }
            )
        } else {
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val targetDir = File(baseDir, "DirectBeam").apply { mkdirs() }
            val outFile = uniqueFile(targetDir, fileName)
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            return DestinationTarget(
                uri = uri,
                outputStream = FileOutputStream(outFile),
                finalizeDestination = {},
                abortDestination = { runCatching { outFile.delete() } }
            )
        }
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIndex = fileName.lastIndexOf('.')
        val base = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val ext = if (dotIndex > 0) fileName.substring(dotIndex) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun resolveExactFileSize(file: SelectedFileItem): Long {
        if (file.sizeBytes > 0L) return file.sizeBytes
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(file.uri, "r")?.use { afd ->
                afd.length.takeIf { it > 0L }
            }
        }.getOrNull() ?: 0L
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        return cleaned.ifBlank { "received_file_${System.currentTimeMillis()}" }
    }

    fun loadExistingReceivedFiles() {
        scope.launch(Dispatchers.IO) {
            val loaded = mutableListOf<ReceivedFileItem>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.MIME_TYPE,
                    MediaStore.Downloads.DATE_MODIFIED,
                    MediaStore.Downloads.RELATIVE_PATH
                )
                val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf("%DirectBeam%")
                val sortOrder = "${MediaStore.Downloads.DATE_MODIFIED} DESC"

                runCatching {
                    context.contentResolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        projection,
                        selection,
                        selectionArgs,
                        sortOrder
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                        val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
                        val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)

                        while (cursor.moveToNext()) {
                            val id = cursor.getLong(idCol)
                            val name = cursor.getString(nameCol) ?: "File"
                            val size = cursor.getLong(sizeCol)
                            val mime = cursor.getString(mimeCol) ?: "*/*"
                            val dateMs = cursor.getLong(dateCol) * 1000L
                            val uri = Uri.withAppendedPath(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                id.toString()
                            )
                            loaded.add(
                                ReceivedFileItem(
                                    id = id.toString(),
                                    name = name,
                                    sizeBytes = size,
                                    mimeType = mime,
                                    uri = uri,
                                    receivedAtMillis = dateMs,
                                    senderName = "Wi-Fi Direct"
                                )
                            )
                        }
                    }
                }
            } else {
                val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                val targetDir = File(baseDir, "DirectBeam")
                if (targetDir.exists()) {
                    targetDir.listFiles()
                        ?.sortedByDescending { it.lastModified() }
                        ?.forEach { f ->
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                f
                            )
                            loaded.add(
                                ReceivedFileItem(
                                    id = f.absolutePath,
                                    name = f.name,
                                    sizeBytes = f.length(),
                                    mimeType = "*/*",
                                    uri = uri,
                                    receivedAtMillis = f.lastModified(),
                                    senderName = "Wi-Fi Direct"
                                )
                            )
                        }
                }
            }
            _receivedFiles.value = loaded
        }
    }
}
