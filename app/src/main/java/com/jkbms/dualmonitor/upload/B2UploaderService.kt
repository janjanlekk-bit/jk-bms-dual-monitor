package com.jkbms.dualmonitor.upload

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import com.jkbms.dualmonitor.ble.BmsConnection
import com.jkbms.dualmonitor.model.BmsData
import com.jkbms.dualmonitor.model.ConnectionStatus
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * Headless BLE -> Firebase uploader for Battery 2 (Malapatan).
 * Connects to the B2 JK BMS over BLE and PUTs live JSON to /telemetry_b2.json every ~5 s,
 * so the Angono ESP32 (which owns /telemetry) never overwrites it.
 */
@SuppressLint("MissingPermission")
class B2UploaderService : Service() {

    companion object {
        private const val TAG = "B2Uploader"
        private const val CHANNEL_ID = "b2_uploader"
        private const val NOTIFICATION_ID = 2002
        private const val UPLOAD_INTERVAL_MS = 5000L
        private const val FRESH_MS = 15000L

        const val PREFS = "jk_bms_prefs"
        const val PREF_ENABLED = "b2_uploader_enabled"
        const val PREF_MAC = "b2_uploader_mac"
        const val DEFAULT_MAC = "C8:47:80:1C:14:68"
        const val DEFAULT_FIREBASE_URL = "https://jkbms-monitor-963f7-default-rtdb.asia-southeast1.firebasedatabase.app"
        const val DEFAULT_FIREBASE_AUTH = "5VfH1ajdcxr3ohBzIc8pyT13wycrsBN6yzKdT6k0"

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, false)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()
            if (enabled) {
                val intent = Intent(context, B2UploaderService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } else {
                context.stopService(Intent(context, B2UploaderService::class.java))
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runJob: Job? = null
    private var connection: BmsConnection? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (runJob?.isActive != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jkbms:b2uploader").apply {
                setReferenceCounted(false)
                acquire()
            }
            runJob = scope.launch { runUploader() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runJob?.cancel()
        connection?.disconnect()
        connection = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Battery 2 uploader", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("JK BMS Battery 2 uploader")
            .setContentText("BLE \u2192 Firebase /telemetry_b2")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private suspend fun runUploader() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val mac = prefs.getString(PREF_MAC, DEFAULT_MAC) ?: DEFAULT_MAC

        val conn = BmsConnection("B2", applicationContext, scope)
        connection = conn
        scope.launch { conn.logFlow.collect { Log.d(TAG, it) } }

        // A short scan lets the stack learn the device's address type before connectGatt.
        val found = scanForDevice(mac, 15000L)
        Log.i(TAG, "Scan for $mac: ${if (found) "found" else "not seen, connecting anyway"}")
        conn.connect(mac)

        while (currentCoroutineContext().isActive) {
            delay(UPLOAD_INTERVAL_MS)
            try {
                val ok = uploadB2(buildJson(conn.bmsState.value))
                if (!ok) Log.w(TAG, "Firebase upload failed")
            } catch (e: Exception) {
                Log.w(TAG, "Firebase upload error", e)
            }
        }
    }

    private suspend fun scanForDevice(mac: String, timeoutMs: Long): Boolean {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
        val scanner = adapter.bluetoothLeScanner ?: return false
        val result = CompletableDeferred<Boolean>()
        val seen = HashMap<String, Pair<String?, Int>>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val addr = r.device.address
                seen[addr] = Pair(r.scanRecord?.deviceName ?: r.device.name, r.rssi)
                if (addr.equals(mac, ignoreCase = true)) result.complete(true)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "BLE scan failed: $errorCode")
                result.complete(false)
            }
        }
        return try {
            // Unfiltered scan, matched by address in the callback: more robust than a hardware address filter.
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(null, settings, callback)
            val found = withTimeoutOrNull(timeoutMs) { result.await() } ?: false
            Log.i(TAG, "Scan saw ${seen.size} BLE devices: " +
                seen.entries.sortedByDescending { it.value.second }.take(12)
                    .joinToString { "${it.key}(${it.value.first ?: "?"},${it.value.second}dBm)" })
            found
        } catch (e: Exception) {
            Log.w(TAG, "BLE scan error", e)
            false
        } finally {
            try { scanner.stopScan(callback) } catch (_: Exception) {}
        }
    }

    private fun r(value: Float, decimals: Int): Double {
        if (value.isNaN() || value.isInfinite()) return 0.0
        var f = 1.0
        repeat(decimals) { f *= 10.0 }
        return (value * f).roundToInt() / f
    }

    private fun buildJson(b: BmsData): String {
        val fresh = b.connectionStatus == ConnectionStatus.CONNECTED &&
            b.lastUpdate > 0 && System.currentTimeMillis() - b.lastUpdate < FRESH_MS
        val cells = JSONArray()
        b.cells.forEach { cells.put(r(it.voltage, 3)) }
        return JSONObject().apply {
            put("name", "48V 100Ah #2")
            put("connected", fresh)
            put("voltage", r(b.voltage, 2))
            put("current", if (fresh) r(b.current, 2) else 0.0)
            put("power", if (fresh) r(b.power, 1) else 0.0)
            put("soc", b.soc)
            put("remainingAh", r(b.remainingCapacityAh, 1))
            put("nominalAh", r(b.nominalCapacityAh, 1))
            put("deltaMv", b.deltaVoltageMv)
            put("tempBatt", r(b.tempBatt, 1))
            put("tempMos", r(b.tempMos, 1))
            put("cycles", b.cycleCount)
            put("cells", cells)
            put("timestamp", System.currentTimeMillis() / 1000L)
        }.toString()
    }

    private fun uploadB2(json: String): Boolean {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val base = (prefs.getString("firebase_url", DEFAULT_FIREBASE_URL) ?: DEFAULT_FIREBASE_URL).trim().removeSuffix("/")
        val auth = prefs.getString("firebase_auth", DEFAULT_FIREBASE_AUTH) ?: DEFAULT_FIREBASE_AUTH
        val authParam = if (auth.isNotBlank()) "?auth=$auth" else ""
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$base/telemetry_b2.json$authParam").openConnection() as HttpURLConnection
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } finally {
            conn?.disconnect()
        }
    }
}
