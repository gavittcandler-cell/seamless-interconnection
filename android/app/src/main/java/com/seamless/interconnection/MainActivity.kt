package com.seamless.interconnection

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), BleClientListener {

    private lateinit var bleManager: BleClientManager
    private lateinit var tvStatus: TextView
    private lateinit var tvDeviceInfo: TextView
    private lateinit var btnScan: Button
    private lateinit var btnReconnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var lvDevices: ListView
    private lateinit var etMessage: EditText
    private lateinit var btnSend: Button
    private lateinit var tvLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var tvClearLog: TextView

    private val discoveredDevices = mutableListOf<DiscoveredDevice>()
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private var isScanningUi = false
    private var pendingAction: (() -> Unit)? = null

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val allGranted = result.values.all { it }
        if (allGranted) {
            appendLog("蓝牙权限已授予")
            pendingAction?.invoke()
        } else {
            appendLog("权限被拒绝：$result")
            Toast.makeText(this, "需要蓝牙权限才能扫描和连接设备", Toast.LENGTH_SHORT).show()
        }
        pendingAction = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvDeviceInfo = findViewById(R.id.tvDeviceInfo)
        btnScan = findViewById(R.id.btnScan)
        btnReconnect = findViewById(R.id.btnReconnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        lvDevices = findViewById(R.id.lvDevices)
        etMessage = findViewById(R.id.etMessage)
        btnSend = findViewById(R.id.btnSend)
        tvLog = findViewById(R.id.tvLog)
        svLog = findViewById(R.id.svLog)
        tvClearLog = findViewById(R.id.tvClearLog)

        deviceAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        lvDevices.adapter = deviceAdapter

        bleManager = BleClientManager(applicationContext, this)
        bleManager.register()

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

        btnSend.setOnClickListener {
            val text = etMessage.text.toString()
            if (text.isEmpty()) {
                Toast.makeText(this, "请输入要发送的文本", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            bleManager.sendText(text)
        }

        tvClearLog.setOnClickListener {
            tvLog.text = ""
        }

        appendLog("M1 验证 App 已启动（Service=0xFFF0, Char=0xFFF1）")
    }

    override fun onDestroy() {
        bleManager.release()
        super.onDestroy()
    }

    override fun onLog(message: String) {
        appendLog(message)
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
        appendLog("[电脑 -> 手机] ($byteLength B): $text")
    }

    override fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int) {
        val tag = if (success) "成功" else "失败(status=$status)"
        appendLog("[手机 -> 电脑] ($byteLength B) $tag: $text")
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

    private fun appendLog(line: String) {
        val ts = timeFormat.format(Date())
        tvLog.append("[$ts] $line\n")
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
    }
}
