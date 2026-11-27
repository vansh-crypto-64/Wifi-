package com.example.viewmodel

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.model.DeviceConnectionStatus
import com.example.model.DiscoveredDevice
import com.example.model.ReceivedFileItem
import com.example.model.SelectedFileItem
import com.example.model.TransferProgress
import com.example.model.WifiDirectState
import com.example.model.categorizeMimeAndName
import com.example.network.BrowserShareServer
import com.example.network.FastFileTransferEngine
import com.example.network.PeerDiscoveryEngine
import com.example.network.WifiDirectController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AppTab {
    SEND,
    RECEIVE
}

data class DirectBeamUiState(
    val activeTab: AppTab = AppTab.SEND,
    val selectedFiles: List<SelectedFileItem> = emptyList(),
    val devices: List<DiscoveredDevice> = emptyList(),
    val wifiDirectState: WifiDirectState = WifiDirectState(),
    val transferProgress: TransferProgress = TransferProgress(),
    val receivedFiles: List<ReceivedFileItem> = emptyList(),
    val isReceiverListening: Boolean = false,
    val isBrowserShareRunning: Boolean = false,
    val isDevicePickerOpen: Boolean = false,
    val pendingAutoSendName: String? = null,
    val snackbarMessage: String? = null
) {
    val totalSelectedBytes: Long
        get() = selectedFiles.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    val browserShareUrl: String
        get() {
            val ip = wifiDirectState.localP2pIp
                ?: if (wifiDirectState.isGroupFormed && wifiDirectState.isGroupOwner) "192.168.49.1" else "192.168.49.1"
            return "http://$ip:${BrowserShareServer.HTTP_PORT}"
        }
}

class DirectBeamViewModel(application: Application) : AndroidViewModel(application) {

    private val wifiDirectController = WifiDirectController(application)
    private val peerDiscoveryEngine = PeerDiscoveryEngine(application, viewModelScope)
    private val transferEngine = FastFileTransferEngine(application, viewModelScope)
    private val browserShareServer = BrowserShareServer(application, viewModelScope)

    private val activeTab = MutableStateFlow(AppTab.SEND)
    private val selectedFiles = MutableStateFlow<List<SelectedFileItem>>(emptyList())
    private val isDevicePickerOpen = MutableStateFlow(false)
    private val pendingAutoSendName = MutableStateFlow<String?>(null)
    private val snackbarMessage = MutableStateFlow<String?>(null)

    private val mergedDevices: StateFlow<List<DiscoveredDevice>> = combine(
        peerDiscoveryEngine.livePeers,
        wifiDirectController.p2pPeers,
        wifiDirectController.groupClients,
        wifiDirectController.state,
        peerDiscoveryEngine.arpIps
    ) { livePeers, p2pPeers, groupClients, p2pState, arpIps ->
        buildUnifiedDeviceList(
            livePeers = livePeers,
            p2pPeers = p2pPeers,
            groupClients = groupClients,
            p2pState = p2pState,
            arpIps = arpIps
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val uiState: StateFlow<DirectBeamUiState> = combine(
        combine(activeTab, selectedFiles, mergedDevices, wifiDirectController.state) { tab, files, devs, p2p ->
            Quad(tab, files, devs, p2p)
        },
        combine(
            transferEngine.progress,
            transferEngine.receivedFiles,
            transferEngine.isReceiverListening,
            browserShareServer.isRunning
        ) { prog, recFiles, listening, httpRunning ->
            Quad(prog, recFiles, listening, httpRunning)
        },
        combine(isDevicePickerOpen, pendingAutoSendName, snackbarMessage) { picker, pending, snack ->
            Triple(picker, pending, snack)
        }
    ) { left, mid, right ->
        DirectBeamUiState(
            activeTab = left.first,
            selectedFiles = left.second,
            devices = left.third,
            wifiDirectState = left.fourth,
            transferProgress = mid.first,
            receivedFiles = mid.second,
            isReceiverListening = mid.third,
            isBrowserShareRunning = mid.fourth,
            isDevicePickerOpen = right.first,
            pendingAutoSendName = right.second,
            snackbarMessage = right.third
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, DirectBeamUiState())

    init {
        wifiDirectController.onGroupConnected = { info ->
            peerDiscoveryEngine.probeNow(info.groupOwnerAddress?.hostAddress)
            checkAndTriggerPendingSend()
        }
        wifiDirectController.initialize()
        peerDiscoveryEngine.start(wifiDirectController.state.value.localDeviceName)
        transferEngine.startReceiverServer()

        viewModelScope.launch {
            wifiDirectController.state.collect { p2pState ->
                peerDiscoveryEngine.updateDeviceName(p2pState.localDeviceName)
            }
        }
        viewModelScope.launch {
            mergedDevices.collect {
                checkAndTriggerPendingSend()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        pendingAutoSendName.value = null
        browserShareServer.stop()
        transferEngine.stopReceiverServer()
        peerDiscoveryEngine.stop()
        wifiDirectController.release()
    }

    fun selectTab(tab: AppTab) {
        activeTab.value = tab
        if (tab == AppTab.RECEIVE) {
            transferEngine.startReceiverServer()
            transferEngine.loadExistingReceivedFiles()
            wifiDirectController.refreshConnectionAndGroupInfo()
        }
    }

    fun onPermissionsResult() {
        wifiDirectController.updatePermissionState()
        refreshDevices()
    }

    fun addSelectedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            val newItems = uris.mapNotNull { uri ->
                runCatching {
                    var displayName = "file_${System.currentTimeMillis()}"
                    var size = 0L
                    resolver.query(uri, null, null, null, null)?.use { cursor ->
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (cursor.moveToFirst()) {
                            if (nameIdx != -1) {
                                displayName = cursor.getString(nameIdx) ?: displayName
                            }
                            if (sizeIdx != -1 && !cursor.isNull(sizeIdx)) {
                                size = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                    if (size <= 0L) {
                        resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                            if (afd.length > 0L) size = afd.length
                        }
                    }
                    val mime = resolver.getType(uri) ?: "*/*"
                    SelectedFileItem(
                        uri = uri,
                        name = displayName,
                        sizeBytes = size,
                        mimeType = mime,
                        category = categorizeMimeAndName(mime, displayName)
                    )
                }.getOrNull()
            }

            if (newItems.isNotEmpty()) {
                selectedFiles.update { current ->
                    val existingUris = current.map { it.uri }.toSet()
                    current + newItems.filterNot { it.uri in existingUris }
                }
                browserShareServer.updateSharedFiles(selectedFiles.value)
            }
        }
    }

    fun removeSelectedFile(uri: Uri) {
        selectedFiles.update { list -> list.filterNot { it.uri == uri } }
        browserShareServer.updateSharedFiles(selectedFiles.value)
    }

    fun clearSelectedFiles() {
        selectedFiles.value = emptyList()
        browserShareServer.updateSharedFiles(emptyList())
    }

    fun openDevicePicker() {
        if (selectedFiles.value.isEmpty()) {
            snackbarMessage.value = "Select at least one file to send"
            return
        }
        isDevicePickerOpen.value = true
        refreshDevices()
    }

    fun closeDevicePicker() {
        isDevicePickerOpen.value = false
    }

    fun refreshDevices() {
        wifiDirectController.refreshConnectionAndGroupInfo()
        wifiDirectController.discoverPeers()
        peerDiscoveryEngine.probeNow(wifiDirectController.state.value.groupOwnerIp)
    }

    fun onDeviceClicked(device: DiscoveredDevice) {
        val files = selectedFiles.value
        if (files.isEmpty()) {
            snackbarMessage.value = "Select files first"
            return
        }

        if (device.canSendImmediately && !device.ipAddress.isNullOrBlank()) {
            isDevicePickerOpen.value = false
            pendingAutoSendName.value = null
            transferEngine.sendFiles(
                targetIp = device.ipAddress,
                targetPort = device.tcpPort,
                peerName = device.name,
                localDeviceName = wifiDirectController.state.value.localDeviceName,
                files = files
            )
            return
        }

        if (device.deviceAddress.isNotBlank()) {
            pendingAutoSendName.value = device.name
            wifiDirectController.connectToPeer(device.deviceAddress) { started, message ->
                if (!started) {
                    pendingAutoSendName.value = null
                    snackbarMessage.value = message
                } else {
                    snackbarMessage.value = "Connecting to ${device.name}... Accept on other phone if prompted"
                }
            }
        } else {
            snackbarMessage.value = "Waiting for IP address from ${device.name}"
            peerDiscoveryEngine.probeNow(wifiDirectController.state.value.groupOwnerIp)
        }
    }

    fun sendToManualIp(rawIp: String) {
        val cleanIp = rawIp.trim()
        if (cleanIp.isBlank()) {
            snackbarMessage.value = "Enter a valid IP address"
            return
        }
        val files = selectedFiles.value
        if (files.isEmpty()) return

        isDevicePickerOpen.value = false
        transferEngine.sendFiles(
            targetIp = cleanIp,
            targetPort = PeerDiscoveryEngine.TCP_TRANSFER_PORT,
            peerName = cleanIp,
            localDeviceName = wifiDirectController.state.value.localDeviceName,
            files = files
        )
    }

    fun toggleBrowserShare() {
        if (browserShareServer.isRunning.value) {
            browserShareServer.stop()
        } else {
            browserShareServer.start(selectedFiles.value)
            if (!wifiDirectController.state.value.isGroupFormed) {
                wifiDirectController.createGroup { _, msg ->
                    snackbarMessage.value = msg
                }
            }
        }
    }

    fun createWifiDirectGroup() {
        wifiDirectController.createGroup { _, message ->
            snackbarMessage.value = message
        }
    }

    fun disconnectWifiDirectGroup() {
        wifiDirectController.removeGroup { ok ->
            snackbarMessage.value = if (ok) "Wi-Fi Direct group disconnected" else "Could not disconnect group"
        }
    }

    fun cancelActiveTransfer() {
        transferEngine.cancelActiveTransfer()
        pendingAutoSendName.value = null
    }

    fun dismissTransferProgress() {
        transferEngine.dismissProgress()
    }

    fun consumeSnackbar() {
        snackbarMessage.value = null
    }

    private fun checkAndTriggerPendingSend() {
        val targetName = pendingAutoSendName.value ?: return
        val files = selectedFiles.value
        if (files.isEmpty()) {
            pendingAutoSendName.value = null
            return
        }

        val readyDevice = mergedDevices.value.firstOrNull { dev ->
            dev.canSendImmediately && (
                dev.name.equals(targetName, ignoreCase = true) ||
                    dev.status == DeviceConnectionStatus.CONNECTED_READY
                )
        }

        if (readyDevice != null && !readyDevice.ipAddress.isNullOrBlank()) {
            pendingAutoSendName.value = null
            isDevicePickerOpen.value = false
            transferEngine.sendFiles(
                targetIp = readyDevice.ipAddress,
                targetPort = readyDevice.tcpPort,
                peerName = readyDevice.name,
                localDeviceName = wifiDirectController.state.value.localDeviceName,
                files = files
            )
        }
    }

    private fun buildUnifiedDeviceList(
        livePeers: List<DiscoveredDevice>,
        p2pPeers: List<DiscoveredDevice>,
        groupClients: List<android.net.wifi.p2p.WifiP2pDevice>,
        p2pState: WifiDirectState,
        arpIps: List<String>
    ): List<DiscoveredDevice> {
        val result = mutableListOf<DiscoveredDevice>()
        val usedIps = mutableSetOf<String>()
        val matchedNames = mutableSetOf<String>()

        // 1. Live UDP/NSD DirectBeam peers (highest priority - ready for instant transfer)
        livePeers.forEach { live ->
            live.ipAddress?.let { usedIps.add(it) }
            matchedNames.add(live.name.lowercase())
            result.add(live)
        }

        // 2. If connected to a Wi-Fi Direct Group Owner and Group Owner IP isn't already in livePeers
        val ownerIp = p2pState.groupOwnerIp
        if (p2pState.isGroupFormed && !p2pState.isGroupOwner && !ownerIp.isNullOrBlank() && ownerIp !in usedIps) {
            val connectedPeer = p2pPeers.firstOrNull { it.status == DeviceConnectionStatus.CONNECTED_P2P }
            val name = connectedPeer?.name ?: "Wi-Fi Direct Host"
            usedIps.add(ownerIp)
            matchedNames.add(name.lowercase())
            result.add(
                DiscoveredDevice(
                    id = "go_$ownerIp",
                    name = name,
                    deviceAddress = connectedPeer?.deviceAddress.orEmpty(),
                    ipAddress = ownerIp,
                    status = DeviceConnectionStatus.CONNECTED_P2P,
                    isGroupOwner = true,
                    supportsDirectBeam = false,
                    subtitle = "Group Host Connected • $ownerIp"
                )
            )
        }

        // 3. Connected group clients (when this phone is Group Owner)
        groupClients.forEach { client ->
            val clientName = client.deviceName.ifBlank { "Android Client" }
            if (clientName.lowercase() !in matchedNames) {
                // Match first unused ARP IP if available
                val guessedIp = arpIps.firstOrNull { it !in usedIps && it != p2pState.localP2pIp }
                if (guessedIp != null) usedIps.add(guessedIp)
                matchedNames.add(clientName.lowercase())
                result.add(
                    DiscoveredDevice(
                        id = client.deviceAddress.ifBlank { clientName },
                        name = clientName,
                        deviceAddress = client.deviceAddress,
                        ipAddress = guessedIp,
                        status = DeviceConnectionStatus.CONNECTED_P2P,
                        subtitle = if (guessedIp != null) {
                            "Connected • $guessedIp"
                        } else {
                            "Connected via Wi-Fi Direct • Waiting for app"
                        }
                    )
                )
            }
        }

        // 4. Unpaired ARP neighbors (e.g. Android 4 connected via system settings)
        arpIps.forEach { ip ->
            if (ip !in usedIps && ip != p2pState.localP2pIp) {
                usedIps.add(ip)
                result.add(
                    DiscoveredDevice(
                        id = "arp_$ip",
                        name = "Connected Phone ($ip)",
                        ipAddress = ip,
                        status = DeviceConnectionStatus.CONNECTED_P2P,
                        subtitle = "Wi-Fi Direct Subnet • $ip"
                    )
                )
            }
        }

        // 5. Remaining Wi-Fi Direct nearby peers (not yet connected)
        p2pPeers.forEach { peer ->
            if (peer.name.lowercase() !in matchedNames) {
                result.add(peer)
            }
        }

        return result.sortedWith(
            compareByDescending<DiscoveredDevice> { it.canSendImmediately }
                .thenByDescending { it.status == DeviceConnectionStatus.CONNECTED_P2P }
                .thenBy { it.name }
        )
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )
}
