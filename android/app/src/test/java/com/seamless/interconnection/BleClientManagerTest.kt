package com.seamless.interconnection

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.DeadObjectException
import android.os.Looper
import android.os.ParcelUuid
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BleClientManagerTest {

    private lateinit var baseApp: Application
    private lateinit var testContext: Context
    private lateinit var mockBluetoothManager: BluetoothManager
    private lateinit var mockAdapter: BluetoothAdapter
    private lateinit var mockDevice: BluetoothDevice
    private lateinit var mockService: BluetoothGattService
    private lateinit var mockCharacteristic: BluetoothGattCharacteristic
    private lateinit var mockCccd: BluetoothGattDescriptor

    private lateinit var listener: RecordingListener
    private lateinit var manager: BleClientManager

    private val pcAddress = "EC:1A:C3:55:41:2D"
    private val pcName = "QH-11193980D1"

    private class RecordingListener : BleClientListener {
        val logs = mutableListOf<String>()
        val states = mutableListOf<String>()
        val deviceSnapshots = mutableListOf<List<DiscoveredDevice>>()
        val sentEvents = mutableListOf<SentEvent>()
        val receivedEvents = mutableListOf<Pair<String, Int>>()
        val pendingPairings = mutableListOf<PendingPairingState?>()

        data class SentEvent(val text: String, val byteLength: Int, val success: Boolean, val status: Int)

        override fun onLog(message: String) {
            logs.add(message)
        }

        override fun onStateChanged(
            stateText: String,
            deviceName: String?,
            address: String?,
            bondState: Int?,
            mtu: Int?,
        ) {
            states.add(stateText)
        }

        override fun onDevicesUpdated(devices: List<DiscoveredDevice>) {
            deviceSnapshots.add(devices)
        }

        override fun onMessageReceived(text: String, byteLength: Int) {
            receivedEvents.add(text to byteLength)
        }

        override fun onMessageSent(text: String, byteLength: Int, success: Boolean, status: Int) {
            sentEvents.add(SentEvent(text, byteLength, success, status))
        }

        override fun onPendingPairingChanged(pending: PendingPairingState?) {
            pendingPairings.add(pending)
        }
    }

    @Before
    fun setUp() {
        baseApp = RuntimeEnvironment.getApplication()
        baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        mockBluetoothManager = mock(BluetoothManager::class.java)
        mockAdapter = mock(BluetoothAdapter::class.java)
        mockDevice = createMockDevice(pcAddress, pcName, BluetoothDevice.BOND_BONDED)
        mockService = mock(BluetoothGattService::class.java)
        mockCharacteristic = mock(BluetoothGattCharacteristic::class.java)
        mockCccd = mock(BluetoothGattDescriptor::class.java)

        `when`(mockBluetoothManager.adapter).thenReturn(mockAdapter)
        `when`(mockAdapter.isEnabled).thenReturn(true)
        `when`(mockAdapter.bondedDevices).thenReturn(setOf(mockDevice))
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_CONNECTED)

        `when`(mockService.getCharacteristic(BleConstants.CHAR_UUID)).thenReturn(mockCharacteristic)
        `when`(mockCharacteristic.uuid).thenReturn(BleConstants.CHAR_UUID)
        `when`(mockCharacteristic.getDescriptor(BleConstants.CCCD_UUID)).thenReturn(mockCccd)
        `when`(mockCccd.uuid).thenReturn(BleConstants.CCCD_UUID)

        testContext = object : ContextWrapper(baseApp) {
            override fun getSystemService(name: String): Any? {
                return if (name == Context.BLUETOOTH_SERVICE) mockBluetoothManager else super.getSystemService(name)
            }
        }

        listener = RecordingListener()
        manager = BleClientManager(testContext, listener)
        manager.register()

        // 预设历史绑定设备记录
        baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(BleConstants.KEY_LAST_ADDRESS, pcAddress)
            .putString(BleConstants.KEY_LAST_NAME, pcName)
            .commit()
    }

    @After
    fun tearDown() {
        manager.release()
        idleMain()
    }

    private fun createMockDevice(address: String, name: String, bondState: Int): BluetoothDevice {
        val dev = mock(BluetoothDevice::class.java)
        `when`(dev.address).thenReturn(address)
        `when`(dev.name).thenReturn(name)
        `when`(dev.bondState).thenReturn(bondState)
        return dev
    }

    private fun createMockGatt(device: BluetoothDevice = mockDevice): BluetoothGatt {
        val g = mock(BluetoothGatt::class.java)
        `when`(g.device).thenReturn(device)
        `when`(g.requestMtu(anyInt())).thenReturn(true)
        `when`(g.discoverServices()).thenReturn(true)
        `when`(g.getService(BleConstants.SERVICE_UUID)).thenReturn(mockService)
        `when`(g.services).thenReturn(listOf(mockService))
        `when`(g.setCharacteristicNotification(mockCharacteristic, true)).thenReturn(true)
        `when`(g.writeDescriptor(eq(mockCccd), any(ByteArray::class.java))).thenReturn(0)
        `when`(g.writeCharacteristic(eq(mockCharacteristic), any(ByteArray::class.java), anyInt())).thenReturn(0)
        `when`(g.requestConnectionPriority(anyInt())).thenReturn(true)
        return g
    }

    private fun bindConnectGattSequence(device: BluetoothDevice, vararg gatts: BluetoothGatt): ArgumentCaptor<BluetoothGattCallback> {
        val captor = ArgumentCaptor.forClass(BluetoothGattCallback::class.java)
        var stubbing = `when`(
            device.connectGatt(
                any(Context::class.java),
                anyBoolean(),
                captor.capture(),
                eq(BluetoothDevice.TRANSPORT_LE),
            )
        ).thenReturn(gatts.first())
        for (i in 1 until gatts.size) {
            stubbing = stubbing.thenReturn(gatts[i])
        }
        return captor
    }

    private fun connectAndBecomeReady(gatt: BluetoothGatt, cb: BluetoothGattCallback) {
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onDescriptorWrite(gatt, mockCccd, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        assertTrue("通道应处于就绪状态", manager.isChannelReady())
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun advanceMain(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    }

    // ==================== 失效模式 4：MTU 超时兜底与重复 STATE_CONNECTED 防重入 ====================

    @Test
    fun test4_mtuTimeoutSkipsToDiscoverServices_andLateMtuDoesNotDuplicateDiscovery() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        assertTrue(manager.reconnectLastBondedSilent())
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()

        verify(gatt, times(1)).requestMtu(BleConstants.REQUESTED_MTU)
        verify(gatt, never()).discoverServices()

        // 推进 1000ms 触发 MTU 超时兜底，直接发起服务发现
        advanceMain(1000L)
        verify(gatt, times(1)).discoverServices()

        // 迟到的 onMtuChanged 仅更新 MTU，不重复触发 discoverServices()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        verify(gatt, times(1)).discoverServices()

        // 完成后续发现与订阅后通道正常就绪
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onDescriptorWrite(gatt, mockCccd, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        assertTrue(manager.isChannelReady())
    }

    @Test
    fun test4_duplicateStateConnectedIgnoredWhileInitializingAndReady() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        // 初始化进行中再次收到重复 STATE_CONNECTED
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        verify(gatt, times(1)).requestMtu(BleConstants.REQUESTED_MTU)

        // 完成就绪后再次收到重复 STATE_CONNECTED
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onDescriptorWrite(gatt, mockCccd, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()

        verify(gatt, times(1)).requestMtu(BleConstants.REQUESTED_MTU)
        assertTrue(manager.isChannelReady())
    }

    // ==================== 失效模式 5：discoverServices 返回 false / 超时 / 错误码重试与不轮询 ====================

    @Test
    fun test5_discoverServicesReturnsFalse_retriesTwiceThenResetsAndFallsBackToAutoReconnect() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        `when`(gatt1.discoverServices()).thenReturn(false)
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt1, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        // 初次失败
        verify(gatt1, times(1)).discoverServices()
        // 300ms 后第 1 次重试
        advanceMain(300L)
        verify(gatt1, times(2)).discoverServices()
        // 再过 300ms 第 2 次重试失败后耗尽，销毁 gatt1
        advanceMain(300L)
        verify(gatt1, times(3)).discoverServices()
        verify(gatt1, times(1)).close()

        // 1000ms 后回落 autoConnect=true 重建连接
        advanceMain(1000L)
        verify(mockDevice, times(2)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }

    @Test
    fun test5_discoverServicesTimeout_retriesAndRecoversOnSecondAttempt() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        verify(gatt, times(1)).discoverServices()

        // 3000ms 无回调触发超时，再等 300ms 发起第 1 次重试
        advanceMain(3000L)
        advanceMain(300L)
        verify(gatt, times(2)).discoverServices()

        // 重试成功返回服务并完成订阅
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onDescriptorWrite(gatt, mockCccd, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        assertTrue(manager.isChannelReady())
        verify(gatt, never()).close()
    }

    @Test
    fun test5_discoverServicesStatus129_retriesTwiceThenResets() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt1, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        // 连续 3 次返回 status=129 (GATT_INTERNAL_ERROR)
        cb.onServicesDiscovered(gatt1, 129)
        idleMain()
        advanceMain(300L)
        cb.onServicesDiscovered(gatt1, 129)
        idleMain()
        advanceMain(300L)
        cb.onServicesDiscovered(gatt1, 129)
        idleMain()

        verify(gatt1, times(3)).discoverServices()
        verify(gatt1, times(1)).close()

        advanceMain(1000L)
        verify(mockDevice, times(2)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }

    @Test
    fun test5_missingService0xFFF0_doesNotPoll() {
        val gatt = createMockGatt()
        `when`(gatt.getService(BleConstants.SERVICE_UUID)).thenReturn(null)
        `when`(gatt.services).thenReturn(emptyList())
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        // 等待 10 秒，确认 M5 边界：不轮询、不误标就绪、不强拆链路
        advanceMain(10_000L)
        verify(gatt, times(1)).discoverServices()
        verify(gatt, never()).close()
        assertFalse(manager.isChannelReady())
    }

    // ==================== 失效模式 6：CCCD 同步失败销毁防 mDeviceBusy 死锁 / 异常捕获 / 异步重试 ====================

    @Test
    fun test6_writeDescriptorSyncNonZero_destroysGattInsteadOfMarkingReady() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        // 模拟 K70 writeDescriptor 同步返回 4 (ERROR_DEVICE_NOT_CONNECTED)，此时框架层 mDeviceBusy 已锁死
        `when`(gatt1.writeDescriptor(eq(mockCccd), any(ByteArray::class.java))).thenReturn(4)
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt1, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt1, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        assertFalse("同步失败绝不能误标为就绪", manager.isChannelReady())
        verify(gatt1, times(1)).close()

        // 1s 后重建新 gatt2，避免复用锁死对象
        advanceMain(1000L)
        verify(mockDevice, times(2)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }

    @Test
    fun test6_writeDescriptorThrowsDeadObjectRuntimeException_caughtAndReconnects() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        `when`(gatt1.writeDescriptor(eq(mockCccd), any(ByteArray::class.java)))
            .thenThrow(RuntimeException(DeadObjectException()))
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt1, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt1, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        assertFalse(manager.isChannelReady())
        verify(gatt1, times(1)).close()

        advanceMain(1000L)
        verify(mockDevice, times(2)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }

    @Test
    fun test6_onDescriptorWriteAsyncNonAuthFailure_retriesTwiceThenResets() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt1, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt1, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        // 连续 3 次异步失败 (status=133)
        cb.onDescriptorWrite(gatt1, mockCccd, 133)
        idleMain()
        advanceMain(300L)
        cb.onDescriptorWrite(gatt1, mockCccd, 133)
        idleMain()
        advanceMain(300L)
        cb.onDescriptorWrite(gatt1, mockCccd, 133)
        idleMain()

        verify(gatt1, times(3)).writeDescriptor(eq(mockCccd), any(ByteArray::class.java))
        verify(gatt1, times(1)).close()

        advanceMain(1000L)
        verify(mockDevice, times(2)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }

    // ==================== 失效模式 P2：配对密钥失步停止盲目重试并明确提示 ====================

    @Test
    fun testP2_onDescriptorWriteAuthDesync_stopsRetryingAndReportsKeyDesync() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        // 已配对状态下收到 status=5 (GATT_INSUFFICIENT_AUTHENTICATION)
        cb.onDescriptorWrite(gatt, mockCccd, 5)
        idleMain()
        advanceMain(5000L)

        verify(gatt, times(1)).writeDescriptor(eq(mockCccd), any(ByteArray::class.java))
        verify(gatt, never()).close()
        assertFalse(manager.isChannelReady())
        assertTrue(
            "状态提示应包含密钥失步提示",
            listener.states.any { it.contains("配对密钥失步") },
        )
    }

    // ==================== 失效模式 8：电脑移除服务后异步回执 status=1 弹失败提示 ====================

    @Test
    fun test8_onCharacteristicWriteStatus1_reportsFailureCallback() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        connectAndBecomeReady(gatt, cb)

        assertTrue(manager.sendText("hello_m5"))
        cb.onCharacteristicWrite(gatt, mockCharacteristic, 1)
        idleMain()

        assertEquals(1, listener.sentEvents.size)
        val ev = listener.sentEvents.single()
        assertEquals("hello_m5", ev.text)
        assertEquals(8, ev.byteLength)
        assertFalse(ev.success)
        assertEquals(1, ev.status)
    }

    // ==================== 失效模式 9：假就绪双保险拦截 + 自动转直连补发 ====================

    @Test
    fun test9_fakeReadyGuard1_getConnectionStateDisconnected_interceptsAndDirectConnectFlushes() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt1, cbCaptor.value)

        // 模拟冻结期间断连：断连回调滞留未到，但系统 getConnectionState 已为 STATE_DISCONNECTED
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_DISCONNECTED)

        assertTrue(manager.sendTextOrConnectAndSend("clip_after_freeze"))
        idleMain()

        // 第一道防线拦截：绝不在死 gatt1 上写入，直接关闭 gatt1 并发起 autoConnect=false 直连
        verify(gatt1, never()).writeCharacteristic(any(), any(ByteArray::class.java), anyInt())
        verify(gatt1, times(1)).close()
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(false),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        // 新直连建连成功并就绪后自动补发暂存文本
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_CONNECTED)
        val cb2 = cbCaptor.allValues.last()
        connectAndBecomeReady(gatt2, cb2)

        val payloadCaptor = ArgumentCaptor.forClass(ByteArray::class.java)
        verify(gatt2, times(1)).writeCharacteristic(
            eq(mockCharacteristic),
            payloadCaptor.capture(),
            eq(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
        )
        assertEquals("clip_after_freeze", FrameCodec.decodeFrame(payloadCaptor.value)!!.payload.toString(Charsets.UTF_8))
        cb2.onCharacteristicWrite(gatt2, mockCharacteristic, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        assertEquals(1, listener.sentEvents.size)
        assertTrue(listener.sentEvents.single().success)
    }

    @Test
    fun test9_fakeReadyGuard2_syncError4InGetConnectionStateBlindSpot_interceptsAndDirectConnectFlushes() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt1, cbCaptor.value)

        // 模拟系统其他服务仍连着电脑：getConnectionState 仍返 STATE_CONNECTED，
        // 但本应用 connId == null，writeCharacteristic 同步返回 4 (ERROR_DEVICE_NOT_CONNECTED)
        `when`(gatt1.writeCharacteristic(eq(mockCharacteristic), any(ByteArray::class.java), anyInt()))
            .thenReturn(4)

        assertTrue(manager.sendTextOrConnectAndSend("clip_connid_null"))
        idleMain()

        // 第二道防线拦截：清理脏 gatt1 并自动转入 autoConnect=false 直连补发
        verify(gatt1, times(1)).close()
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(false),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        val cb2 = cbCaptor.allValues.last()
        connectAndBecomeReady(gatt2, cb2)
        val payloadCaptor = ArgumentCaptor.forClass(ByteArray::class.java)
        verify(gatt2, times(1)).writeCharacteristic(
            eq(mockCharacteristic),
            payloadCaptor.capture(),
            eq(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
        )
        assertEquals("clip_connid_null", FrameCodec.decodeFrame(payloadCaptor.value)!!.payload.toString(Charsets.UTF_8))
    }

    @Test
    fun test9_fakeReadyGuard2_writeCharacteristicDeadObjectException_noCrashAndDirectConnectFlushes() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt1, cbCaptor.value)

        `when`(gatt1.writeCharacteristic(eq(mockCharacteristic), any(ByteArray::class.java), anyInt()))
            .thenThrow(RuntimeException(DeadObjectException()))

        assertTrue(manager.sendTextOrConnectAndSend("clip_dead_binder"))
        idleMain()

        verify(gatt1, times(1)).close()
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(false),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        val cb2 = cbCaptor.allValues.last()
        connectAndBecomeReady(gatt2, cb2)
        val payloadCaptor = ArgumentCaptor.forClass(ByteArray::class.java)
        verify(gatt2, times(1)).writeCharacteristic(
            eq(mockCharacteristic),
            payloadCaptor.capture(),
            eq(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
        )
        assertEquals("clip_dead_binder", FrameCodec.decodeFrame(payloadCaptor.value)!!.payload.toString(Charsets.UTF_8))
    }

    @Test
    fun test9_fakeReadyGuard2_syncError9ProfileNotBound_interceptsAndDirectConnectFlushes() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt1, cbCaptor.value)

        // 模拟蓝牙服务未绑定：writeCharacteristic 同步返回 9 (ERROR_PROFILE_SERVICE_NOT_BOUND)
        `when`(gatt1.writeCharacteristic(eq(mockCharacteristic), any(ByteArray::class.java), anyInt()))
            .thenReturn(9)

        assertTrue(manager.sendTextOrConnectAndSend("clip_service_not_bound"))
        idleMain()

        verify(gatt1, times(1)).close()
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(false),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        val cb2 = cbCaptor.allValues.last()
        connectAndBecomeReady(gatt2, cb2)
        val payloadCaptor = ArgumentCaptor.forClass(ByteArray::class.java)
        verify(gatt2, times(1)).writeCharacteristic(
            eq(mockCharacteristic),
            payloadCaptor.capture(),
            eq(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
        )
        assertEquals("clip_service_not_bound", FrameCodec.decodeFrame(payloadCaptor.value)!!.payload.toString(Charsets.UTF_8))
    }

    // ==================== 失效模式 3 & 7：链路复用与 onServiceChanged ====================

    @Test
    fun test3_physicalLinkConnectedButNotReady_reusesLinkAndFlushesWithoutClosingGatt() {
        val gatt = createMockGatt()
        // 首次连接时电脑暂未注册 0xFFF0，物理链路保持连接但未就绪
        `when`(gatt.getService(BleConstants.SERVICE_UUID)).thenReturn(null)
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        assertFalse(manager.isChannelReady())

        // 电脑端服务就绪后点击磁贴：应复用当前物理链路重启 L4 初始化，不关闭 gatt
        `when`(gatt.getService(BleConstants.SERVICE_UUID)).thenReturn(mockService)
        assertTrue(manager.sendTextOrConnectAndSend("clip_reuse_link"))
        idleMain()

        verify(gatt, never()).close()
        verify(gatt, times(2)).requestMtu(BleConstants.REQUESTED_MTU)

        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onDescriptorWrite(gatt, mockCccd, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        val payloadCaptor = ArgumentCaptor.forClass(ByteArray::class.java)
        verify(gatt, times(1)).writeCharacteristic(
            eq(mockCharacteristic),
            payloadCaptor.capture(),
            eq(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
        )
        assertEquals("clip_reuse_link", FrameCodec.decodeFrame(payloadCaptor.value)!!.payload.toString(Charsets.UTF_8))
    }

    @Test
    fun test7_onServiceChanged_rediscoversAndResubscribesWithoutDroppingPhysicalLink() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        connectAndBecomeReady(gatt, cb)

        cb.onServiceChanged(gatt)
        idleMain()
        assertFalse("服务变更重新发现期间应先退出就绪态", manager.isChannelReady())
        verify(gatt, never()).close()
        verify(gatt, times(2)).discoverServices()

        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onDescriptorWrite(gatt, mockCccd, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        assertTrue(manager.isChannelReady())
        verify(gatt, times(2)).writeDescriptor(eq(mockCccd), any(ByteArray::class.java))
    }

    // ==================== 失效模式 P1 / P4 / P5 / P6：配对广播与状态机边界 ====================

    @Test
    fun testP1_systemUnbondBroadcast_clearsGattAndSavedPrefs() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt, cbCaptor.value)

        val unbondIntent = Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
            putExtra(BluetoothDevice.EXTRA_DEVICE, mockDevice)
            putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_BONDED)
            putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
        }
        baseApp.sendBroadcast(unbondIntent)
        idleMain()

        verify(gatt, times(1)).close()
        assertFalse(manager.isChannelReady())
        val prefs = baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
        assertNull(prefs.getString(BleConstants.KEY_LAST_ADDRESS, null))
        assertNull(prefs.getString(BleConstants.KEY_LAST_NAME, null))
        assertTrue(listener.states.any { it.contains("已取消配对") })
    }

    @Test
    fun testP4_bondReceiverMatchesByDeviceNameWhenRpaResolvesToIdentityAddress() {
        val rpaDevice = createMockDevice("45:5B:E9:05:E8:2A", pcName, BluetoothDevice.BOND_NONE)
        `when`(rpaDevice.createBond()).thenReturn(true)
        val gatt = createMockGatt(rpaDevice)
        val cbCaptor = bindConnectGattSequence(rpaDevice, gatt)

        manager.connectOrPair(rpaDevice)
        advanceMain(200L)
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        verify(rpaDevice, times(1)).createBond()

        // 配对完成广播携带解析后的新身份地址，但设备名一致
        val identityDevice = createMockDevice(pcAddress, pcName, BluetoothDevice.BOND_BONDED)
        val bondedIntent = Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
            putExtra(BluetoothDevice.EXTRA_DEVICE, identityDevice)
            putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_BONDING)
            putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED)
        }
        baseApp.sendBroadcast(bondedIntent)
        idleMain()

        // 不漏接广播：更新历史地址并继续开启 CCCD 订阅
        verify(gatt, times(1)).writeDescriptor(eq(mockCccd), any(ByteArray::class.java))
        val prefs = baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals(pcAddress, prefs.getString(BleConstants.KEY_LAST_ADDRESS, null))
    }

    @Test
    fun testP5_unbondedDeviceMissingDedicatedService_disconnectsWithoutPairing() {
        val strangerDevice = createMockDevice("AA:BB:CC:11:22:33", "xiaolan-1155", BluetoothDevice.BOND_NONE)
        val gatt = createMockGatt(strangerDevice)
        `when`(gatt.getService(BleConstants.SERVICE_UUID)).thenReturn(null)
        `when`(gatt.services).thenReturn(emptyList())
        val cbCaptor = bindConnectGattSequence(strangerDevice, gatt)

        manager.connectOrPair(strangerDevice)
        advanceMain(200L)
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()

        verify(strangerDevice, never()).createBond()
        verify(gatt, times(1)).disconnect()
        verify(gatt, times(1)).close()
        assertFalse(manager.isDeviceSaved("AA:BB:CC:11:22:33"))
        val pending = manager.getPendingPairing()
        assertTrue(pending != null && pending.isFailed && !pending.canRetry)
    }

    @Test
    fun testP6_pairingCancelledDuringBonding_closesLingeringPhysicalLink() {
        val unbondedDevice = createMockDevice(pcAddress, pcName, BluetoothDevice.BOND_NONE)
        `when`(unbondedDevice.createBond()).thenReturn(true)
        val gatt = createMockGatt(unbondedDevice)
        val cbCaptor = bindConnectGattSequence(unbondedDevice, gatt)

        manager.connectOrPair(unbondedDevice)
        advanceMain(200L)
        val cb = cbCaptor.value

        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        verify(unbondedDevice, times(1)).createBond()

        val cancelIntent = Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
            putExtra(BluetoothDevice.EXTRA_DEVICE, unbondedDevice)
            putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_BONDING)
            putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
        }
        baseApp.sendBroadcast(cancelIntent)
        idleMain()

        verify(gatt, times(1)).disconnect()
        verify(gatt, times(1)).close()
        assertTrue(listener.states.any { it.contains("配对未完成") })
    }

    // ==================== 核心回归验证：1B / P3 / 2 / 10 ====================

    @Test
    fun test1B_and_P3_btOffInAutoConnectWaitingAndDisconnectWhileBtOff_thenOnRebuilds() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        manager.reconnectLastBondedSilent()

        // 挂起等待态关闭蓝牙（不发 GATT 回调）
        `when`(mockAdapter.isEnabled).thenReturn(false)
        `when`(mockDevice.bondState).thenReturn(BluetoothDevice.BOND_NONE)
        baseApp.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_OFF)
            }
        )
        idleMain()
        verify(gatt1, times(1)).close()

        // 重开蓝牙，500ms 后自动重建 autoConnect=true
        `when`(mockAdapter.isEnabled).thenReturn(true)
        `when`(mockDevice.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        baseApp.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON)
            }
        )
        advanceMain(500L)
        verify(mockDevice, times(2)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }

    @Test
    fun test2_staleGattDisconnectFromBinderThread_isolatedFromActiveConnection() {
        val gatt1 = createMockGatt()
        val gatt2 = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt1, gatt2)

        // gatt1 处于 autoConnect=true 等待态，此时物理链路未连接
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_DISCONNECTED)
        manager.reconnectLastBondedSilent()
        val cb1 = cbCaptor.value

        // 点磁贴触发直连，清理旧句柄 300ms 缓冲后切换到新对象 gatt2 并建连就绪
        manager.sendTextOrConnectAndSend("trigger_new_gatt")
        advanceMain(300L)
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_CONNECTED)
        val cb2 = cbCaptor.allValues.last()
        connectAndBecomeReady(gatt2, cb2)

        // 从后台线程模拟旧 gatt1 迟到断连回调
        val latch = CountDownLatch(1)
        Thread {
            cb1.onConnectionStateChange(gatt1, 8, BluetoothProfile.STATE_DISCONNECTED)
            latch.countDown()
        }.start()
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        idleMain()

        // 旧回调被隔离，不影响活跃的 gatt2
        assertTrue(manager.isChannelReady())
        verify(gatt2, never()).close()
        verify(gatt1, atLeastOnce()).close()
    }

    @Test
    fun test10_concurrentMultiChunkSend_preservesInFlightQueueAndFlushesNext() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)

        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        connectAndBecomeReady(gatt, cb)

        val msg1 = "A".repeat(600) // 分 2 片：512 B + 88 B
        val msg2 = "B".repeat(600) // 分 2 片：512 B + 88 B

        assertTrue(manager.sendText(msg1))
        // 第 1 笔第 1 片仍在途，立即发起第 2 笔写入
        assertTrue(manager.sendText(msg2))

        // 依次收到 4 片写回执
        repeat(4) {
            cb.onCharacteristicWrite(gatt, mockCharacteristic, BluetoothGatt.GATT_SUCCESS)
            idleMain()
        }

        val payloadCaptor = ArgumentCaptor.forClass(ByteArray::class.java)
        verify(gatt, times(4)).writeCharacteristic(
            eq(mockCharacteristic),
            payloadCaptor.capture(),
            eq(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
        )
        // 每帧 8 字节帧头 + 最多 504 字节数据区：600 B 拆为 (8+504=512 B) + (8+96=104 B)
        assertEquals(listOf(512, 104, 512, 104), payloadCaptor.allValues.map { it.size })
        val f0 = FrameCodec.decodeFrame(payloadCaptor.allValues[0])!!
        val f1 = FrameCodec.decodeFrame(payloadCaptor.allValues[1])!!
        val f2 = FrameCodec.decodeFrame(payloadCaptor.allValues[2])!!
        val f3 = FrameCodec.decodeFrame(payloadCaptor.allValues[3])!!
        assertEquals(f0.msgId, f1.msgId)
        assertEquals(f2.msgId, f3.msgId)
        assertEquals((f0.msgId + 1) and 0xFFFF, f2.msgId)
        assertEquals(2, listener.sentEvents.size)
        assertEquals(msg1, listener.sentEvents[0].text)
        assertEquals(600, listener.sentEvents[0].byteLength)
        assertTrue(listener.sentEvents[0].success)
        assertEquals(msg2, listener.sentEvents[1].text)
        assertEquals(600, listener.sentEvents[1].byteLength)
        assertTrue(listener.sentEvents[1].success)
    }

    @Test
    fun testScanPrunesStaleDeviceAfterTwoSecondsAndKeepsActiveDevice() {
        val mockScanner = mock(BluetoothLeScanner::class.java)
        `when`(mockAdapter.bluetoothLeScanner).thenReturn(mockScanner)

        val scanCbCaptor = ArgumentCaptor.forClass(ScanCallback::class.java)
        manager.startScan()
        idleMain()
        verify(mockScanner).startScan(eq(null), any(ScanSettings::class.java), scanCbCaptor.capture())
        val scanCb = scanCbCaptor.value

        val mockRecord = mock(ScanRecord::class.java)
        `when`(mockRecord.serviceUuids).thenReturn(listOf(ParcelUuid(BleConstants.SERVICE_UUID)))
        `when`(mockRecord.getServiceData(ParcelUuid(BleConstants.SERVICE_UUID))).thenReturn(null)
        `when`(mockRecord.deviceName).thenReturn(pcName)

        val mockResult = mock(ScanResult::class.java)
        `when`(mockResult.scanRecord).thenReturn(mockRecord)
        `when`(mockResult.device).thenReturn(mockDevice)
        `when`(mockResult.rssi).thenReturn(-45)

        // 首次收到广播，列表出现 1 台设备
        scanCb.onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, mockResult)
        idleMain()
        assertEquals(1, listener.deviceSnapshots.last().size)
        assertEquals(pcAddress, listener.deviceSnapshots.last()[0].address)

        // 1.2 秒后继续收到广播，设备刷新时间戳，不应被误移除
        shadowOf(Looper.getMainLooper()).idleFor(1200, TimeUnit.MILLISECONDS)
        scanCb.onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, mockResult)
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(1000, TimeUnit.MILLISECONDS)
        assertEquals(1, listener.deviceSnapshots.last().size)

        // 停止广播超过 2 秒后，巡检任务自动移除过期设备
        shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)
        assertTrue(listener.deviceSnapshots.last().isEmpty())

        manager.stopScan()
    }

    @Test
    fun testSavedDeviceStore_multiDeviceUpsertRemoveAndLegacyMigration() {
        val prefs = baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putString(BleConstants.KEY_LAST_ADDRESS, "AA:BB:CC:DD:EE:01")
            .putString(BleConstants.KEY_LAST_NAME, "Desktop-Home")
            .commit()

        // 兼容旧版单设备自动迁入列表
        val migrated = SavedDeviceStore.loadAll(prefs)
        assertEquals(1, migrated.size)
        assertEquals("AA:BB:CC:DD:EE:01", migrated[0].address)
        assertTrue(SavedDeviceStore.contains(prefs, "aa:bb:cc:dd:ee:01"))

        // 追加第二台设备并设为活跃
        val two = SavedDeviceStore.upsert(prefs, "AA:BB:CC:DD:EE:02", "Laptop-Work", makeActive = true, nowMs = 2000L)
        assertEquals(2, two.size)
        assertEquals("AA:BB:CC:DD:EE:02", two[0].address)
        assertEquals("AA:BB:CC:DD:EE:02", SavedDeviceStore.getActiveAddress(prefs))

        // 移除当前活跃设备后自动回退到剩余设备
        val afterRemove = SavedDeviceStore.remove(prefs, "AA:BB:CC:DD:EE:02")
        assertEquals(1, afterRemove.size)
        assertEquals("AA:BB:CC:DD:EE:01", afterRemove[0].address)
        assertEquals("AA:BB:CC:DD:EE:01", SavedDeviceStore.getActiveAddress(prefs))
        assertFalse(SavedDeviceStore.contains(prefs, "AA:BB:CC:DD:EE:02"))
    }

    @Test
    fun testMultiDeviceSwitchAndRemoveInBleClientManager() {
        val pc2Address = "EC:1A:C3:55:99:88"
        val pc2Name = "Laptop-Office"
        val mockDevice2 = mock(BluetoothDevice::class.java)
        `when`(mockDevice2.address).thenReturn(pc2Address)
        `when`(mockDevice2.name).thenReturn(pc2Name)
        `when`(mockDevice2.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        `when`(mockAdapter.bondedDevices).thenReturn(setOf(mockDevice, mockDevice2))
        `when`(mockBluetoothManager.getConnectionState(mockDevice2, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_CONNECTED)

        val gatt1 = createMockGatt()
        val gatt2 = mock(BluetoothGatt::class.java)
        `when`(gatt2.device).thenReturn(mockDevice2)
        `when`(gatt2.services).thenReturn(listOf(mockService))
        `when`(gatt2.getService(BleConstants.SERVICE_UUID)).thenReturn(mockService)
        `when`(gatt2.requestMtu(anyInt())).thenReturn(true)
        `when`(gatt2.discoverServices()).thenReturn(true)
        `when`(gatt2.setCharacteristicNotification(any(), anyBoolean())).thenReturn(true)
        `when`(gatt2.writeDescriptor(any(), any())).thenReturn(0)

        val cb1Captor = bindConnectGattSequence(mockDevice, gatt1)
        val cb2Captor = bindConnectGattSequence(mockDevice2, gatt2)

        // 先连 PC1 并就绪
        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt1, cb1Captor.value)
        assertTrue(manager.isChannelReady())

        // 切换到 PC2：应自动保存两台设备，断开 PC1 并连上 PC2
        assertTrue(manager.connectSavedDevice(pc2Address))
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        connectAndBecomeReady(gatt2, cb2Captor.value)

        val saved = manager.getSavedDevices()
        assertEquals(2, saved.size)
        assertEquals(pc2Address, saved[0].address)
        assertEquals(pcAddress, saved[1].address)
        verify(gatt1, atLeastOnce()).close()
        assertTrue(manager.isChannelReady())

        // 移除非活跃的 PC1，不影响 PC2 的活跃通道
        manager.removeSavedDevice(pcAddress)
        assertTrue(manager.isChannelReady())
        assertEquals(1, manager.getSavedDevices().size)
        assertEquals(pc2Address, manager.getSavedDevices()[0].address)
    }

    @Test
    fun testAdr007_connectSavedDeviceRejectsUnbondedAndPrunesStaleRecords() {
        val prefs = baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val staleAddr = "45:AA:BB:CC:DD:EE"
        SavedDeviceStore.upsert(prefs, staleAddr, "Stale-RPA-PC", makeActive = false)

        // 蓝牙开启时与系统已配对列表核对，自动清理未在系统配对表中的残留记录
        val synced = manager.getSavedDevices()
        assertEquals(1, synced.size)
        assertEquals(pcAddress, synced[0].address)

        // 尝试连接未配对地址：直接返回 false 且绝不写入保存列表
        assertFalse(manager.connectSavedDevice(staleAddr))
        assertFalse(manager.isDeviceSaved(staleAddr))
    }

    @Test
    fun testAdr007_pairingFailureRetainsRetryablePendingAndSkipsOldPcSilentReconnect() {
        val newPc = createMockDevice("45:11:22:33:44:55", "ZHIPENG-LEI", BluetoothDevice.BOND_NONE)
        `when`(newPc.createBond()).thenReturn(true)
        val pairingGatt = createMockGatt(newPc)
        val pairingCbCaptor = bindConnectGattSequence(newPc, pairingGatt)

        // 发起新电脑配对
        manager.connectOrPair(newPc)
        advanceMain(200L)
        val cb = pairingCbCaptor.value

        // 配对进行中，保活服务触发静默回连应直接跳过，不得拉起旧电脑
        assertFalse(manager.reconnectLastBondedSilent())
        verify(mockDevice, never()).connectGatt(
            any(Context::class.java),
            anyBoolean(),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        // 模拟服务发现后发起配对，随后对端因未开启配对通知超时断开
        cb.onConnectionStateChange(pairingGatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        idleMain()
        cb.onMtuChanged(pairingGatt, 517, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        cb.onServicesDiscovered(pairingGatt, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        verify(newPc, times(1)).createBond()

        cb.onConnectionStateChange(pairingGatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        idleMain()

        // 未配对设备绝不写入已保存列表，但在内存中保留可重试的待配对卡片
        assertFalse(manager.isDeviceSaved("45:11:22:33:44:55"))
        val failedPending = manager.getPendingPairing()
        assertTrue(failedPending != null && failedPending.isFailed && failedPending.canRetry)
        assertTrue(failedPending!!.statusText.contains("当新的蓝牙设备要连接时通知我"))
    }

    @Test
    fun testAdr007_multiDeviceStandbyAutoConnect_switchesToSecondPcWhenConnected() {
        val pc2Address = "EC:1A:C3:55:99:88"
        val pc2Name = "Laptop-Office"
        val mockDevice2 = createMockDevice(pc2Address, pc2Name, BluetoothDevice.BOND_BONDED)
        `when`(mockAdapter.bondedDevices).thenReturn(setOf(mockDevice, mockDevice2))
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_DISCONNECTED)
        `when`(mockBluetoothManager.getConnectionState(mockDevice2, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_CONNECTED)

        val prefs = baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
        SavedDeviceStore.upsert(prefs, pcAddress, pcName, makeActive = true)
        SavedDeviceStore.upsert(prefs, pc2Address, pc2Name, makeActive = false)

        val gatt1 = createMockGatt(mockDevice)
        val gatt2 = createMockGatt(mockDevice2)
        bindConnectGattSequence(mockDevice, gatt1)
        val cb2Captor = bindConnectGattSequence(mockDevice2, gatt2)

        // 无活跃连接时静默回连：主等待 PC1 立即挂起，待命 PC2 延后 300 ms 错峰挂起
        assertTrue(manager.reconnectLastBondedSilent())
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
        verify(mockDevice2, never()).connectGatt(
            any(Context::class.java),
            anyBoolean(),
            any(BluetoothGattCallback::class.java),
            anyInt(),
        )

        advanceMain(300L)
        verify(mockDevice2, times(1)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        // 模拟用户走到 PC2 旁，PC2 率先连上并完成初始化
        val cb2 = cb2Captor.value
        connectAndBecomeReady(gatt2, cb2)

        // PC2 成为当前活跃连接，PC1 的等待句柄应被关闭释放
        verify(gatt1, atLeastOnce()).close()
        assertTrue(manager.isChannelReady())
        assertEquals(pc2Address, manager.getActiveSavedAddress())
    }

    @Test
    fun test16_payloadOver16Kb_rejectedBeforeConnectAndWrite() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)
        manager.reconnectLastBondedSilent()
        connectAndBecomeReady(gatt, cbCaptor.value)

        val oversized = "A".repeat(FrameCodec.MAX_MESSAGE_BYTES + 1)
        assertTrue(manager.sendTextOrConnectAndSend(oversized))
        idleMain()

        verify(gatt, never()).writeCharacteristic(
            eq(mockCharacteristic),
            any(ByteArray::class.java),
            anyInt(),
        )
        assertEquals(1, listener.sentEvents.size)
        assertFalse(listener.sentEvents.single().success)
        assertEquals(BleClientManager.STATUS_PAYLOAD_TOO_LARGE, listener.sentEvents.single().status)
    }

    @Test
    fun test17_shortMessageBelow10Chunks_doesNotRequestHighPriority() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)
        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        connectAndBecomeReady(gatt, cb)

        // 9 帧 = 9 * 504 B = 4536 B，低于 10 帧阈值，不应触发连接优先级切换
        val nineChunks = "A".repeat(9 * 504)
        assertTrue(manager.sendText(nineChunks))
        repeat(9) {
            cb.onCharacteristicWrite(gatt, mockCharacteristic, BluetoothGatt.GATT_SUCCESS)
            idleMain()
        }

        verify(gatt, never()).requestConnectionPriority(anyInt())
        assertEquals(1, listener.sentEvents.size)
        assertTrue(listener.sentEvents.single().success)
    }

    @Test
    fun test18_longMessageAtLeast10Chunks_requestsHighAndDebouncesFallback5s() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)
        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        connectAndBecomeReady(gatt, cb)

        // 10 帧 = 10 * 504 B = 5040 B，发出首帧时立刻申请 HIGH
        val tenChunks = "B".repeat(10 * 504)
        assertTrue(manager.sendText(tenChunks))
        verify(gatt, times(1)).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

        repeat(10) {
            cb.onCharacteristicWrite(gatt, mockCharacteristic, BluetoothGatt.GATT_SUCCESS)
            idleMain()
        }
        verify(gatt, never()).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)

        // 3 秒后发一条新消息：应取消上次 5 秒倒计时、直接复用当前 HIGH（不重复请求 HIGH）
        advanceMain(3000L)
        verify(gatt, never()).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)

        assertTrue(manager.sendText("follow_up_within_5s"))
        cb.onCharacteristicWrite(gatt, mockCharacteristic, BluetoothGatt.GATT_SUCCESS)
        idleMain()
        verify(gatt, times(1)).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

        // 再过 4 秒（距上次发送 4 秒）仍保持 HIGH，满 5 秒后自动回退 BALANCED
        advanceMain(4000L)
        verify(gatt, never()).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        advanceMain(1000L)
        verify(gatt, times(1)).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
    }

    @Test
    fun test19_disconnectDuringHighPriorityFallbackWindow_cancelsTimerWithoutBalancedCall() {
        val gatt = createMockGatt()
        val cbCaptor = bindConnectGattSequence(mockDevice, gatt)
        manager.reconnectLastBondedSilent()
        val cb = cbCaptor.value
        connectAndBecomeReady(gatt, cb)

        val tenChunks = "C".repeat(10 * 504)
        assertTrue(manager.sendText(tenChunks))
        repeat(10) {
            cb.onCharacteristicWrite(gatt, mockCharacteristic, BluetoothGatt.GATT_SUCCESS)
            idleMain()
        }
        verify(gatt, times(1)).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

        // 2 秒后主动断开，5 秒防抖计时器应被取消，不再对已关闭 GATT 调用 BALANCED
        advanceMain(2000L)
        manager.disconnect()
        advanceMain(5000L)
        verify(gatt, never()).requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
    }

    @Test
    fun test20_sendTimeoutFallback_buffersCleanupAndStaggersStandbyConnects() {
        val pc2Address = "EC:1A:C3:55:99:77"
        val pc2Name = "Laptop-Backup"
        val mockDevice2 = createMockDevice(pc2Address, pc2Name, BluetoothDevice.BOND_BONDED)
        `when`(mockAdapter.bondedDevices).thenReturn(setOf(mockDevice, mockDevice2))
        `when`(mockBluetoothManager.getConnectionState(mockDevice, BluetoothProfile.GATT))
            .thenReturn(BluetoothProfile.STATE_DISCONNECTED)

        val prefs = baseApp.getSharedPreferences(BleConstants.PREFS_NAME, Context.MODE_PRIVATE)
        SavedDeviceStore.upsert(prefs, pcAddress, pcName, makeActive = true)
        SavedDeviceStore.upsert(prefs, pc2Address, pc2Name, makeActive = false)

        val directGatt = createMockGatt(mockDevice)
        val autoGatt1 = createMockGatt(mockDevice)
        val autoGatt2 = createMockGatt(mockDevice2)
        bindConnectGattSequence(mockDevice, directGatt, autoGatt1)
        bindConnectGattSequence(mockDevice2, autoGatt2)

        // 发起串行投送（冷启动直接发起 autoConnect=false 直连）
        assertTrue(manager.sendTextOrConnectAndSend("hello", connectTimeoutMs = 5000L))
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(false),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        // 5 秒直连超时：应先关闭超时直连句柄，且不立即在同一毫秒发起 autoConnect=true
        advanceMain(5000L)
        verify(directGatt, atLeastOnce()).close()
        verify(mockDevice, never()).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
        verify(mockDevice2, never()).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        // 300 ms 缓冲后挂起首台 PC1（autoConnect=true），此时 PC2 仍未挂起
        advanceMain(300L)
        verify(mockDevice, times(1)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
        verify(mockDevice2, never()).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )

        // 再过 300 ms 后错峰挂起第 2 台 PC2（autoConnect=true）
        advanceMain(300L)
        verify(mockDevice2, times(1)).connectGatt(
            any(Context::class.java),
            eq(true),
            any(BluetoothGattCallback::class.java),
            eq(BluetoothDevice.TRANSPORT_LE),
        )
    }
}
