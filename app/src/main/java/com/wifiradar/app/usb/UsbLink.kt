package com.wifiradar.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.wifiradar.app.model.ConnStatus
import com.wifiradar.app.model.RadarEvent
import com.wifiradar.app.model.RadarState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.sin
import kotlin.random.Random

/**
 * CDC-ACM host for the WifiRadar ESP32-S3, using android.hardware.usb directly.
 * Newline-delimited JSON in, plain text commands out.
 */
class UsbLink(context: Context) {

    private val appContext: Context = context.applicationContext
    private val usbManager: UsbManager =
        appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val permissionAction = "${appContext.packageName}.USB_PERMISSION"
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(RadarState())
    val state: StateFlow<RadarState> = _state.asStateFlow()

    private val _status = MutableStateFlow<ConnStatus>(ConnStatus.Disconnected)
    val status: StateFlow<ConnStatus> = _status.asStateFlow()

    private val _events = MutableStateFlow<List<RadarEvent>>(emptyList())
    val events: StateFlow<List<RadarEvent>> = _events.asStateFlow()

    private val _ratioHistory = MutableStateFlow<List<Float>>(emptyList())
    val ratioHistory: StateFlow<List<Float>> = _ratioHistory.asStateFlow()

    private val _demo = MutableStateFlow(false)
    val demo: StateFlow<Boolean> = _demo.asStateFlow()

    @Volatile private var receiverRegistered = false
    @Volatile private var device: UsbDevice? = null
    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var epOut: UsbEndpoint? = null
    @Volatile private var helloReceived = false
    private var commIface: UsbInterface? = null
    private var dataIface: UsbInterface? = null
    private var demoJob: Job? = null
    private var lastState = RadarState()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                permissionAction -> {
                    val dev = intent.usbDeviceExtra() ?: return
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        scope.launch { openDevice(dev) }
                    } else if (device == null) {
                        _status.value = ConnStatus.Disconnected
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev = intent.usbDeviceExtra() ?: return
                    if (isCandidate(dev)) requestOrOpen(dev)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val dev = intent.usbDeviceExtra() ?: return
                    if (dev.deviceName == device?.deviceName) closeDevice()
                }
            }
        }
    }

    /** Registers USB receivers and opens an already attached device, if any. */
    fun start() {
        synchronized(lock) {
            if (!receiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(permissionAction)
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }
                ContextCompat.registerReceiver(
                    appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            }
        }
        if (device == null) {
            findCandidate()?.let { requestOrOpen(it) }
        }
    }

    /** Closes the device, stops demo mode and unregisters receivers. */
    fun stop() {
        synchronized(lock) {
            cancelDemo()
            closeDevice()
            if (receiverRegistered) {
                appContext.unregisterReceiver(receiver)
                receiverRegistered = false
            }
        }
    }

    /** Writes one command line (a newline is appended). */
    fun send(cmd: String) {
        val conn = connection ?: return
        val ep = epOut ?: return
        scope.launch { writeLine(conn, ep, cmd) }
    }

    /** Finds a candidate device and opens it, requesting permission if needed. */
    fun connect() {
        if (device != null) return
        val dev = findCandidate() ?: return
        requestOrOpen(dev)
    }

    fun setDemo(on: Boolean) {
        if (on) startDemo() else stopDemo()
    }

    // ---- device handling -------------------------------------------------

    private fun findCandidate(): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { isCandidate(it) }

    private fun requestOrOpen(dev: UsbDevice) {
        if (device != null) return
        if (usbManager.hasPermission(dev)) {
            scope.launch { openDevice(dev) }
        } else {
            _status.value = ConnStatus.NeedsPermission
            usbManager.requestPermission(dev, permissionIntent())
        }
    }

    private fun permissionIntent(): PendingIntent {
        val intent = Intent(permissionAction).setPackage(appContext.packageName)
        // The system fills EXTRA_DEVICE / EXTRA_PERMISSION_GRANTED, so it must be mutable on 31+.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(appContext, 0, intent, flags)
    }

    private fun openDevice(dev: UsbDevice) {
        synchronized(lock) {
            if (device != null) return
            val ifaces = (0 until dev.interfaceCount).map { dev.getInterface(it) }
            val data = ifaces.firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && bulkEndpoints(it) != null
            } ?: return
            val comm = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
            val (inEp, outEp) = bulkEndpoints(data) ?: return

            val conn = usbManager.openDevice(dev) ?: return
            if (!conn.claimInterface(data, true)) {
                conn.close()
                return
            }
            if (comm != null && !conn.claimInterface(comm, true)) {
                conn.releaseInterface(data)
                conn.close()
                return
            }

            val ctrlIndex = (comm ?: data).id
            // SET_LINE_CODING: 115200 baud, 1 stop bit, no parity, 8 data bits
            conn.controlTransfer(
                0x21, 0x20, 0, ctrlIndex, LINE_CODING_115200_8N1, LINE_CODING_115200_8N1.size,
                CTRL_TIMEOUT_MS
            )
            // SET_CONTROL_LINE_STATE: DTR on
            conn.controlTransfer(0x21, 0x22, 0x0001, ctrlIndex, null, 0, CTRL_TIMEOUT_MS)

            device = dev
            connection = conn
            commIface = comm
            dataIface = data
            epOut = outEp
            helloReceived = false
            cancelDemo()
            _status.value = ConnStatus.Disconnected
            scope.launch { readLoop(conn, inEp, outEp) }
        }
    }

    private fun closeDevice() {
        synchronized(lock) {
            val conn = connection
            connection = null
            if (conn != null) {
                dataIface?.let { conn.releaseInterface(it) }
                commIface?.let { conn.releaseInterface(it) }
                conn.close()
            }
            device = null
            commIface = null
            dataIface = null
            epOut = null
            helloReceived = false
            _status.value = ConnStatus.Disconnected
        }
    }

    /** Blocking read loop; runs until the connection is replaced or closed. */
    private fun readLoop(conn: UsbDeviceConnection, inEp: UsbEndpoint, outEp: UsbEndpoint) {
        val buf = ByteArray(64)
        val line = ByteArrayOutputStream()
        var helloTries = 0
        var nextHelloAt = 0L
        try {
            while (connection === conn) {
                if (!helloReceived && helloTries < 5 && System.currentTimeMillis() >= nextHelloAt) {
                    helloTries++
                    nextHelloAt = System.currentTimeMillis() + 1000L
                    writeLine(conn, outEp, "hello")
                }
                val n = conn.bulkTransfer(inEp, buf, buf.size, READ_TIMEOUT_MS)
                if (n <= 0) {
                    Thread.sleep(5)
                    continue
                }
                for (i in 0 until n) {
                    val b = buf[i]
                    if (b == NEWLINE) {
                        handleLine(String(line.toByteArray(), Charsets.UTF_8))
                        line.reset()
                    } else if (line.size() < MAX_LINE) {
                        line.write(b.toInt())
                    }
                }
            }
        } catch (e: Exception) {
            // Device went away or the read failed; fall through to close.
        }
        synchronized(lock) {
            if (connection === conn) closeDevice()
        }
    }

    private fun writeLine(conn: UsbDeviceConnection, ep: UsbEndpoint, cmd: String) {
        val bytes = "$cmd\n".toByteArray(Charsets.UTF_8)
        conn.bulkTransfer(ep, bytes, bytes.size, WRITE_TIMEOUT_MS)
    }

    // ---- protocol --------------------------------------------------------

    private fun handleLine(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val obj = try {
            JSONObject(trimmed)
        } catch (e: JSONException) {
            return
        }
        when (obj.optString("type")) {
            "hello" -> {
                helloReceived = true
                _status.value = ConnStatus.Connected(obj.optString("fw", "?"))
            }
            "state" -> onState(parseState(obj))
            "event" -> {
                val ev = obj.optString("ev")
                if (ev.isNotEmpty()) addEvent(ev)
            }
        }
    }

    private fun parseState(o: JSONObject): RadarState = RadarState(
        phase = o.optString("phase", "scan"),
        cal = o.optDouble("cal", 0.0).toFloat(),
        pps = o.optInt("pps", 0),
        mv = o.optDouble("mv", 0.0),
        thr = o.optDouble("thr", 0.0),
        ratio = o.optDouble("ratio", 0.0).toFloat(),
        human = o.optInt("human", 0) != 0,
        periodic = o.optInt("periodic", 0) != 0,
        obj = o.optInt("obj", 0) != 0,
        dist = o.optDouble("dist", -1.0).toFloat(),
        ssid = o.optString("ssid", ""),
        ch = o.optInt("ch", 0),
        rssi = o.optInt("rssi", 0),
        up = o.optInt("up", 0),
        temp = o.optDouble("temp", -1.0).toFloat(),
        thermal = o.optInt("thermal", 0) != 0 || o.optString("phase") == "thermal",
        treason = o.optInt("treason", 0),
        tcool = o.optInt("tcool", 0)
    )

    private fun onState(s: RadarState) {
        val prev = lastState
        lastState = s
        _state.value = s
        if (!prev.obj && s.obj) addEvent("object")
        _ratioHistory.update { (it + s.ratio).takeLast(RATIO_LIMIT) }
        if (_status.value !is ConnStatus.Connected) {
            _status.value = ConnStatus.Connected("?")
        }
    }

    private fun addEvent(ev: String) {
        _events.update { (listOf(RadarEvent(System.currentTimeMillis(), ev)) + it).take(EVENT_LIMIT) }
    }

    // ---- demo mode -------------------------------------------------------

    private fun startDemo() {
        synchronized(lock) {
            if (device != null || demoJob?.isActive == true) return
            _demo.value = true
            _status.value = ConnStatus.Connected("demo")
            demoJob = scope.launch { runDemo() }
        }
    }

    private fun stopDemo() {
        synchronized(lock) {
            cancelDemo()
            if (device == null) _status.value = ConnStatus.Disconnected
        }
    }

    private fun cancelDemo() {
        demoJob?.cancel()
        demoJob = null
        _demo.value = false
    }

    /** Synthetic 10 Hz state: calibration ramp, then person in/out cycles and occasional objects. */
    private suspend fun runDemo() {
        val t0 = System.currentTimeMillis()
        var wasCalibrated = false
        var wasHuman = false
        var wasObj = false
        var objUntil = 0L
        var nextObjAt = t0 + 20_000L
        while (true) {
            val now = System.currentTimeMillis()
            val t = now - t0
            val calibrating = t < DEMO_CAL_MS

            if (!calibrating && !wasCalibrated) {
                wasCalibrated = true
                addEvent("calibrated")
            }
            val cyclePos = if (calibrating) 0L else (t - DEMO_CAL_MS) % DEMO_CYCLE_MS
            val human = !calibrating && cyclePos in 2_000L..8_000L
            if (human != wasHuman) {
                wasHuman = human
                addEvent(if (human) "human_in" else "human_out")
            }

            if (!calibrating && now >= nextObjAt) {
                objUntil = now + 1_500L
                nextObjAt = now + 20_000L + Random.nextLong(0L, 15_000L)
            }
            val obj = now < objUntil
            if (obj && !wasObj) addEvent("object")
            wasObj = obj

            val thr = if (calibrating) 0.0 else 3.4e-5
            val ratio: Float = when {
                calibrating -> 0f
                human -> 1.35f + 0.35f * sin(t / 2_300.0).toFloat()
                else -> 0.18f + 0.1f * Random.nextFloat()
            }
            val dist: Float =
                if (human) 0.3f + 0.3f * ((sin(t / 4_000.0) + 1.0) / 2.0).toFloat() else -1f

            val s = RadarState(
                phase = if (calibrating) "baseline" else "run",
                cal = if (calibrating) (t.toFloat() / DEMO_CAL_MS).coerceIn(0f, 1f) else 1f,
                pps = 46 + Random.nextInt(-3, 4),
                mv = ratio * thr,
                thr = thr,
                ratio = ratio,
                human = human,
                periodic = false,
                obj = obj,
                dist = dist,
                ssid = "HomeNet",
                ch = 6,
                rssi = -54 + Random.nextInt(-3, 4),
                up = (t / 1000L).toInt()
            )
            _state.value = s
            _ratioHistory.update { (it + s.ratio).takeLast(RATIO_LIMIT) }
            delay(100L)
        }
    }

    // ---- helpers ---------------------------------------------------------

    private fun isCandidate(dev: UsbDevice): Boolean {
        if (dev.vendorId == ESP_VENDOR_ID) return true
        return (0 until dev.interfaceCount).any {
            dev.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_CDC_DATA
        }
    }

    private fun bulkEndpoints(iface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        val bulk = (0 until iface.endpointCount)
            .map { iface.getEndpoint(it) }
            .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val inEp = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
        val outEp = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
        return Pair(inEp, outEp)
    }

    @Suppress("DEPRECATION")
    private fun Intent.usbDeviceExtra(): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private companion object {
        const val ESP_VENDOR_ID = 0x303A
        const val CTRL_TIMEOUT_MS = 1000
        const val READ_TIMEOUT_MS = 200
        const val WRITE_TIMEOUT_MS = 1000
        const val NEWLINE: Byte = 10
        const val MAX_LINE = 4096
        const val EVENT_LIMIT = 50
        const val RATIO_LIMIT = 600
        const val DEMO_CAL_MS = 6_000L
        const val DEMO_CYCLE_MS = 12_000L
        // dwDTERate 115200 (little endian), bCharFormat 0 (1 stop), bParityType 0, bDataBits 8
        val LINE_CODING_115200_8N1 = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08)
    }
}
