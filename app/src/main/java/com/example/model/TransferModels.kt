package com.example.model

import android.net.Uri
import android.os.Build

enum class FileCategory {
    PHOTO,
    VIDEO,
    AUDIO,
    DOCUMENT,
    APK,
    OTHER
}

data class SelectedFileItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val category: FileCategory
)

enum class DeviceConnectionStatus {
    CONNECTED_READY,
    CONNECTED_P2P,
    INVITED,
    AVAILABLE,
    UNAVAILABLE
}

data class DiscoveredDevice(
    val id: String,
    val name: String,
    val deviceAddress: String = "",
    val ipAddress: String? = null,
    val tcpPort: Int = 8988,
    val status: DeviceConnectionStatus = DeviceConnectionStatus.AVAILABLE,
    val isGroupOwner: Boolean = false,
    val supportsDirectBeam: Boolean = false,
    val androidVersionLabel: String? = null,
    val subtitle: String = ""
) {
    val canSendImmediately: Boolean
        get() = !ipAddress.isNullOrBlank()
}

enum class TransferDirection {
    SENDING,
    RECEIVING
}

data class TransferProgress(
    val isActive: Boolean = false,
    val direction: TransferDirection = TransferDirection.SENDING,
    val peerName: String = "",
    val currentFileName: String = "",
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val elapsedMillis: Long = 0L,
    val isCompleted: Boolean = false,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) {
            (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else 0f
}

data class ReceivedFileItem(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val uri: Uri,
    val receivedAtMillis: Long,
    val senderName: String
)

data class WifiDirectState(
    val isWifiP2pEnabled: Boolean = false,
    val isP2pSupported: Boolean = true,
    val isDiscovering: Boolean = false,
    val isGroupFormed: Boolean = false,
    val isGroupOwner: Boolean = false,
    val groupOwnerIp: String? = null,
    val localP2pIp: String? = null,
    val localDeviceName: String = Build.MODEL ?: "Android Device",
    val groupNetworkName: String? = null,
    val groupPassphrase: String? = null,
    val hasRequiredPermissions: Boolean = false,
    val statusMessage: String = "Ready to scan"
)

fun formatByteSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes < kb -> "$bytes B"
        bytes < mb -> String.format("%.1f KB", bytes / kb)
        bytes < gb -> String.format("%.2f MB", bytes / mb)
        else -> String.format("%.2f GB", bytes / gb)
    }
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 MB/s"
    val mbPerSec = bytesPerSec / (1024.0 * 1024.0)
    return if (mbPerSec >= 1.0) {
        String.format("%.1f MB/s", mbPerSec)
    } else {
        String.format("%.0f KB/s", bytesPerSec / 1024.0)
    }
}

fun categorizeMimeAndName(mimeType: String, fileName: String): FileCategory {
    val lowerMime = mimeType.lowercase()
    val lowerName = fileName.lowercase()
    return when {
        lowerMime.startsWith("image/") -> FileCategory.PHOTO
        lowerMime.startsWith("video/") -> FileCategory.VIDEO
        lowerMime.startsWith("audio/") -> FileCategory.AUDIO
        lowerName.endsWith(".apk") || lowerMime == "application/vnd.android.package-archive" -> FileCategory.APK
        lowerMime.startsWith("text/") ||
            lowerMime.contains("pdf") ||
            lowerMime.contains("document") ||
            lowerMime.contains("spreadsheet") ||
            lowerMime.contains("presentation") ||
            lowerName.endsWith(".pdf") ||
            lowerName.endsWith(".docx") ||
            lowerName.endsWith(".doc") ||
            lowerName.endsWith(".zip") -> FileCategory.DOCUMENT
        else -> FileCategory.OTHER
    }
}
