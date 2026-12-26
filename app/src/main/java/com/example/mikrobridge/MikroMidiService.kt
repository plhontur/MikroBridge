package com.example.mikrobridge

import android.media.midi.MidiDeviceService
import android.media.midi.MidiReceiver
import android.util.Log

class MikroMidiService : MidiDeviceService() {

    companion object {
        @Volatile
        var instance: MikroMidiService? = null

        fun sendMidiToDaw(bytes: ByteArray) {
            try {
                instance?.outputPortReceivers?.firstOrNull()?.send(bytes, 0, bytes.size)
            } catch (e: Exception) {
                Log.e("MikroMidiService", "Failed to send MIDI", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onGetInputPortReceivers(): Array<MidiReceiver> {
        // Receives MIDI sent FROM the DAW back to the bridge (e.g. for LED feedback later)
        return arrayOf(object : MidiReceiver() {
            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                // Handle outbound DAW -> MK3 feedback here
            }
        })
    }
}
