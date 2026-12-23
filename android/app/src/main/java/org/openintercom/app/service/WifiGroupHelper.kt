package org.openintercom.app.service

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openintercom.app.nativebridge.NativeIntercom

data class P2pPeer(
    val name: String,
    val address: String,
    val statusLabel: String,
)

data class WifiGroupState(
    val modeLabel: String = "IDLE",
    val detailText: String = "Scan nearby devices or scan/show QR to connect",
    val isHostingHotspot: Boolean = false,
    val isP2pActive: Boolean = false,
    val hotspotQrPayload: String? = null,
    val discoveredPeers: List<P2pPeer> = emptyList(),
)

/**
 * Automates password-free rider discovery and connection:
 * - Wi-Fi Direct (`WifiP2pManager`) populates a tap-to-connect list of nearby devices.
 * - Local-Only Hotspot generates a standard `WIFI:` QR code for instant zero-typing join.
 * - Scanning a host QR code joins via `WifiNetworkSpecifier` without typing any password.
 */
class WifiGroupHelper(private val context: Context) {

    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val p2pManager =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val nsdManager =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private var p2pChannel: WifiP2pManager.Channel? = null
    private var localP2pService: WifiP2pDnsSdServiceInfo? = null
    private var p2pServiceRequest: WifiP2pDnsSdServiceRequest? = null
    private var nsdRegListener: NsdManager.RegistrationListener? = null
    private var nsdDiscListener: NsdManager.DiscoveryListener? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var joinedNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var receiverRegistered = false

    private val _state = MutableStateFlow(WifiGroupState())
    val state: StateFlow<WifiGroupState> = _state.asStateFlow()

    private val p2pReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    val ch = p2pChannel ?: return
                    p2pManager?.requestPeers(ch) { peers ->
                        val mapped = peers.deviceList.map { dev ->
                            P2pPeer(
                                name = dev.deviceName?.ifBlank { dev.deviceAddress } ?: dev.deviceAddress,
                                address = dev.deviceAddress,
                                statusLabel = p2pStatusName(dev.status),
                            )
                        }
                        _state.value = _state.value.copy(discoveredPeers = mapped)
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val ch = p2pChannel ?: return
                    p2pManager?.requestConnectionInfo(ch) { info ->
                        if (info.groupFormed) {
                            NativeIntercom.rebindTransport()
                            val goIp = info.groupOwnerAddress?.hostAddress
                            if (!info.isGroupOwner && !goIp.isNullOrBlank()) {
                                NativeIntercom.addManualPeer(goIp, 47890)
                            }
                            NativeIntercom.addManualPeer("192.168.49.255", 47890)
                            val role = if (info.isGroupOwner) "GROUP OWNER" else "CLIENT ($goIp)"
                            _state.value = _state.value.copy(
                                modeLabel = "P2P LINK UP",
                                detailText = "Wi-Fi Direct link up ($role) · Waiting for OpenIntercom on peer",
                                isP2pActive = true,
                            )
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startAutoPairP2p(callsign: String = "Rider") {
        stopHotspot()
        val mgr = p2pManager
        if (mgr == null) {
            _state.value = _state.value.copy(
                modeLabel = "UNSUPPORTED",
                detailText = "Wi-Fi Direct not available on this device",
            )
            return
        }
        if (p2pChannel == null) {
            p2pChannel = mgr.initialize(context, Looper.getMainLooper(), null)
        }
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(p2pReceiver, filter)
            }
            receiverRegistered = true
        }
        val ch = p2pChannel ?: return

        // Advertise this phone as an OpenIntercom rider via Wi-Fi Direct DNS-SD.
        val record = mapOf("profile" to callsign.take(24))
        val svcInfo = WifiP2pDnsSdServiceInfo.newInstance("_openintercom", "_openintercom._tcp", record)
        localP2pService = svcInfo
        mgr.clearLocalServices(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mgr.addLocalService(ch, svcInfo, null)
            }
            override fun onFailure(reason: Int) {
                mgr.addLocalService(ch, svcInfo, null)
            }
        })

        // Filter discovery to ONLY OpenIntercom devices (ignore TVs/printers/other phones).
        mgr.setDnsSdResponseListeners(
            ch,
            { instanceName, _, srcDevice ->
                if (instanceName.contains("openintercom", ignoreCase = true)) {
                    addOrUpdateDiscoveredPeer(
                        P2pPeer(
                            name = srcDevice.deviceName?.ifBlank { srcDevice.deviceAddress } ?: srcDevice.deviceAddress,
                            address = srcDevice.deviceAddress,
                            statusLabel = p2pStatusName(srcDevice.status),
                        )
                    )
                }
            },
            { _, txtRecordMap, srcDevice ->
                val profile = txtRecordMap["profile"]?.ifBlank { null }
                val displayName = profile ?: srcDevice.deviceName?.ifBlank { srcDevice.deviceAddress } ?: srcDevice.deviceAddress
                addOrUpdateDiscoveredPeer(
                    P2pPeer(
                        name = displayName,
                        address = srcDevice.deviceAddress,
                        statusLabel = p2pStatusName(srcDevice.status),
                    )
                )
            }
        )

        val req = WifiP2pDnsSdServiceRequest.newInstance()
        p2pServiceRequest = req
        mgr.clearServiceRequests(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mgr.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mgr.discoverServices(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                _state.value = _state.value.copy(
                                    modeLabel = "SCANNING",
                                    detailText = "Scanning for nearby OpenIntercom riders...",
                                    isP2pActive = true,
                                    discoveredPeers = emptyList(),
                                )
                            }
                            override fun onFailure(reason: Int) {
                                _state.value = _state.value.copy(
                                    modeLabel = "P2P BUSY",
                                    detailText = "Turn on Wi-Fi or use Host / Scan QR instead",
                                )
                            }
                        })
                    }
                    override fun onFailure(reason: Int) {}
                })
            }
            override fun onFailure(reason: Int) {}
        })
    }

    private fun addOrUpdateDiscoveredPeer(peer: P2pPeer) {
        val current = _state.value.discoveredPeers.toMutableList()
        val idx = current.indexOfFirst { it.address == peer.address }
        if (idx >= 0) current[idx] = peer else current.add(peer)
        _state.value = _state.value.copy(discoveredPeers = current)
    }

    /**
     * Registers and discovers `_openintercom._udp.` via mDNS/NSD on the active Wi-Fi/Hotspot.
     */
    fun startNsd(callsign: String) {
        val mgr = nsdManager ?: return
        stopNsd()

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "OpenIntercom-${callsign.take(16)}"
            serviceType = "_openintercom._udp."
            port = 47890
        }
        val reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, err: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, err: Int) {}
        }
        nsdRegListener = reg
        runCatching { mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, reg) }

        val disc = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("_openintercom")) {
                    @Suppress("DEPRECATION")
                    runCatching {
                        mgr.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, err: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                val host = si.host?.hostAddress ?: return
                                NativeIntercom.addManualPeer(host, si.port)
                            }
                        })
                    }
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, err: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, err: Int) {}
        }
        nsdDiscListener = disc
        runCatching { mgr.discoverServices("_openintercom._udp.", NsdManager.PROTOCOL_DNS_SD, disc) }
    }

    private fun stopNsd() {
        val mgr = nsdManager ?: return
        nsdRegListener?.let { runCatching { mgr.unregisterService(it) } }
        nsdDiscListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        nsdRegListener = null
        nsdDiscListener = null
    }

    @SuppressLint("MissingPermission")
    fun connectToP2pDevice(address: String) {
        val mgr = p2pManager ?: return
        val ch = p2pChannel ?: return
        val cfg = WifiP2pConfig().apply { deviceAddress = address }
        _state.value = _state.value.copy(
            modeLabel = "CONNECTING",
            detailText = "Connecting to $address...",
        )
        mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.value = _state.value.copy(
                    modeLabel = "INVITED",
                    detailText = "Pairing request sent to $address",
                )
            }

            override fun onFailure(reason: Int) {
                _state.value = _state.value.copy(
                    modeLabel = "FAILED",
                    detailText = "Could not pair with $address (code $reason)",
                )
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun startHostHotspot() {
        stopP2p()
        if (hotspotReservation != null) {
            stopHotspot()
            _state.value = WifiGroupState()
            return
        }
        wifiManager.startLocalOnlyHotspot(
            object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspotReservation = reservation
                    val config = reservation.softApConfiguration
                    val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        config?.wifiSsid?.toString()?.trim('"') ?: "LocalGroup"
                    } else {
                        @Suppress("DEPRECATION")
                        config?.ssid ?: "LocalGroup"
                    }
                    val pass = config?.passphrase ?: ""
                    val qr = "WIFI:T:WPA;S:$ssid;P:$pass;;"
                    _state.value = _state.value.copy(
                        modeLabel = "HOSTING QR",
                        detailText = "Have riders scan this QR to join ($ssid)",
                        isHostingHotspot = true,
                        hotspotQrPayload = qr,
                    )
                }

                override fun onFailed(reason: Int) {
                    _state.value = _state.value.copy(
                        modeLabel = "HOTSPOT FAILED",
                        detailText = "Enable Location/Wi-Fi or use Wi-Fi Direct",
                        hotspotQrPayload = null,
                    )
                }
            },
            Handler(Looper.getMainLooper())
        )
    }

    /**
     * Parses a standard `WIFI:T:WPA;S:<ssid>;P:<pass>;;` QR code and connects
     * automatically on Android 10+ without typing any password.
     */
    fun joinHotspotFromQr(qrContent: String) {
        val ssid = extractWifiField(qrContent, "S:")
        val pass = extractWifiField(qrContent, "P:")
        if (ssid.isNullOrBlank()) {
            _state.value = _state.value.copy(
                modeLabel = "INVALID QR",
                detailText = "QR code is not a valid Wi-Fi hotspot code",
            )
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            _state.value = _state.value.copy(
                modeLabel = "ANDROID < 10",
                detailText = "Connect manually to $ssid",
            )
            return
        }

        releaseJoinedNetwork()
        val specifierBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (!pass.isNullOrBlank()) {
            specifierBuilder.setWpa2Passphrase(pass)
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifierBuilder.build())
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                connectivityManager.bindProcessToNetwork(network)
                NativeIntercom.rebindTransport()
                probeNetworkLink(network)
                _state.value = _state.value.copy(
                    modeLabel = "JOINED QR",
                    detailText = "Connected to $ssid automatically",
                )
            }

            override fun onUnavailable() {
                _state.value = _state.value.copy(
                    modeLabel = "JOIN FAILED",
                    detailText = "Could not connect to $ssid",
                )
            }
        }
        joinedNetworkCallback = callback
        _state.value = _state.value.copy(
            modeLabel = "JOINING",
            detailText = "Connecting to $ssid...",
        )
        runCatching {
            connectivityManager.requestNetwork(request, callback)
        }.onFailure { err ->
            _state.value = _state.value.copy(
                modeLabel = "JOIN ERROR",
                detailText = err.message ?: "Failed to request Wi-Fi network",
            )
        }
    }

    private fun probeNetworkLink(network: Network) {
        runCatching {
            val lp = connectivityManager.getLinkProperties(network) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                (lp.dhcpServerAddress as? Inet4Address)?.hostAddress?.let {
                    NativeIntercom.addManualPeer(it, 47890)
                }
            }
            for (route in lp.routes) {
                val gw = (route.gateway as? Inet4Address)?.hostAddress
                if (!gw.isNullOrBlank() && gw != "0.0.0.0") {
                    NativeIntercom.addManualPeer(gw, 47890)
                }
            }
            for (la in lp.linkAddresses) {
                val addr = la.address as? Inet4Address ?: continue
                val prefix = la.prefixLength
                if (prefix in 1..30) {
                    val bytes = addr.address
                    val ipInt = ((bytes[0].toInt() and 0xff) shl 24) or
                        ((bytes[1].toInt() and 0xff) shl 16) or
                        ((bytes[2].toInt() and 0xff) shl 8) or
                        (bytes[3].toInt() and 0xff)
                    val mask = (-1 shl (32 - prefix))
                    val bcast = (ipInt and mask) or mask.inv()
                    val bcastStr = "${bcast ushr 24 and 0xff}.${bcast ushr 16 and 0xff}.${bcast ushr 8 and 0xff}.${bcast and 0xff}"
                    NativeIntercom.addManualPeer(bcastStr, 47890)
                }
            }
        }
        NativeIntercom.addManualPeer("192.168.43.1", 47890)
    }

    /**
     * Reads the active Wi-Fi DHCP gateway and directed broadcast address so
     * peers on any router/hotspot subnet are probed even if 255.255.255.255 is dropped.
     */
    @Suppress("DEPRECATION")
    fun probeActiveWifiSubnet() {
        connectivityManager.activeNetwork?.let { probeNetworkLink(it) }
        runCatching {
            val dhcp = wifiManager.dhcpInfo ?: return
            if (dhcp.gateway != 0) {
                NativeIntercom.addManualPeer(intToIpv4(dhcp.gateway), 47890)
            }
            if (dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                val bcast = (dhcp.ipAddress and dhcp.netmask) or dhcp.netmask.inv()
                NativeIntercom.addManualPeer(intToIpv4(bcast), 47890)
            }
        }
    }

    private fun intToIpv4(ip: Int): String =
        "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"

    fun stopAll() {
        stopHotspot()
        stopP2p()
        stopNsd()
        releaseJoinedNetwork()
        _state.value = WifiGroupState()
    }

    private fun stopHotspot() {
        hotspotReservation?.close()
        hotspotReservation = null
    }

    private fun releaseJoinedNetwork() {
        joinedNetworkCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
        joinedNetworkCallback = null
        connectivityManager.bindProcessToNetwork(null)
    }

    @SuppressLint("MissingPermission")
    private fun stopP2p() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(p2pReceiver) }
            receiverRegistered = false
        }
        p2pChannel?.let { ch ->
            runCatching { p2pManager?.removeGroup(ch, null) }
            runCatching { p2pManager?.stopPeerDiscovery(ch, null) }
        }
    }

    private fun extractWifiField(qr: String, prefix: String): String? {
        val start = qr.indexOf(prefix)
        if (start < 0) return null
        val rest = qr.substring(start + prefix.length)
        val end = rest.indexOf(';')
        return if (end >= 0) rest.substring(0, end) else rest
    }

    private fun p2pStatusName(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "CONNECTED"
        WifiP2pDevice.INVITED -> "INVITED"
        WifiP2pDevice.FAILED -> "FAILED"
        WifiP2pDevice.AVAILABLE -> "AVAILABLE"
        else -> "UNAVAILABLE"
    }
}
