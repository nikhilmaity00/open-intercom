package org.openintercom.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.session.MediaButtonReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.openintercom.app.MainActivity
import org.openintercom.app.R
import org.openintercom.app.nativebridge.NativeIntercom

data class PeerInfo(
    val id: Long,
    val callsign: String,
    val muted: Boolean,
    val reconnecting: Boolean,
    val transport: String,
)

data class IntercomUiState(
    val running: Boolean = false,
    val muted: Boolean = false,
    val vadEnabled: Boolean = true,
    val vadTransmitting: Boolean = false,
    val btAudioActive: Boolean = false,
    val btDeviceName: String = "Phone Speaker",
    val peers: List<PeerInfo> = emptyList(),
)

class IntercomService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): IntercomService = this@IntercomService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(IntercomUiState())
    val uiState: StateFlow<IntercomUiState> = _uiState.asStateFlow()

    private var audioLoopJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var mediaSession: MediaSessionCompat? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private lateinit var audioManager: AudioManager
    private lateinit var wifiGroupHelper: WifiGroupHelper
    private lateinit var btP2pHelper: BluetoothP2pHelper

    val wifiGroupState: StateFlow<WifiGroupState>
        get() = wifiGroupHelper.state

    val btP2pState: StateFlow<BtP2pState>
        get() = btP2pHelper.state

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wifiGroupHelper = WifiGroupHelper(this)
        btP2pHelper = BluetoothP2pHelper(this, serviceScope)
        createNotificationChannel()
        setupMediaSession()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        when (intent?.action) {
            ACTION_START -> {
                val callsign = intent.getStringExtra(EXTRA_CALLSIGN) ?: "Rider"
                val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
                val vad = intent.getBooleanExtra(EXTRA_VAD, true)
                val windPreset = intent.getIntExtra(EXTRA_WIND_PRESET, 1)
                startIntercom(callsign, pin, vad, windPreset)
            }
            ACTION_STOP -> stopIntercom()
            ACTION_TOGGLE_MUTE -> toggleMute()
            ACTION_JOIN_QR -> {
                val qr = intent.getStringExtra(EXTRA_QR_PAYLOAD)
                val callsign = intent.getStringExtra(EXTRA_CALLSIGN) ?: "Rider"
                val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
                val vad = intent.getBooleanExtra(EXTRA_VAD, true)
                val windPreset = intent.getIntExtra(EXTRA_WIND_PRESET, 1)
                if (!_uiState.value.running) {
                    startIntercom(callsign, pin, vad, windPreset)
                }
                if (!qr.isNullOrBlank()) {
                    wifiGroupHelper.joinHotspotFromQr(qr)
                }
            }
        }
        return START_STICKY
    }

    fun startIntercom(callsign: String, pin: String, vadEnabled: Boolean, windPreset: Int = 1) {
        if (_uiState.value.running) {
            NativeIntercom.startEngine(callsign, pin)
            NativeIntercom.setVadEnabled(vadEnabled)
            NativeIntercom.setWindPreset(windPreset)
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) return

        val notification = buildNotification("Intercom active · $callsign")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireMulticastLock()
        requestAudioFocusAndRouteBluetooth()

        if (!NativeIntercom.startEngine(callsign, pin)) {
            stopSelf()
            return
        }
        NativeIntercom.setVadEnabled(vadEnabled)
        NativeIntercom.setWindPreset(windPreset)
        wifiGroupHelper.probeActiveWifiSubnet()
        wifiGroupHelper.startNsd(callsign)
        mediaSession?.isActive = true
        btP2pHelper.startServer()

        _uiState.value = _uiState.value.copy(
            running = true,
            muted = false,
            vadEnabled = vadEnabled,
        )

        audioLoopJob = serviceScope.launch { runAudioEngineLoop() }
    }

    fun stopIntercom() {
        audioLoopJob?.cancel()
        audioLoopJob = null
        wifiGroupHelper.stopAll()
        btP2pHelper.stopAll()
        NativeIntercom.stopEngine(SystemClock.elapsedRealtime())
        mediaSession?.isActive = false
        releaseAudioRouting()
        releaseMulticastLock()
        _uiState.value = IntercomUiState(running = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun toggleMute() {
        val nextMuted = !_uiState.value.muted
        NativeIntercom.setMuted(nextMuted)
        _uiState.value = _uiState.value.copy(muted = nextMuted)
        playFeedbackTone(if (nextMuted) ToneGenerator.TONE_PROP_NACK else ToneGenerator.TONE_PROP_ACK)
    }

    fun setVadEnabled(enabled: Boolean) {
        NativeIntercom.setVadEnabled(enabled)
        _uiState.value = _uiState.value.copy(vadEnabled = enabled)
    }

    fun setWindPreset(preset: Int) {
        NativeIntercom.setWindPreset(preset)
    }

    fun setLoopbackEnabled(enabled: Boolean) {
        NativeIntercom.setLoopback(enabled)
    }

    fun startAutoPairP2p(callsign: String) = wifiGroupHelper.startAutoPairP2p(callsign)

    fun connectToP2pDevice(address: String) = wifiGroupHelper.connectToP2pDevice(address)

    fun toggleHostHotspot() {
        wifiGroupHelper.startHostHotspot()
        NativeIntercom.rebindTransport()
    }

    fun joinHotspotFromQr(qrContent: String) = wifiGroupHelper.joinHotspotFromQr(qrContent)

    fun refreshBtPeers() = btP2pHelper.refreshPairedDevices()

    fun connectToBtPeer(address: String) = btP2pHelper.connectToDevice(address)

    fun addManualPeer(ip: String): Boolean = NativeIntercom.addManualPeer(ip, 47890)

    @SuppressLint("MissingPermission")
    private suspend fun runAudioEngineLoop() {
        val sampleRate = 16_000
        val frameSamples = 320 // 20ms
        val minRecBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 4)

        val minPlayBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 4)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecBuf
        )

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minPlayBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val micBuf = ShortArray(frameSamples)
        val playBuf = ShortArray(frameSamples)
        var lastUiPollMs = 0L

        try {
            recorder.startRecording()
            track.play()

            while (serviceScope.isActive && _uiState.value.running) {
                val nowMs = SystemClock.elapsedRealtime()
                val read = recorder.read(micBuf, 0, frameSamples)
                if (read == frameSamples) {
                    NativeIntercom.pushMicPcm(micBuf, nowMs)
                }

                NativeIntercom.tick(nowMs)
                btP2pHelper.flushOutbound()

                val outSamples = NativeIntercom.popPlaybackPcm(playBuf)
                if (outSamples > 0) {
                    track.write(playBuf, 0, outSamples)
                }

                if (nowMs - lastUiPollMs >= 400L) {
                    lastUiPollMs = nowMs
                    updateUiSnapshot(nowMs)
                }
            }
        } finally {
            runCatching { recorder.stop(); recorder.release() }
            runCatching { track.stop(); track.release() }
        }
    }

    private fun updateUiSnapshot(nowMs: Long) {
        val raw = NativeIntercom.getStatusJson(nowMs)
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val peersArr = obj.optJSONArray("peers")
        val peers = buildList {
            if (peersArr != null) {
                for (i in 0 until peersArr.length()) {
                    val p = peersArr.getJSONObject(i)
                    add(
                        PeerInfo(
                            id = p.optLong("id"),
                            callsign = p.optString("callsign", "Rider"),
                            muted = p.optBoolean("muted", false),
                            reconnecting = p.optBoolean("reconnecting", false),
                            transport = p.optString("transport", "WIFI"),
                        )
                    )
                }
            }
        }
        val (btActive, btName) = detectBluetoothAudioDevice()
        _uiState.value = _uiState.value.copy(
            muted = obj.optBoolean("muted", _uiState.value.muted),
            vadEnabled = obj.optBoolean("vad", _uiState.value.vadEnabled),
            vadTransmitting = obj.optBoolean("vad_transmitting", false),
            btAudioActive = btActive,
            btDeviceName = btName,
            peers = peers,
        )
    }

    private fun detectBluetoothAudioDevice(): Pair<Boolean, String> {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
        return if (bt != null) {
            true to (bt.productName?.toString()?.ifBlank { "BT Helmet" } ?: "BT Helmet")
        } else {
            false to "Phone Speaker"
        }
    }

    private fun requestAudioFocusAndRouteBluetooth() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                routeToCommunicationDevice()
            }
        }
        audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
            .also { audioManager.requestAudioFocus(it) }

        routeToCommunicationDevice()
    }

    private fun routeToCommunicationDevice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices
            val target = devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            } ?: devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (target != null) {
                audioManager.setCommunicationDevice(target)
            }
        } else {
            val hasBt = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
            if (hasBt) {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = true
            }
        }
    }

    private fun releaseAudioRouting() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
        }
        audioManager.mode = AudioManager.MODE_NORMAL
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    }

    private fun setupMediaSession() {
        mediaSession = MediaSessionCompat(this, "OpenIntercomSession").apply {
            setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY or
                            PlaybackStateCompat.ACTION_PAUSE
                    )
                    .setState(PlaybackStateCompat.STATE_PLAYING, 0L, 1f)
                    .build()
            )
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                    val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (keyEvent?.action == KeyEvent.ACTION_DOWN) {
                        when (keyEvent.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_PLAY,
                            KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK -> {
                                toggleMute()
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
            })
        }
    }

    private fun playFeedbackTone(tone: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70)
            tg.startTone(tone, 110)
        }
    }

    private fun acquireMulticastLock() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock("OpenIntercomLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Open Intercom",
            NotificationManager.IMPORTANCE_LOW
        )
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val muteIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, IntercomService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentIntent(openIntent)
            .addAction(0, "MUTE / TALK", muteIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaSession?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "open_intercom_channel"
        private const val NOTIFICATION_ID = 4789
        const val ACTION_START = "org.openintercom.app.START"
        const val ACTION_STOP = "org.openintercom.app.STOP"
        const val ACTION_TOGGLE_MUTE = "org.openintercom.app.TOGGLE_MUTE"
        const val ACTION_JOIN_QR = "org.openintercom.app.JOIN_QR"
        const val EXTRA_CALLSIGN = "callsign"
        const val EXTRA_PIN = "pin"
        const val EXTRA_VAD = "vad"
        const val EXTRA_WIND_PRESET = "wind_preset"
        const val EXTRA_QR_PAYLOAD = "qr_payload"
    }
}
