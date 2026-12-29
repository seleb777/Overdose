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

    /**
     * Opens the UAC2 USB DAC, negotiates the best supported sample rate (via UAC2 RANGE + CUR),
     * invokes [onRateNegotiated] if the engine must resample to the DAC's clock, and starts
     * direct isochronous USB streaming (Async w/ feedback, Sync, or Adaptive; 16/24/32-bit PCM).
     */
    fun open(device: UsbDevice, onRateNegotiated: (Int) -> Boolean = { true }): String {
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
                "Нужен USB Audio 2.0 ЦАП с поддержкой PCM 16/24/32 бит"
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
            val savedRate = bytesToRate(saved)
            val desiredRate = native.outputSampleRate()

            val targetRate = if (!p.clockProgrammable) {
                savedRate
            } else {
                val supported = conn.queryRates(address).filter { p.fitsSampleRate(it) }
                pickBestRate(desiredRate, supported, p)
            }

            if (p.clockProgrammable) {
                val requested = rateToBytes(targetRate)
                if (!saved.contentEquals(requested)) {
                    previousRate = saved
                    check(conn.setRate(address, requested) && conn.rate(address).contentEquals(requested)) {
                        "ЦАП не принял частоту $targetRate Гц"
                    }
                }
            }

            if (targetRate != desiredRate) {
                check(onRateNegotiated(targetRate)) {
                    "Не удалось адаптировать поток под $targetRate Гц"
                }
            }

            check(conn.setInterface(alt)) { "ЦАП не принял режим ${p.pcmFormat.label}" }
            val error = native.startUsb(
                fd = conn.fileDescriptor,
                endpoint = p.endpoint,
                maxPacket = p.maxPacket,
                interval = p.interval,
                pcmFormat = p.pcmFormat.nativeCode,
                fbEndpoint = p.feedbackEndpoint,
                fbMaxPacket = p.feedbackMaxPacket,
                fbInterval = p.feedbackInterval
            )
            check(error == 0) { "Не удалось запустить прямой USB-выход ($error)" }
            return "${p.syncMode.label} • ${p.pcmFormat.label}"
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    // UAC2 Clock Source, CS_SAM_FREQ_CONTROL (0x0100), CUR (request=1) & RANGE (request=2).
    private fun UsbDeviceConnection.rate(address: Int) = ByteArray(4).also {
        check(controlTransfer(0xa1, 1, 0x100, address, it, 4, 500) == 4) { "ЦАП не сообщил частоту" }
    }

    private fun UsbDeviceConnection.setRate(address: Int, bytes: ByteArray) =
        controlTransfer(0x21, 1, 0x100, address, bytes, 4, 500) == 4

    private fun UsbDeviceConnection.queryRates(address: Int): List<Int> {
        val countBuf = ByteArray(2)
        if (controlTransfer(0xa1, 2, 0x100, address, countBuf, 2, 500) != 2) return emptyList()
        val numRanges = (countBuf[0].toInt() and 0xFF) or ((countBuf[1].toInt() and 0xFF) shl 8)
        if (numRanges <= 0 || numRanges > 64) return emptyList()
        val totalLen = 2 + numRanges * 12
        val buf = ByteArray(totalLen)
        if (controlTransfer(0xa1, 2, 0x100, address, buf, totalLen, 500) < totalLen) return emptyList()
        return parseSampleRateRanges(buf)
    }

    companion object {
        internal fun parseSampleRateRanges(buf: ByteArray): List<Int> {
            if (buf.size < 2) return emptyList()
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val numRanges = bb.short.toInt() and 0xFFFF
            if (numRanges <= 0 || buf.size < 2 + numRanges * 12) return emptyList()
            val standard = listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800, 384_000)
            val rates = linkedSetOf<Int>()
            for (i in 0 until numRanges) {
                val min = bb.int
                val max = bb.int
                val res = bb.int
                if (min in 8_000..384_000 && max >= min) {
                    if (min == max || res <= 0) {
                        rates.add(min)
                    } else if ((max - min) / res <= 32) {
                        var r = min
                        while (r <= max) {
                            if (r in 8_000..384_000) rates.add(r)
                            if (r > max - res) break
                            r += res
                        }
                    } else {
                        standard.filterTo(rates) { it in min..max && (it - min) % res == 0 }
                        rates.add(min)
                        rates.add(max.coerceAtMost(384_000))
                    }
                }
            }
            return rates.sorted()
        }

        internal fun pickBestRate(desired: Int, supported: List<Int>, profile: Uac2Profile): Int {
            if (supported.isEmpty()) {
                return if (profile.fitsSampleRate(desired)) desired else profile.maxSupportedSampleRate()
            }
            if (desired in supported) return desired
            // 1. Prefer exact integer multiple (e.g. 44.1k -> 88.2k/176.4k)
            supported.firstOrNull { it > desired && it % desired == 0 }?.let { return it }
            // 2. Otherwise lowest supported rate above desired (avoid downsampling)
            supported.firstOrNull { it > desired }?.let { return it }
            // 3. Otherwise highest rate the DAC supports
            return supported.last()
        }

        private fun rateToBytes(rate: Int): ByteArray =
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(rate).array()

        private fun bytesToRate(bytes: ByteArray): Int =
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
    }
}
