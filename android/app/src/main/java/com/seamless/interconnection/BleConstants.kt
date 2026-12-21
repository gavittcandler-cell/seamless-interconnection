package com.seamless.interconnection

import java.util.UUID

object BleConstants {
    val SERVICE_UUID: UUID = UUID.fromString("9f6a4c10-3b7e-4d28-9a51-6e8b2c4f7a01")
    val CHAR_UUID: UUID = UUID.fromString("9f6a4c11-3b7e-4d28-9a51-6e8b2c4f7a01")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val REQUESTED_MTU = 517
    const val PREFS_NAME = "seamless_ble_m1"
    const val KEY_LAST_ADDRESS = "last_bonded_address"
    const val KEY_LAST_NAME = "last_bonded_name"
    const val KEY_SAVED_DEVICES = "saved_paired_devices_json"
}
