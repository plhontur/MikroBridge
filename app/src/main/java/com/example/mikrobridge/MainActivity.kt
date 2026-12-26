package com.example.mikrobridge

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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView
    private lateinit var activeNotesText: TextView
    private lateinit var testNoteButton: Button
    private lateinit var testLedButton: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ACTION_USB_PERMISSION = "com.example.mikrobridge.USB_PERMISSION"
    private val VENDOR_ID = 0x17cc   // 6092 (Native Instruments)
    private val PRODUCT_ID = 0x1700  // 5888 (Maschine Mikro MK3)

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var outEndpoint: UsbEndpoint? = null
    private val isReading = AtomicBoolean(false)
    private val isLedProbeRunning = AtomicBoolean(false)

    private val activeNotesByChannel = ConcurrentHashMap<Int, MutableSet<Int>>()
    private var isTestNoteHolding = false
    private val testChannel = 0
    private val testNote = 60 // C3

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                when (intent.action) {
                    ACTION_USB_PERMISSION -> {
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        }
                        if (granted && device != null) {
                            connectToMikro(device)
                        } else {
                            updateStatus("USB permission denied.")
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        allNotesOff()
                        stopReading()
                        updateStatus("Mikro MK3 unplugged. Sent All Notes Off.")
                    }
                }
            } catch (e: Exception) {
                updateStatus("Receiver error: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        statusText = TextView(this).apply {
            textSize = 16f
            setPadding(0, 0, 0, 24)
            text = "Starting MikroBridge..."
        }

        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            mainHandler.post {
                if (::statusText.isInitialized) {
                    statusText.text = "CRASH:\n${throwable.javaClass.simpleName}: ${throwable.message}"
                }
            }
        }

        activeNotesText = TextView(this).apply {
            textSize = 15f
            setPadding(0, 0, 0, 32)
            text = "Active notes: none"
        }

        testNoteButton = Button(this).apply {
            text = "Test Note On (C3)"
            setOnClickListener { toggleTestNote() }
        }

        testLedButton = Button(this).apply {
            text = "Test LEDs (Safe)"
            setOnClickListener { runSafeLedProbe() }
        }

        val panicButton = Button(this).apply {
            text = "All Notes Off (Panic)"
            setOnClickListener {
                allNotesOff()
                updateStatus("Sent All Notes Off on all channels.")
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(48, 64, 48, 48)
            addView(statusText)
            addView(activeNotesText)
            addView(testNoteButton)
            addView(testLedButton)
            addView(panicButton)
        }
        setContentView(root)

        try {
            usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

            val permFilter = IntentFilter(ACTION_USB_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, permFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(usbReceiver, permFilter)
            }

            val detachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, detachFilter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(usbReceiver, detachFilter)
            }

            findAndRequestMikro()
        } catch (e: Exception) {
            updateStatus("Startup error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onPause() {
        super.onPause()
        if (isTestNoteHolding) {
            sendNoteOff(testChannel, testNote)
            isTestNoteHolding = false
            testNoteButton.text = "Test Note On (C3)"
        }
    }

    override fun onDestroy() {
        allNotesOff()
        stopReading()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun runSafeLedProbe() {
        val conn = connection
        val intf = usbInterface
        if (conn == null || intf == null) {
            updateStatus("Connect Mikro MK3 first before running LED probe.")
            return
        }
        if (!isLedProbeRunning.compareAndSet(false, true)) {
            updateStatus("LED probe already running...")
            return
        }

        mainHandler.post { testLedButton.isEnabled = false }
        updateStatus("Running safe HID LED probe...")

        Thread {
            val results = mutableListOf<String>()
            try {
                val epOut = outEndpoint
                if (epOut != null) {
                    val size = epOut.maxPacketSize.coerceIn(1, 64)
                    // Report ID 0x80 is commonly used on NI HID devices for LED/output frames;
                    // keep test bounded to small buffers with short timeout.
                    val outPacket = ByteArray(size).apply {
                        this[0] = 0x80.toByte()
                    }
                    val written = conn.bulkTransfer(epOut, outPacket, outPacket.size, 200)
                    results.add("OUT ep=${epOut.address} rc=$written")
                } else {
                    results.add("OUT ep=none")
                }

                // Conservative HID SET_REPORT (Output) control transfer probes
                val ifaceId = intf.id
                val reportIds = intArrayOf(0x80, 0x00)
                for (repId in reportIds) {
                    val value = (0x02 shl 8) or (repId and 0xFF) // Output report type (2)
                    val payload = byteArrayOf(repId.toByte(), 0x00, 0x00, 0x00)
                    val rc = conn.controlTransfer(
                        0x21,       // Host-to-device | Class | Interface
                        0x09,       // SET_REPORT
                        value,
                        ifaceId,
                        payload,
                        payload.size,
                        200
                    )
                    results.add("CTRL(0x${repId.toString(16)}) rc=$rc")
                }
            } catch (e: Exception) {
                results.add("ERR:${e.javaClass.simpleName}")
            } finally {
                isLedProbeRunning.set(false)
                mainHandler.post {
                    testLedButton.isEnabled = true
                    statusText.text = "LED probe: ${results.joinToString(" | ")}"
                }
            }
        }.start()
    }

    private fun toggleTestNote() {
        if (!isTestNoteHolding) {
            sendNoteOn(testChannel, testNote, 100)
            isTestNoteHolding = true
            testNoteButton.text = "Test Note Off (C3)"
            updateStatus("Sent Test Note On (C3 / 60). Check FL Studio Mobile & G-Stomper.")
        } else {
            sendNoteOff(testChannel, testNote)
            isTestNoteHolding = false
            testNoteButton.text = "Test Note On (C3)"
            updateStatus("Sent Test Note Off (C3 / 60).")
        }
    }

    private fun sendNoteOn(channel: Int, note: Int, velocity: Int) {
        val ch = channel.coerceIn(0, 15)
        val n = note.coerceIn(0, 127)
        val vel = velocity.coerceIn(0, 127)
        if (vel == 0) {
            sendNoteOff(ch, n)
            return
        }

        val status = (0x90 or ch).toByte()
        MikroMidiService.sendMidiToDaw(byteArrayOf(status, n.toByte(), vel.toByte()))

        val set = activeNotesByChannel.computeIfAbsent(ch) { ConcurrentHashMap.newKeySet() }
        set.add(n)
        refreshActiveNotesLabel()
    }

    private fun sendNoteOff(channel: Int, note: Int) {
        val ch = channel.coerceIn(0, 15)
        val n = note.coerceIn(0, 127)

        val status = (0x80 or ch).toByte()
        MikroMidiService.sendMidiToDaw(byteArrayOf(status, n.toByte(), 0x00))

        activeNotesByChannel[ch]?.remove(n)
        refreshActiveNotesLabel()
    }

    private fun allNotesOff() {
        for (ch in 0..15) {
            val notes = activeNotesByChannel[ch]?.toList().orEmpty()
            for (n in notes) {
                val noteOff = (0x80 or ch).toByte()
                MikroMidiService.sendMidiToDaw(byteArrayOf(noteOff, n.toByte(), 0x00))
            }
            activeNotesByChannel[ch]?.clear()

            val ccStatus = (0xB0 or ch).toByte()
            MikroMidiService.sendMidiToDaw(byteArrayOf(ccStatus, 123, 0))
        }
        isTestNoteHolding = false
        mainHandler.post {
            testNoteButton.text = "Test Note On (C3)"
            refreshActiveNotesLabel()
        }
    }

    private fun refreshActiveNotesLabel() {
        val summary = activeNotesByChannel.entries
            .filter { it.value.isNotEmpty() }
            .sortedBy { it.key }
            .joinToString(" | ") { (ch, notes) ->
                "Ch${ch + 1}: ${notes.sorted().joinToString(",")}"
            }
        mainHandler.post {
            activeNotesText.text = if (summary.isEmpty()) "Active notes: none" else "Active notes: $summary"
        }
    }

    private fun updateStatus(message: String) {
        mainHandler.post { statusText.text = message }
    }

    private fun findAndRequestMikro() {
        val device = usbManager.deviceList.values.firstOrNull {
            it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID
        } ?: run {
            updateStatus("Plug in the Mikro MK3 via a powered USB hub (Test button still works).")
            return
        }

        if (usbManager.hasPermission(device)) {
            connectToMikro(device)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val permIntent = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(device, permIntent)
        }
    }

    private fun connectToMikro(device: UsbDevice) {
        val conn = usbManager.openDevice(device) ?: run {
            updateStatus("Could not open USB connection.")
            return
        }

        var foundIntf: UsbInterface? = null
        var inEndpoint: UsbEndpoint? = null
        var foundOutEndpoint: UsbEndpoint? = null
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var intfIn: UsbEndpoint? = null
            var intfOut: UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.direction == UsbConstants.USB_DIR_IN &&
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                    intfIn == null) {
                    intfIn = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT &&
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                    intfOut == null) {
                    intfOut = ep
                }
            }
            if (intfIn != null) {
                foundIntf = intf
                inEndpoint = intfIn
                foundOutEndpoint = intfOut
                break
            }
        }

        if (foundIntf == null || inEndpoint == null) {
            updateStatus("No HID interrupt IN endpoint found.")
            conn.close()
            return
        }

        if (!conn.claimInterface(foundIntf, true)) {
            updateStatus("Could not claim HID interface.")
            conn.close()
            return
        }

        connection = conn
        usbInterface = foundIntf
        outEndpoint = foundOutEndpoint
        updateStatus("Connected to Mikro MK3! Try Test LEDs (Safe) or Test Note On (C3).")

        startReading(conn, inEndpoint)
    }

    private fun startReading(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        isReading.set(true)
        val buffer = ByteArray(inEp.maxPacketSize.coerceAtLeast(64))

        Thread {
            while (isReading.get()) {
                val len = conn.bulkTransfer(inEp, buffer, buffer.size, 100)
                if (len > 0) {
                    // Replace with real Mikro MK3 HID byte-to-note parser once test note works.
                }
            }
        }.start()
    }

    private fun stopReading() {
        isReading.set(false)
        try {
            usbInterface?.let { connection?.releaseInterface(it) }
            connection?.close()
        } catch (_: Exception) {}
        connection = null
        usbInterface = null
        outEndpoint = null
    }
}
