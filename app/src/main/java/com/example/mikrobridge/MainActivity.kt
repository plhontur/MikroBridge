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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ACTION_USB_PERMISSION = "com.example.mikrobridge.USB_PERMISSION"
    private val VENDOR_ID = 0x17cc   // 6092 (Native Instruments)
    private val PRODUCT_ID = 0x1700  // 5888 (Maschine Mikro MK3)

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private val isReading = AtomicBoolean(false)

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
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.direction == UsbConstants.USB_DIR_IN &&
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                    foundIntf = intf
                    inEndpoint = ep
                    break
                }
            }
            if (foundIntf != null) break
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
        updateStatus("Connected to Mikro MK3! Use Test Note On (C3) to verify DAWs.")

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
    }
}
