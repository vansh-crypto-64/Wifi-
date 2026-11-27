package com.example.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.model.DeviceConnectionStatus
import com.example.model.DiscoveredDevice
import com.example.model.WifiDirectState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.NetworkInterface

class WifiDirectController(private val context: Context) {

    private val manager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private var channel: WifiP2pManager.Channel? = null
    private var isReceiverRegistered = false

    private val _state = MutableStateFlow(
        WifiDirectState(
            isP2pSupported = manager != null,
            hasRequiredPermissions = hasDiscoveryPermission()
        )
    )
    val state: StateFlow<WifiDirectState> = _state.asStateFlow()

    private val _p2pPeers = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val p2pPeers: StateFlow<List<DiscoveredDevice>> = _p2pPeers.asStateFlow()

    private val _groupClients = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val groupClients: StateFlow<List<WifiP2pDevice>> = _groupClients.asStateFlow()

    var onGroupConnected: ((WifiP2pInfo) -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val p2pState = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    val enabled = p2pState == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    _state.update {
                        it.copy(
                            isWifiP2pEnabled = enabled,
                            statusMessage = if (enabled) "Wi-Fi Direct ready" else "Turn on Wi-Fi to scan"
                        )
                    }
                    if (enabled && hasDiscoveryPermission()) {
                        refreshConnectionAndGroupInfo()
                    }
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    requestPeers()
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val networkInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(
                            WifiP2pManager.EXTRA_NETWORK_INFO,
                            NetworkInfo::class.java
                        )
                    } else {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                    }

                    refreshConnectionAndGroupInfo()
                    if (networkInfo?.isConnected == true) {
                        requestPeers()
                    } else {
                        _groupClients.value = emptyList()
                    }
                }

                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val thisDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(
                            WifiP2pManager.EXTRA_WIFI_P2P_DEVICE,
                            WifiP2pDevice::class.java
                        )
                    } else {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                    }
                    if (thisDevice != null && thisDevice.deviceName.isNotBlank()) {
                        _state.update { it.copy(localDeviceName = thisDevice.deviceName) }
                    }
                }
            }
        }
    }

    fun initialize() {
        if (manager == null) {
            _state.update {
                it.copy(
                    isP2pSupported = false,
                    statusMessage = "Wi-Fi Direct hardware not available"
                )
            }
            return
        }
        if (channel == null) {
            channel = manager.initialize(context, Looper.getMainLooper(), null)
        }
        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isReceiverRegistered = true
        }
        updatePermissionState()
        refreshConnectionAndGroupInfo()
    }

    fun release() {
        if (isReceiverRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            isReceiverRegistered = false
        }
    }

    fun hasDiscoveryPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun updatePermissionState() {
        val granted = hasDiscoveryPermission()
        _state.update { it.copy(hasRequiredPermissions = granted) }
        if (granted) {
            refreshConnectionAndGroupInfo()
            requestPeers()
        }
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasDiscoveryPermission()) {
            _state.update {
                it.copy(
                    hasRequiredPermissions = false,
                    statusMessage = "Permission required for Wi-Fi Direct scan"
                )
            }
            return
        }
        _state.update { it.copy(isDiscovering = true, statusMessage = "Scanning Wi-Fi Direct...") }
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                requestPeers()
                refreshConnectionAndGroupInfo()
                _state.update {
                    it.copy(
                        isDiscovering = false,
                        statusMessage = if (it.isGroupFormed) "Connected via Wi-Fi Direct" else "Peers updated"
                    )
                }
            }

            override fun onFailure(reason: Int) {
                val msg = when (reason) {
                    WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported"
                    WifiP2pManager.BUSY -> "Wi-Fi radio busy, retrying..."
                    else -> "Turn on Wi-Fi to discover peers"
                }
                _state.update { it.copy(isDiscovering = false, statusMessage = msg) }
                refreshConnectionAndGroupInfo()
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun requestPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasDiscoveryPermission()) return

        mgr.requestPeers(ch) { peerList ->
            val mapped = peerList.deviceList.map { device ->
                val status = when (device.status) {
                    WifiP2pDevice.CONNECTED -> DeviceConnectionStatus.CONNECTED_P2P
                    WifiP2pDevice.INVITED -> DeviceConnectionStatus.INVITED
                    WifiP2pDevice.AVAILABLE -> DeviceConnectionStatus.AVAILABLE
                    else -> DeviceConnectionStatus.UNAVAILABLE
                }
                val statusLabel = when (device.status) {
                    WifiP2pDevice.CONNECTED -> "Wi-Fi Direct Connected"
                    WifiP2pDevice.INVITED -> "Connecting..."
                    WifiP2pDevice.AVAILABLE -> "Nearby • Tap to Connect & Send"
                    else -> "Unavailable"
                }
                DiscoveredDevice(
                    id = device.deviceAddress.ifBlank { device.deviceName },
                    name = device.deviceName.ifBlank { "Android Device" },
                    deviceAddress = device.deviceAddress,
                    ipAddress = null,
                    status = status,
                    isGroupOwner = device.isGroupOwner,
                    supportsDirectBeam = false,
                    subtitle = statusLabel
                )
            }
            _p2pPeers.value = mapped
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshConnectionAndGroupInfo() {
        val mgr = manager ?: return
        val ch = channel ?: return

        mgr.requestConnectionInfo(ch) { info ->
            val localP2p = findLocalP2pIp()
            val ownerIp = info?.groupOwnerAddress?.hostAddress
            val formed = info?.groupFormed == true
            val isOwner = info?.isGroupOwner == true

            _state.update {
                it.copy(
                    isGroupFormed = formed,
                    isGroupOwner = isOwner,
                    groupOwnerIp = ownerIp,
                    localP2pIp = localP2p ?: if (isOwner && formed) "192.168.49.1" else null,
                    statusMessage = when {
                        formed && isOwner -> "Group Host Active (${localP2p ?: "192.168.49.1"})"
                        formed -> "Connected to Host (${ownerIp ?: "Wi-Fi Direct"})"
                        else -> "Wi-Fi Direct ready"
                    }
                )
            }

            if (formed && info != null) {
                onGroupConnected?.invoke(info)
            }
        }

        if (hasDiscoveryPermission()) {
            mgr.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                if (group != null) {
                    val clients = group.clientList?.toList().orEmpty()
                    _groupClients.value = clients
                    _state.update {
                        it.copy(
                            groupNetworkName = group.networkName,
                            groupPassphrase = group.passphrase
                        )
                    }
                } else {
                    _groupClients.value = emptyList()
                    _state.update {
                        it.copy(groupNetworkName = null, groupPassphrase = null)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(deviceAddress: String, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        val mgr = manager ?: return onResult(false, "Wi-Fi Direct unavailable")
        val ch = channel ?: return onResult(false, "Channel not ready")
        if (!hasDiscoveryPermission()) {
            return onResult(false, "Nearby Wi-Fi permission required")
        }

        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            wps.setup = WpsInfo.PBC
        }

        _state.update { it.copy(statusMessage = "Connecting to peer...") }
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update { it.copy(statusMessage = "Pairing initiated...") }
                onResult(true, "Connecting via Wi-Fi Direct...")
            }

            override fun onFailure(reason: Int) {
                val msg = "Connection failed (code $reason)"
                _state.update { it.copy(statusMessage = msg) }
                onResult(false, msg)
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun createGroup(onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        val mgr = manager ?: return onResult(false, "Wi-Fi Direct unavailable")
        val ch = channel ?: return onResult(false, "Channel not ready")
        if (!hasDiscoveryPermission()) {
            return onResult(false, "Nearby Wi-Fi permission required")
        }
        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                refreshConnectionAndGroupInfo()
                onResult(true, "Wi-Fi Direct group created")
            }

            override fun onFailure(reason: Int) {
                onResult(false, "Could not create group (code $reason)")
            }
        })
    }

    fun removeGroup(onResult: (Boolean) -> Unit = {}) {
        val mgr = manager ?: return onResult(false)
        val ch = channel ?: return onResult(false)
        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _groupClients.value = emptyList()
                refreshConnectionAndGroupInfo()
                onResult(true)
            }

            override fun onFailure(reason: Int) {
                onResult(false)
            }
        })
    }

    fun findLocalP2pIp(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            // Prefer p2p interface first, then any 192.168.49.x address, then wlan
            val p2pIp = interfaces
                .filter { it.isUp && !it.isLoopback && it.name.contains("p2p", ignoreCase = true) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress

            if (p2pIp != null) return@runCatching p2pIp

            val subnet49 = interfaces
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.hostAddress?.startsWith("192.168.49.") == true }
                ?.hostAddress

            subnet49
        }.getOrNull()
    }
}
