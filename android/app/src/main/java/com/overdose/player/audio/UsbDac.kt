package com.overdose.player.audio

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** All connection and alternate-setting changes run on the serial loader. */
internal class UsbDac(private val app: Context, private val native: OverdoseNative) {
    private val manager = app.getSystemService(UsbManager::class.java)
    private var release: (() -> Unit)? = null

    private fun UsbDevice.interfaces() = (0 until interfaceCount).map { getInterface(it) }

    suspend fun requestDevice(): UsbDevice {
        val devices = manager?.deviceList?.values.orEmpty().filter { device ->
            device.interfaces().any { it.interfaceClass == 1 && it.interfaceSubclass == 2 &&
                it.interfaceProtocol == 0x20 && (0 until it.endpointCount).any { i ->
                    it.getEndpoint(i).direction == 0 && it.getEndpoint(i).type == 1
                } }
        }
        check(devices.isNotEmpty()) { "Подключите USB-ЦАП с поддержкой USB Audio 2.0" }
        val device = checkNotNull(devices.singleOrNull()) { "Оставьте подключённым один USB-ЦАП" }
        if (manager.hasPermission(device)) return device
        val action = "${app.packageName}.USB_ACCESS.${System.nanoTime()}"
        val answer = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) answer.complete(manager.hasPermission(device))
            }
        }
        val token = PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            manager.requestPermission(device, token)
            check(withTimeoutOrNull(60_000) { answer.await() } == true) { "Нет доступа к USB-ЦАП" }
        } finally {
            app.unregisterReceiver(receiver)
            token.cancel()
        }
        return device
    }

    fun close() {
        release?.invoke()
        release = null
    }

    fun open(device: UsbDevice): String {
        close()
        native.stopOutput()
        val conn = checkNotNull(manager.openDevice(device)) { "Не удалось открыть USB-ЦАП" }
        var control: UsbInterface? = null
        var stream: UsbInterface? = null
        var idle: UsbInterface? = null
        var previousRate: ByteArray? = null
        var address = 0
        release = {
            native.stopUsb()
            idle?.let { runCatching { conn.setInterface(it) } }
            previousRate?.let { runCatching { conn.setRate(address, it) } }
            stream?.let { runCatching { conn.releaseInterface(it) } }
            control?.let { runCatching { conn.releaseInterface(it) } }
            conn.close()
        }
        try {
            val p = checkNotNull(Uac2Profile.parse(conn.rawDescriptors)) {
                "Нужен синхронный USB Audio 2.0 с PCM 24 бит"
            }
            val interfaces = device.interfaces()
            val ac = interfaces.first { it.id == p.control && it.alternateSetting == 0 }
            val alt = interfaces.first { it.id == p.stream && it.alternateSetting == p.alternate }
            val zero = interfaces.first { it.id == p.stream && it.alternateSetting == 0 }
            check(conn.claimInterface(ac, true)) { "Управление USB-ЦАП занято" }
            control = ac
            check(conn.claimInterface(alt, true)) { "Аудиоинтерфейс USB занят" }
            stream = alt
            idle = zero
            address = (p.clock shl 8) or p.control
            val saved = conn.rate(address)
            val requested = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(native.outputSampleRate()).array()
            if (!saved.contentEquals(requested)) {
                previousRate = saved
                check(conn.setRate(address, requested) && conn.rate(address).contentEquals(requested)) {
                    "ЦАП не принял частоту ${native.outputSampleRate()} Гц"
                }
            }
            check(conn.setInterface(alt)) { "ЦАП не принял PCM 24 бит" }
            val error = native.startUsb(conn.fileDescriptor, p.endpoint, p.maxPacket)
            check(error == 0) { "Не удалось запустить прямой USB-выход ($error)" }
            return "USB Exclusive • PCM 24 бит"
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    // UAC2 Clock Source, SAM_FREQ_CONTROL, CUR (little endian).
    private fun UsbDeviceConnection.rate(address: Int) = ByteArray(4).also {
        check(controlTransfer(0xa1, 1, 0x100, address, it, 4, 500) == 4) { "ЦАП не сообщил частоту" }
    }
    private fun UsbDeviceConnection.setRate(address: Int, bytes: ByteArray) =
        controlTransfer(0x21, 1, 0x100, address, bytes, 4, 500) == 4
}
