package com.example.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.example.model.DeviceConnectionStatus
import com.example.model.DiscoveredDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

class PeerDiscoveryEngine(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        const val UDP_DISCOVERY_PORT = 8987
        const val TCP_TRANSFER_PORT = 8988
        private const val NSD_SERVICE_TYPE = "_directbeam._tcp."
        private const val PREFIX_HELLO = "DB_HELLO"
        private const val PREFIX_ACK = "DB_ACK"
    }

    private data class LiveEndpoint(
        val ip: String,
        val name: String,
        val tcpPort: Int,
        val androidLabel: String,
        val lastSeenMs: Long
    )

    private val endpoints = mutableMapOf<String, LiveEndpoint>()

    private val _livePeers = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val livePeers: StateFlow<List<DiscoveredDevice>> = _livePeers.asStateFlow()

    private val _arpIps = MutableStateFlow<List<String>>(emptyList())
    val arpIps: StateFlow<List<String>> = _arpIps.asStateFlow()

    private var udpListenerJob: Job? = null
    private var beaconJob: Job? = null
    private var udpSocket: DatagramSocket? = null

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private var localDeviceName: String = Build.MODEL ?: "Android Phone"

    fun start(deviceName: String) {
        localDeviceName = deviceName.ifBlank { Build.MODEL ?: "Android Phone" }
        startUdpListener()
        startBeaconLoop()
        startNsd()
    }

    fun updateDeviceName(name: String) {
        if (name.isNotBlank()) {
            localDeviceName = name
        }
    }

    fun probeNow(groupOwnerIp: String? = null) {
        scope.launch(Dispatchers.IO) {
            sendBeacon(PREFIX_HELLO, groupOwnerIp)
            refreshArpNeighbors()
            pruneStaleEndpoints()
        }
    }

    fun stop() {
        udpListenerJob?.cancel()
        beaconJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        stopNsd()
    }

    private fun startUdpListener() {
        if (udpListenerJob?.isActive == true) return
        udpListenerJob = scope.launch(Dispatchers.IO) {
            try {
                val socket = DatagramSocket(UDP_DISCOVERY_PORT).apply {
                    broadcast = true
                    reuseAddress = true
                }
                udpSocket = socket
                val buffer = ByteArray(1024)
                val localIps = getLocalIpv4Addresses()

                while (isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val senderIp = packet.address?.hostAddress ?: continue
                    if (senderIp in getLocalIpv4Addresses()) continue

                    val payload = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    val parts = payload.split("|")
                    if (parts.size >= 4 && (parts[0] == PREFIX_HELLO || parts[0] == PREFIX_ACK)) {
                        val peerName = parts[1].ifBlank { "Android Device" }
                        val peerPort = parts[2].toIntOrNull() ?: TCP_TRANSFER_PORT
                        val androidVer = parts[3]

                        synchronized(endpoints) {
                            endpoints[senderIp] = LiveEndpoint(
                                ip = senderIp,
                                name = peerName,
                                tcpPort = peerPort,
                                androidLabel = androidVer,
                                lastSeenMs = System.currentTimeMillis()
                            )
                        }
                        publishLivePeers()

                        if (parts[0] == PREFIX_HELLO) {
                            sendUnicastReply(socket, packet.address, PREFIX_ACK)
                        }
                    }
                    // Refresh local IPs periodically
                    if (localIps.isEmpty()) {
                        getLocalIpv4Addresses()
                    }
                }
            } catch (_: Exception) {
                // Socket closed or port unavailable
            }
        }
    }

    private fun startBeaconLoop() {
        if (beaconJob?.isActive == true) return
        beaconJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                sendBeacon(PREFIX_HELLO, null)
                refreshArpNeighbors()
                pruneStaleEndpoints()
                delay(2500L)
            }
        }
    }

    private fun sendBeacon(prefix: String, explicitTargetIp: String?) {
        val socket = udpSocket ?: return
        val androidVer = "Android ${Build.VERSION.RELEASE}"
        val message = "$prefix|${localDeviceName.replace("|", " ")}|$TCP_TRANSFER_PORT|$androidVer"
        val bytes = message.toByteArray(Charsets.UTF_8)

        val targets = buildSet {
            add("255.255.255.255")
            add("192.168.49.255")
            add("192.168.49.1")
            if (!explicitTargetIp.isNullOrBlank()) add(explicitTargetIp)
            addAll(getInterfaceBroadcasts())
        }

        targets.forEach { ip ->
            runCatching {
                val addr = InetAddress.getByName(ip)
                val packet = DatagramPacket(bytes, bytes.size, addr, UDP_DISCOVERY_PORT)
                socket.send(packet)
            }
        }
    }

    private fun sendUnicastReply(socket: DatagramSocket, targetAddr: InetAddress, prefix: String) {
        val androidVer = "Android ${Build.VERSION.RELEASE}"
        val message = "$prefix|${localDeviceName.replace("|", " ")}|$TCP_TRANSFER_PORT|$androidVer"
        val bytes = message.toByteArray(Charsets.UTF_8)
        runCatching {
            socket.send(DatagramPacket(bytes, bytes.size, targetAddr, UDP_DISCOVERY_PORT))
        }
    }

    private fun startNsd() {
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "DirectBeam-${localDeviceName.take(16)}"
            serviceType = NSD_SERVICE_TYPE
            port = TCP_TRANSFER_PORT
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo?) {}
            override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo?) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
        }
        registrationListener = regListener
        runCatching {
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)
        }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onServiceFound(service: NsdServiceInfo?) {
                val info = service ?: return
                if (!info.serviceType.contains("_directbeam")) return
                if (info.serviceName.contains(localDeviceName.take(12))) return
                runCatching {
                    mgr.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                        override fun onServiceResolved(resolved: NsdServiceInfo?) {
                            val host = resolved?.host?.hostAddress ?: return
                            if (host in getLocalIpv4Addresses()) return
                            val cleanName = resolved.serviceName.removePrefix("DirectBeam-").ifBlank { "Android Phone" }
                            synchronized(endpoints) {
                                endpoints[host] = LiveEndpoint(
                                    ip = host,
                                    name = cleanName,
                                    tcpPort = resolved.port.takeIf { it > 0 } ?: TCP_TRANSFER_PORT,
                                    androidLabel = "NSD Peer",
                                    lastSeenMs = System.currentTimeMillis()
                                )
                            }
                            publishLivePeers()
                        }
                    })
                }
            }

            override fun onServiceLost(service: NsdServiceInfo?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        }
        discoveryListener = discListener
        runCatching {
            mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener)
        }
    }

    private fun stopNsd() {
        val mgr = nsdManager ?: return
        registrationListener?.let { runCatching { mgr.unregisterService(it) } }
        discoveryListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        registrationListener = null
        discoveryListener = null
    }

    private fun refreshArpNeighbors() {
        val found = runCatching {
            val file = File("/proc/net/arp")
            if (!file.exists() || !file.canRead()) return@runCatching emptyList<String>()
            file.readLines()
                .drop(1)
                .mapNotNull { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 4) {
                        val ip = cols[0]
                        val mac = cols[3]
                        if (ip.startsWith("192.168.49.") && mac != "00:00:00:00:00:00") ip else null
                    } else null
                }
        }.getOrDefault(emptyList())
        _arpIps.value = found
    }

    private fun pruneStaleEndpoints() {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(endpoints) {
            val iterator = endpoints.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value.lastSeenMs > 12_000L) {
                    iterator.remove()
                    changed = true
                }
            }
        }
        if (changed) publishLivePeers()
    }

    private fun publishLivePeers() {
        val list = synchronized(endpoints) {
            endpoints.values.map { ep ->
                DiscoveredDevice(
                    id = ep.ip,
                    name = ep.name,
                    ipAddress = ep.ip,
                    tcpPort = ep.tcpPort,
                    status = DeviceConnectionStatus.CONNECTED_READY,
                    supportsDirectBeam = true,
                    androidVersionLabel = ep.androidLabel,
                    subtitle = "Ready to Send • ${ep.ip}"
                )
            }
        }
        _livePeers.value = list
    }

    private fun getLocalIpv4Addresses(): Set<String> {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .toSet()
        }.getOrDefault(emptySet())
    }

    private fun getInterfaceBroadcasts(): List<String> {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast?.hostAddress }
        }.getOrDefault(emptyList())
    }
}
