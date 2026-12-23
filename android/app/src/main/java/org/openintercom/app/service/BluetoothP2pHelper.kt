package org.openintercom.app.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.openintercom.app.nativebridge.NativeIntercom
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

data class BtPeerDevice(
    val name: String,
    val address: String,
)

data class BtP2pState(
    val statusLabel: String = "IDLE",
    val detailText: String = "Tap Scan BT to list paired phones for Bluetooth intercom",
    val devices: List<BtPeerDevice> = emptyList(),
    val connectedCount: Int = 0,
)

/**
 * Phone-to-phone Bluetooth Classic RFCOMM transport for zero-Wi-Fi intercom.
 */
class BluetoothP2pHelper(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val btAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val _state = MutableStateFlow(BtP2pState())
    val state: StateFlow<BtP2pState> = _state.asStateFlow()

    private val sockets = CopyOnWriteArrayList<BluetoothSocket>()
    private var serverSocket: BluetoothServerSocket? = null
    private var acceptJob: Job? = null

    @SuppressLint("MissingPermission")
    fun startServer() {
        val adapter = btAdapter ?: return
        if (!adapter.isEnabled || acceptJob?.isActive == true) return

        acceptJob = scope.launch(Dispatchers.IO) {
            runCatching {
                serverSocket = adapter.listenUsingRfcommWithServiceRecord("OpenIntercom", SERVICE_UUID)
                while (isActive) {
                    val sock = serverSocket?.accept() ?: break
                    attachSocket(sock)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshPairedDevices() {
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            _state.value = _state.value.copy(
                statusLabel = "BT OFF",
                detailText = "Turn on Bluetooth to pair with another phone",
                devices = emptyList(),
            )
            return
        }
        startServer()
        val paired = adapter.bondedDevices.orEmpty().map { dev ->
            BtPeerDevice(
                name = dev.name?.ifBlank { dev.address } ?: dev.address,
                address = dev.address,
            )
        }
        _state.value = _state.value.copy(
            statusLabel = if (sockets.isNotEmpty()) "BT LINKED" else "BT READY",
            detailText = if (paired.isEmpty()) {
                "Pair the other phone in Android Bluetooth settings first, then tap here"
            } else {
                "Tap a paired phone below to connect over Bluetooth"
            },
            devices = paired,
        )
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(address: String) {
        val adapter = btAdapter ?: return
        val device: BluetoothDevice = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
            ?: return

        _state.value = _state.value.copy(
            statusLabel = "BT CONNECTING",
            detailText = "Connecting to ${device.name ?: address}...",
        )

        scope.launch(Dispatchers.IO) {
            runCatching {
                val sock = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                sock.connect()
                attachSocket(sock)
            }.onFailure {
                _state.value = _state.value.copy(
                    statusLabel = "BT FAILED",
                    detailText = "Ensure OpenIntercom is running on ${device.name ?: address}",
                )
            }
        }
    }

    /**
     * Flushes queued Rust packets to all connected Bluetooth RFCOMM peers.
     */
    fun flushOutbound() {
        if (sockets.isEmpty()) return
        val packed = NativeIntercom.drainOutboundBt()
        if (packed.isEmpty()) return
        for (sock in sockets) {
            runCatching {
                sock.outputStream.write(packed)
                sock.outputStream.flush()
            }.onFailure {
                sockets.remove(sock)
                runCatching { sock.close() }
                updateCount()
            }
        }
    }

    fun stopAll() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        _state.value = BtP2pState()
    }

    @SuppressLint("MissingPermission")
    private fun attachSocket(sock: BluetoothSocket) {
        sockets.add(sock)
        updateCount()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val input = DataInputStream(sock.inputStream)
                while (isActive && sock.isConnected) {
                    val len = input.readUnsignedShort()
                    if (len in 1..2048) {
                        val buf = ByteArray(len)
                        input.readFully(buf)
                        NativeIntercom.feedExternalPacket(buf, SystemClock.elapsedRealtime())
                    }
                }
            }
            sockets.remove(sock)
            runCatching { sock.close() }
            updateCount()
        }
    }

    private fun updateCount() {
        val count = sockets.size
        _state.value = _state.value.copy(
            connectedCount = count,
            statusLabel = if (count > 0) "BT LINKED ($count)" else "BT READY",
            detailText = if (count > 0) {
                "Bluetooth RFCOMM link active ($count peer${if (count == 1) "" else "s"})"
            } else {
                _state.value.detailText
            },
        )
    }

    companion object {
        private val SERVICE_UUID: UUID = UUID.fromString("8d6e4c10-4b2a-4c9a-9e3d-7a2b5c8d1e01")
    }
}
