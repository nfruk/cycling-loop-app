package com.cyclingloop.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.view.WindowManager
import android.webkit.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingGeoOrigin: String? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var isScanning = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val hrServiceUuid = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
    private val hrCharUuid = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
    private val cccDescUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
            pendingGeoCallback = null
            pendingGeoOrigin = null
        }

    private val blePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val allGranted = permissions.values.all { it }
            if (allGranted) {
                startBleHeartRateScan()
            } else {
                notifyWatchStatus("يرجى منح صلاحية البلوتوث لربط الساعة", true)
            }
        }

    inner class AndroidBleBridge {
        @JavascriptInterface
        fun connectHeartRate() {
            mainHandler.post { checkBlePermissionsAndScan() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(true)
            allowFileAccess = true
            databaseEnabled = true
            cacheMode = android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK
        }

        webView.addJavascriptInterface(AndroidBleBridge(), "AndroidBleBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("https://www.google.com/maps")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                val fineGranted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED

                if (fineGranted) {
                    callback?.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun checkBlePermissionsAndScan() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (needed.isNotEmpty()) {
            blePermissionLauncher.launch(needed.toTypedArray())
        } else {
            startBleHeartRateScan()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleHeartRateScan() {
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            notifyWatchStatus("يرجى تشغيل البلوتوث في الهاتف أولاً", true)
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            notifyWatchStatus("البلوتوث غير متاح", true)
            return
        }
        if (isScanning) return
        isScanning = true

        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(hrServiceUuid)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val device = result?.device ?: return
                if (!isScanning) return
                isScanning = false
                scanner.stopScan(this)
                val name = device.name ?: "Huawei Watch"
                notifyWatchStatus("تم العثور على $name، جاري الاتصال...", false)
                connectToHeartRateDevice(device, name)
            }
        }

        scanner.startScan(listOf(filter), settings, callback)
        mainHandler.postDelayed({
            if (isScanning) {
                isScanning = false
                try { scanner.stopScan(callback) } catch (_: Exception) {}
                notifyWatchStatus("لم يتم العثور على ساعة تبث نبض القلب؛ فعّل (بث معدل ضربات القلب) في ساعة هواوي", true)
            }
        }, 10000)
    }

    @SuppressLint("MissingPermission")
    private fun connectToHeartRateDevice(device: BluetoothDevice, deviceName: String) {
        bluetoothGatt?.close()
        bluetoothGatt = device.connectGatt(this, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    notifyWatchStatus("تم ربط الساعة بنجاح!", false)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    notifyWatchStatus("انقطع الاتصال بالساعة", true)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val service = gatt.getService(hrServiceUuid) ?: return
                val char = service.getCharacteristic(hrCharUuid) ?: return
                gatt.setCharacteristicNotification(char, true)
                val desc = char.getDescriptor(cccDescUuid)
                if (desc != null) {
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(desc)
                }
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (characteristic.uuid == hrCharUuid) {
                    val data = characteristic.value ?: return
                    if (data.isEmpty()) return
                    val flag = data[0].toInt()
                    val isUint16 = (flag and 0x01) != 0
                    val bpm = if (isUint16 && data.size >= 3) {
                        ((data[2].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    } else if (data.size >= 2) {
                        data[1].toInt() and 0xFF
                    } else 0
                    if (bpm > 0) {
                        mainHandler.post {
                            webView.evaluateJavascript("window.onHeartRateData($bpm, '${deviceName.replace("'", "")}')", null)
                        }
                    }
                }
            }
        })
    }

    private fun notifyWatchStatus(msg: String, isError: Boolean) {
        val safeMsg = msg.replace("'", "")
        mainHandler.post {
            webView.evaluateJavascript("window.onWatchStatus('$safeMsg', $isError)", null)
        }
    }

    override fun onDestroy() {
        try { bluetoothGatt?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
