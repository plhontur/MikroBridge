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
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView

    private val ACTION_USB_PERMISSION = "com.example.mikrobridge.USB_PERMISSION"
    private val VENDOR_ID = 0x17cc   // 6092 (Native Instruments)
    private val PRODUCT_ID = 0x1700  // 5888 (Maschine Mikro MK3)

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private val isReading = AtomicBoolean(false)

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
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
                        statusText.text = "USB permission denied."
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    stopReading()
                    statusText.text = "Mikro MK3 unplugged."
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusText = TextView(this).apply {
            textSize = 18f
            setPadding(48, 48, 48, 48)
            text = "Looking for Maschine Mikro MK3..."
        }
        setContentView(statusText)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        findAndRequestMikro()
    }

    override fun onDestroy() {
        stopReading()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun findAndRequestMikro() {
        val device = usbManager.deviceList.values.firstOrNull {
            it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID
        } ?: run {
            statusText.text = "Plug in the Mikro MK3 via a powered USB hub."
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
            statusText.text = "Could not open USB connection."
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
            statusText.text = "No HID interrupt IN endpoint found."
            conn.close()
            return
        }

        if (!conn.claimInterface(foundIntf, true)) {
            statusText.text = "Could not claim HID interface."
            conn.close()
            return
        }

        connection = conn
        usbInterface = foundIntf
        statusText.text = "Connected to Mikro MK3! Listening for HID packets..."

        startReading(conn, inEndpoint)
    }

    private fun startReading(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        isReading.set(true)
        val buffer = ByteArray(inEp.maxPacketSize.coerceAtLeast(64))

        Thread {
            while (isReading.get()) {
                val len = conn.bulkTransfer(inEp, buffer, buffer.size, 100)
                if (len > 0) {
                    // Translate raw HID report bytes into MIDI here using
                    // the byte map from jimpo/mikro-mk3-driver.
                    // Example placeholder note-on on pad report:
                    // MikroMidiService.sendMidiToDaw(byteArrayOf(0x90.toByte(), 36, 100))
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
