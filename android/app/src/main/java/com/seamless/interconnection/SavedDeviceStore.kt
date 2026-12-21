package com.seamless.interconnection

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 应用本地维护的已配对设备记录（展示在主页「已配对设备」列表中）。
 */
data class SavedDevice(
    val address: String,
    val name: String,
    val lastConnectedMs: Long = 0L,
)

object SavedDeviceStore {

    fun loadAll(prefs: SharedPreferences): List<SavedDevice> {
        val raw = prefs.getString(BleConstants.KEY_SAVED_DEVICES, null)
        val result = mutableListOf<SavedDevice>()
        val seen = HashSet<String>()

        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val addr = obj.optString("address", "").trim()
                    if (addr.isEmpty()) continue
                    val key = addr.uppercase()
                    if (!seen.add(key)) continue
                    val name = obj.optString("name", "").ifBlank { addr }
                    val lastMs = obj.optLong("lastConnectedMs", 0L)
                    result.add(SavedDevice(addr, name, lastMs))
                }
            } catch (_: Exception) {
            }
        }

        // 兼容旧版单设备存储：若旧字段存在且尚未进入多设备列表，自动补录
        val legacyAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)?.trim()
        if (!legacyAddr.isNullOrEmpty() && seen.add(legacyAddr.uppercase())) {
            val legacyName = prefs.getString(BleConstants.KEY_LAST_NAME, null)?.ifBlank { null } ?: legacyAddr
            result.add(0, SavedDevice(legacyAddr, legacyName, 0L))
        }

        return result
    }

    fun getActiveAddress(prefs: SharedPreferences): String? {
        val active = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)?.trim()
        if (!active.isNullOrEmpty()) return active
        return loadAll(prefs).firstOrNull()?.address
    }

    fun contains(prefs: SharedPreferences, address: String): Boolean {
        return loadAll(prefs).any { it.address.equals(address, ignoreCase = true) }
    }

    fun upsert(
        prefs: SharedPreferences,
        address: String,
        name: String?,
        makeActive: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): List<SavedDevice> {
        val cleanAddr = address.trim()
        if (cleanAddr.isEmpty()) return loadAll(prefs)

        val current = loadAll(prefs).toMutableList()
        val existingIdx = current.indexOfFirst { it.address.equals(cleanAddr, ignoreCase = true) }
        val existingName = if (existingIdx >= 0) current[existingIdx].name else null
        val resolvedName = name?.trim()?.takeIf { it.isNotEmpty() } ?: existingName ?: cleanAddr
        val updated = SavedDevice(cleanAddr, resolvedName, nowMs)

        if (existingIdx >= 0) {
            current.removeAt(existingIdx)
        }
        if (makeActive) {
            current.add(0, updated)
        } else {
            current.add(updated)
        }

        val editor = prefs.edit().putString(BleConstants.KEY_SAVED_DEVICES, serialize(current))
        if (makeActive) {
            editor.putString(BleConstants.KEY_LAST_ADDRESS, cleanAddr)
            editor.putString(BleConstants.KEY_LAST_NAME, resolvedName)
        }
        editor.apply()
        return current
    }

    fun remove(prefs: SharedPreferences, address: String): List<SavedDevice> {
        val current = loadAll(prefs).toMutableList()
        current.removeAll { it.address.equals(address, ignoreCase = true) }

        val editor = prefs.edit().putString(BleConstants.KEY_SAVED_DEVICES, serialize(current))
        val activeAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)
        if (activeAddr == null || activeAddr.equals(address, ignoreCase = true)) {
            val next = current.firstOrNull()
            if (next != null) {
                editor.putString(BleConstants.KEY_LAST_ADDRESS, next.address)
                editor.putString(BleConstants.KEY_LAST_NAME, next.name)
            } else {
                editor.remove(BleConstants.KEY_LAST_ADDRESS)
                editor.remove(BleConstants.KEY_LAST_NAME)
            }
        }
        editor.apply()
        return current
    }

    /**
     * 与 Android 系统已配对列表核对，清理本地残留的未配对记录（仅在蓝牙开启时调用）。
     */
    fun pruneUnbonded(prefs: SharedPreferences, bondedAddresses: Set<String>): List<SavedDevice> {
        val bondedUpper = bondedAddresses.map { it.trim().uppercase() }.toHashSet()
        val current = loadAll(prefs)
        val filtered = current.filter { bondedUpper.contains(it.address.uppercase()) }
        val activeAddr = prefs.getString(BleConstants.KEY_LAST_ADDRESS, null)?.trim()
        val activeInvalid = !activeAddr.isNullOrEmpty() && !bondedUpper.contains(activeAddr.uppercase())
        if (filtered.size == current.size && !activeInvalid) {
            return current
        }

        val editor = prefs.edit().putString(BleConstants.KEY_SAVED_DEVICES, serialize(filtered))
        if (activeInvalid || activeAddr.isNullOrEmpty()) {
            val next = filtered.firstOrNull()
            if (next != null) {
                editor.putString(BleConstants.KEY_LAST_ADDRESS, next.address)
                editor.putString(BleConstants.KEY_LAST_NAME, next.name)
            } else {
                editor.remove(BleConstants.KEY_LAST_ADDRESS)
                editor.remove(BleConstants.KEY_LAST_NAME)
            }
        }
        editor.apply()
        return filtered
    }

    private fun serialize(devices: List<SavedDevice>): String {
        val arr = JSONArray()
        for (d in devices) {
            val obj = JSONObject()
            obj.put("address", d.address)
            obj.put("name", d.name)
            obj.put("lastConnectedMs", d.lastConnectedMs)
            arr.put(obj)
        }
        return arr.toString()
    }
}
