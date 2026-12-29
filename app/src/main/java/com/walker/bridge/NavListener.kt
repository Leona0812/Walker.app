package com.walker.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale
import java.util.UUID

/**
 * 這個服務由 Android 系統常駐執行（打開「通知讀取權限」後就會自動啟動，
 * 手機重開機也會自己啟動），負責三件事：
 *  1. 讀 Google 地圖的導航通知 → 解析出左轉/右轉/距離
 *  2. 用藍牙把方向傳給助行器（R4），並接收助行器的警示
 *  3. 用中文語音唸出助行器的警示（有藍牙耳機就從耳機播）
 */
@SuppressLint("MissingPermission")
class NavListener : NotificationListenerService() {

    companion object {
        const val TAG = "WalkerBridge"
        const val MAPS_PKG = "com.google.android.apps.maps"
        const val DEVICE_NAME = "Walker-R4"
        val SERVICE_UUID: UUID = UUID.fromString("19b10000-e8f2-537e-4f6c-d104768a1214")
        val NAV_UUID: UUID = UUID.fromString("19b10001-e8f2-537e-4f6c-d104768a1214")
        val MSG_UUID: UUID = UUID.fromString("19b10002-e8f2-537e-4f6c-d104768a1214")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        @Volatile var instance: NavListener? = null
        @Volatile var bleStatus = "尚未開始"
        @Volatile var navStatus = "沒有導航"
        @Volatile var lastAlert = ""
        @Volatile var lastNotifText = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var navChar: BluetoothGattCharacteristic? = null
    private var connected = false
    private var writeBusy = false

    // 目前要送給助行器的導航
    private var navDir: Char = 'N'
    private var navMeters: Int = -1
    private var lastMsgSeq = -1

    // ───────────────── 服務生命週期 ─────────────────
    override fun onListenerConnected() {
        instance = this
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.TAIWAN
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                ttsReady = true
            }
        }
        startBle()
        main.postDelayed(heartbeat, 10_000)
    }

    override fun onListenerDisconnected() {
        main.removeCallbacksAndMessages(null)
        stopBle()
        tts?.shutdown(); tts = null; ttsReady = false
        instance = null
    }

    // ───────────────── Google 地圖通知 ─────────────────
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != MAPS_PKG || !sbn.isOngoing) return   // 只看導航中的常駐通知
        val ex = sbn.notification.extras
        val text = listOfNotNull(
            ex.getCharSequence("android.title"),
            ex.getCharSequence("android.text"),
            ex.getCharSequence("android.bigText"),
            ex.getCharSequence("android.subText")
        ).joinToString(" ").trim()
        if (text.isEmpty()) return
        lastNotifText = text
        val r = NavParser.parse(text)
        navStatus = NavParser.describe(r)
        Log.i(TAG, "導航通知：$text → ${r.dir} ${r.meters}")
        if (r.dir != navDir || r.meters != navMeters) {
            navDir = r.dir; navMeters = r.meters
            sendNav()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != MAPS_PKG || !sbn.isOngoing) return
        navDir = 'N'; navMeters = -1
        navStatus = "沒有導航"
        sendNav()
    }

    // 每 10 秒重送一次（讓助行器知道導航還在進行）
    private val heartbeat = object : Runnable {
        override fun run() {
            if (navDir != 'N') sendNav()
            main.postDelayed(this, 10_000)
        }
    }

    /** 測試用：從 App 畫面按按鈕 */
    fun testNav(dir: Char, meters: Int) {
        navDir = dir; navMeters = meters
        navStatus = "測試：" + NavParser.describe(NavParser.Result(dir, meters))
        sendNav()
    }

    // ───────────────── 藍牙 ─────────────────
    private fun hasBlePermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31)
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        else
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun restartBle() { stopBle(); main.postDelayed({ startBle() }, 500) }

    private fun startBle() {
        if (!hasBlePermission()) { bleStatus = "缺少藍牙權限（請打開 App 按「允許藍牙」）"; retryLater(); return }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) { bleStatus = "手機藍牙沒開"; retryLater(); return }
        scanner = adapter.bluetoothLeScanner
        val filters = listOf(ScanFilter.Builder().setDeviceName(DEVICE_NAME).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner?.startScan(filters, settings, scanCb)
            scanning = true
            bleStatus = "搜尋助行器中…"
        } catch (e: Exception) {
            bleStatus = "搜尋失敗：${e.message}"; retryLater()
        }
    }

    private fun stopBle() {
        try { if (scanning) scanner?.stopScan(scanCb) } catch (_: Exception) {}
        scanning = false
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; navChar = null; connected = false; writeBusy = false
    }

    private fun retryLater() {
        main.removeCallbacks(retryRunnable)
        main.postDelayed(retryRunnable, 5000)
    }
    private val retryRunnable = Runnable { stopBle(); startBle() }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (gatt != null) return
            try { scanner?.stopScan(this) } catch (_: Exception) {}
            scanning = false
            bleStatus = "連線中…"
            gatt = result.device.connectGatt(this@NavListener, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false; bleStatus = "搜尋失敗（$errorCode）"; retryLater()
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post { bleStatus = "已連線，讀取中…" }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val was = connected
                main.post {
                    try { g.close() } catch (_: Exception) {}
                    gatt = null; navChar = null; connected = false; writeBusy = false
                    bleStatus = "已斷線，重新搜尋中…"
                    if (was) speak("助行器藍牙斷線", true)
                    retryLater()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(SERVICE_UUID)
            if (svc == null) { main.post { bleStatus = "找不到助行器服務（R4 程式版本不對？）" }; g.disconnect(); return }
            val nav = svc.getCharacteristic(NAV_UUID)
            val msg = svc.getCharacteristic(MSG_UUID)
            main.post {
                navChar = nav
                connected = true
                bleStatus = "已連接助行器"
                speak("助行器已連接", false)
            }
            if (msg != null) {
                g.setCharacteristicNotification(msg, true)
                val d = msg.getDescriptor(CCCD_UUID)
                if (d != null) {
                    writeBusy = true
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(d)
                    }
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { writeBusy = false; sendNav() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { writeBusy = false; if (pendingNav) sendNav() }
        }

        // Android 13 以上
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == MSG_UUID) main.post { onAlert(value) }
        }
        // Android 12 以下
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            if (c.uuid == MSG_UUID) main.post { onAlert(v) }
        }
    }

    private var pendingNav = false

    /** 送導航給助行器：[方向字元, 距離低位元組, 距離高位元組]，距離 0xFFFF = 不知道 */
    private fun sendNav() {
        val g = gatt; val c = navChar
        if (g == null || c == null || !connected) return
        if (writeBusy) { pendingNav = true; return }
        pendingNav = false
        val m = if (navMeters in 0..65534) navMeters else 0xFFFF
        val bytes = byteArrayOf(navDir.code.toByte(), (m and 0xFF).toByte(), ((m shr 8) and 0xFF).toByte())
        writeBusy = true
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            c.value = bytes
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
        if (!ok) { writeBusy = false; pendingNav = true; main.postDelayed({ if (pendingNav) sendNav() }, 300) }
        // 保險：萬一沒收到寫入完成的回呼
        main.postDelayed({ writeBusy = false }, 500)
    }

    // ───────────────── 助行器警示 → 語音 ─────────────────
    // 助行器送來 4 個位元組：[序號, 訊息代碼, 參數1, 參數2]
    private fun onAlert(v: ByteArray) {
        if (v.size < 4) return
        val seq = v[0].toInt() and 0xFF
        if (seq == lastMsgSeq) return
        lastMsgSeq = seq
        val id = v[1].toInt() and 0xFF
        val p1 = v[2].toInt() and 0xFF
        val p2 = v[3].toInt() and 0xFF
        val (text, urgent) = alertText(id, p1, p2) ?: return
        lastAlert = text
        speak(text, urgent)
    }

    private fun side(i: Int) = when (i) { 0 -> "左前方"; 2 -> "右前方"; else -> "前方" }

    private fun alertText(id: Int, p1: Int, p2: Int): Pair<String, Boolean>? = when (id) {
        1 -> "前方很近，請停下" to true
        2 -> "前方約 ${p1 * 10} 公分有障礙" to false
        3 -> "前方已淨空" to false
        4 -> "左前方有障礙" to false
        5 -> "左前方很近，小心" to true
        6 -> "右前方有障礙" to false
        7 -> "右前方很近，小心" to true
        8 -> "${side(p1)}感測器異常，請小心" to true
        9 -> "偵測到紅燈，請停下等待" to true
        10 -> "偵測到綠燈，請確認安全再通行" to false
        11 -> "${side(p1)}有人" to false
        12 -> "${side(p1)}是認識的人" to false
        13 -> "相機斷線" to false
        14 -> "快撞到了，煞車中" to true
        15 -> "紅燈，助力暫停" to true
        16 -> "前方感測器異常，助力暫停" to true
        17 -> "壓力感測未就緒，推力輔助關閉" to false
        18 -> "助行器已啟動" to false
        else -> null
    }

    private fun speak(text: String, urgent: Boolean) {
        if (!ttsReady) return
        tts?.speak(text, if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "w${System.nanoTime()}")
    }
}
