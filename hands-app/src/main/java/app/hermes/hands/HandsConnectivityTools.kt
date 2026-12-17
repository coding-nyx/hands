package app.hermes.hands

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Connectivity, location, sensors, haptics, and audio routing controls for Hands.
 */
internal class HandsConnectivityTools(
    private val context: Context,
    private val runShell: ((String) -> JSONObject)? = null,
) {
    fun execute(action: String, args: JSONObject, checkAllowed: () -> Unit): JSONObject? {
        if (action !in ACTIONS) return null
        checkAllowed()
        return when (action) {
            "device.wifi.status" -> wifiStatus()
            "device.wifi.scan" -> wifiScan()
            "device.wifi.set" -> wifiSet(args)
            "device.bluetooth.status" -> bluetoothStatus()
            "device.bluetooth.devices" -> bluetoothDevices()
            "device.bluetooth.set" -> bluetoothSet(args)
            "device.network.control" -> networkControl(args)
            "device.location.current" -> currentLocation(args)
            "device.sensors.list" -> listSensors()
            "device.sensors.read" -> readSensor(args)
            "device.haptics.vibrate" -> vibrate(args)
            "device.audio.route" -> audioRoute(args)
            else -> null
        }
    }

    @SuppressLint("MissingPermission")
    private fun wifiStatus(): JSONObject {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val link = active?.let { cm.getLinkProperties(it) }
        val info = runCatching { wm?.connectionInfo }.getOrNull()
        val out = JSONObject()
            .put("enabled", wm?.isWifiEnabled == true)
            .put("connected", onWifi)
            .put("interface", link?.interfaceName.orEmpty())
            .put("ip_addresses", JSONArray(link?.linkAddresses?.map { it.address.hostAddress }.orEmpty()))
        if (info != null) {
            out.put("ssid", info.ssid?.trim('"').orEmpty())
            out.put("rssi_dbm", info.rssi)
            out.put("link_speed_mbps", info.linkSpeed)
            out.put("frequency_mhz", info.frequency)
        }
        val shell = runShell?.let { fn -> runCatching { fn("cmd wifi status | head -n 25") }.getOrNull() }
        if (shell != null && shell.optInt("exit_code", -1) == 0) {
            out.put("shell_status", shell.optString("stdout").trim())
        }
        return out
    }

    @SuppressLint("MissingPermission")
    private fun wifiScan(): JSONObject {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        val results = JSONArray()
        val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fineGranted && wm != null) {
            runCatching { wm.startScan() }
            wm.scanResults.orEmpty().sortedByDescending { it.level }.take(40).forEach { r ->
                val ssid = if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString().orEmpty() else @Suppress("DEPRECATION") r.SSID.orEmpty()
                results.put(
                    JSONObject()
                        .put("ssid", ssid.trim('"'))
                        .put("bssid", r.BSSID.orEmpty())
                        .put("level_dbm", r.level)
                        .put("frequency_mhz", r.frequency)
                        .put("capabilities", r.capabilities.orEmpty()),
                )
            }
            return JSONObject().put("networks", results).put("count", results.length()).put("source", "wifi_manager")
        }
        val shell = runShell?.invoke("cmd wifi start-scan >/dev/null 2>&1; sleep 1; cmd wifi list-scan-results")
        if (shell != null && shell.optInt("exit_code", -1) == 0) {
            return JSONObject()
                .put("raw_scan", shell.optString("stdout").trim())
                .put("source", "shizuku_wifi")
        }
        throw IllegalStateException("permission_missing:android.permission.ACCESS_FINE_LOCATION")
    }

    private fun wifiSet(args: JSONObject): JSONObject {
        require(args.has("enabled")) { "enabled is required" }
        val enabled = args.getBoolean("enabled")
        val cmdFn = runShell
        if (cmdFn != null) {
            val res = cmdFn("cmd wifi set-wifi-enabled ${if (enabled) "enabled" else "disabled"}")
            if (res.optInt("exit_code", -1) == 0) {
                return JSONObject().put("enabled", enabled).put("source", "shizuku")
            }
        }
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val changed = runCatching { wm?.setWifiEnabled(enabled) == true }.getOrDefault(false)
        if (!changed) throw IllegalStateException("shizuku_required")
        return JSONObject().put("enabled", enabled).put("source", "wifi_manager")
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothStatus(): JSONObject {
        val bm = context.getSystemService(BluetoothManager::class.java)
        val adapter = bm?.adapter ?: throw IllegalStateException("bluetooth_unavailable")
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            val shell = runShell?.let { fn -> runCatching { fn("dumpsys bluetooth_manager | head -n 30") }.getOrNull() }
            if (shell != null && shell.optInt("exit_code", -1) == 0) {
                val raw = shell.optString("stdout")
                val enabled = raw.contains("enabled: true", ignoreCase = true)
                return JSONObject().put("enabled", enabled).put("source", "shizuku_dumpsys").put("summary", raw.take(800))
            }
            throw IllegalStateException("permission_missing:android.permission.BLUETOOTH_CONNECT")
        }
        val stateName = when (adapter.state) {
            BluetoothAdapter.STATE_ON -> "on"
            BluetoothAdapter.STATE_OFF -> "off"
            BluetoothAdapter.STATE_TURNING_ON -> "turning_on"
            BluetoothAdapter.STATE_TURNING_OFF -> "turning_off"
            else -> "unknown"
        }
        val a2dp = runCatching { bm.getConnectedDevices(BluetoothProfile.A2DP).size }.getOrDefault(0)
        val headset = runCatching { bm.getConnectedDevices(BluetoothProfile.HEADSET).size }.getOrDefault(0)
        return JSONObject()
            .put("enabled", adapter.isEnabled)
            .put("state", stateName)
            .put("name", runCatching { adapter.name }.getOrNull().orEmpty())
            .put("connected_audio_count", a2dp + headset)
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothDevices(): JSONObject {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IllegalStateException("bluetooth_unavailable")
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IllegalStateException("permission_missing:android.permission.BLUETOOTH_CONNECT")
        }
        val list = JSONArray()
        adapter.bondedDevices.orEmpty().forEach { dev ->
            val connected = runCatching {
                dev.javaClass.getMethod("isConnected").invoke(dev) as? Boolean ?: false
            }.getOrDefault(false)
            list.put(
                JSONObject()
                    .put("name", dev.name.orEmpty())
                    .put("address", dev.address.orEmpty())
                    .put("type", dev.type)
                    .put("connected", connected),
            )
        }
        return JSONObject().put("devices", list).put("count", list.length())
    }

    private fun bluetoothSet(args: JSONObject): JSONObject {
        require(args.has("enabled")) { "enabled is required" }
        val enabled = args.getBoolean("enabled")
        val cmdFn = runShell ?: throw IllegalStateException("shizuku_required")
        val res = cmdFn("cmd bluetooth_manager ${if (enabled) "enable" else "disable"}")
        if (res.optInt("exit_code", -1) != 0) throw IllegalStateException("bluetooth_toggle_failed")
        return JSONObject().put("enabled", enabled).put("source", "shizuku")
    }

    @SuppressLint("MissingPermission")
    private fun networkControl(args: JSONObject): JSONObject {
        val op = args.optString("operation", "status").lowercase()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        when (op) {
            "mobile_data" -> {
                val enabled = args.getBoolean("enabled")
                val cmdFn = runShell ?: throw IllegalStateException("shizuku_required")
                val res = cmdFn("svc data ${if (enabled) "enable" else "disable"}")
                if (res.optInt("exit_code", -1) != 0) throw IllegalStateException("mobile_data_failed")
            }
            "airplane_mode" -> {
                val enabled = args.getBoolean("enabled")
                val cmdFn = runShell ?: throw IllegalStateException("shizuku_required")
                val res = cmdFn("cmd connectivity airplane-mode ${if (enabled) "enable" else "disable"}")
                if (res.optInt("exit_code", -1) != 0) throw IllegalStateException("airplane_mode_failed")
            }
            "status" -> Unit
            else -> throw IllegalArgumentException("unsupported_network_operation")
        }
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val transports = buildList {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("cellular")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("vpn")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
        }
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().mapNotNull { iface ->
                if (!iface.isUp || iface.isLoopback) null
                else JSONObject()
                    .put("name", iface.name)
                    .put("addresses", JSONArray(iface.inetAddresses.toList().mapNotNull { it.hostAddress }))
            }
        }.getOrDefault(emptyList())
        val tm = context.getSystemService(TelephonyManager::class.java)
        val dataEnabled = if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            runCatching { tm?.isDataEnabled == true }.getOrNull()
        } else null
        return JSONObject()
            .put("operation", op)
            .put("connected", caps != null)
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put("transports", JSONArray(transports))
            .put("vpn_active", transports.contains("vpn"))
            .put("mobile_data_enabled", dataEnabled ?: JSONObject.NULL)
            .put("interfaces", JSONArray(interfaces))
    }

    @SuppressLint("MissingPermission")
    private fun currentLocation(args: JSONObject): JSONObject {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) throw IllegalStateException("permission_missing:android.permission.ACCESS_FINE_LOCATION")
        val lm = context.getSystemService(LocationManager::class.java)
            ?: throw IllegalStateException("location_unavailable")
        val provider = when {
            fine && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> throw IllegalStateException("location_disabled")
        }
        val timeoutMs = args.optLong("timeout_ms", 8_000L).coerceIn(1_000L, 15_000L)
        val latch = CountDownLatch(1)
        var fix: Location? = null
        val signal = CancellationSignal()
        val exec = Executors.newSingleThreadExecutor()
        try {
            lm.getCurrentLocation(provider, signal, exec) { loc ->
                fix = loc
                latch.countDown()
            }
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                signal.cancel()
            }
        } finally {
            exec.shutdownNow()
        }
        val finalLoc = fix
            ?: runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
            ?: runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            ?: throw IllegalStateException("location_timeout")
        return JSONObject()
            .put("latitude", finalLoc.latitude)
            .put("longitude", finalLoc.longitude)
            .put("accuracy_m", finalLoc.accuracy.toDouble())
            .put("altitude_m", finalLoc.altitude)
            .put("speed_mps", finalLoc.speed.toDouble())
            .put("bearing", finalLoc.bearing.toDouble())
            .put("provider", finalLoc.provider.orEmpty())
            .put("timestamp_ms", finalLoc.time)
            .put("age_ms", (System.currentTimeMillis() - finalLoc.time).coerceAtLeast(0L))
    }

    private fun listSensors(): JSONObject {
        val sm = context.getSystemService(SensorManager::class.java)
            ?: throw IllegalStateException("sensors_unavailable")
        val rows = JSONArray()
        sm.getSensorList(Sensor.TYPE_ALL).forEach { s ->
            rows.put(
                JSONObject()
                    .put("name", s.name)
                    .put("type", s.type)
                    .put("string_type", s.stringType.orEmpty())
                    .put("vendor", s.vendor.orEmpty())
                    .put("max_range", s.maximumRange.toDouble())
                    .put("resolution", s.resolution.toDouble()),
            )
        }
        return JSONObject().put("sensors", rows).put("count", rows.length())
    }

    private fun readSensor(args: JSONObject): JSONObject {
        val sm = context.getSystemService(SensorManager::class.java)
            ?: throw IllegalStateException("sensors_unavailable")
        val name = args.optString("sensor", "accelerometer").lowercase()
        val type = if (args.has("type")) args.getInt("type") else when (name) {
            "accelerometer" -> Sensor.TYPE_ACCELEROMETER
            "gyroscope" -> Sensor.TYPE_GYROSCOPE
            "magnetometer", "magnetic_field" -> Sensor.TYPE_MAGNETIC_FIELD
            "light" -> Sensor.TYPE_LIGHT
            "proximity" -> Sensor.TYPE_PROXIMITY
            "pressure", "barometer" -> Sensor.TYPE_PRESSURE
            "step_counter" -> Sensor.TYPE_STEP_COUNTER
            "gravity" -> Sensor.TYPE_GRAVITY
            "rotation_vector" -> Sensor.TYPE_ROTATION_VECTOR
            else -> throw IllegalArgumentException("unknown_sensor")
        }
        val sensor = sm.getDefaultSensor(type) ?: throw IllegalStateException("sensor_unavailable")
        val thread = HandlerThread("hands-sensor").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var values: FloatArray? = null
        var accuracy = 0
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                values = event.values.copyOf()
                accuracy = event.accuracy
                latch.countDown()
            }
            override fun onAccuracyChanged(sensor: Sensor?, acc: Int) = Unit
        }
        try {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI, handler)
            val timeoutMs = args.optLong("timeout_ms", 1_500L).coerceIn(200L, 5_000L)
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || values == null) {
                throw IllegalStateException("sensor_timeout")
            }
            return JSONObject()
                .put("sensor", sensor.name)
                .put("type", sensor.type)
                .put("accuracy", accuracy)
                .put("values", JSONArray(values!!.map { it.toDouble() }))
        } finally {
            sm.unregisterListener(listener)
            thread.quitSafely()
        }
    }

    private fun vibrate(args: JSONObject): JSONObject {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        } ?: throw IllegalStateException("vibrator_unavailable")
        if (!vibrator.hasVibrator()) throw IllegalStateException("vibrator_unavailable")

        val effectName = args.optString("effect").lowercase()
        val durationMs = args.optLong("duration_ms", 160L).coerceIn(10L, 5_000L)
        val amplitude = args.optInt("amplitude", VibrationEffect.DEFAULT_AMPLITUDE)
            .let { if (it == VibrationEffect.DEFAULT_AMPLITUDE) it else it.coerceIn(1, 255) }
        val pattern = args.optJSONArray("pattern_ms")

        val effect = when {
            pattern != null && pattern.length() >= 2 -> {
                val timings = LongArray(pattern.length()) { idx -> pattern.getLong(idx).coerceIn(0L, 3_000L) }
                VibrationEffect.createWaveform(timings, -1)
            }
            effectName == "click" -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
            effectName == "double_click" -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
            effectName == "heavy_click" -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
            effectName == "tick" -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            else -> VibrationEffect.createOneShot(durationMs, amplitude)
        }
        vibrator.vibrate(effect)
        return JSONObject().put("vibrated", true).put("duration_ms", durationMs)
    }

    private fun audioRoute(args: JSONObject): JSONObject {
        val am = context.getSystemService(AudioManager::class.java)
            ?: throw IllegalStateException("audio_unavailable")
        if (args.has("speakerphone")) {
            val enable = args.getBoolean("speakerphone")
            if (enable) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) am.setCommunicationDevice(speaker)
                else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = true }
            } else {
                am.clearCommunicationDevice()
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
        }
        if (args.has("microphone_mute")) {
            am.isMicrophoneMute = args.getBoolean("microphone_mute")
        }
        if (args.has("mode")) {
            am.mode = when (args.getString("mode").lowercase()) {
                "normal" -> AudioManager.MODE_NORMAL
                "in_communication" -> AudioManager.MODE_IN_COMMUNICATION
                "ringtone" -> AudioManager.MODE_RINGTONE
                else -> throw IllegalArgumentException("invalid_audio_mode")
            }
        }
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { dev ->
            JSONObject()
                .put("id", dev.id)
                .put("type", dev.type)
                .put("product_name", dev.productName.toString())
        }
        val activeComm = am.communicationDevice
        return JSONObject()
            .put("mode", am.mode)
            .put("speakerphone", @Suppress("DEPRECATION") am.isSpeakerphoneOn || activeComm?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            .put("microphone_mute", am.isMicrophoneMute)
            .put("active_communication_device", activeComm?.productName?.toString().orEmpty())
            .put("outputs", JSONArray(outputs))
    }

    companion object {
        val ACTIONS = setOf(
            "device.wifi.status",
            "device.wifi.scan",
            "device.wifi.set",
            "device.bluetooth.status",
            "device.bluetooth.devices",
            "device.bluetooth.set",
            "device.network.control",
            "device.location.current",
            "device.sensors.list",
            "device.sensors.read",
            "device.haptics.vibrate",
            "device.audio.route",
        )
    }
}
