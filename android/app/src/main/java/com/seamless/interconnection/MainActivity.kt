package com.seamless.interconnection

import android.Manifest
import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity(), BleClientListener {

    private lateinit var app: SeamlessApp
    private lateinit var bleManager: BleClientManager
    private lateinit var tvStatus: TextView
    private lateinit var tvDeviceInfo: TextView
    private lateinit var tvKeepAliveStatus: TextView
    private lateinit var btnBatteryWhitelist: Button
    private lateinit var btnAutoStart: Button
    private lateinit var btnScan: Button
    private lateinit var btnReconnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var lvDevices: ListView
    private lateinit var tvClipboardPreview: TextView
    private lateinit var btnSendClipboard: Button
    private lateinit var btnAddTile: Button
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var tvClearLog: TextView

    private val discoveredDevices = mutableListOf<DiscoveredDevice>()
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private var isScanningUi = false
    private var pendingAction: (() -> Unit)? = null
    private val bgFinishHandler = Handler(Looper.getMainLooper())
    private val bgFinishRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            app.recordLog("[主界面] 退居后台满 30 秒，自动销毁并移除多任务卡片")
            Log.i(TAG, "MainActivity background timeout (30s), calling finishAndRemoveTask()")
            finishAndRemoveTask()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val allGranted = result.values.all { it }
        if (allGranted) {
            app.recordLog("蓝牙权限已授予")
            BleKeepAliveService.startIfPermitted(this, "主界面授权完成")
            refreshKeepAliveStatus()
            pendingAction?.invoke()
        } else {
            app.recordLog("权限被拒绝：$result")
            val denied = result.filterValues { !it }.keys
            val permanentlyDenied = denied.any {
                !ActivityCompat.shouldShowRequestPermissionRationale(this, it)
            }
            if (permanentlyDenied) {
                app.recordLog("蓝牙权限已被系统禁止弹窗，跳转应用详情页引导开启「附近设备」")
                Toast.makeText(this, "请在权限管理中开启「附近设备」权限", Toast.LENGTH_LONG).show()
                openAppDetailsSettings()
            } else {
                Toast.makeText(this, "需要蓝牙权限才能扫描和连接设备", Toast.LENGTH_SHORT).show()
            }
        }
        pendingAction = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            app.recordLog("通知权限已授予（磁贴投送将走零遮挡模式）")
        } else {
            app.recordLog("通知权限未授予（磁贴投送将自动降级为前台等回执模式）")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        app = application as SeamlessApp
        bleManager = app.bleManager

        tvStatus = findViewById(R.id.tvStatus)
        tvDeviceInfo = findViewById(R.id.tvDeviceInfo)
        tvKeepAliveStatus = findViewById(R.id.tvKeepAliveStatus)
        btnBatteryWhitelist = findViewById(R.id.btnBatteryWhitelist)
        btnAutoStart = findViewById(R.id.btnAutoStart)
        btnScan = findViewById(R.id.btnScan)
        btnReconnect = findViewById(R.id.btnReconnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        lvDevices = findViewById(R.id.lvDevices)
        tvClipboardPreview = findViewById(R.id.tvClipboardPreview)
        btnSendClipboard = findViewById(R.id.btnSendClipboard)
        btnAddTile = findViewById(R.id.btnAddTile)
        tvLog = findViewById(R.id.tvLog)
        svLog = findViewById(R.id.svLog)
        tvClearLog = findViewById(R.id.tvClearLog)

        deviceAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        lvDevices.adapter = deviceAdapter

        btnScan.setOnClickListener {
            runWithBlePermissions {
                if (isScanningUi) {
                    bleManager.stopScan()
                    isScanningUi = false
                    btnScan.text = "扫描设备"
                } else {
                    if (!bleManager.isBluetoothEnabled()) {
                        Toast.makeText(this, "请先开启系统蓝牙", Toast.LENGTH_SHORT).show()
                        return@runWithBlePermissions
                    }
                    bleManager.startScan()
                    isScanningUi = true
                    btnScan.text = "停止扫描"
                }
            }
        }

        btnReconnect.setOnClickListener {
            runWithBlePermissions {
                isScanningUi = false
                btnScan.text = "扫描设备"
                bleManager.reconnectLastBonded()
            }
        }

        btnDisconnect.setOnClickListener {
            isScanningUi = false
            btnScan.text = "扫描设备"
            bleManager.disconnect()
        }

        lvDevices.setOnItemClickListener { _, _, position, _ ->
            val item = discoveredDevices.getOrNull(position) ?: return@setOnItemClickListener
            runWithBlePermissions {
                isScanningUi = false
                btnScan.text = "扫描设备"
                bleManager.connectOrPair(item.device)
            }
        }

        btnSendClipboard.setOnClickListener {
            val text = ClipboardHelper.readLatestText(this)
            if (text == null) {
                tvClipboardPreview.text = "最新剪贴板：（空）"
                app.recordLog("[前台投送] 剪贴板为空")
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val byteLen = text.toByteArray(Charsets.UTF_8).size
            tvClipboardPreview.text = "最新剪贴板 ($byteLen B)：$text"
            app.recordLog("[前台投送] 读取剪贴板 ($byteLen B): $text")
            if (!bleManager.sendText(text)) {
                Toast.makeText(this, "BLE 通道未就绪，请先连接电脑", Toast.LENGTH_SHORT).show()
            }
        }

        btnAddTile.setOnClickListener {
            requestAddQuickSettingsTile()
        }

        btnBatteryWhitelist.setOnClickListener {
            openPowerSaverOrBatteryWhitelist()
        }

        btnAutoStart.setOnClickListener {
            openHyperOsAutoStartSettings()
        }

        tvClearLog.setOnClickListener {
            app.clearLogs()
            tvLog.text = ""
        }

        restoreUiSnapshot()
        requestNotificationPermissionOnceIfNeeded()
        handleIntentPermissionRequest(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentPermissionRequest(intent)
    }

    private fun handleIntentPermissionRequest(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_REQUEST_BLE_PERMISSION, false) == true) {
            intent.removeExtra(EXTRA_REQUEST_BLE_PERMISSION)
            app.recordLog("[主界面] 收到磁贴跳转，自动引导蓝牙权限授权")
            runWithBlePermissions {
                BleKeepAliveService.startIfPermitted(this, "磁贴跳转授权")
                refreshKeepAliveStatus()
            }
        }
    }

    private fun requestNotificationPermissionOnceIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val prefs = getSharedPreferences(BleConstants.PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_NOTIFICATION, false)) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        prefs.edit().putBoolean(KEY_ASKED_NOTIFICATION, true).apply()
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        bgFinishHandler.removeCallbacks(bgFinishRunnable)
        app.attachUiListener(this)
        restoreUiSnapshot()
    }

    override fun onResume() {
        super.onResume()
        if (BleKeepAliveService.hasBluetoothConnectPermission(this)) {
            BleKeepAliveService.startIfPermitted(this, "主界面onResume")
        }
        refreshKeepAliveStatus()
    }

    override fun onStop() {
        app.attachUiListener(null)
        if (!isFinishing && !isChangingConfigurations) {
            bgFinishHandler.removeCallbacks(bgFinishRunnable)
            bgFinishHandler.postDelayed(bgFinishRunnable, AUTO_FINISH_BG_DELAY_MS)
        }
        super.onStop()
    }

    override fun onDestroy() {
        bgFinishHandler.removeCallbacks(bgFinishRunnable)
        super.onDestroy()
    }

    private fun refreshKeepAliveStatus() {
        val fgsText = if (BleKeepAliveService.isRunning) "运行中" else "未运行"
        val batteryOk = BleKeepAliveService.isIgnoringBatteryOptimizations(this)
        val batteryText = if (batteryOk) "已开启" else "未开启"
        tvKeepAliveStatus.text = "前台服务：$fgsText | 电池白名单：$batteryText"
        btnBatteryWhitelist.text = if (batteryOk) "省电策略(已开)" else "省电无限制"
    }

    @SuppressLint("BatteryLife")
    private fun openPowerSaverOrBatteryWhitelist() {
        // 优先尝试直达 HyperOS 本应用「省电策略」页面（选择“无限制”一步打通白名单与防冻结）
        val hyperOsPowerIntent = Intent().apply {
            component = ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
            )
            putExtra("package_name", packageName)
            putExtra("package_label", getString(R.string.app_name))
        }
        try {
            app.recordLog("[保活引导] 跳转 HyperOS 省电策略页，请选择「无限制」")
            startActivity(hyperOsPowerIntent)
            return
        } catch (_: Exception) {
            // 非小米/HyperOS 或目标页不可用，降级走 Android 标准电池优化白名单
        }

        if (BleKeepAliveService.isIgnoringBatteryOptimizations(this)) {
            Toast.makeText(this, "已加入系统电池优化白名单", Toast.LENGTH_SHORT).show()
            refreshKeepAliveStatus()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            app.recordLog("[保活引导] 拉起系统电池优化白名单申请")
            startActivity(intent)
        } catch (e: Exception) {
            app.recordLog("[保活引导] 电池白名单直接申请失败(${e.message})，跳转应用详情页")
            openAppDetailsSettings()
        }
    }

    private fun openHyperOsAutoStartSettings() {
        val autoStartIntent = Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            )
        }
        try {
            app.recordLog("[保活引导] 跳转 HyperOS 自启动管理页，请开启本应用自启动")
            startActivity(autoStartIntent)
        } catch (e: Exception) {
            app.recordLog("[保活引导] 跳转自启动页失败(${e.message})，降级跳转应用详情页")
            openAppDetailsSettings()
        }
    }

    private fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "请手动前往系统设置开启省电无限制与自启动", Toast.LENGTH_LONG).show()
        }
    }

    private fun restoreUiSnapshot() {
        val st = app.lastUiState
        onStateChanged(st.stateText, st.deviceName, st.address, st.bondState, st.mtu)
        onDevicesUpdated(app.lastDiscoveredDevices)
        tvLog.text = app.getLogSnapshot()
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            if (sbm == null) {
                Toast.makeText(this, "系统不支持快捷磁贴弹窗，请下拉面板手动编辑添加", Toast.LENGTH_LONG).show()
                return
            }
            val component = ComponentName(this, SendClipboardTileService::class.java)
            val icon = Icon.createWithResource(this, R.drawable.ic_tile_send)
            sbm.requestAddTileService(
                component,
                "投送剪贴板",
                icon,
                mainExecutor,
            ) { resultCode ->
                val desc = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "快捷磁贴已添加到下拉面板"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "快捷磁贴已在下拉面板中"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "用户取消添加快捷磁贴"
                    else -> "添加磁贴返回码: $resultCode"
                }
                app.recordLog("[磁贴] $desc")
                Toast.makeText(this, desc, Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "请下拉系统快捷面板，点击编辑并将「投送剪贴板」拖入面板", Toast.LENGTH_LONG).show()
        }
    }

    override fun onLog(message: String) {
        tvLog.append("$message\n")
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onStateChanged(
        stateText: String,
        deviceName: String?,
        address: String?,
        bondState: Int?,
        mtu: Int?,
    ) {
        tvStatus.text = "状态：$stateText"
        val devLabel = if (address != null) "${deviceName ?: "(未命名)"} ($address)" else "未选择"
        val bondLabel = BleClientManager.bondStateName(bondState)
        val mtuLabel = mtu?.let { "$it B" } ?: "-"
        tvDeviceInfo.text = "目标设备：$devLabel | 配对状态：$bondLabel | MTU：$mtuLabel"
    }

    override fun onDevicesUpdated(devices: List<DiscoveredDevice>) {
        discoveredDevices.clear()
        discoveredDevices.addAll(devices)
        val rows = devices.map { d ->
            val bond = BleClientManager.bondStateName(d.bondState)
            "${d.name}  [${d.rssi} dBm]  $bond\n${d.address} | Data: ${d.serviceDataHex}"
        }
        deviceAdapter.clear()
        deviceAdapter.addAll(rows)
        deviceAdapter.notifyDataSetChanged()
    }

    override fun onMessageReceived(text: String, byteLength: Int) {
        // 日志已由 SeamlessApp 统一记录并回调 onLog
    }

    override fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int) {
        // 日志已由 SeamlessApp 统一记录并回调 onLog
    }

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }

    private fun runWithBlePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val AUTO_FINISH_BG_DELAY_MS = 30_000L
        const val EXTRA_REQUEST_BLE_PERMISSION = "extra_request_ble_permission"
        private const val KEY_ASKED_NOTIFICATION = "asked_notification_permission"
    }
}
