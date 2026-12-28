package com.seamless.interconnection

import android.Manifest
import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.TransitionManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.snackbar.Snackbar
import com.seamless.interconnection.UiMotion.applyTactilePress
import com.seamless.interconnection.UiMotion.performLightTapHaptic
import com.seamless.interconnection.UiMotion.startBreathingPulse
import com.seamless.interconnection.UiMotion.stopBreathingPulse

class MainActivity : AppCompatActivity(), BleClientListener {

    private enum class Screen {
        HOME,
        SETTINGS,
        LOGS,
    }

    private enum class StatusCategory {
        READY,
        BUSY,
        WARN,
        IDLE,
    }

    private data class PairedDeviceUi(
        val address: String,
        val name: String,
        val statusCategory: StatusCategory,
        val statusText: String,
        val shortBadgeText: String,
        val bondState: Int?,
        val mtu: Int?,
        val isActiveTarget: Boolean,
        val isSavedInApp: Boolean,
    )

    private lateinit var app: SeamlessApp
    private lateinit var bleManager: BleClientManager

    private lateinit var rootCoordinator: CoordinatorLayout
    private lateinit var screenContainer: FrameLayout
    private lateinit var viewHome: ViewGroup
    private lateinit var viewSettings: ViewGroup
    private lateinit var viewLogs: ViewGroup

    // 首页控件
    private lateinit var homeHeaderContainer: ViewGroup
    private lateinit var homeTopBar: View
    private lateinit var btnTopAdd: ImageButton
    private lateinit var btnOpenSearch: ImageButton
    private lateinit var btnOpenSettings: ImageButton
    private lateinit var vSettingsBadgeDot: View
    private lateinit var searchContainer: View
    private lateinit var btnSearchBack: ImageButton
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton
    private lateinit var homeScroll: NestedScrollView
    private lateinit var homeContentColumn: LinearLayout
    private lateinit var tvPairedSectionHeader: TextView
    private lateinit var layoutPendingPairingSection: LinearLayout
    private lateinit var rowPendingPairing: View
    private lateinit var vPendingAccentStrip: View
    private lateinit var tvPendingDeviceName: TextView
    private lateinit var vPendingStatusDot: View
    private lateinit var tvPendingDeviceStatus: TextView
    private lateinit var tvBluetoothOffBadge: TextView
    private lateinit var rvPairedDevices: RecyclerView
    private lateinit var cardEmptyState: View
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySubtitle: TextView
    private lateinit var btnEmptyScan: MaterialButton

    // 设置页控件
    private lateinit var settingsTopBar: View
    private lateinit var btnSettingsBack: ImageButton
    private lateinit var settingsScroll: NestedScrollView
    private lateinit var tvFgsStatusBadge: TextView
    private lateinit var rowBatteryWhitelist: View
    private lateinit var tvBatteryStatusBadge: TextView
    private lateinit var rowAutoStart: View
    private lateinit var rowAddTile: View
    private lateinit var rowOpenLogs: View

    // 日志页控件
    private lateinit var logsTopBar: View
    private lateinit var btnLogsBack: ImageButton
    private lateinit var btnClearLog: MaterialButton
    private lateinit var logTerminalWrapper: View
    private lateinit var svLog: ScrollView
    private lateinit var tvLog: TextView

    private lateinit var pairedAdapter: PairedDeviceAdapter
    private var currentScreen: Screen = Screen.HOME
    private var searchQuery: String = ""
    private var currentPendingPairing: PendingPairingState? = null
    private var isScanningUi: Boolean = false
    private var fgsStartingGrace: Boolean = false
    private var awaitingBatterySettingsReturn: Boolean = false
    private var batteryBeforeSettingsJump: Boolean? = null
    private var batteryRecheckRemaining: Int = 0
    private var pendingAction: (() -> Unit)? = null

    private var pairedDevicesList: List<PairedDeviceUi> = emptyList()
    private var latestDiscoveredDevices: List<DiscoveredDevice> = emptyList()

    // 活跃抽屉引用（用于实时同步状态变化）
    private var detailDialog: BottomSheetDialog? = null
    private var detailViews: DetailSheetViews? = null
    private var detailTargetAddress: String? = null
    private var detailInlineFeedback: Pair<StatusCategory, String>? = null
    private var detailLastStateKey: String? = null
    private val detailFeedbackHideRunnable = Runnable {
        detailInlineFeedback = null
        val activeViews = detailViews ?: return@Runnable
        val latest = findPairedDeviceByAddress(detailTargetAddress) ?: return@Runnable
        renderDetailInlineFeedback(activeViews, latest)
    }
    private var pendingDialog: BottomSheetDialog? = null
    private var pendingViews: PendingSheetViews? = null
    private var scanDialog: BottomSheetDialog? = null
    private var scanViews: ScanSheetViews? = null
    private var scannedAdapter: ScannedDeviceAdapter? = null
    private var scanNoNewDeviceHintRunnable: Runnable? = null

    private val bgFinishHandler = Handler(Looper.getMainLooper())
    private val fgsGraceRunnable = Runnable {
        fgsStartingGrace = false
        if (!isFinishing && !isDestroyed) {
            refreshKeepAliveUi(animated = true)
        }
    }
    private val batteryRecheckRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val currentBatteryOk = BleKeepAliveService.isIgnoringBatteryOptimizations(this@MainActivity)
            refreshKeepAliveUi(animated = true)
            batteryRecheckRemaining--
            val changed = batteryBeforeSettingsJump != null && currentBatteryOk != batteryBeforeSettingsJump
            if (!changed && batteryRecheckRemaining > 0) {
                bgFinishHandler.postDelayed(this, BATTERY_RECHECK_INTERVAL_MS)
            } else {
                batteryRecheckRemaining = 0
                batteryBeforeSettingsJump = null
            }
        }
    }
    private val bgFinishRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            app.recordLog("[主界面] 退居后台满 30 秒，自动销毁并移除多任务卡片")
            Log.i(TAG, "MainActivity background timeout (30s), calling finishAndRemoveTask()")
            finishAndRemoveTask()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val allGranted = result.values.all { it }
        if (allGranted) {
            app.recordLog("蓝牙权限已授予")
            BleKeepAliveService.startIfPermitted(this, "主界面授权完成")
            refreshKeepAliveUi(animated = true)
            pendingAction?.invoke()
        } else {
            app.recordLog("权限被拒绝：$result")
            val denied = result.filterValues { !it }.keys
            val permanentlyDenied = denied.any {
                !ActivityCompat.shouldShowRequestPermissionRationale(this, it)
            }
            if (permanentlyDenied) {
                app.recordLog("蓝牙权限已被系统禁止弹窗，跳转应用详情页引导开启「附近设备」")
                showSnackbar("请在权限管理中开启「附近设备」权限", Snackbar.LENGTH_LONG)
                openAppDetailsSettings()
            } else {
                showSnackbar("需要蓝牙权限才能扫描和连接设备")
            }
        }
        pendingAction = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            app.recordLog("通知权限已授予（磁贴投送将走零遮挡模式）")
        } else {
            app.recordLog("通知权限未授予（磁贴投送将自动降级为前台等回执模式）")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 关闭三键导航栏的系统强制半透明遮罩，让页面底色自然透出到导航键下方
            window.isNavigationBarContrastEnforced = false
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        app = application as SeamlessApp
        bleManager = app.bleManager

        bindViews()
        setupEdgeToEdgeInsets()
        setupPairedList()
        setupClickListeners()
        setupBackNavigation()

        restoreUiSnapshot()
        requestNotificationPermissionOnceIfNeeded()
        handleIntentPermissionRequest(intent)
    }

    private fun bindViews() {
        rootCoordinator = findViewById(R.id.rootCoordinator)
        screenContainer = findViewById(R.id.screenContainer)
        viewHome = findViewById(R.id.viewHome)
        viewSettings = findViewById(R.id.viewSettings)
        viewLogs = findViewById(R.id.viewLogs)

        homeHeaderContainer = findViewById(R.id.homeHeaderContainer)
        homeTopBar = findViewById(R.id.homeTopBar)
        btnTopAdd = findViewById(R.id.btnTopAdd)
        btnOpenSearch = findViewById(R.id.btnOpenSearch)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        vSettingsBadgeDot = findViewById(R.id.vSettingsBadgeDot)
        searchContainer = findViewById(R.id.searchContainer)
        btnSearchBack = findViewById(R.id.btnSearchBack)
        etSearch = findViewById(R.id.etSearch)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        homeScroll = findViewById(R.id.homeScroll)
        homeContentColumn = findViewById(R.id.homeContentColumn)
        tvPairedSectionHeader = findViewById(R.id.tvPairedSectionHeader)
        layoutPendingPairingSection = findViewById(R.id.layoutPendingPairingSection)
        rowPendingPairing = findViewById(R.id.rowPendingPairing)
        vPendingAccentStrip = findViewById(R.id.vPendingAccentStrip)
        tvPendingDeviceName = findViewById(R.id.tvPendingDeviceName)
        vPendingStatusDot = findViewById(R.id.vPendingStatusDot)
        tvPendingDeviceStatus = findViewById(R.id.tvPendingDeviceStatus)
        tvBluetoothOffBadge = findViewById(R.id.tvBluetoothOffBadge)
        rvPairedDevices = findViewById(R.id.rvPairedDevices)
        cardEmptyState = findViewById(R.id.cardEmptyState)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptySubtitle = findViewById(R.id.tvEmptySubtitle)
        btnEmptyScan = findViewById(R.id.btnEmptyScan)

        settingsTopBar = findViewById(R.id.settingsTopBar)
        btnSettingsBack = findViewById(R.id.btnSettingsBack)
        settingsScroll = findViewById(R.id.settingsScroll)
        tvFgsStatusBadge = findViewById(R.id.tvFgsStatusBadge)
        rowBatteryWhitelist = findViewById(R.id.rowBatteryWhitelist)
        tvBatteryStatusBadge = findViewById(R.id.tvBatteryStatusBadge)
        rowAutoStart = findViewById(R.id.rowAutoStart)
        rowAddTile = findViewById(R.id.rowAddTile)
        rowOpenLogs = findViewById(R.id.rowOpenLogs)

        logsTopBar = findViewById(R.id.logsTopBar)
        btnLogsBack = findViewById(R.id.btnLogsBack)
        btnClearLog = findViewById(R.id.btnClearLog)
        logTerminalWrapper = findViewById(R.id.logTerminalWrapper)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)
    }

    private fun setupEdgeToEdgeInsets() {
        val homeTopBase = homeTopBar.paddingTop
        val searchTopBase = searchContainer.paddingTop
        val settingsTopBase = settingsTopBar.paddingTop
        val logsTopBase = logsTopBar.paddingTop
        val homeBottomBase = homeScroll.paddingBottom
        val settingsBottomBase = settingsScroll.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootCoordinator) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(sysBars.bottom, ime.bottom)

            homeTopBar.updatePadding(top = homeTopBase + sysBars.top)
            searchContainer.updatePadding(top = searchTopBase + sysBars.top)
            settingsTopBar.updatePadding(top = settingsTopBase + sysBars.top)
            logsTopBar.updatePadding(top = logsTopBase + sysBars.top)

            homeScroll.updatePadding(bottom = homeBottomBase + bottomInset)
            settingsScroll.updatePadding(bottom = settingsBottomBase + sysBars.bottom)
            // 日志滑动窗口严格止步于底部导航键上边界，与导航键隔离
            logTerminalWrapper.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = sysBars.bottom
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootCoordinator)
    }

    private fun setupPairedList() {
        pairedAdapter = PairedDeviceAdapter(
            onCardClick = { device ->
                openDeviceDetailSheet(device)
            },
        )
        rvPairedDevices.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = pairedAdapter
            // 禁用默认 ItemAnimator，避免与父容器 TransitionManager 叠加触发 tmpDetached 异常或状态闪烁
            itemAnimator = null
        }
    }

    private fun setupClickListeners() {
        // 触感微回弹
        btnEmptyScan.applyTactilePress(0.96f)

        btnTopAdd.setOnClickListener {
            it.performLightTapHaptic()
            openScanSheetWithPermissions()
        }

        btnOpenSearch.setOnClickListener {
            it.performLightTapHaptic()
            setSearchBarVisible(true)
        }

        btnSearchBack.setOnClickListener {
            it.performLightTapHaptic()
            setSearchBarVisible(false)
        }

        btnClearSearch.setOnClickListener {
            it.performLightTapHaptic()
            etSearch.setText("")
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                btnClearSearch.isVisible = searchQuery.isNotEmpty()
                renderPairedList(animated = true)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnOpenSettings.setOnClickListener {
            it.performLightTapHaptic()
            navigateTo(Screen.SETTINGS, forward = true)
        }

        rowPendingPairing.setOnClickListener {
            val p = currentPendingPairing ?: return@setOnClickListener
            it.performLightTapHaptic()
            openPendingPairingSheet(p)
        }

        btnEmptyScan.setOnClickListener {
            it.performLightTapHaptic()
            openScanSheetWithPermissions()
        }

        btnSettingsBack.setOnClickListener {
            it.performLightTapHaptic()
            navigateTo(Screen.HOME, forward = false)
        }

        rowBatteryWhitelist.setOnClickListener {
            it.performLightTapHaptic()
            openPowerSaverOrBatteryWhitelist()
        }

        rowAutoStart.setOnClickListener {
            it.performLightTapHaptic()
            openHyperOsAutoStartSettings()
        }

        rowAddTile.setOnClickListener {
            it.performLightTapHaptic()
            requestAddQuickSettingsTile()
        }

        rowOpenLogs.setOnClickListener {
            it.performLightTapHaptic()
            navigateTo(Screen.LOGS, forward = true)
        }

        btnLogsBack.setOnClickListener {
            it.performLightTapHaptic()
            navigateTo(Screen.SETTINGS, forward = false)
        }

        btnClearLog.setOnClickListener {
            it.performLightTapHaptic()
            app.clearLogs()
            tvLog.text = ""
            showSnackbar("运行日志已清空")
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    currentScreen == Screen.LOGS -> navigateTo(Screen.SETTINGS, forward = false)
                    currentScreen == Screen.SETTINGS -> navigateTo(Screen.HOME, forward = false)
                    searchContainer.isVisible -> setSearchBarVisible(false)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    private fun navigateTo(target: Screen, forward: Boolean) {
        if (currentScreen == target) return
        if (currentScreen == Screen.HOME && searchContainer.isVisible) {
            hideKeyboard(etSearch)
        }
        TransitionManager.beginDelayedTransition(
            screenContainer,
            UiMotion.createSharedAxisTransition(forward),
        )
        viewHome.isVisible = target == Screen.HOME
        viewSettings.isVisible = target == Screen.SETTINGS
        viewLogs.isVisible = target == Screen.LOGS
        currentScreen = target

        if (target == Screen.SETTINGS) {
            refreshKeepAliveUi(animated = false)
        }
        if (target == Screen.LOGS) {
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun setSearchBarVisible(visible: Boolean) {
        if (searchContainer.isVisible == visible) return
        TransitionManager.beginDelayedTransition(
            homeHeaderContainer,
            UiMotion.createSmoothLayoutTransition(180L),
        )
        homeTopBar.isVisible = !visible
        searchContainer.isVisible = visible
        if (visible) {
            btnClearSearch.isVisible = etSearch.text.isNotEmpty()
            etSearch.requestFocus()
            etSearch.post { showKeyboard(etSearch) }
        } else {
            if (etSearch.text.isNotEmpty()) {
                etSearch.setText("")
            }
            searchQuery = ""
            hideKeyboard(etSearch)
            renderPairedList(animated = true)
        }
    }

    private fun openDeviceDetailSheet(device: PairedDeviceUi) {
        if (detailDialog?.isShowing == true) return
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_Seamless_BottomSheetDialog)
        val content = LayoutInflater.from(this).inflate(R.layout.sheet_device_detail, null)
        dialog.setContentView(content)

        val rootView = content.findViewById<View>(R.id.sheetDetailRoot)

        val views = DetailSheetViews(
            root = rootView,
            iconContainer = content.findViewById(R.id.detailIconContainer),
            ivIcon = content.findViewById(R.id.ivDetailDeviceIcon),
            tvName = content.findViewById(R.id.tvDetailName),
            tvAddress = content.findViewById(R.id.tvDetailAddress),
            tvStatusBadge = content.findViewById(R.id.tvDetailStatusBadge),
            layoutInlineFeedback = content.findViewById(R.id.layoutDetailInlineFeedback),
            ivFeedbackIcon = content.findViewById(R.id.ivDetailFeedbackIcon),
            tvFeedbackText = content.findViewById(R.id.tvDetailFeedbackText),
            tvBond = content.findViewById(R.id.tvDetailBond),
            tvMtu = content.findViewById(R.id.tvDetailMtu),
            btnSend = content.findViewById(R.id.btnDetailSend),
            btnDisconnect = content.findViewById(R.id.btnDetailDisconnect),
            vDangerDivider = content.findViewById(R.id.vDetailDangerDivider),
            btnRemove = content.findViewById(R.id.btnDetailRemove),
        )

        views.btnSend.applyTactilePress(0.97f)
        views.btnDisconnect.applyTactilePress(0.96f)

        views.btnSend.setOnClickListener {
            it.performLightTapHaptic()
            val latest = findPairedDeviceByAddress(device.address) ?: device
            if (latest.isActiveTarget && latest.statusCategory == StatusCategory.READY) {
                sendClipboardFromUi(latest.address)
            } else {
                connectSavedDeviceFromUi(latest.address, latest.name)
            }
        }

        views.btnDisconnect.setOnClickListener {
            it.performLightTapHaptic()
            val latest = findPairedDeviceByAddress(device.address) ?: device
            isScanningUi = false
            bleManager.disconnect(device.address)
            if (latest.isActiveTarget && latest.statusCategory == StatusCategory.BUSY) {
                // 连接中点击「取消连接」停留在抽屉内，由状态回调切回未连接态
                clearDetailInlineFeedback()
            } else {
                dialog.dismiss()
                showSnackbar("已手动断开连接")
            }
        }

        views.btnRemove.setOnClickListener {
            it.performLightTapHaptic()
            bleManager.removeSavedDevice(device.address)
            dialog.dismiss()
            showSnackbar("已从设备列表中移除 ${device.name}")
        }

        detailInlineFeedback = null
        detailLastStateKey = null
        bindDetailSheet(views, device)

        dialog.setOnDismissListener {
            bgFinishHandler.removeCallbacks(detailFeedbackHideRunnable)
            detailInlineFeedback = null
            detailLastStateKey = null
            detailDialog = null
            detailViews = null
            detailTargetAddress = null
        }

        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        detailDialog = dialog
        detailViews = views
        detailTargetAddress = device.address
        applyBottomSheetSystemBars(dialog)
        dialog.show()
    }

    private fun bindDetailSheet(views: DetailSheetViews, device: PairedDeviceUi) {
        val stateKey = "${device.isActiveTarget}|${device.statusCategory}|${device.shortBadgeText}"
        if (detailLastStateKey != null && detailLastStateKey != stateKey) {
            clearDetailInlineFeedback()
        }
        detailLastStateKey = stateKey

        views.tvName.text = device.name
        views.tvAddress.text = device.address
        applyStatusBadge(views.tvStatusBadge, device.statusCategory, device.shortBadgeText)

        // 设备图标按状态动态着色，与首页列表保持一致
        val (iconBgRes, iconTintRes) = when (device.statusCategory) {
            StatusCategory.READY -> R.color.brand_container to R.color.brand_primary
            StatusCategory.BUSY -> R.color.status_busy_bg to R.color.status_busy_text
            StatusCategory.WARN -> R.color.status_warn_bg to R.color.status_warn_text
            StatusCategory.IDLE -> R.color.status_idle_bg to R.color.status_idle_text
        }
        views.iconContainer.backgroundTintList = ColorStateList.valueOf(getColor(iconBgRes))
        views.ivIcon.imageTintList = ColorStateList.valueOf(getColor(iconTintRes))

        views.tvBond.text = when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> "已配对"
            BluetoothDevice.BOND_BONDING -> "配对中"
            BluetoothDevice.BOND_NONE -> "未配对"
            else -> "—"
        }
        views.tvMtu.text = if (device.statusCategory == StatusCategory.READY && device.mtu != null) {
            "${device.mtu} B"
        } else {
            "—"
        }

        val btEnabled = bleManager.isBluetoothEnabled()

        when {
            device.isActiveTarget && device.statusCategory == StatusCategory.READY -> {
                views.btnSend.isEnabled = true
                views.btnSend.text = "读取剪贴板并立即投送"
                views.btnSend.setIconResource(R.drawable.ic_send_paperplane)
                views.btnDisconnect.isVisible = true
                views.btnDisconnect.text = "断开连接"
            }
            device.isActiveTarget && device.statusCategory == StatusCategory.BUSY -> {
                views.btnSend.isEnabled = false
                views.btnSend.text = "正在连接…"
                views.btnSend.icon = null
                views.btnDisconnect.isVisible = true
                views.btnDisconnect.text = "取消连接"
            }
            else -> {
                views.btnSend.isEnabled = btEnabled
                views.btnSend.text = "连接此设备"
                views.btnSend.icon = null
                views.btnDisconnect.isVisible = false
            }
        }

        views.vDangerDivider.isVisible = device.isSavedInApp
        views.btnRemove.isVisible = device.isSavedInApp
        renderDetailInlineFeedback(views, device)
    }

    private fun clearDetailInlineFeedback() {
        bgFinishHandler.removeCallbacks(detailFeedbackHideRunnable)
        detailInlineFeedback = null
    }

    private fun showDetailInlineFeedback(category: StatusCategory, message: String) {
        val activeViews = detailViews ?: return
        val latest = findPairedDeviceByAddress(detailTargetAddress) ?: return
        bgFinishHandler.removeCallbacks(detailFeedbackHideRunnable)
        detailInlineFeedback = category to message
        renderDetailInlineFeedback(activeViews, latest)
        bgFinishHandler.postDelayed(detailFeedbackHideRunnable, DETAIL_INLINE_FEEDBACK_DURATION_MS)
    }

    private fun renderDetailInlineFeedback(views: DetailSheetViews, device: PairedDeviceUi) {
        val transient = detailInlineFeedback
        val display: Pair<StatusCategory, String>? = when {
            transient != null && device.statusCategory == StatusCategory.READY -> transient
            // 未连接、连接中、蓝牙已关闭均不显示内联条；仅「需要处理」类异常显示具体原因
            device.statusCategory == StatusCategory.WARN && bleManager.isBluetoothEnabled() ->
                StatusCategory.WARN to device.statusText
            else -> null
        }

        if (display == null) {
            views.layoutInlineFeedback.isVisible = false
            return
        }

        val (cat, msg) = display
        val (bgRes, textRes) = when (cat) {
            StatusCategory.READY -> R.color.status_ready_bg to R.color.status_ready_text
            StatusCategory.BUSY -> R.color.status_busy_bg to R.color.status_busy_text
            StatusCategory.WARN -> R.color.status_warn_bg to R.color.status_warn_text
            StatusCategory.IDLE -> R.color.status_idle_bg to R.color.status_idle_text
        }
        views.layoutInlineFeedback.backgroundTintList = ColorStateList.valueOf(getColor(bgRes))
        views.ivFeedbackIcon.imageTintList = ColorStateList.valueOf(getColor(textRes))
        views.tvFeedbackText.setTextColor(getColor(textRes))
        views.tvFeedbackText.text = msg
        views.layoutInlineFeedback.isVisible = true
    }

    private fun connectSavedDeviceFromUi(address: String, name: String) {
        runWithBlePermissions {
            isScanningUi = false
            val ok = bleManager.connectSavedDevice(address)
            if (!ok) {
                val hint = if (!bleManager.isBluetoothEnabled()) {
                    "请先开启系统蓝牙"
                } else {
                    "无法连接 $name，请检查设备蓝牙状态"
                }
                if (detailDialog?.isShowing != true) {
                    showSnackbar(hint)
                }
            } else if (detailDialog?.isShowing != true) {
                showSnackbar("正在连接 $name...")
            }
        }
    }

    private fun findPairedDeviceByAddress(address: String?): PairedDeviceUi? {
        if (address.isNullOrBlank()) return null
        return pairedDevicesList.firstOrNull { it.address.equals(address, ignoreCase = true) }
    }

    private fun openScanSheetWithPermissions() {
        runWithBlePermissions {
            if (!bleManager.isBluetoothEnabled()) {
                showSnackbar("请先开启系统蓝牙")
                return@runWithBlePermissions
            }
            openScanSheet()
        }
    }

    private fun openScanSheet() {
        if (scanDialog?.isShowing == true) return
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_Seamless_BottomSheetDialog)
        val content = LayoutInflater.from(this).inflate(R.layout.sheet_scan_devices, null)
        dialog.setContentView(content)

        val root = content.findViewById<ViewGroup>(R.id.sheetScanRoot)
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = baseBottom + sysBars.bottom)
            insets
        }

        val views = ScanSheetViews(
            root = root,
            pulseDot = content.findViewById(R.id.vScanPulseDot),
            btnToggleScan = content.findViewById(R.id.btnToggleScan),
            layoutEmpty = content.findViewById(R.id.layoutScanEmpty),
            progressScan = content.findViewById(R.id.progressScan),
            tvEmptyText = content.findViewById(R.id.tvScanEmptyText),
            rvScanned = content.findViewById(R.id.rvScannedDevices),
        )

        val adapter = ScannedDeviceAdapter { item ->
            runWithBlePermissions {
                isScanningUi = false
                bleManager.stopScan()
                dialog.dismiss()
                bleManager.connectOrPair(item.device)
                showSnackbar("正在连接 ${item.name}...")
            }
        }
        views.rvScanned.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            this.adapter = adapter
            // BLE 扫描每 100~200ms 刷新一次 RSSI，关闭 ItemAnimator 防止反复重绘闪烁及 tmpDetached 崩溃
            itemAnimator = null
        }
        scannedAdapter = adapter

        views.btnToggleScan.applyTactilePress(0.95f)
        views.btnToggleScan.setOnClickListener {
            it.performLightTapHaptic()
            if (isScanningUi) {
                cancelScanEmptyHintTimer(views)
                bleManager.stopScan()
                isScanningUi = false
                updateScanSheetVisuals(views)
                val visible = filterUnsavedDevices(latestDiscoveredDevices)
                if (visible.isEmpty()) {
                    showStoppedEmptyText(views)
                    updateScanListVisibility(views, emptyList(), animated = true)
                }
            } else {
                if (!bleManager.isBluetoothEnabled()) {
                    showSnackbar("请先开启系统蓝牙")
                    return@setOnClickListener
                }
                latestDiscoveredDevices = emptyList()
                adapter.submitList(emptyList())
                isScanningUi = true
                updateScanSheetVisuals(views)
                preparePureSpinnerState(views)
                updateScanListVisibility(views, emptyList(), animated = true)
                bleManager.startScan()
                scheduleScanEmptyHintTimer(views)
            }
        }

        dialog.setOnDismissListener {
            cancelScanEmptyHintTimer(views)
            views.pulseDot.stopBreathingPulse()
            views.layoutEmpty.animate().cancel()
            views.tvEmptyText.animate().cancel()
            views.rvScanned.animate().cancel()
            views.rvScanned.adapter = null
            bleManager.stopScan()
            isScanningUi = false
            scanDialog = null
            scanViews = null
            scannedAdapter = null
        }

        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        scanDialog = dialog
        scanViews = views

        // 打开弹窗先显示纯转圈（不显示下方文字），超过 5 秒未发现新设备再在转圈下淡入「暂未发现新设备」
        latestDiscoveredDevices = emptyList()
        adapter.submitList(emptyList())
        isScanningUi = true
        updateScanSheetVisuals(views)
        preparePureSpinnerState(views)
        views.layoutEmpty.isVisible = true
        views.layoutEmpty.alpha = 1f
        views.rvScanned.isVisible = false
        views.rvScanned.alpha = 0f

        applyBottomSheetSystemBars(dialog)
        dialog.show()

        // 等抽屉首帧开始渲染后再发 BLE 扫描 IPC，并启动 5 秒无新设备提示计时
        views.root.post {
            if (scanViews === views && scanDialog?.isShowing == true) {
                bleManager.startScan()
                scheduleScanEmptyHintTimer(views)
            }
        }
    }

    private fun preparePureSpinnerState(views: ScanSheetViews) {
        views.progressScan.isVisible = true
        views.tvEmptyText.animate().cancel()
        views.tvEmptyText.visibility = View.INVISIBLE
        views.tvEmptyText.alpha = 0f
        views.tvEmptyText.translationY = 6f * resources.displayMetrics.density
    }

    private fun showStoppedEmptyText(views: ScanSheetViews) {
        views.progressScan.isVisible = false
        views.tvEmptyText.animate().cancel()
        views.tvEmptyText.text = "扫描已停止，点击右上角可重新扫描"
        views.tvEmptyText.visibility = View.VISIBLE
        views.tvEmptyText.alpha = 1f
        views.tvEmptyText.translationY = 0f
    }

    private fun scheduleScanEmptyHintTimer(views: ScanSheetViews) {
        cancelScanEmptyHintTimer(views)
        val task = Runnable {
            scanNoNewDeviceHintRunnable = null
            if (scanViews !== views || scanDialog?.isShowing != true || !isScanningUi) return@Runnable
            if (filterUnsavedDevices(latestDiscoveredDevices).isNotEmpty()) return@Runnable
            views.tvEmptyText.animate().cancel()
            views.tvEmptyText.text = "暂未发现新设备"
            views.tvEmptyText.visibility = View.VISIBLE
            views.tvEmptyText.alpha = 0f
            views.tvEmptyText.translationY = 6f * resources.displayMetrics.density
            views.tvEmptyText.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200L)
                .setInterpolator(UiMotion.EMPHASIZED_STANDARD)
                .start()
        }
        scanNoNewDeviceHintRunnable = task
        views.root.postDelayed(task, SCAN_NO_NEW_DEVICE_HINT_DELAY_MS)
    }

    private fun cancelScanEmptyHintTimer(views: ScanSheetViews?) {
        val task = scanNoNewDeviceHintRunnable ?: return
        views?.root?.removeCallbacks(task)
        scanNoNewDeviceHintRunnable = null
    }

    private fun applyBottomSheetSystemBars(dialog: BottomSheetDialog) {
        val win = dialog.window ?: return
        win.setDimAmount(0.32f)
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(win, win.decorView).apply {
            isAppearanceLightNavigationBars = !isNight
            isAppearanceLightStatusBars = !isNight
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            win.isNavigationBarContrastEnforced = false
        }
    }

    private fun updateScanSheetVisuals(views: ScanSheetViews) {
        if (isScanningUi) {
            views.btnToggleScan.text = "停止扫描"
            views.pulseDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.brand_primary))
            views.pulseDot.startBreathingPulse()
            views.progressScan.isVisible = true
        } else {
            views.btnToggleScan.text = "重新扫描"
            views.pulseDot.stopBreathingPulse()
            views.pulseDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_idle_dot))
            views.progressScan.isVisible = false
        }
    }

    private fun filterUnsavedDevices(rawDevices: List<DiscoveredDevice>): List<DiscoveredDevice> {
        val savedAddrs = bleManager.getSavedDevices().map { it.address.uppercase() }.toHashSet()
        if (savedAddrs.isEmpty()) return rawDevices.toList()
        return rawDevices.filter { !savedAddrs.contains(it.address.uppercase()) }
    }

    private fun updateScanListVisibility(
        views: ScanSheetViews,
        devices: List<DiscoveredDevice>,
        animated: Boolean = true,
    ) {
        val hasItems = devices.isNotEmpty()
        val targetVisible = if (hasItems) views.rvScanned else views.layoutEmpty
        val targetHidden = if (hasItems) views.layoutEmpty else views.rvScanned
        if (targetVisible.isVisible && !targetHidden.isVisible) return

        views.layoutEmpty.animate().cancel()
        views.rvScanned.animate().cancel()

        if (!animated) {
            targetHidden.isVisible = false
            targetHidden.alpha = 0f
            targetVisible.isVisible = true
            targetVisible.alpha = 1f
            return
        }

        targetHidden.isVisible = false
        targetHidden.alpha = 0f
        targetVisible.alpha = 0f
        targetVisible.isVisible = true
        targetVisible.animate()
            .alpha(1f)
            .setDuration(160L)
            .setInterpolator(UiMotion.EMPHASIZED_STANDARD)
            .start()
    }

    private fun sendClipboardFromUi(targetAddress: String? = null) {
        if (!bleManager.isBluetoothEnabled() ||
            !bleManager.isChannelReady() ||
            (targetAddress != null && !bleManager.getActiveSavedAddress().equals(targetAddress, ignoreCase = true))
        ) {
            return
        }
        val text = ClipboardHelper.readLatestText(this)
        if (text == null) {
            app.recordLog("[前台投送] 剪贴板为空")
            showDetailInlineFeedback(StatusCategory.IDLE, "剪贴板为空，暂无可投送内容")
            return
        }
        val byteLen = text.toByteArray(Charsets.UTF_8).size
        if (byteLen > FrameCodec.MAX_MESSAGE_BYTES) {
            app.recordLog("[前台投送] 文本长度 $byteLen B 超过 16 KB 上限")
            showDetailInlineFeedback(StatusCategory.WARN, "文本超过 16 KB 上限，暂不支持蓝牙投送")
            return
        }
        app.recordLog("[前台投送] 读取剪贴板 ($byteLen B): $text")

        val sent = bleManager.sendText(text, targetAddress = targetAddress)
        if (!sent) {
            showDetailInlineFeedback(StatusCategory.WARN, "当前连接不可用，请重试")
        }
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
                refreshKeepAliveUi(animated = true)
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
            val wasRunning = BleKeepAliveService.isRunning
            val started = BleKeepAliveService.startIfPermitted(this, "主界面onResume")
            if (!wasRunning && started) {
                fgsStartingGrace = true
                bgFinishHandler.removeCallbacks(fgsGraceRunnable)
                bgFinishHandler.postDelayed(fgsGraceRunnable, 400L)
            }
        }
        refreshKeepAliveUi(animated = true)
        if (awaitingBatterySettingsReturn) {
            awaitingBatterySettingsReturn = false
            val currentBatteryOk = BleKeepAliveService.isIgnoringBatteryOptimizations(this)
            if (batteryBeforeSettingsJump == null || currentBatteryOk == batteryBeforeSettingsJump) {
                batteryRecheckRemaining = BATTERY_RECHECK_MAX_COUNT
                bgFinishHandler.removeCallbacks(batteryRecheckRunnable)
                bgFinishHandler.postDelayed(batteryRecheckRunnable, BATTERY_RECHECK_INTERVAL_MS)
            } else {
                batteryBeforeSettingsJump = null
            }
        }
        renderPairedList(animated = false)
    }

    override fun onStop() {
        bgFinishHandler.removeCallbacks(fgsGraceRunnable)
        bgFinishHandler.removeCallbacks(batteryRecheckRunnable)
        batteryRecheckRemaining = 0
        fgsStartingGrace = false
        app.attachUiListener(null)
        if (!isFinishing && !isChangingConfigurations) {
            bgFinishHandler.removeCallbacks(bgFinishRunnable)
            bgFinishHandler.postDelayed(bgFinishRunnable, AUTO_FINISH_BG_DELAY_MS)
        }
        super.onStop()
    }

    override fun onDestroy() {
        bgFinishHandler.removeCallbacks(fgsGraceRunnable)
        bgFinishHandler.removeCallbacks(batteryRecheckRunnable)
        bgFinishHandler.removeCallbacks(bgFinishRunnable)
        bgFinishHandler.removeCallbacks(detailFeedbackHideRunnable)
        detailDialog?.dismiss()
        pendingDialog?.dismiss()
        scanDialog?.dismiss()
        super.onDestroy()
    }

    private fun refreshKeepAliveUi(animated: Boolean) {
        val fgsRunning = BleKeepAliveService.isRunning || fgsStartingGrace
        val batteryOk = BleKeepAliveService.isIgnoringBatteryOptimizations(this)

        applyStatusBadge(
            tvFgsStatusBadge,
            if (fgsRunning) StatusCategory.READY else StatusCategory.IDLE,
            if (fgsRunning) "运行中" else "未运行",
        )
        applyStatusBadge(
            tvBatteryStatusBadge,
            if (batteryOk) StatusCategory.READY else StatusCategory.WARN,
            if (batteryOk) "已开启" else "未开启",
        )

        val needAttention = !batteryOk || !fgsRunning
        vSettingsBadgeDot.isVisible = needAttention
    }

    @SuppressLint("BatteryLife")
    private fun openPowerSaverOrBatteryWhitelist() {
        awaitingBatterySettingsReturn = true
        batteryBeforeSettingsJump = BleKeepAliveService.isIgnoringBatteryOptimizations(this)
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
            // 非小米/HyperOS 降级走 Android 标准电池优化白名单
        }

        if (BleKeepAliveService.isIgnoringBatteryOptimizations(this)) {
            showSnackbar("已加入系统电池优化白名单")
            refreshKeepAliveUi(animated = true)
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
            showSnackbar("请手动前往系统设置开启省电无限制与自启动", Snackbar.LENGTH_LONG)
        }
    }

    private fun restoreUiSnapshot() {
        val st = app.lastUiState
        onStateChanged(st.stateText, st.deviceName, st.address, st.bondState, st.mtu)
        renderPendingPairingSection(bleManager.getPendingPairing() ?: app.lastPendingPairing, animated = false)
        onDevicesUpdated(app.lastDiscoveredDevices)
        tvLog.text = app.getLogSnapshot()
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        refreshKeepAliveUi(animated = false)
    }

    override fun onPendingPairingChanged(pending: PendingPairingState?) {
        renderPendingPairingSection(pending, animated = viewHome.isVisible)
    }

    private fun renderPendingPairingSection(pending: PendingPairingState?, animated: Boolean) {
        currentPendingPairing = pending
        val wasVisible = layoutPendingPairingSection.isVisible
        val shouldShow = pending != null

        if (animated && wasVisible != shouldShow) {
            TransitionManager.beginDelayedTransition(
                homeContentColumn,
                UiMotion.createSmoothLayoutTransition(240L),
            )
        }

        tvPairedSectionHeader.isVisible = shouldShow && pairedDevicesList.isNotEmpty()

        if (pending == null) {
            vPendingStatusDot.stopBreathingPulse()
            layoutPendingPairingSection.animate().cancel()
            layoutPendingPairingSection.isVisible = false
            layoutPendingPairingSection.alpha = 1f
            layoutPendingPairingSection.translationY = 0f
            pendingDialog?.dismiss()
            return
        }

        tvPendingDeviceName.text = pending.name
        if (pending.isFailed) {
            vPendingAccentStrip.setBackgroundColor(getColor(R.color.status_warn_dot))
            vPendingStatusDot.stopBreathingPulse()
            vPendingStatusDot.isVisible = false
            tvPendingDeviceStatus.text = "配对失败"
            tvPendingDeviceStatus.setTextColor(getColor(R.color.status_warn_text))
        } else {
            vPendingAccentStrip.setBackgroundColor(getColor(R.color.brand_primary))
            vPendingStatusDot.isVisible = true
            vPendingStatusDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.brand_primary))
            vPendingStatusDot.startBreathingPulse()
            tvPendingDeviceStatus.text = "配对中…"
            tvPendingDeviceStatus.setTextColor(getColor(R.color.brand_primary))
        }

        pendingViews?.let { bindPendingSheet(it, pending) }

        if (!wasVisible) {
            layoutPendingPairingSection.animate().cancel()
            layoutPendingPairingSection.isVisible = true
            if (animated) {
                layoutPendingPairingSection.alpha = 0f
                layoutPendingPairingSection.translationY = 10f * resources.displayMetrics.density
                layoutPendingPairingSection.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240L)
                    .setInterpolator(UiMotion.EMPHASIZED_DECELERATE)
                    .start()
            } else {
                layoutPendingPairingSection.alpha = 1f
                layoutPendingPairingSection.translationY = 0f
            }
        }
    }

    private fun openPendingPairingSheet(pending: PendingPairingState) {
        if (pendingDialog?.isShowing == true) return
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_Seamless_BottomSheetDialog)
        val content = LayoutInflater.from(this).inflate(R.layout.sheet_pending_pairing, null)
        dialog.setContentView(content)

        val views = PendingSheetViews(
            tvName = content.findViewById(R.id.tvPendingSheetName),
            tvAddress = content.findViewById(R.id.tvPendingSheetAddress),
            tvBadge = content.findViewById(R.id.tvPendingSheetBadge),
            tvReason = content.findViewById(R.id.tvPendingSheetReason),
            btnCancel = content.findViewById(R.id.btnPendingSheetCancel),
            btnRetry = content.findViewById(R.id.btnPendingSheetRetry),
        )

        views.btnCancel.applyTactilePress(0.96f)
        views.btnRetry.applyTactilePress(0.96f)

        views.btnCancel.setOnClickListener {
            it.performLightTapHaptic()
            bleManager.cancelPairing()
            dialog.dismiss()
            showSnackbar("已取消配对")
        }

        views.btnRetry.setOnClickListener {
            it.performLightTapHaptic()
            runWithBlePermissions {
                bleManager.retryPairing()
            }
            dialog.dismiss()
        }

        bindPendingSheet(views, pending)

        dialog.setOnDismissListener {
            pendingDialog = null
            pendingViews = null
        }

        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        pendingDialog = dialog
        pendingViews = views
        applyBottomSheetSystemBars(dialog)
        dialog.show()
    }

    private fun bindPendingSheet(views: PendingSheetViews, pending: PendingPairingState) {
        views.tvName.text = pending.name
        views.tvAddress.text = pending.address
        views.tvReason.text = pending.statusText
        if (pending.isFailed) {
            applyStatusBadge(views.tvBadge, StatusCategory.WARN, "配对失败")
        } else {
            applyStatusBadge(views.tvBadge, StatusCategory.BUSY, "配对中")
        }
        views.btnRetry.isVisible = pending.isFailed && pending.canRetry
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java)
            if (sbm == null) {
                showSnackbar("系统不支持快捷磁贴弹窗，请下拉面板手动编辑添加", Snackbar.LENGTH_LONG)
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
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "已取消添加快捷磁贴"
                    else -> "添加磁贴返回码: $resultCode"
                }
                app.recordLog("[磁贴] $desc")
                showSnackbar(desc)
            }
        } else {
            showSnackbar("请下拉系统快捷面板，点击编辑并将「投送剪贴板」拖入面板", Snackbar.LENGTH_LONG)
        }
    }

    override fun onLog(message: String) {
        tvLog.append("$message\n")
        if (currentScreen == Screen.LOGS) {
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onStateChanged(
        stateText: String,
        deviceName: String?,
        address: String?,
        bondState: Int?,
        mtu: Int?,
    ) {
        val savedList = bleManager.getSavedDevices()
        val activeAddr = address ?: bleManager.getActiveSavedAddress()

        val effectiveStateText = stateText
        val (activeCategory, activeShortLabel) = classifyStatus(effectiveStateText)

        val built = mutableListOf<PairedDeviceUi>()
        val includedAddrs = HashSet<String>()

        // 仅展示通过系统已配对列表核对的本地已保存设备（未配对设备独立展示在「待配对设备」栏）
        for (saved in savedList) {
            if (!includedAddrs.add(saved.address.uppercase())) continue
            val isActive = activeAddr != null && saved.address.equals(activeAddr, ignoreCase = true)
            if (isActive) {
                built.add(
                    PairedDeviceUi(
                        address = saved.address,
                        name = deviceName?.takeIf { it.isNotBlank() } ?: saved.name,
                        statusCategory = activeCategory,
                        statusText = effectiveStateText,
                        shortBadgeText = activeShortLabel,
                        bondState = bondState ?: BluetoothDevice.BOND_BONDED,
                        mtu = mtu,
                        isActiveTarget = true,
                        isSavedInApp = true,
                    ),
                )
            } else {
                built.add(
                    PairedDeviceUi(
                        address = saved.address,
                        name = saved.name,
                        statusCategory = StatusCategory.IDLE,
                        statusText = "未连接",
                        shortBadgeText = "未连接",
                        bondState = BluetoothDevice.BOND_BONDED,
                        mtu = null,
                        isActiveTarget = false,
                        isSavedInApp = true,
                    ),
                )
            }
        }

        // 当前活跃设备始终排在列表最前，便于查看与一键投送
        val prevCount = pairedDevicesList.size
        pairedDevicesList = built.sortedByDescending { it.isActiveTarget }

        tvBluetoothOffBadge.isVisible = !bleManager.isBluetoothEnabled()
        tvPairedSectionHeader.isVisible = currentPendingPairing != null && pairedDevicesList.isNotEmpty()
        renderPairedList(animated = viewHome.isVisible && prevCount != pairedDevicesList.size)

        // 若扫描抽屉正打开，同步按最新已配对列表重新过滤扫描结果
        refreshVisibleScanDevices()

        val activeDetail = detailViews
        val detailTarget = findPairedDeviceByAddress(detailTargetAddress)
        if (activeDetail != null && detailTarget != null) {
            bindDetailSheet(activeDetail, detailTarget)
        }
    }

    override fun onDevicesUpdated(devices: List<DiscoveredDevice>) {
        latestDiscoveredDevices = devices
        refreshVisibleScanDevices()
    }

    private fun refreshVisibleScanDevices() {
        val activeViews = scanViews ?: return
        val activeAdapter = scannedAdapter ?: return
        val visibleSnapshot = filterUnsavedDevices(latestDiscoveredDevices)
        activeAdapter.submitList(visibleSnapshot) {
            if (scanViews !== activeViews || scanDialog?.isShowing != true) return@submitList
            if (visibleSnapshot.isNotEmpty()) {
                cancelScanEmptyHintTimer(activeViews)
                updateScanListVisibility(activeViews, visibleSnapshot, animated = true)
            } else if (activeViews.rvScanned.isVisible) {
                // 之前显示的设备均已超时移除，切回转圈并重新起算 5 秒提示计时
                if (isScanningUi) {
                    preparePureSpinnerState(activeViews)
                    scheduleScanEmptyHintTimer(activeViews)
                } else {
                    showStoppedEmptyText(activeViews)
                }
                updateScanListVisibility(activeViews, emptyList(), animated = true)
            }
        }
    }

    override fun onMessageReceived(text: String, byteLength: Int) = Unit

    override fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int) {
        val activeDetail = detailViews
        val detailTarget = findPairedDeviceByAddress(detailTargetAddress)
        if (activeDetail != null && detailTarget != null) {
            bindDetailSheet(activeDetail, detailTarget)
            if (detailTarget.isActiveTarget && detailTarget.statusCategory == StatusCategory.READY) {
                if (success) {
                    showDetailInlineFeedback(StatusCategory.READY, "已投送（$byteLength B）")
                } else {
                    showDetailInlineFeedback(StatusCategory.WARN, "投送失败 (status=$status)")
                }
            }
        }
    }

    private fun renderPairedList(animated: Boolean) {
        val allDevices = pairedDevicesList
        val query = searchQuery
        val filtered = if (query.isBlank()) {
            allDevices
        } else {
            allDevices.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.address.contains(query, ignoreCase = true)
            }
        }

        pairedAdapter.submitList(filtered)

        val showEmpty = filtered.isEmpty()
        if (showEmpty) {
            if (allDevices.isNotEmpty() && query.isNotBlank()) {
                tvEmptyTitle.text = "没有匹配的设备"
                tvEmptySubtitle.text = "未找到名称或地址包含「$query」的已配对电脑"
                btnEmptyScan.isVisible = false
            } else {
                tvEmptyTitle.text = "还没有已配对的电脑"
                tvEmptySubtitle.text = "先在 Windows 端运行无感互联，再点击下方按钮搜索附近设备完成配对"
                btnEmptyScan.isVisible = true
            }
        }
        if (cardEmptyState.isVisible != showEmpty) {
            if (animated && viewHome.isVisible) {
                TransitionManager.beginDelayedTransition(
                    homeContentColumn,
                    UiMotion.createSmoothLayoutTransition(200L),
                )
            }
            cardEmptyState.isVisible = showEmpty
        }
    }

    private fun classifyStatus(stateText: String): Pair<StatusCategory, String> {
        if (!bleManager.isBluetoothEnabled() || stateText.contains("蓝牙已关闭")) {
            return StatusCategory.WARN to "蓝牙已关闭"
        }
        if (bleManager.isChannelReady() || stateText.contains("已就绪")) {
            return StatusCategory.READY to "已就绪"
        }
        if (stateText.contains("失败") ||
            stateText.contains("失步") ||
            stateText.contains("取消配对") ||
            stateText.contains("未找到") ||
            stateText.contains("缺少")
        ) {
            return StatusCategory.WARN to "需要处理"
        }
        if (stateText.contains("连接中") ||
            stateText.contains("已建连") ||
            stateText.contains("协商") ||
            stateText.contains("重连") ||
            stateText.contains("回连") ||
            stateText.contains("配对中") ||
            stateText.contains("扫描") ||
            stateText.contains("发现") ||
            stateText.contains("订阅") ||
            stateText.contains("变更") ||
            stateText.contains("初始化")
        ) {
            return StatusCategory.BUSY to "连接中"
        }
        return StatusCategory.IDLE to "未连接"
    }

    private fun applyStatusBadge(badge: TextView, category: StatusCategory, text: String) {
        val (bgRes, textRes) = when (category) {
            StatusCategory.READY -> R.color.status_ready_bg to R.color.status_ready_text
            StatusCategory.BUSY -> R.color.status_busy_bg to R.color.status_busy_text
            StatusCategory.WARN -> R.color.status_warn_bg to R.color.status_warn_text
            StatusCategory.IDLE -> R.color.status_idle_bg to R.color.status_idle_text
        }
        badge.text = text
        badge.backgroundTintList = ColorStateList.valueOf(getColor(bgRes))
        badge.setTextColor(getColor(textRes))
    }

    private fun showSnackbar(message: String, duration: Int = Snackbar.LENGTH_SHORT) {
        Snackbar.make(rootCoordinator, message, duration)
            .setBackgroundTint(getColor(R.color.snackbar_bg))
            .setTextColor(getColor(R.color.snackbar_text))
            .show()
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun requiredPermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
            else -> arrayOf(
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

    // ==================== 内部视图持有与列表适配器 ====================

    private data class DetailSheetViews(
        val root: View,
        val iconContainer: View,
        val ivIcon: ImageView,
        val tvName: TextView,
        val tvAddress: TextView,
        val tvStatusBadge: TextView,
        val layoutInlineFeedback: View,
        val ivFeedbackIcon: ImageView,
        val tvFeedbackText: TextView,
        val tvBond: TextView,
        val tvMtu: TextView,
        val btnSend: MaterialButton,
        val btnDisconnect: MaterialButton,
        val vDangerDivider: View,
        val btnRemove: MaterialButton,
    )

    private data class PendingSheetViews(
        val tvName: TextView,
        val tvAddress: TextView,
        val tvBadge: TextView,
        val tvReason: TextView,
        val btnCancel: MaterialButton,
        val btnRetry: MaterialButton,
    )

    private data class ScanSheetViews(
        val root: ViewGroup,
        val pulseDot: View,
        val btnToggleScan: MaterialButton,
        val layoutEmpty: View,
        val progressScan: View,
        val tvEmptyText: TextView,
        val rvScanned: RecyclerView,
    )

    private inner class PairedDeviceAdapter(
        private val onCardClick: (PairedDeviceUi) -> Unit,
    ) : ListAdapter<PairedDeviceUi, PairedDeviceAdapter.Holder>(PairedDiff) {

        inner class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val row: View = itemView.findViewById(R.id.cardDevice)
            val vAccentStrip: View = itemView.findViewById(R.id.vAccentStrip)
            val iconContainer: View = itemView.findViewById(R.id.iconAvatarContainer)
            val ivDeviceIcon: ImageView = itemView.findViewById(R.id.ivDeviceIcon)
            val tvName: TextView = itemView.findViewById(R.id.tvDeviceName)
            val vDot: View = itemView.findViewById(R.id.vStatusDot)
            val tvStatus: TextView = itemView.findViewById(R.id.tvDeviceStatus)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_paired_device, parent, false)
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            val isConnected = item.isActiveTarget && item.statusCategory == StatusCategory.READY
            val isBusy = item.isActiveTarget && item.statusCategory == StatusCategory.BUSY

            holder.tvName.text = item.name
            holder.vAccentStrip.visibility = if (isConnected) View.VISIBLE else View.INVISIBLE

            if (isConnected) {
                holder.iconContainer.backgroundTintList = ColorStateList.valueOf(getColor(R.color.brand_container))
                holder.ivDeviceIcon.imageTintList = ColorStateList.valueOf(getColor(R.color.brand_primary))
                holder.vDot.isVisible = true
                holder.vDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_ready_dot))
                holder.vDot.stopBreathingPulse()
                holder.tvStatus.text = "已连接"
                holder.tvStatus.setTextColor(getColor(R.color.text_secondary))
            } else if (isBusy) {
                holder.iconContainer.backgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_subtle))
                holder.ivDeviceIcon.imageTintList = ColorStateList.valueOf(getColor(R.color.text_secondary))
                holder.vDot.isVisible = false
                holder.vDot.stopBreathingPulse()
                holder.tvStatus.text = "连接中…"
                holder.tvStatus.setTextColor(getColor(R.color.brand_primary))
            } else {
                holder.iconContainer.backgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_subtle))
                holder.ivDeviceIcon.imageTintList = ColorStateList.valueOf(getColor(R.color.text_secondary))
                holder.vDot.isVisible = false
                holder.vDot.stopBreathingPulse()
                holder.tvStatus.text = "未连接"
                holder.tvStatus.setTextColor(getColor(R.color.text_secondary))
            }

            holder.row.setOnClickListener {
                it.performLightTapHaptic()
                onCardClick(item)
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.vDot.stopBreathingPulse()
            super.onViewRecycled(holder)
        }
    }

    private object PairedDiff : DiffUtil.ItemCallback<PairedDeviceUi>() {
        override fun areItemsTheSame(oldItem: PairedDeviceUi, newItem: PairedDeviceUi): Boolean {
            return oldItem.address.equals(newItem.address, ignoreCase = true)
        }

        override fun areContentsTheSame(oldItem: PairedDeviceUi, newItem: PairedDeviceUi): Boolean {
            return oldItem == newItem
        }
    }

    private inner class ScannedDeviceAdapter(
        private val onItemClick: (DiscoveredDevice) -> Unit,
    ) : ListAdapter<DiscoveredDevice, ScannedDeviceAdapter.Holder>(ScannedDiff) {

        inner class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val card: MaterialCardView = itemView.findViewById(R.id.cardScannedItem)
            val tvName: TextView = itemView.findViewById(R.id.tvScannedName)
            val tvMeta: TextView = itemView.findViewById(R.id.tvScannedMeta)
            val tvBond: TextView = itemView.findViewById(R.id.tvScannedBond)
            val tvRssi: TextView = itemView.findViewById(R.id.tvScannedRssi)

            init {
                card.applyTactilePress(0.97f)
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_scanned_device, parent, false)
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            holder.tvName.text = item.name
            holder.tvMeta.text = item.address
            holder.tvRssi.text = "${item.rssi} dBm"

            val isBonded = item.bondState == BluetoothDevice.BOND_BONDED
            applyStatusBadge(
                holder.tvBond,
                if (isBonded) StatusCategory.READY else StatusCategory.IDLE,
                if (isBonded) "已配对" else "未配对",
            )

            holder.card.setOnClickListener {
                it.performLightTapHaptic()
                onItemClick(item)
            }
        }
    }

    private object ScannedDiff : DiffUtil.ItemCallback<DiscoveredDevice>() {
        override fun areItemsTheSame(oldItem: DiscoveredDevice, newItem: DiscoveredDevice): Boolean {
            return oldItem.address.equals(newItem.address, ignoreCase = true)
        }

        override fun areContentsTheSame(oldItem: DiscoveredDevice, newItem: DiscoveredDevice): Boolean {
            return oldItem.address == newItem.address &&
                oldItem.name == newItem.name &&
                oldItem.rssi == newItem.rssi &&
                oldItem.bondState == newItem.bondState
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val AUTO_FINISH_BG_DELAY_MS = 30_000L
        private const val SCAN_NO_NEW_DEVICE_HINT_DELAY_MS = 5_000L
        private const val DETAIL_INLINE_FEEDBACK_DURATION_MS = 3_000L
        private const val BATTERY_RECHECK_INTERVAL_MS = 300L
        private const val BATTERY_RECHECK_MAX_COUNT = 10
        const val EXTRA_REQUEST_BLE_PERMISSION = "extra_request_ble_permission"
        private const val KEY_ASKED_NOTIFICATION = "asked_notification_permission"
    }
}
