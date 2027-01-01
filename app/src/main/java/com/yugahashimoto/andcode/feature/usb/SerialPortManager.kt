package com.yugahashimoto.andcode.feature.usb

import android.content.Context
import android.hardware.usb.UsbManager
import com.almushrea.selfdev.env.SerialLineParams
import com.almushrea.selfdev.env.UsbRxBuffer
import com.almushrea.selfdev.env.parseSerialParams
import com.almushrea.selfdev.env.usbHexEncode
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Real USB-serial support via the open-source **usb-serial-for-android**
 * library (Apache-2.0, mik3y/usb-serial-for-android, pinned v3.10.0):
 * CDC-ACM, FTDI, CP210x, CH34x and Prolific chip protocols.
 *
 * Lifecycle (Phase 2.1 fixes): [openPort] calls `port.open(connection)`
 * BEFORE `setParameters` (the library requires it — setParameters/write on
 * an unopened port fail), and closes the port again if parameter setup
 * fails, so a failed open never leaks a claimed interface. IO errors
 * (`onRunError`, write IOException) **unregister and close the port**: the
 * session surfaces the error in `lastError` and later serial calls fail
 * clearly instead of returning empty forever. Writes loop over partial
 * writes until all bytes are sent or the deadline passes.
 *
 * Attachment goes through `UsbDriverManager` (one driver per session); this
 * manager owns only the library port itself.
 */
object SerialPortManager {
    internal class AttachedPort(
        val driverLabel: String,
        val sessionId: String,
        val port: UsbSerialPort,
        val ioManager: SerialInputOutputManager,
        val rxBuffer: UsbRxBuffer,
    )

    private val ports = ConcurrentHashMap<String, AttachedPort>()

    fun listPorts(context: Context): JsonValue {
        val manager =
            context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IllegalArgumentException("UsbManager unavailable on this device")
        val probe = UsbSerialProberCompat()
        val devices =
            probe.findAllDrivers(manager).map { driver ->
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "deviceName" to JsonString(driver.device.deviceName ?: ""),
                        "vendorId" to JsonNumber(driver.device.vendorId.toString()),
                        "productId" to JsonNumber(driver.device.productId.toString()),
                        "driver" to JsonString(driver.javaClass.simpleName),
                        "ports" to JsonNumber(driver.ports.size.toString()),
                    ),
                )
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "count" to JsonNumber(devices.size.toString()),
                "devices" to JsonArray(devices),
            ),
        )
    }

    /**
     * Opens the library port on an existing core session. Throws
     * IllegalArgumentException with a precise reason on any failure;
     * on failure nothing is registered and no interface stays claimed.
     */
    internal fun openPort(
        session: UsbSession,
        lines: SerialLineParams,
    ): AttachedPort {
        checkOpenable(session)
        val driver = resolveSerialDriver(session)
        val usbPort =
            requireNotNull(driver.ports.firstOrNull()) {
                "serial driver exposes no ports for this device"
            }
        openUsbPort(session, usbPort, lines)
        val attached = buildAttachedPort(session, usbPort, driver)
        try {
            attached.ioManager.start()
        } catch (e: Exception) {
            ports.remove(session.id)
            closeAttached(attached)
            throw IllegalArgumentException("failed to start serial IO: ${e.message}")
        }
        return attached
    }

    /** Preconditions before probing/opening a serial port on [session]. */
    private fun checkOpenable(session: UsbSession) {
        require(!ports.containsKey(session.id)) {
            "a serial port is already open on session ${session.id} — serial_close first"
        }
        require(session.claimedInterfaces.isEmpty()) {
            "session ${session.id} has interfaces claimed via usb_claim_interface " +
                "${session.claimedInterfaces.keys.sorted()} — release them first; " +
                "the serial driver claims its own interfaces"
        }
    }

    /** Resolves the library driver for the session's device, or refuses. */
    private fun resolveSerialDriver(session: UsbSession): UsbSerialDriver {
        val probe = UsbSerialProberCompat()
        return requireNotNull(probe.probeDevice(session.device)) {
            "no serial driver recognizes this device " +
                "(VID ${session.device.vendorId.toString(16)}, " +
                "PID ${session.device.productId.toString(16)}). " +
                "See serial_ports for what the library recognizes."
        }
    }

    /** Opens the port and applies the line parameters; closes the port on failure. */
    private fun openUsbPort(
        session: UsbSession,
        usbPort: UsbSerialPort,
        lines: SerialLineParams,
    ) {
        var opened = false
        try {
            usbPort.open(session.connection)
            opened = true
            usbPort.setParameters(
                lines.baudRate,
                lines.dataBits,
                stopBitsConstant(lines.stopBits),
                parityConstant(lines.parity),
            )
        } catch (e: Exception) {
            if (opened) runCatching { usbPort.close() }
            session.lastError = "serial open failed: ${e.message}"
            throw IllegalArgumentException("failed to open serial port: ${e.message}")
        }
    }

    /** Builds the IO manager + attachment and registers it for [session]. */
    private fun buildAttachedPort(
        session: UsbSession,
        usbPort: UsbSerialPort,
        driver: UsbSerialDriver,
    ): AttachedPort {
        val rxBuffer = UsbRxBuffer()
        val ioManager =
            SerialInputOutputManager(
                usbPort,
                object : SerialInputOutputManager.Listener {
                    override fun onNewData(data: ByteArray) {
                        rxBuffer.append(data)
                    }

                    override fun onRunError(e: Exception?) {
                        onPortError(session.id, "serial IO error: ${e?.message ?: e}")
                    }
                },
            )
        val attached =
            AttachedPort(
                driver.javaClass.simpleName,
                session.id,
                usbPort,
                ioManager,
                rxBuffer,
            )
        ports[session.id] = attached
        return attached
    }

    fun appliedParamsJson(lines: SerialLineParams): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "baudRate" to JsonNumber(lines.baudRate.toString()),
                "dataBits" to JsonNumber(lines.dataBits.toString()),
                "stopBits" to JsonString(lines.stopBits),
                "parity" to JsonString(lines.parity),
            ),
        )

    fun configure(
        sessionId: String,
        params: Map<String, JsonValue>,
    ): JsonValue {
        val attached = attachedOrThrow(sessionId)
        val lines = parseSerialParams(params)
        try {
            attached.port.setParameters(
                lines.baudRate,
                lines.dataBits,
                stopBitsConstant(lines.stopBits),
                parityConstant(lines.parity),
            )
        } catch (e: IOException) {
            throw IllegalArgumentException("setting serial parameters failed: ${e.message}")
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "parameters" to appliedParamsJson(lines),
            ),
        )
    }

    fun read(
        sessionId: String,
        maxBytes: Int,
        timeoutMs: Int,
    ): JsonValue {
        val attached = attachedOrThrow(sessionId)
        val data = drainBlocking(attached.rxBuffer, maxBytes, timeoutMs)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "byteCount" to JsonNumber(data.size.toString()),
                "dataHex" to JsonString(usbHexEncode(data)),
                "bufferedBytes" to JsonNumber(attached.rxBuffer.size().toString()),
                "droppedBytes" to JsonNumber(attached.rxBuffer.droppedBytes.toString()),
            ),
        )
    }

    /** Byte-level read for protocol clients (Flipper RPC transport). */
    internal fun readBytesBlocking(
        sessionId: String,
        maxBytes: Int,
        timeoutMs: Int,
    ): ByteArray = drainBlocking(attachedOrThrow(sessionId).rxBuffer, maxBytes, timeoutMs)

    fun write(
        sessionId: String,
        data: ByteArray,
        timeoutMs: Int,
    ): JsonValue {
        val written = writeBytes(sessionId, data, timeoutMs)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "bytesWritten" to JsonNumber(written.toString()),
            ),
        )
    }

    /**
     * Writes ALL of [data] within the timeout budget (the v3 library write
     * loops internally and throws on failure; see call site). On IOException
     * the port is unregistered + closed and a precise error thrown — a
     * disconnected cable must not look like success.
     */
    internal fun writeBytes(
        sessionId: String,
        data: ByteArray,
        timeoutMs: Int,
    ): Int {
        val attached = attachedOrThrow(sessionId)
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1)
        var sent = 0
        try {
            while (sent < data.size) {
                val remainingMs = (deadline - System.currentTimeMillis()).toInt()
                if (remainingMs <= 0) {
                    throw IOException(
                        "serial write timed out after $sent/${data.size} bytes",
                    )
                }
                val slice = data.copyOfRange(sent, data.size)
                // usb-serial-for-android v3.10.0: UsbSerialPort.write returns
                // Unit — drivers loop internally over bulkTransfer and throw
                // IOException on failure, so a successful call means every
                // byte of `slice` was written (no partial count exists).
                attached.port.write(slice, remainingMs)
                sent = data.size
            }
        } catch (e: IOException) {
            onPortError(sessionId, "serial write failed: ${e.message}")
            throw IllegalArgumentException(
                "serial write failed after $sent/${data.size} bytes: ${e.message} " +
                    "(port closed; reopen with serial_open)",
            )
        }
        return sent
    }

    /** Closes and unregisters the port (driver detach path). */
    internal fun closePort(sessionId: String) {
        ports.remove(sessionId)?.let { closeAttached(it) }
    }

    internal fun isPortOpen(sessionId: String): Boolean = ports.containsKey(sessionId)

    /** (driverLabel, portNumber) of the open port, or null when closed. */
    internal fun portInfo(sessionId: String): Pair<String, Int>? = ports[sessionId]?.let { it.driverLabel to it.port.portNumber }

    /** Called by [UsbCoreService] when a session closes for any reason. */
    fun onSessionClosed(sessionId: String) {
        ports.remove(sessionId)?.let { closeAttached(it) }
    }

    /**
     * Terminal port failure: unregister + close + stamp the core session AND
     * invalidate the driver-framework attachment (Phase 2.2, F4), so
     * driver_status no longer reports a dead port as ATTACHED and raw-tool
     * conflict gates stop refusing on a phantom driver. Subsequent serial
     * calls fail with a clear "not open" error instead of empty reads.
     */
    private fun onPortError(
        sessionId: String,
        message: String,
    ) {
        val removed = ports.remove(sessionId)
        runCatching { UsbCoreService.sessionOrThrow(sessionId).lastError = message }
        runCatching { UsbDriverManager.invalidate(sessionId, message) }
        if (removed != null) closeAttached(removed)
    }

    private fun closeAttached(attached: AttachedPort) {
        runCatching { attached.ioManager.stop() }
        // The UsbDeviceConnection belongs to the core session; only the
        // library port (and its interface claims) is released here.
        runCatching { attached.port.close() }
    }

    private fun attachedOrThrow(sessionId: String): AttachedPort =
        ports[sessionId]
            ?: throw IllegalArgumentException(
                "no serial port open on session $sessionId — serial_open first",
            )
}

private fun drainBlocking(
    buffer: UsbRxBuffer,
    maxBytes: Int,
    timeoutMs: Int,
): ByteArray {
    val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0)
    while (true) {
        if (buffer.size() > 0) return buffer.drain(maxBytes)
        if (System.currentTimeMillis() >= deadline) return ByteArray(0)
        Thread.sleep(10)
    }
}

private fun stopBitsConstant(stopBits: String): Int =
    when (stopBits) {
        "1" -> UsbSerialPort.STOPBITS_1
        "1.5" -> UsbSerialPort.STOPBITS_1_5
        "2" -> UsbSerialPort.STOPBITS_2
        else -> throw IllegalArgumentException("stopBits must be \"1\", \"1.5\", or \"2\"")
    }

private fun parityConstant(parity: String): Int =
    when (parity.lowercase()) {
        "none" -> UsbSerialPort.PARITY_NONE
        "odd" -> UsbSerialPort.PARITY_ODD
        "even" -> UsbSerialPort.PARITY_EVEN
        "mark" -> UsbSerialPort.PARITY_MARK
        "space" -> UsbSerialPort.PARITY_SPACE
        else -> throw IllegalArgumentException(
            "parity must be none/odd/even/mark/space",
        )
    }
