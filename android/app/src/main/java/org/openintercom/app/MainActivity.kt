package org.openintercom.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.openintercom.app.data.AppSettings
import org.openintercom.app.data.UpdateCheckResult
import org.openintercom.app.data.UpdateChecker
import org.openintercom.app.databinding.ActivityMainBinding
import org.openintercom.app.service.BtPeerDevice
import org.openintercom.app.service.IntercomService
import org.openintercom.app.service.IntercomUiState
import org.openintercom.app.service.P2pPeer

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: AppSettings

    private var service: IntercomService? = null
    private var bound = false
    private var pendingUpdateUrl: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionBadge()
        if (hasRequiredPermissions()) {
            startOrToggleIntercom()
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (!contents.isNullOrBlank()) {
            val svc = service
            if (svc != null) {
                if (!svc.uiState.value.running) {
                    startOrToggleIntercom()
                }
                svc.joinHotspotFromQr(contents)
            } else {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, IntercomService::class.java).apply {
                        action = IntercomService.ACTION_JOIN_QR
                        putExtra(IntercomService.EXTRA_QR_PAYLOAD, contents)
                        putExtra(IntercomService.EXTRA_CALLSIGN, settings.callsign)
                        putExtra(IntercomService.EXTRA_PIN, settings.roomPin)
                        putExtra(IntercomService.EXTRA_VAD, settings.isVadEnabled)
                        putExtra(IntercomService.EXTRA_WIND_PRESET, settings.windPreset)
                    }
                )
            }
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? IntercomService.LocalBinder)?.getService() ?: return
            service = local
            bound = true
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    launch { local.uiState.collectLatest { state -> renderState(state) } }
                    launch {
                        local.wifiGroupState.collectLatest { g ->
                            binding.tvGroupModeBadge.text = g.modeLabel
                            binding.tvGroupDetail.text = g.detailText
                            binding.btnHostHotspot.text =
                                if (g.isHostingHotspot) "Stop QR" else "Host QR"
                            renderQrCode(g.hotspotQrPayload)
                            renderDiscoveredPeers(g.discoveredPeers, local.btP2pState.value.devices)
                        }
                    }
                    launch {
                        local.btP2pState.collectLatest { bt ->
                            if (bt.connectedCount > 0 || bt.statusLabel.startsWith("BT")) {
                                binding.tvGroupModeBadge.text = bt.statusLabel
                                binding.tvGroupDetail.text = bt.detailText
                            }
                            renderDiscoveredPeers(local.wifiGroupState.value.discoveredPeers, bt.devices)
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupNavigation()
        setupControls()
        observeSettings()
        updatePermissionBadge()

        bindService(Intent(this, IntercomService::class.java), serviceConn, Context.BIND_AUTO_CREATE)
        if (settings.isAutoUpdateEnabled) {
            runUpdateCheck(silentIfUpToDate = true)
        }
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(serviceConn)
            bound = false
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (settings.isVolumeKeyMuteEnabled && service?.uiState?.value?.running == true) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                service?.toggleMute()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabIntercom.visibility = if (item.itemId == R.id.nav_intercom) View.VISIBLE else View.GONE
            binding.tabRoom.visibility = if (item.itemId == R.id.nav_room) View.VISIBLE else View.GONE
            binding.tabSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            true
        }
    }

    private fun setupControls() {
        binding.etCallsign.setText(settings.callsign)

        binding.btnTopAction.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (service?.uiState?.value?.running == true) {
                service?.toggleMute()
            } else {
                startOrToggleIntercom()
            }
        }

        binding.btnToggleService.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (service?.uiState?.value?.running == true) {
                service?.stopIntercom()
            } else {
                startOrToggleIntercom()
            }
        }

        binding.btnGloveHero.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (service?.uiState?.value?.running == true) {
                service?.toggleMute()
            } else {
                startOrToggleIntercom()
            }
        }

        binding.btnAutoPairP2p.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!hasRequiredPermissions()) {
                requestRequiredPermissions()
                return@setOnClickListener
            }
            if (service?.uiState?.value?.running != true) {
                startOrToggleIntercom()
            }
            service?.startAutoPairP2p(settings.callsign)
        }

        binding.btnScanBtP2p.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!hasRequiredPermissions()) {
                requestRequiredPermissions()
                return@setOnClickListener
            }
            if (service?.uiState?.value?.running != true) {
                startOrToggleIntercom()
            }
            service?.refreshBtPeers()
        }

        binding.btnHostHotspot.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!hasRequiredPermissions()) {
                requestRequiredPermissions()
                return@setOnClickListener
            }
            if (service?.uiState?.value?.running != true) {
                startOrToggleIntercom()
            }
            service?.toggleHostHotspot()
        }

        binding.btnScanQrJoin.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val options = ScanOptions().apply {
                setCaptureActivity(PortraitCaptureActivity::class.java)
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan Host Rider QR Code")
                setBeepEnabled(true)
                setOrientationLocked(true)
            }
            qrScanLauncher.launch(options)
        }

        binding.btnSaveProfile.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            settings.callsign = binding.etCallsign.text.toString()
            settings.roomPin = ""
            if (service?.uiState?.value?.running == true) {
                service?.startIntercom(settings.callsign, "", settings.isVadEnabled, settings.windPreset)
            }
            Toast.makeText(this, "Profile saved: ${settings.callsign}", Toast.LENGTH_SHORT).show()
        }

        binding.switchVad.setOnCheckedChangeListener { _, checked ->
            settings.isVadEnabled = checked
            service?.setVadEnabled(checked)
        }

        binding.switchVolumeMute.setOnCheckedChangeListener { _, checked ->
            settings.isVolumeKeyMuteEnabled = checked
        }

        binding.btnWindCalm.setOnClickListener {
            settings.windPreset = 0
            service?.setWindPreset(0)
        }
        binding.btnWindCity.setOnClickListener {
            settings.windPreset = 1
            service?.setWindPreset(1)
        }
        binding.btnWindHighway.setOnClickListener {
            settings.windPreset = 2
            service?.setWindPreset(2)
        }

        binding.switchLoopback.setOnCheckedChangeListener { _, checked ->
            if (checked && service?.uiState?.value?.running != true) {
                startOrToggleIntercom()
            }
            service?.setLoopbackEnabled(checked)
        }

        binding.switchAutoUpdate.setOnCheckedChangeListener { _, checked ->
            settings.isAutoUpdateEnabled = checked
        }

        binding.btnCheckUpdates.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            runUpdateCheck(silentIfUpToDate = false)
        }

        binding.btnInstallUpdate.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val url = pendingUpdateUrl ?: return@setOnClickListener
            binding.tvUpdateStatus.text = "Downloading update APK..."
            lifecycleScope.launch {
                UpdateChecker.downloadAndPromptInstall(this@MainActivity, url)
                    .onFailure { err ->
                        binding.tvUpdateStatus.text = "Download failed: ${err.message}"
                    }
            }
        }

        binding.btnThemeStealth.setOnClickListener { settings.themeKey = AppSettings.THEME_STEALTH }
        binding.btnThemeWine.setOnClickListener { settings.themeKey = AppSettings.THEME_WINE_RED }
        binding.btnThemeAmber.setOnClickListener { settings.themeKey = AppSettings.THEME_AMBER }
        binding.btnThemeMint.setOnClickListener { settings.themeKey = AppSettings.THEME_MINT }
        binding.btnThemeBlue.setOnClickListener { settings.themeKey = AppSettings.THEME_BLUE }
        binding.btnThemeAmoled.setOnClickListener { settings.themeKey = AppSettings.THEME_AMOLED }
    }

    private fun observeSettings() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    settings.themeFlow.collectLatest { key -> applyTheme(key) }
                }
                launch {
                    settings.vadFlow.collectLatest { binding.switchVad.isChecked = it }
                }
                launch {
                    settings.volumeKeyPttFlow.collectLatest { binding.switchVolumeMute.isChecked = it }
                }
                launch {
                    settings.windPresetFlow.collectLatest { preset -> updateWindPresetButtons(preset) }
                }
                launch {
                    settings.autoUpdateFlow.collectLatest { binding.switchAutoUpdate.isChecked = it }
                }
            }
        }
    }

    private fun applyTheme(key: String) {
        val theme = AppSettings.resolveTheme(key)
        val primary = ContextCompat.getColor(this, theme.accentPrimaryRes)
        val light = ContextCompat.getColor(this, theme.accentLightRes)
        val subtle = ContextCompat.getColor(this, theme.accentSubtleRes)
        val border = ContextCompat.getColor(this, theme.accentBorderRes)
        val cardBorder = ContextCompat.getColor(this, theme.borderColorRes)

        binding.btnTopAction.backgroundTintList = ColorStateList.valueOf(subtle)
        binding.btnTopAction.setTextColor(light)
        binding.btnTopAction.strokeColor = ColorStateList.valueOf(border)

        binding.btnToggleService.backgroundTintList = ColorStateList.valueOf(subtle)
        binding.btnToggleService.setTextColor(light)
        binding.btnToggleService.strokeColor = ColorStateList.valueOf(border)

        binding.btnSaveProfile.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnHostHotspot.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnAutoPairP2p.backgroundTintList = ColorStateList.valueOf(subtle)
        binding.btnAutoPairP2p.setTextColor(light)
        binding.btnAutoPairP2p.strokeColor = ColorStateList.valueOf(border)
        binding.btnScanBtP2p.backgroundTintList = ColorStateList.valueOf(subtle)
        binding.btnScanBtP2p.setTextColor(light)
        binding.btnScanBtP2p.strokeColor = ColorStateList.valueOf(border)
        binding.btnScanQrJoin.backgroundTintList = ColorStateList.valueOf(subtle)
        binding.btnScanQrJoin.setTextColor(light)
        binding.btnScanQrJoin.strokeColor = ColorStateList.valueOf(border)
        binding.btnCheckUpdates.backgroundTintList = ColorStateList.valueOf(subtle)
        binding.btnCheckUpdates.setTextColor(light)
        binding.btnCheckUpdates.strokeColor = ColorStateList.valueOf(border)

        listOf(
            binding.cardConnection,
            binding.cardVoiceControl,
            binding.cardPeers,
            binding.cardGroupDiscovery,
            binding.cardDiscoveredDevices,
            binding.cardProfile,
            binding.cardAudioSettings,
            binding.cardAppUpdates,
            binding.cardThemePicker
        ).forEach { card ->
            card.strokeColor = cardBorder
        }
    }

    private fun runUpdateCheck(silentIfUpToDate: Boolean) {
        binding.tvUpdateStatus.text = "Checking GitHub releases..."
        lifecycleScope.launch {
            when (val res = UpdateChecker.checkForUpdate(this@MainActivity)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    pendingUpdateUrl = res.apkUrl
                    binding.tvUpdateStatus.text = "Update v${res.latestVersion} available"
                    binding.btnInstallUpdate.visibility = View.VISIBLE
                    Toast.makeText(
                        this@MainActivity,
                        "OpenIntercom v${res.latestVersion} available",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                is UpdateCheckResult.UpToDate -> {
                    pendingUpdateUrl = null
                    binding.btnInstallUpdate.visibility = View.GONE
                    binding.tvUpdateStatus.text = "Up to date (v${res.currentVersion})"
                    if (!silentIfUpToDate) {
                        Toast.makeText(this@MainActivity, "Up to date", Toast.LENGTH_SHORT).show()
                    }
                }
                is UpdateCheckResult.Error -> {
                    binding.tvUpdateStatus.text = res.message
                }
            }
        }
    }

    private fun renderQrCode(payload: String?) {
        if (payload.isNullOrBlank()) {
            binding.ivHotspotQr.visibility = View.GONE
            binding.ivHotspotQr.setImageBitmap(null)
            return
        }
        val size = 512
        val matrix = runCatching {
            QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        }.getOrNull() ?: return
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        binding.ivHotspotQr.setImageBitmap(bmp)
        binding.ivHotspotQr.visibility = View.VISIBLE
    }

    private fun renderDiscoveredPeers(
        wifiPeers: List<P2pPeer>,
        btPeers: List<BtPeerDevice>,
    ) {
        binding.llDiscoveredPeers.removeAllViews()
        binding.tvDiscoveredEmpty.visibility =
            if (wifiPeers.isEmpty() && btPeers.isEmpty()) View.VISIBLE else View.GONE
        val theme = AppSettings.resolveTheme(settings.themeKey)
        val subtle = ContextCompat.getColor(this, theme.accentSubtleRes)
        val light = ContextCompat.getColor(this, theme.accentLightRes)
        val border = ContextCompat.getColor(this, theme.accentBorderRes)

        wifiPeers.forEach { peer ->
            val btn = MaterialButton(this).apply {
                text = "[Wi-Fi Direct] ${peer.name}  ·  ${peer.statusLabel}"
                textSize = 14f
                isAllCaps = false
                setTextColor(light)
                backgroundTintList = ColorStateList.valueOf(subtle)
                strokeColor = ColorStateList.valueOf(border)
                strokeWidth = 2
                cornerRadius = 24
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (50 * resources.displayMetrics.density).toInt()
                ).apply {
                    bottomMargin = (8 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    service?.connectToP2pDevice(peer.address)
                }
            }
            binding.llDiscoveredPeers.addView(btn)
        }

        btPeers.forEach { peer ->
            val btn = MaterialButton(this).apply {
                text = "[Bluetooth] ${peer.name}  ·  TAP TO LINK"
                textSize = 14f
                isAllCaps = false
                setTextColor(light)
                backgroundTintList = ColorStateList.valueOf(subtle)
                strokeColor = ColorStateList.valueOf(border)
                strokeWidth = 2
                cornerRadius = 24
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (50 * resources.displayMetrics.density).toInt()
                ).apply {
                    bottomMargin = (8 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    service?.connectToBtPeer(peer.address)
                }
            }
            binding.llDiscoveredPeers.addView(btn)
        }
    }

    private fun updateWindPresetButtons(preset: Int) {
        val theme = AppSettings.resolveTheme(settings.themeKey)
        val activeBg = ContextCompat.getColor(this, theme.accentPrimaryRes)
        val idleBg = ContextCompat.getColor(this, theme.accentSubtleRes)
        val activeText = ContextCompat.getColor(this, R.color.on_primary)
        val idleText = ContextCompat.getColor(this, R.color.text_secondary)
        val buttons = listOf(binding.btnWindCalm, binding.btnWindCity, binding.btnWindHighway)
        buttons.forEachIndexed { idx, btn ->
            val selected = idx == preset
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) activeBg else idleBg)
            btn.setTextColor(if (selected) activeText else idleText)
        }
    }

    private fun renderState(state: IntercomUiState) {
        val theme = AppSettings.resolveTheme(settings.themeKey)
        val primary = ContextCompat.getColor(this, theme.accentPrimaryRes)
        val connectedColor = ContextCompat.getColor(this, R.color.status_connected)
        val scanningColor = ContextCompat.getColor(this, R.color.status_scanning)
        val disconnectedColor = ContextCompat.getColor(this, R.color.status_disconnected)

        val dotColor = when {
            !state.running -> disconnectedColor
            state.peers.isEmpty() -> scanningColor
            else -> connectedColor
        }
        binding.viewTopStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.viewCardStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        binding.tvTopStatusLabel.text = when {
            !state.running -> "OFFLINE"
            state.peers.isEmpty() -> "SEARCHING"
            else -> "CONNECTED"
        }

        binding.tvAudioRouteBadge.text = state.btDeviceName.uppercase()

        binding.tvVadStateBadge.text = when {
            !state.running -> "IDLE"
            state.muted -> "MANUAL MUTE"
            !state.vadEnabled -> "OPEN MIC"
            state.vadTransmitting -> "SPEAKING"
            else -> "AUTO-MUTED"
        }
        binding.tvVadStateBadge.setTextColor(
            when {
                !state.running -> ContextCompat.getColor(this, R.color.text_secondary)
                state.muted -> disconnectedColor
                state.vadTransmitting || !state.vadEnabled -> connectedColor
                else -> scanningColor
            }
        )

        if (!state.running) {
            binding.tvConnectionHeadline.text = "Disconnected"
            binding.tvConnectionSub.text = "Tap Start to open full-duplex channel"
            binding.btnToggleService.text = "Start"
            binding.btnTopAction.text = "START"
            binding.btnGloveHero.text = "START INTERCOM"
            binding.btnGloveHero.backgroundTintList = ColorStateList.valueOf(primary)
        } else {
            val count = state.peers.size
            binding.tvConnectionHeadline.text = if (count == 0) {
                "Searching for riders..."
            } else {
                "Connected · $count rider${if (count == 1) "" else "s"}"
            }
            binding.tvConnectionSub.text = "Profile: ${settings.callsign} · Zero-signup P2P"
            binding.btnToggleService.text = "Stop"
            binding.btnTopAction.text = if (state.muted) "TALK" else "MUTE"
            binding.btnGloveHero.text = if (state.muted) "MUTED · TAP TO TALK" else "TALKING · TAP TO MUTE"
            binding.btnGloveHero.backgroundTintList = ColorStateList.valueOf(
                if (state.muted) disconnectedColor else connectedColor
            )
        }

        binding.tvPeersList.text = if (state.peers.isEmpty()) {
            "No riders discovered yet. Connect on same Wi-Fi or Hotspot."
        } else {
            state.peers.joinToString("\n") { peer ->
                val stateLabel = when {
                    peer.reconnecting -> "RECONNECTING"
                    peer.muted -> "MUTED"
                    else -> "LIVE"
                }
                "${peer.callsign}  ·  ${peer.transport}  ·  $stateLabel"
            }
        }
    }

    private fun startOrToggleIntercom() {
        if (!hasRequiredPermissions()) {
            requestRequiredPermissions()
            return
        }
        val intent = Intent(this, IntercomService::class.java).apply {
            action = IntercomService.ACTION_START
            putExtra(IntercomService.EXTRA_CALLSIGN, settings.callsign)
            putExtra(IntercomService.EXTRA_PIN, settings.roomPin)
            putExtra(IntercomService.EXTRA_VAD, settings.isVadEnabled)
            putExtra(IntercomService.EXTRA_WIND_PRESET, settings.windPreset)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requiredPermissions(): Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
    }.toTypedArray()

    private fun hasRequiredPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        permissionLauncher.launch(requiredPermissions())
    }

    private fun updatePermissionBadge() {
        binding.tvPermsBadge.visibility = if (hasRequiredPermissions()) View.GONE else View.VISIBLE
    }
}
