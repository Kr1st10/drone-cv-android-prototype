package ru.university.dronecv.diagnostics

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
import android.hardware.usb.UsbRequest
import android.util.Log
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import ru.university.dronecv.weact.SerialIo
import ru.university.dronecv.weact.UsbTrace
import ru.university.dronecv.weact.UsbTraceContext
import ru.university.dronecv.weact.UsbTraceEntry

internal object AndroidWeActTrace {
    val buffer = UsbTrace()
    fun event(kind: String, detail: String? = null) {
        val now = SystemClock.elapsedRealtimeNanos()
        buffer.add(UsbTraceEntry(now, now, kind, UsbTraceContext(), detail = detail))
    }
}

internal class AndroidWeActUsb(private val context: Context) {
    suspend fun open(): WeActConnection = adapter().open()

    suspend fun prepare(): PreparedWeAct = adapter().prepare()

    private fun adapter(): WeActUsb {
        val usb = context.getSystemService(UsbManager::class.java)
            ?: throw WeActUsbException(WeActUsbIssue.ABSENT)
        return WeActUsb {
            usb.deviceList.values.filter(::isWeAct).map { Device(usb, it) }
        }
    }

    private inner class Device(private val usb: UsbManager, private val device: UsbDevice) : WeActUsbDevice {
        override val name get() = device.deviceName

        override fun permittedSerial(): String? = try {
            if (usb.hasPermission(device)) device.serialNumber?.takeIf { it.isNotBlank() } else null
        } catch (_: SecurityException) {
            null
        }

        override suspend fun ensurePermission() {
            currentCoroutineContext().ensureActive()
            usb.checkAttached(device)
            if (!usb.hasPermission(device)) requestPermission(usb, device)
        }

        override fun open(observeAttachedCount: ((Int) -> Unit)?): SerialIo =
            openPort(usb, device, observeAttachedCount)
    }

    private fun openPort(usb: UsbManager, device: UsbDevice, observeAttachedCount: ((Int) -> Unit)?): SerialIo {
        usb.checkAttached(device, observeAttachedCount)
        val port = CdcPort.find(device)
        Log.i("DjiCentering", "usb_open address=${device.deviceName}")
        val connection = try {
            usb.openDevice(device)
        } catch (error: SecurityException) {
            usb.checkAttached(device)
            throw WeActUsbException(WeActUsbIssue.ACCESS_DENIED).also { it.initCause(error) }
        } ?: run {
            usb.checkAttached(device)
            if (!usb.hasPermission(device)) throw WeActUsbException(WeActUsbIssue.ACCESS_DENIED)
            throw IOException("WeAct USB open failed")
        }
        val serial = AndroidUsbSerialIo(usb, device, connection, port, observeAttachedCount)
        try {
            serial.configure()
            return serial
        } catch (error: IOException) {
            try { serial.close() } catch (closeError: Throwable) { error.addSuppressed(closeError) }
            usb.checkAttached(device)
            throw error
        } catch (error: RuntimeException) {
            try { serial.close() } catch (closeError: Throwable) { error.addSuppressed(closeError) }
            throw error
        }
    }

    private suspend fun requestPermission(usb: UsbManager, device: UsbDevice) {
        val action = "${context.packageName}.USB_PERMISSION.${UUID.randomUUID()}"
        val response = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) {
                    response.complete(Unit)
                } else if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED &&
                    IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) == device
                ) {
                    response.completeExceptionally(WeActUsbException(WeActUsbIssue.DETACHED))
                }
            }
        }
        val callback = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        try {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                usb.checkAttached(device)
                notifyUsbPermissionRequest(true)
                val received = try {
                    usb.requestPermission(device, callback)
                    withTimeoutOrNull(60_000) { response.await(); true } ?: false
                } finally {
                    notifyUsbPermissionRequest(false)
                }
                if (!received) throw WeActUsbException(WeActUsbIssue.PERMISSION_TIMEOUT)
                usb.checkAttached(device)
                if (!usb.hasPermission(device)) throw WeActUsbException(WeActUsbIssue.ACCESS_DENIED)
            } finally {
                context.unregisterReceiver(receiver)
            }
        } finally {
            callback.cancel()
        }
    }
}

private fun isWeAct(device: UsbDevice): Boolean =
    device.vendorId == 0x0483 && device.productId == 0x5740 &&
        device.manufacturerName == "WeAct Studio" && device.productName == "USB2CANV1 ComPort"

private fun UsbManager.checkAttached(device: UsbDevice, observeAttachedCount: ((Int) -> Unit)? = null) {
    val devices = deviceList
    observeAttachedCount?.invoke(devices.values.count(::isWeAct))
    if (device.deviceName !in devices) throw WeActUsbException(WeActUsbIssue.DETACHED)
}

private data class CdcPort(
    val control: UsbInterface,
    val data: UsbInterface,
    val input: UsbEndpoint,
    val output: UsbEndpoint,
) {
    companion object {
        fun find(device: UsbDevice): CdcPort {
            val interfaces = (0 until device.interfaceCount).map(device::getInterface)
            val control = interfaces.singleOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == 2
            }
            val data = interfaces.singleOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            if (control != null && data != null) {
                val endpoints = (0 until data.endpointCount).map(data::getEndpoint)
                    .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                val input = endpoints.singleOrNull { it.direction == UsbConstants.USB_DIR_IN }
                val output = endpoints.singleOrNull { it.direction == UsbConstants.USB_DIR_OUT }
                if (input != null && output != null) return CdcPort(control, data, input, output)
            }
            throw IOException("WeAct CDC ACM interfaces unavailable")
        }
    }
}

private class AndroidUsbSerialIo(
    private val usb: UsbManager,
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val port: CdcPort,
    private val observeAttachedCount: ((Int) -> Unit)?,
) : SerialIo {
    private var input: PendingUsbInput? = null
    private var closed = false
    private var traceContext = UsbTraceContext()
    private var controlClaimed = false
    private var dataClaimed = false

    fun configure() {
        controlClaimed = connection.claimInterface(port.control, true)
        if (!controlClaimed) throw IOException("WeAct USB control interface claim failed")
        dataClaimed = connection.claimInterface(port.data, true)
        if (!dataClaimed) throw IOException("WeAct USB data interface claim failed")

        // CDC line coding is little-endian: 115200 baud, one stop bit, no parity, 8 data bits.
        val lineCoding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08)
        if (connection.controlTransfer(0x21, 0x20, 0, port.control.id, lineCoding, lineCoding.size, 500)
            != lineCoding.size
        ) {
            throw IOException("WeAct USB line coding failed")
        }
        if (connection.controlTransfer(0x21, 0x22, 0x03, port.control.id, null, 0, 500) != 0) {
            throw IOException("WeAct USB DTR/RTS setup failed")
        }
        val backend = AndroidPendingInput()
        input = PendingUsbInput(backend)
        input!!.start()
    }

    override fun read(timeoutNs: Long): ByteArray? {
        checkOpen()
        val deadline = System.nanoTime() + timeoutNs
        while (true) {
            checkInterrupted()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) {
                traceEvent("read_timeout")
                return null
            }
            val started = SystemClock.elapsedRealtimeNanos()
            val bytes = try {
                checkNotNull(input) { "USB input not configured" }.waitForCompletion(remaining.toUsbMillis().coerceAtMost(100))
            } catch (error: Exception) {
                AndroidWeActTrace.buffer.add(UsbTraceEntry(started, SystemClock.elapsedRealtimeNanos(), "in_error", traceContext,
                    port.input.maxPacketSize, detail = error.javaClass.simpleName))
                throw if (error is IOException) error else IOException("WeAct USB input failed", error)
            }
            if (bytes != null && bytes.isNotEmpty()) return bytes
            usb.checkAttached(device, observeAttachedCount)
        }
    }

    override fun pollAvailable(timeoutNs: Long): ByteArray? = read(minOf(timeoutNs, 1_000_000L))

    override fun write(bytes: ByteArray, timeoutNs: Long) {
        checkOpen()
        if (observeAttachedCount != null) {
            checkInterrupted()
            usb.checkAttached(device, observeAttachedCount)
        }
        val deadline = System.nanoTime() + timeoutNs
        var sent = 0
        while (sent < bytes.size) {
            checkInterrupted()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) {
                traceEvent("write_timeout")
                throw SocketTimeoutException("WeAct USB write timed out")
            }
            val started = SystemClock.elapsedRealtimeNanos()
            val count = try {
                connection.bulkTransfer(port.output, bytes, sent, bytes.size - sent, remaining.toUsbMillis())
            } catch (error: RuntimeException) {
                AndroidWeActTrace.buffer.add(UsbTraceEntry(started, SystemClock.elapsedRealtimeNanos(), "out_error", traceContext,
                    bytes.size - sent, detail = error.javaClass.simpleName))
                throw error
            }
            AndroidWeActTrace.buffer.add(UsbTraceEntry(started, SystemClock.elapsedRealtimeNanos(), "out", traceContext,
                bytes.size - sent, count, if (count > 0) bytes.copyOfRange(sent, sent + count) else byteArrayOf()))
            if (count <= 0) {
                usb.checkAttached(device, observeAttachedCount)
                throw IOException("WeAct USB write failed")
            }
            sent += count
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val pending = input
        if (pending != null) pending.close() else {
            try {
                if (dataClaimed) connection.releaseInterface(port.data)
                if (controlClaimed) connection.releaseInterface(port.control)
            } finally { connection.close() }
        }
    }

    private fun checkOpen() {
        if (closed) throw IOException("WeAct USB port is closed")
    }

    private inner class AndroidPendingInput : PendingUsbInput.Backend {
        private val request = UsbRequest()
        private val buffer = ByteBuffer.allocateDirect(port.input.maxPacketSize)
        init {
            if (!request.initialize(connection, port.input)) {
                request.close()
                throw IOException("WeAct USB input request initialization failed")
            }
        }
        override fun queue() {
            buffer.clear()
            if (!request.queue(buffer)) throw IOException("WeAct USB input queue failed")
        }
        override fun waitForCompletion(timeoutMs: Int): ByteArray? {
            val started = SystemClock.elapsedRealtimeNanos()
            val completed = try { connection.requestWait(timeoutMs.toLong()) } catch (_: TimeoutException) {
                AndroidWeActTrace.buffer.add(UsbTraceEntry(started, SystemClock.elapsedRealtimeNanos(), "in", traceContext,
                    port.input.maxPacketSize, detail = "wait_timeout"))
                return null
            } ?: throw IOException("WeAct USB input wait failed")
            if (completed !== request) throw IOException("Unexpected WeAct USB request completion")
            val count = buffer.position()
            buffer.flip()
            val bytes = ByteArray(count).also { buffer.get(it) }
            AndroidWeActTrace.buffer.add(UsbTraceEntry(started, SystemClock.elapsedRealtimeNanos(), "in", traceContext,
                port.input.maxPacketSize, count, bytes, detail = "async_completion"))
            return bytes
        }
        override fun cancel(): Boolean = request.cancel()
        override fun releaseRequest() {
            request.close()
            if (dataClaimed) connection.releaseInterface(port.data)
            if (controlClaimed) connection.releaseInterface(port.control)
        }
        override fun closeConnection() { connection.close() }
        override fun releaseAfterConnectionClosed() { request.close() }
    }

    override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
        traceContext = UsbTraceContext(operationId, phase, fragment, djiSequence)
    }

    override fun traceEvent(kind: String, detail: String?) {
        val now = SystemClock.elapsedRealtimeNanos()
        AndroidWeActTrace.buffer.add(UsbTraceEntry(now, now, kind, traceContext, detail = detail))
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("WeAct USB I/O interrupted")
    }

    private fun Long.toUsbMillis(): Int =
        (1 + (this - 1) / 1_000_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
