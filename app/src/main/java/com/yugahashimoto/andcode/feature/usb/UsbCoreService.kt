package com.yugahashimoto.andcode.feature.usb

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
import android.os.Build
import androidx.core.content.ContextCompat
import com.almushrea.selfdev.env.EndpointInfo
import com.almushrea.selfdev.env.EndpointKind
import com.almushrea.selfdev.env.UsbDriverDescriptor
import com.almushrea.selfdev.env.UsbDriverRegistry
import com.almushrea.selfdev.env.UsbDrivers
import com.almushrea.selfdev.env.UsbIdInfo
import com.almushrea.selfdev.env.UsbProfile
import com.almushrea.selfdev.env.UsbRxBuffer
import com.almushrea.selfdev.env.UsbSessionRef
import com.almushrea.selfdev.env.rawClaimRefusal
import com.almushrea.selfdev.env.rawTransferRefusal
import com.almushrea.selfdev.env.sessionsToInvalidateOnDetach
import com.almushrea.selfdev.env.usbHexDecode
import com.almushrea.selfdev.env.usbHexEncode
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Central USB subsystem for AndCode: discovery, per-device permission
 * requests, connection sessions and raw transfers over the Android USB Host
 * API. This is the ONLY place that talks to [UsbManager] — both the
 * ExternalEnv MCP path (`usb_*` tools) and the SelfDev path (`usb.list`
 * primitive) delegate here, so enumeration logic exists exactly once.
 *
 * Honesty boundaries baked into the implementation:
 * - Discovery/inspect need no permission: interface/endpoint structure comes
 *   from the [UsbDevice] descriptor cache the system fills at enumeration.
 *   Serial numbers may be withheld by the system until permission is granted.
 * - Opening a connection requires the per-device user grant (Android system
 *   dialog via [UsbManager.requestPermission]); there is no bypass.
 * - Transfers: control (ep0) and bulk are synchronous and exact. Streaming
 *   receive runs on a per-session background thread using [UsbRequest]
 *   (bulk or interrupt IN). Isochronous transfers are NOT exposed by
 *   Android's public USB API and are reported as such, never faked.
 * - Sessions do not auto-reopen after a physical disconnect (the underlying
 *   connection object is dead); call `usb_open` again after reconnecting —
 *   the system-side permission normally survives, so no prompt reappears.
 *
 * Device-type knowledge (which VID/PID/class means what) lives in the pure
 * JVM [UsbDriverRegistry] (`:core-engine`), keeping Android types out of the
 * matching policy and letting future protocol handlers register by profile id.
 *
 * Single facade over all session transports (56 entry points by design: every
 * usb_* tool + protocol-client internal lands here). Splitting the hub is a
 * structural refactor beyond a style pass, so the size rules are acknowledged
 * here instead of being hidden in the detekt baseline.
 */
@Suppress("LargeClass", "TooManyFunctions")
object UsbCoreService {
    private const val ACTION_PERMISSION =
        "com.yugahashimoto.andcode.feature.usb.USB_PERMISSION"
    private const val EXTRA_DEVICE_NAME = "device_name"

    private const val MAX_TRANSFER_BYTES = 262_144
    private const val MAX_CONTROL_BYTES = 65_536
    private const val READ_CHUNK_BYTES = 16_384
    private const val READ_POLL_MS = 250L

    private val sessions = ConcurrentHashMap<String, UsbSession>()

    // ---- Permission pending-state (one latch per device awaiting the user) ----

    private class PendingPermission {
        val latch = CountDownLatch(1)

        @Volatile
        var granted: Boolean = false
    }

    private val pendingLock = Any()
    private val pendingPermissions = HashMap<String, PendingPermission>()

    @Volatile
    private var receiverRegistered = false

    // ================================ Discovery ================================

    /** Enriched enumeration for MCP/UI: one entry per attached device. */
    fun discover(context: Context): JsonValue {
        val manager = managerOrThrow(context)
        val snapshots = manager.deviceList.values.map { deviceSnapshot(it, manager) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "count" to JsonNumber(snapshots.size.toString()),
                "devices" to JsonArray(snapshots.map { it.toJson() }),
            ),
        )
    }

    /** Typed snapshots for the USB Hub UI (same source as [discover]). */
    fun discoverSnapshots(context: Context): List<UsbDeviceSnapshot> {
        val manager = context.getSystemService(UsbManager::class.java) ?: return emptyList()
        return manager.deviceList.values.map { deviceSnapshot(it, manager) }
    }

    /** Descriptor-level detail for one device. No connection is opened. */
    fun inspect(
        context: Context,
        selector: String,
    ): JsonValue {
        val manager = managerOrThrow(context)
        val device = findDevice(manager, selector)
        val profile = profileOf(device)
        val interfaces =
            (0 until device.interfaceCount).mapNotNull { index ->
                val iface = device.getInterface(index) ?: return@mapNotNull null
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "id" to JsonNumber(iface.id.toString()),
                        "alternateSetting" to JsonNumber(iface.alternateSetting.toString()),
                        "interfaceClass" to JsonNumber(iface.interfaceClass.toString()),
                        "interfaceSubclass" to JsonNumber(iface.interfaceSubclass.toString()),
                        "interfaceProtocol" to JsonNumber(iface.interfaceProtocol.toString()),
                        "name" to JsonString(iface.name ?: ""),
                        "endpoints" to
                            JsonArray(
                                (0 until iface.endpointCount).mapNotNull { epIndex ->
                                    iface.getEndpoint(epIndex)?.let { endpointJson(it) }
                                },
                            ),
                    ),
                )
            }
        // Note: raw descriptor bytes are not exposed by Android's public API
        // (UsbDevice.getRawDescriptors is not in the SDK stubs); the interface/
        // endpoint structure above is derived from the descriptors by the system.
        return JsonObject(
            LinkedHashMap<String, JsonValue>().apply {
                putAll(deviceSnapshot(device, manager).toJson().entries)
                put("interfaces", JsonArray(interfaces))
                put("profile", profileJson(profile))
            },
        )
    }

    /** What can actually be done with this device in this build, honestly stated. */
    fun capabilities(
        context: Context,
        selector: String,
    ): JsonValue {
        val manager = managerOrThrow(context)
        val device = findDevice(manager, selector)
        val profile = profileOf(device)
        val granted = manager.hasPermission(device)
        val byType = endpointInventory(device)
        val supported =
            mutableListOf(
                "discover + inspect (no permission needed)",
            )
        val limitations =
            mutableListOf(
                "bulk/interrupt transfers require claiming the endpoint's interface first " +
                    "(usb_claim_interface)",
            )
        if (granted) {
            supported += "open connection (usb_open)"
            supported += "control transfers on endpoint 0 (usb_control_transfer)"
        } else {
            supported += "request permission (usb_request_permission)"
            limitations += "connection-level operations blocked until the user grants " +
                "USB permission for this device"
        }
        if (byType["bulkIn"].orEmpty().isNotEmpty()) {
            supported += "bulk read + streaming receive (usb_bulk_read / usb_session_start)"
        }
        if (byType["bulkOut"].orEmpty().isNotEmpty()) {
            supported += "bulk write (usb_bulk_write / usb_session_write)"
        }
        if (byType["interruptIn"].orEmpty().isNotEmpty()) {
            supported += "interrupt streaming receive via usb_session_start (UsbRequest)"
            limitations += "no one-shot interrupt read tool; use session streaming"
        }
        if (byType["interruptOut"].orEmpty().isNotEmpty()) {
            supported += "interrupt write via usb_session_write (kernel-dependent)"
        }
        if (byType["isochronousIn"].orEmpty().isNotEmpty() ||
            byType["isochronousOut"].orEmpty().isNotEmpty()
        ) {
            limitations += "isochronous endpoints are present but UNSUPPORTED: Android's " +
                "public USB API exposes no isochronous transfers"
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "deviceName" to JsonString(device.deviceName ?: ""),
                "vendorId" to JsonNumber(device.vendorId.toString()),
                "productId" to JsonNumber(device.productId.toString()),
                "profile" to profileJson(profile),
                "permissionGranted" to JsonBool(granted),
                "driver" to (
                    UsbDrivers.driverFor(
                        UsbIdInfo(
                            vendorId = device.vendorId,
                            productId = device.productId,
                            deviceClass = device.deviceClass,
                            deviceSubclass = device.deviceSubclass,
                            deviceProtocol = device.deviceProtocol,
                            manufacturerName = device.manufacturerName ?: "",
                            productName = device.productName ?: "",
                        ),
                    )?.let { driverJson(it.descriptor) } ?: JsonNull
                ),
                "endpoints" to
                    JsonObject(
                        byType.mapValues { (_, addrs) ->
                            JsonArray(addrs.map { JsonNumber(it.toString()) })
                        },
                    ),
                "supportedNow" to JsonArray(supported.map { JsonString(it) }),
                "limitations" to JsonArray(limitations.map { JsonString(it) }),
            ),
        )
    }

    // ================================ Permissions ================================

    /**
     * Asks the user (Android system dialog) for access to one device and waits
     * for the answer. Already-granted returns immediately. A timeout returns
     * granted=false — the dialog may still be answered afterwards; the system
     * records the grant either way, so a later `usb_open` will succeed.
     */
    fun requestPermission(
        context: Context,
        selector: String,
        timeoutMs: Long,
    ): JsonValue {
        val manager = managerOrThrow(context)
        val device = findDevice(manager, selector)
        val deviceName = device.deviceName ?: ""
        if (manager.hasPermission(device)) {
            return permissionResult(deviceName, true, timedOut = false, manager, device)
        }
        ensureReceiverRegistered(context)
        val pending =
            synchronized(pendingLock) {
                pendingPermissions.getOrPut(deviceName) { PendingPermission() }
            }
        val intent =
            Intent(ACTION_PERMISSION).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        val pendingIntent =
            PendingIntent.getBroadcast(
                context,
                deviceName.hashCode() and 0x7FFFFFFF,
                intent,
                flags,
            )
        manager.requestPermission(device, pendingIntent)
        val waitMs = timeoutMs.coerceIn(1_000L, 300_000L)
        val answered = pending.latch.await(waitMs, TimeUnit.MILLISECONDS)
        synchronized(pendingLock) {
            if (pendingPermissions[deviceName] === pending) {
                pendingPermissions.remove(deviceName)
            }
        }
        return permissionResult(
            deviceName,
            granted = answered && pending.granted,
            timedOut = !answered,
            manager,
            device,
        )
    }

    private fun permissionResult(
        deviceName: String,
        granted: Boolean,
        timedOut: Boolean,
        manager: UsbManager,
        device: UsbDevice,
    ): JsonValue =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "deviceName" to JsonString(deviceName),
                "granted" to JsonBool(manager.hasPermission(device)),
                "requestedGranted" to JsonBool(granted),
                "timedOut" to JsonBool(timedOut),
            ),
        )

    private fun ensureReceiverRegistered(context: Context) {
        synchronized(pendingLock) {
            if (receiverRegistered) return
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        receiverContext: Context,
                        intent: Intent,
                    ) {
                        when (intent.action) {
                            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                                val device =
                                    intent.getParcelableExtra<UsbDevice>(
                                        UsbManager.EXTRA_DEVICE,
                                    )
                                invalidateSessionsForDevice(device?.deviceName)
                            }
                            ACTION_PERMISSION -> {
                                val name = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: return
                                val granted =
                                    intent.getBooleanExtra(
                                        UsbManager.EXTRA_PERMISSION_GRANTED,
                                        false,
                                    )
                                val pending =
                                    synchronized(pendingLock) { pendingPermissions[name] }
                                        ?: return
                                pending.granted = granted
                                pending.latch.countDown()
                            }
                        }
                    }
                }
            val filter =
                IntentFilter(ACTION_PERMISSION)
                    .apply { addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
            // Register on the application context: callers may pass an
            // Activity (USB Hub UI) and this receiver lives for the process
            // lifetime, so an Activity here would leak. The single
            // registration is guarded by receiverRegistered under pendingLock.
            val appContext = context.applicationContext
            // NOT_EXPORTED (Phase 2.2): the permission result is delivered by
            // the SYSTEM to our own PendingIntent (FLAG_MUTABLE), and detach
            // broadcasts are system broadcasts — neither needs EXPORTED, and
            // EXPORTED let any app spoof a grant. ContextCompat backports
            // NOT_EXPORTED to API 26+: the flagged platform overload on 33+,
            // and on 26-32 a registration gated by this app's own signature
            // permission (declared in the manifest). System broadcasts arrive
            // on every version either way, and lint's flag requirement is met.
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    /**
     * Phase 2.2: a physical detach invalidates every still-open session bound
     * to the device (F2 — the connection object is dead with the hardware).
     * Closing runs the normal teardown chain in [closeSession], so driver
     * guards, serial ports, HID caches and MTP state are released too.
     * A blank/unparseable device name invalidates nothing (never guess).
     */
    fun invalidateSessionsForDevice(deviceName: String?) {
        val refs = sessions.values.map { UsbSessionRef(it.id, it.deviceName, it.closed) }
        sessionsToInvalidateOnDetach(refs, deviceName).forEach { id ->
            sessions[id]?.let { closeSession(it) }
        }
    }

    // ================================ Sessions ================================

    /**
     * Phase 2.2 raw-tool/driver conflict gate: raw transfers and claims are
     * refused while a protocol driver owns the session (the guard in
     * [UsbDriverManager] is the source of truth). Internal typed transfers
     * used by the protocol handlers themselves are unaffected.
     */
    private fun refuseIfDriverAttached(
        sessionId: String,
        tool: String,
    ) {
        rawTransferRefusal(UsbDriverManager.attachedDriverId(sessionId), tool)
            ?.let { throw IllegalArgumentException(it) }
    }

    /**
     * Opens (or returns the live) core session for a selector. Shared by the
     * usb_open JSON tool and protocol clients (MTP) in this package.
     */
    internal fun openSessionBySelector(
        context: Context,
        selector: String,
    ): UsbSession {
        ensureReceiverRegistered(context)
        val manager = managerOrThrow(context)
        val device = findDevice(manager, selector)
        val deviceName = device.deviceName ?: ""
        sessions.values.firstOrNull { it.deviceName == deviceName && !it.closed }?.let {
            return it
        }
        if (!manager.hasPermission(device)) {
            throw IllegalArgumentException(
                "USB permission not granted for $deviceName — call " +
                    "usb_request_permission first (Android requires the user's grant " +
                    "per device; it cannot be bypassed)",
            )
        }
        val connection =
            manager.openDevice(device)
                ?: throw IllegalArgumentException(
                    "openDevice returned null for $deviceName (permission revoked, " +
                        "device busy, or device disconnected)",
                )
        val session =
            UsbSession(
                id = "usb-" + UUID.randomUUID().toString().take(8),
                device = device,
                connection = connection,
            )
        session.driverId =
            UsbDrivers.driverFor(
                UsbIdInfo(
                    vendorId = device.vendorId,
                    productId = device.productId,
                    deviceClass = device.deviceClass,
                    deviceSubclass = device.deviceSubclass,
                    deviceProtocol = device.deviceProtocol,
                    manufacturerName = device.manufacturerName ?: "",
                    productName = device.productName ?: "",
                ),
            )?.descriptor?.id
        sessions[session.id] = session
        return session
    }

    fun open(
        context: Context,
        selector: String,
    ): JsonValue {
        val deviceName = findDevice(managerOrThrow(context), selector).deviceName ?: ""
        val alreadyOpen =
            sessions.values.any {
                it.deviceName == deviceName && !it.closed
            }
        val session = openSessionBySelector(context, selector)
        return sessionJson(session, alreadyOpen = alreadyOpen)
    }

    fun close(sessionId: String): JsonValue {
        val session = sessionOrThrow(sessionId)
        closeSession(session)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "closed" to JsonBool(true),
                "sessionId" to JsonString(sessionId),
                "deviceName" to JsonString(session.deviceName),
            ),
        )
    }

    fun claimInterface(
        sessionId: String,
        interfaceId: Int,
        force: Boolean,
    ): JsonValue {
        val session = sessionOrThrow(sessionId)
        if (session.claimedInterfaces.containsKey(interfaceId)) {
            return JsonObject(
                linkedMapOf<String, JsonValue>(
                    "claimed" to JsonBool(true),
                    "alreadyClaimed" to JsonBool(true),
                    "interfaceId" to JsonNumber(interfaceId.toString()),
                    "sessionId" to JsonString(sessionId),
                ),
            )
        }
        val iface =
            requireNotNull(findInterface(session.device, interfaceId)) {
                "device ${session.deviceName} has no interface with id $interfaceId"
            }
        val refusal =
            rawClaimRefusal(
                UsbDriverManager.attachedDriverId(sessionId),
                alreadyClaimed = false,
                interfaceClass = iface.interfaceClass,
            )
        require(refusal == null) { refusal ?: "usb_claim_interface refused" }
        if (!claimInterfaceInternal(session, iface, force)) {
            throw IllegalArgumentException(
                "claimInterface($interfaceId) failed — the device may be in use by " +
                    "the kernel/another app${if (force) {
                        ""
                    } else {
                        "; retry with force=true " +
                            "only if detaching the kernel driver is intended"
                    }}",
            )
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "claimed" to JsonBool(true),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "interfaceClass" to JsonNumber(iface.interfaceClass.toString()),
                "endpoints" to
                    JsonArray(
                        (0 until iface.endpointCount).mapNotNull { idx ->
                            iface.getEndpoint(idx)?.let { endpointJson(it) }
                        },
                    ),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    internal fun claimInterfaceInternal(
        session: UsbSession,
        iface: UsbInterface,
        force: Boolean,
    ): Boolean {
        if (session.claimedInterfaces.containsKey(iface.id)) return true
        val ok = session.connection.claimInterface(iface, force)
        if (!ok) {
            session.lastError = "claimInterface(${iface.id}) failed"
            return false
        }
        session.claimedInterfaces[iface.id] = iface
        return true
    }

    fun releaseInterface(
        sessionId: String,
        interfaceId: Int,
    ): JsonValue {
        val session = sessionOrThrow(sessionId)
        val iface =
            session.claimedInterfaces.remove(interfaceId)
                ?: throw IllegalArgumentException(
                    "interface $interfaceId is not claimed in session $sessionId",
                )
        runCatching { session.connection.releaseInterface(iface) }
        if (session.readerEndpointInterfaceId() == interfaceId) {
            stopReader(session)
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "released" to JsonBool(true),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    // ================================ Transfers ================================

    fun controlTransfer(
        sessionId: String,
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        dataHex: String?,
        length: Int,
        timeoutMs: Int,
    ): JsonValue {
        refuseIfDriverAttached(sessionId, "usb_control_transfer")
        val session = sessionOrThrow(sessionId)
        val timeout = requireTimeout(timeoutMs)
        return if (dataHex != null) {
            val bytes = usbHexDecode(dataHex)
            require(bytes.size <= MAX_CONTROL_BYTES) {
                "control OUT data too large (${bytes.size} > $MAX_CONTROL_BYTES)"
            }
            val n =
                session.connection.controlTransfer(
                    requestType,
                    request,
                    value,
                    index,
                    bytes,
                    bytes.size,
                    timeout,
                )
            if (n < 0) {
                session.lastError = "controlTransfer OUT failed ($n)"
                throw IllegalArgumentException(
                    "control transfer failed ($n) — device may have disconnected",
                )
            }
            session.txTotalBytes += n.toLong()
            JsonObject(
                linkedMapOf<String, JsonValue>(
                    "transferred" to JsonNumber(n.toString()),
                    "direction" to JsonString("out"),
                    "sessionId" to JsonString(sessionId),
                ),
            )
        } else {
            require(length in 0..MAX_CONTROL_BYTES) {
                "control IN length must be 0..$MAX_CONTROL_BYTES, was $length"
            }
            val buffer = ByteArray(length)
            val n =
                session.connection.controlTransfer(
                    requestType,
                    request,
                    value,
                    index,
                    buffer,
                    length,
                    timeout,
                )
            if (n < 0) {
                session.lastError = "controlTransfer IN failed ($n)"
                throw IllegalArgumentException(
                    "control transfer failed ($n) — device may have disconnected",
                )
            }
            session.rxTotalBytes += n.toLong()
            JsonObject(
                linkedMapOf<String, JsonValue>(
                    "transferred" to JsonNumber(n.toString()),
                    "direction" to JsonString("in"),
                    "dataHex" to JsonString(usbHexEncode(buffer.copyOf(n))),
                    "sessionId" to JsonString(sessionId),
                ),
            )
        }
    }

    fun bulkRead(
        sessionId: String,
        endpointAddress: Int,
        length: Int,
        timeoutMs: Int,
    ): JsonValue {
        refuseIfDriverAttached(sessionId, "usb_bulk_read")
        val session = sessionOrThrow(sessionId)
        require(length in 1..MAX_TRANSFER_BYTES) {
            "length must be 1..$MAX_TRANSFER_BYTES, was $length"
        }
        val timeout = requireTimeout(timeoutMs)
        val endpoint = findClaimedEndpoint(session, endpointAddress)
        requireTransferType(endpoint, UsbConstants.USB_ENDPOINT_XFER_BULK, "usb_bulk_read")
        require((endpointAddress and UsbConstants.USB_DIR_IN) != 0) {
            "endpoint $endpointAddress is OUT; bulk read needs an IN endpoint (address bit 7 set)"
        }
        val buffer = ByteArray(length)
        val n = session.connection.bulkTransfer(endpoint, buffer, length, timeout)
        if (n < 0) {
            session.lastError = "bulkTransfer IN failed ($n)"
            throw IllegalArgumentException(
                "bulk read failed ($n) — timeout or device disconnected",
            )
        }
        session.rxTotalBytes += n.toLong()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "bytesRead" to JsonNumber(n.toString()),
                "dataHex" to JsonString(usbHexEncode(buffer.copyOf(n))),
                "endpoint" to JsonNumber(endpointAddress.toString()),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    fun bulkWrite(
        sessionId: String,
        endpointAddress: Int,
        dataHex: String,
        timeoutMs: Int,
    ): JsonValue = writeBytes(sessionId, endpointAddress, dataHex, timeoutMs, allowInterrupt = false)

    fun sessionWrite(
        sessionId: String,
        endpointAddress: Int,
        dataHex: String,
        timeoutMs: Int,
    ): JsonValue = writeBytes(sessionId, endpointAddress, dataHex, timeoutMs, allowInterrupt = true)

    private fun writeBytes(
        sessionId: String,
        endpointAddress: Int,
        dataHex: String,
        timeoutMs: Int,
        allowInterrupt: Boolean,
    ): JsonValue {
        refuseIfDriverAttached(sessionId, if (allowInterrupt) "usb_session_write" else "usb_bulk_write")
        val session = sessionOrThrow(sessionId)
        val timeout = requireTimeout(timeoutMs)
        val bytes = usbHexDecode(dataHex)
        require(bytes.size <= MAX_TRANSFER_BYTES) {
            "data too large (${bytes.size} > $MAX_TRANSFER_BYTES)"
        }
        val endpoint = findClaimedEndpoint(session, endpointAddress)
        require((endpointAddress and UsbConstants.USB_DIR_IN) == 0) {
            "endpoint $endpointAddress is IN; writes need an OUT endpoint (address bit 7 clear)"
        }
        when (endpoint.type) {
            UsbConstants.USB_ENDPOINT_XFER_BULK -> Unit
            UsbConstants.USB_ENDPOINT_XFER_INT ->
                require(allowInterrupt) {
                    "endpoint $endpointAddress is interrupt OUT — use usb_session_write"
                }
            UsbConstants.USB_ENDPOINT_XFER_ISOC ->
                require(false) {
                    "endpoint $endpointAddress is isochronous — unsupported by Android's " +
                        "public USB API"
                }
            else ->
                require(false) {
                    "endpoint $endpointAddress is not a writable data endpoint " +
                        "(type ${transferTypeName(endpoint.type)})"
                }
        }
        val n = session.connection.bulkTransfer(endpoint, bytes, bytes.size, timeout)
        if (n < 0) {
            session.lastError = "bulkTransfer OUT failed ($n)"
            throw IllegalArgumentException(
                "bulk write failed ($n) — timeout or device disconnected",
            )
        }
        session.txTotalBytes += n.toLong()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "bytesWritten" to JsonNumber(n.toString()),
                "endpoint" to JsonNumber(endpointAddress.toString()),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    // ================================ Streaming ================================

    fun sessionStart(
        sessionId: String,
        endpointAddress: Int,
    ): JsonValue {
        refuseIfDriverAttached(sessionId, "usb_session_start")
        val session = sessionOrThrow(sessionId)
        val endpoint = findClaimedEndpoint(session, endpointAddress)
        require((endpointAddress and UsbConstants.USB_DIR_IN) != 0) {
            "session receive needs an IN endpoint (address bit 7 set), was $endpointAddress"
        }
        when (endpoint.type) {
            UsbConstants.USB_ENDPOINT_XFER_BULK,
            UsbConstants.USB_ENDPOINT_XFER_INT,
            -> Unit
            UsbConstants.USB_ENDPOINT_XFER_ISOC -> throw IllegalArgumentException(
                "isochronous streaming is unsupported by Android's public USB API",
            )
            else -> throw IllegalArgumentException(
                "endpoint $endpointAddress is not a streamable IN endpoint " +
                    "(type ${transferTypeName(endpoint.type)})",
            )
        }
        stopReader(session)
        session.readerEndpointAddress = endpointAddress
        session.readerRunning = true
        val thread = Thread({ readerLoop(session, endpoint) }, "usb-session-rx-${session.id}")
        thread.isDaemon = true
        session.readerThread = thread
        thread.start()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "started" to JsonBool(true),
                "endpoint" to JsonNumber(endpointAddress.toString()),
                "transferType" to JsonString(transferTypeName(endpoint.type)),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    fun sessionRead(
        sessionId: String,
        maxBytes: Int,
    ): JsonValue {
        val session = sessionOrThrow(sessionId)
        val data = session.rxBuffer.drain(maxBytes.coerceAtLeast(0))
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "dataHex" to JsonString(usbHexEncode(data)),
                "byteCount" to JsonNumber(data.size.toString()),
                "bufferedRemaining" to JsonNumber(session.rxBuffer.size().toString()),
                "droppedBytes" to JsonNumber(session.rxBuffer.droppedBytes.toString()),
                "readerRunning" to JsonBool(session.readerRunning),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    fun sessionStop(sessionId: String): JsonValue {
        val session = sessionOrThrow(sessionId)
        stopReader(session)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "stopped" to JsonBool(true),
                "readerRunning" to JsonBool(false),
                "bufferedBytes" to JsonNumber(session.rxBuffer.size().toString()),
                "sessionId" to JsonString(sessionId),
            ),
        )
    }

    fun status(context: Context): JsonValue {
        val deviceCount =
            runCatching {
                context.getSystemService(UsbManager::class.java)?.deviceList?.size ?: 0
            }.getOrDefault(0)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "devicesConnected" to JsonNumber(deviceCount.toString()),
                "sessions" to JsonArray(sessionSnapshots().map { it.toJson() }),
            ),
        )
    }

    fun sessionSnapshots(): List<UsbSessionSnapshot> = sessions.values.filter { !it.closed }.map { it.snapshot() }

    // ==================== Typed transfers (protocol clients) ====================
    // ByteArray-level operations shared by the JSON tools above and the protocol
    // handlers (MTP/HID) in this package. Same-module visibility only.

    internal fun connectionOf(sessionId: String): UsbDeviceConnection = sessionOrThrow(sessionId).connection

    internal fun deviceNameOf(sessionId: String): String = sessionOrThrow(sessionId).deviceName

    internal fun controlTransferBytes(
        session: UsbSession,
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        data: ByteArray?,
        length: Int,
        timeoutMs: Int,
    ): ByteArray {
        val timeout = requireTimeout(timeoutMs)
        return if (data != null) {
            val n =
                session.connection.controlTransfer(
                    requestType,
                    request,
                    value,
                    index,
                    data,
                    data.size,
                    timeout,
                )
            if (n < 0) {
                session.lastError = "controlTransfer OUT failed ($n)"
                throw IllegalArgumentException("control transfer failed ($n)")
            }
            session.txTotalBytes += n.toLong()
            data.copyOf(n)
        } else {
            require(length in 0..MAX_CONTROL_BYTES) {
                "control IN length must be 0..$MAX_CONTROL_BYTES, was $length"
            }
            val buffer = ByteArray(length)
            val n =
                session.connection.controlTransfer(
                    requestType,
                    request,
                    value,
                    index,
                    buffer,
                    length,
                    timeout,
                )
            if (n < 0) {
                session.lastError = "controlTransfer IN failed ($n)"
                throw IllegalArgumentException("control transfer failed ($n)")
            }
            session.rxTotalBytes += n.toLong()
            buffer.copyOf(n)
        }
    }

    internal fun bulkReadBytes(
        session: UsbSession,
        endpoint: UsbEndpoint,
        length: Int,
        timeoutMs: Int,
    ): ByteArray {
        val buffer = ByteArray(length)
        val n =
            session.connection.bulkTransfer(
                endpoint,
                buffer,
                length,
                requireTimeout(timeoutMs),
            )
        if (n < 0) {
            session.lastError = "bulkTransfer IN failed ($n)"
            throw IllegalArgumentException(
                "bulk read failed ($n) — timeout or device disconnected",
            )
        }
        session.rxTotalBytes += n.toLong()
        return buffer.copyOf(n)
    }

    /**
     * Reads up to [totalLength] bytes in chunks. A 0-byte chunk ends the read
     * early (short packet); callers that need exactness verify the size.
     */
    internal fun bulkReadExactBytes(
        session: UsbSession,
        endpoint: UsbEndpoint,
        totalLength: Int,
        timeoutMs: Int,
    ): ByteArray {
        require(totalLength >= 0) { "totalLength must be >= 0" }
        val out = ByteArrayOutputStream()
        var remaining = totalLength
        while (remaining > 0) {
            val chunk = bulkReadBytes(session, endpoint, minOf(remaining, 65_536), timeoutMs)
            if (chunk.isEmpty()) break
            out.write(chunk)
            remaining -= chunk.size
        }
        return out.toByteArray()
    }

    internal fun bulkWriteBytes(
        session: UsbSession,
        endpoint: UsbEndpoint,
        data: ByteArray,
        timeoutMs: Int,
    ): Int {
        val n =
            session.connection.bulkTransfer(
                endpoint,
                data,
                data.size,
                requireTimeout(timeoutMs),
            )
        if (n < 0) {
            session.lastError = "bulkTransfer OUT failed ($n)"
            throw IllegalArgumentException(
                "bulk write failed ($n) — timeout or device disconnected",
            )
        }
        session.txTotalBytes += n.toLong()
        return n
    }

    /** One-shot interrupt-IN packet via a temporary UsbRequest (one outstanding). */
    internal fun interruptReadOnce(
        session: UsbSession,
        endpoint: UsbEndpoint,
        maxBytes: Int,
        timeoutMs: Int,
    ): ByteArray {
        // Phase 2.2: a one-shot UsbRequest shares requestWait() with the
        // streaming readerLoop — running both loses/completes the wrong
        // request. Refuse while streaming is active on this session.
        require(!session.readerRunning) {
            "session ${session.id} has an active streaming reader (usb_session_start) " +
                "on endpoint ${session.readerEndpointAddress} — call usb_session_stop " +
                "before one-shot interrupt reads"
        }
        require(maxBytes in 1..MAX_TRANSFER_BYTES) {
            "maxBytes must be 1..$MAX_TRANSFER_BYTES"
        }
        val request = UsbRequest()
        try {
            require(request.initialize(session.connection, endpoint)) {
                "could not initialize interrupt read request"
            }
            val chunk = ByteArray(maxBytes)
            val buffer = ByteBuffer.wrap(chunk)
            require(request.queue(buffer, chunk.size)) { "interrupt read queue failed" }
            val completed = session.connection.requestWait(requireTimeout(timeoutMs).toLong())
            if (completed == null) {
                session.lastError = "interrupt read timed out"
                throw IllegalArgumentException(
                    "interrupt read timed out after ${timeoutMs}ms",
                )
            }
            buffer.rewind()
            val count = buffer.remaining()
            val out = ByteArray(count)
            buffer.get(out)
            session.rxTotalBytes += count.toLong()
            return out
        } finally {
            runCatching { request.close() }
        }
    }

    fun interruptRead(
        sessionId: String,
        endpointAddress: Int,
        maxBytes: Int,
        timeoutMs: Int,
    ): JsonValue {
        refuseIfDriverAttached(sessionId, "usb_interrupt_read")
        val session = sessionOrThrow(sessionId)
        val endpoint = findClaimedEndpoint(session, endpointAddress)
        require(endpoint.direction == UsbConstants.USB_DIR_IN) {
            "endpoint 0x${endpointAddress.toString(16)} is not an IN endpoint"
        }
        val data = interruptReadOnce(session, endpoint, maxBytes, timeoutMs)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "endpoint" to JsonNumber(endpointAddress.toString()),
                "byteCount" to JsonNumber(data.size.toString()),
                "dataHex" to JsonString(usbHexEncode(data)),
            ),
        )
    }

    /** Endpoint kinds present on a session's device (capability discovery). */
    internal fun endpointInfos(session: UsbSession): List<EndpointInfo> =
        (0 until session.device.interfaceCount).flatMap { index ->
            endpointsOfInterface(session.device.getInterface(index))
        }

    private fun endpointsOfInterface(iface: UsbInterface?): List<EndpointInfo> {
        if (iface == null) return emptyList()
        return (0 until iface.endpointCount).mapNotNull { epIndex ->
            val ep = iface.getEndpoint(epIndex) ?: return@mapNotNull null
            endpointKindOf(ep)?.let { kind ->
                EndpointInfo(ep.address, kind, ep.maxPacketSize)
            }
        }
    }

    private fun endpointKindOf(ep: UsbEndpoint): EndpointKind? =
        when (ep.type) {
            UsbConstants.USB_ENDPOINT_XFER_BULK ->
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    EndpointKind.BULK_IN
                } else {
                    EndpointKind.BULK_OUT
                }
            UsbConstants.USB_ENDPOINT_XFER_INT ->
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    EndpointKind.INTERRUPT_IN
                } else {
                    EndpointKind.INTERRUPT_OUT
                }
            else -> null
        }

    internal fun sessionIdForDevice(deviceName: String): String? =
        sessions.values.firstOrNull { it.deviceName == deviceName && !it.closed }?.id

    fun driverStatus(
        context: Context,
        selector: String,
    ): JsonValue {
        val manager = managerOrThrow(context)
        val device = findDevice(manager, selector)
        val driver =
            UsbDrivers.driverFor(
                UsbIdInfo(
                    vendorId = device.vendorId,
                    productId = device.productId,
                    deviceClass = device.deviceClass,
                    deviceSubclass = device.deviceSubclass,
                    deviceProtocol = device.deviceProtocol,
                    manufacturerName = device.manufacturerName ?: "",
                    productName = device.productName ?: "",
                ),
            )
        val liveSession =
            sessions.values.firstOrNull {
                it.deviceName == (device.deviceName ?: "") && !it.closed
            }
        val capabilities = UsbDriverManager.capabilityBlock(liveSession, driver)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "deviceName" to JsonString(device.deviceName ?: ""),
                "vendorId" to JsonNumber(device.vendorId.toString()),
                "productId" to JsonNumber(device.productId.toString()),
                "profile" to profileJson(profileOf(device)),
                "driver" to (driver?.let { driverJson(it.descriptor) } ?: JsonNull),
                "availableOperations" to capabilities.entries["availableOperations"]!!,
                "missingEndpoints" to capabilities.entries["missingEndpoints"]!!,
                "attachment" to capabilities.entries["attachment"]!!,
                "permissionGranted" to JsonBool(manager.hasPermission(device)),
            ),
        )
    }

    private fun driverJson(descriptor: UsbDriverDescriptor): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "id" to JsonString(descriptor.id),
                "displayName" to JsonString(descriptor.displayName),
                "status" to JsonString(descriptor.status.name),
                "operations" to JsonArray(descriptor.operations.map { JsonString(it) }),
                "lifecycle" to JsonString(descriptor.lifecycle),
                "notes" to JsonString(descriptor.notes),
            ),
        )

    /** Closes every session. Called when the hosting foreground service stops. */
    fun closeAllSessions() {
        sessions.values.toList().forEach { runCatching { closeSession(it) } }
        sessions.clear()
    }

    // ================================ Internals ================================

    private fun readerLoop(
        session: UsbSession,
        endpoint: UsbEndpoint,
    ) {
        val request = UsbRequest()
        try {
            if (!request.initialize(session.connection, endpoint)) {
                session.lastError = "could not initialize streaming receive request"
                return
            }
            // A UsbRequest may have only one transfer outstanding: requestWait
            // returning null means "still pending", NOT "re-queue". Track the
            // outstanding buffer and keep waiting on it across poll timeouts.
            var outstanding: ByteBuffer? = null
            while (session.readerRunning && !session.closed) {
                val current =
                    outstanding ?: queueReaderChunk(request)?.also { queued ->
                        outstanding = queued
                    }
                if (current == null) {
                    session.lastError = "streaming receive queue failed"
                    break
                }
                val completedRequest = session.connection.requestWait(READ_POLL_MS)
                if (completedRequest != null) {
                    outstanding = null
                    appendReaderChunk(session, current)
                }
                // completedRequest == null: still outstanding; keep waiting.
            }
        } catch (e: Exception) {
            session.lastError = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            runCatching { request.close() }
            session.readerRunning = false
        }
    }

    /** Queues one streaming chunk; null when the request refuses it. */
    private fun queueReaderChunk(request: UsbRequest): ByteBuffer? {
        val chunk = ByteArray(READ_CHUNK_BYTES)
        val fresh = ByteBuffer.wrap(chunk)
        return if (request.queue(fresh, chunk.size)) fresh else null
    }

    /** Drains one completed streaming buffer into the session RX buffer. */
    private fun appendReaderChunk(
        session: UsbSession,
        buffer: ByteBuffer,
    ) {
        buffer.rewind()
        val count = buffer.remaining()
        if (count > 0) {
            val bytes = ByteArray(count)
            buffer.get(bytes)
            session.rxBuffer.append(bytes)
            session.rxTotalBytes += count.toLong()
        }
    }

    private fun stopReader(session: UsbSession) {
        session.readerRunning = false
        val thread = session.readerThread
        session.readerThread = null
        if (thread != null && thread.isAlive && thread !== Thread.currentThread()) {
            runCatching { thread.join(1_000) }
        }
        session.readerEndpointAddress = null
    }

    private fun closeSession(session: UsbSession) {
        if (session.closed) return
        session.closed = true
        stopReader(session)
        runCatching { UsbDriverManager.onSessionClosed(session.id) }
        runCatching { SerialPortManager.onSessionClosed(session.id) }
        runCatching { HidManager.onSessionClosed(session.id) }
        runCatching { MtpClient.onCoreSessionClosed(session.id) }
        runCatching { FlipperManager.onSessionClosed(session.id) }
        session.claimedInterfaces.values.forEach { iface ->
            runCatching { session.connection.releaseInterface(iface) }
        }
        session.claimedInterfaces.clear()
        runCatching { session.connection.close() }
        sessions.remove(session.id)
    }

    internal fun sessionOrThrow(sessionId: String): UsbSession {
        val session =
            requireNotNull(sessions[sessionId]) {
                "unknown sessionId: $sessionId (call usb_open first; list with usb_status)"
            }
        require(!session.closed) { "session $sessionId is closed" }
        return session
    }

    private fun findInterface(
        device: UsbDevice,
        interfaceId: Int,
    ): UsbInterface? {
        for (index in 0 until device.interfaceCount) {
            val iface = device.getInterface(index) ?: continue
            if (iface.id == interfaceId) return iface
        }
        return null
    }

    internal fun findClaimedEndpoint(
        session: UsbSession,
        address: Int,
    ): UsbEndpoint {
        for (iface in session.claimedInterfaces.values) {
            for (index in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(index) ?: continue
                if (ep.address == address) return ep
            }
        }
        // Distinguish "no such endpoint" from "exists but interface unclaimed".
        var ownerId: Int? = null
        for (index in 0 until session.device.interfaceCount) {
            val iface = session.device.getInterface(index) ?: continue
            for (epIndex in 0 until iface.endpointCount) {
                if (iface.getEndpoint(epIndex)?.address == address) {
                    ownerId = iface.id
                }
            }
        }
        throw IllegalArgumentException(
            if (ownerId != null) {
                "endpoint $address belongs to interface $ownerId which is not claimed " +
                    "in this session — call usb_claim_interface(sessionId, $ownerId) first"
            } else {
                "no endpoint with address $address on device ${session.deviceName}"
            },
        )
    }

    private fun requireTransferType(
        endpoint: UsbEndpoint,
        expected: Int,
        tool: String,
    ) {
        require(endpoint.type == expected) {
            val kind = transferTypeName(endpoint.type)
            when (endpoint.type) {
                UsbConstants.USB_ENDPOINT_XFER_INT ->
                    "endpoint ${endpoint.address} is interrupt ($kind); $tool is for " +
                        "bulk endpoints — use usb_session_start streaming for interrupt IN"
                UsbConstants.USB_ENDPOINT_XFER_ISOC ->
                    "endpoint ${endpoint.address} is isochronous — unsupported by " +
                        "Android's public USB API"
                else ->
                    "endpoint ${endpoint.address} is $kind, not bulk"
            }
        }
    }

    private fun requireTimeout(timeoutMs: Int): Int {
        require(timeoutMs in 1..120_000) { "timeoutMs must be 1..120000, was $timeoutMs" }
        return timeoutMs
    }

    private fun managerOrThrow(context: Context): UsbManager =
        context.getSystemService(UsbManager::class.java)
            ?: throw IllegalArgumentException("USB service unavailable on this device")

    private fun findDevice(
        manager: UsbManager,
        selector: String,
    ): UsbDevice {
        val devices = manager.deviceList.values
        devices.firstOrNull { it.deviceName == selector }?.let { return it }
        val parts = selector.split(":")
        if (parts.size == 2) {
            val vid = parts[0].trim().removePrefix("0x").toIntOrNull(16)
            val pid = parts[1].trim().removePrefix("0x").toIntOrNull(16)
            if (vid != null && pid != null) {
                val matches = devices.filter { it.vendorId == vid && it.productId == pid }
                if (matches.size == 1) return matches[0]
                if (matches.size > 1) {
                    throw IllegalArgumentException(
                        "selector $selector matches ${matches.size} devices; use a " +
                            "deviceName: " + matches.joinToString(", ") { it.deviceName ?: "" },
                    )
                }
            }
        }
        throw IllegalArgumentException(
            "device not found: $selector. Connected: " +
                devices.joinToString(", ") {
                    "${it.deviceName} (${"%04x:%04x".format(it.vendorId, it.productId)})"
                }.ifEmpty { "(none)" },
        )
    }

    private fun serialNumberOf(device: UsbDevice): String? = runCatching { device.serialNumber }.getOrNull()

    private fun profileOf(device: UsbDevice): UsbProfile =
        UsbDriverRegistry.match(
            UsbIdInfo(
                vendorId = device.vendorId,
                productId = device.productId,
                deviceClass = device.deviceClass,
                deviceSubclass = device.deviceSubclass,
                deviceProtocol = device.deviceProtocol,
                manufacturerName = device.manufacturerName ?: "",
                productName = device.productName ?: "",
            ),
        )

    private fun deviceSnapshot(
        device: UsbDevice,
        manager: UsbManager,
    ): UsbDeviceSnapshot {
        val profile = profileOf(device)
        val inventory = endpointInventory(device)

        fun count(key: String): Int = inventory[key]?.size ?: 0
        return UsbDeviceSnapshot(
            deviceName = device.deviceName ?: "",
            vendorId = device.vendorId,
            productId = device.productId,
            manufacturerName = device.manufacturerName ?: "",
            productName = device.productName ?: "",
            serialNumber = serialNumberOf(device),
            deviceClass = device.deviceClass,
            deviceSubclass = device.deviceSubclass,
            deviceProtocol = device.deviceProtocol,
            hasPermission = manager.hasPermission(device),
            profileId = profile.id,
            profileName = profile.displayName,
            interfaceCount = device.interfaceCount,
            bulkInCount = count("bulkIn"),
            bulkOutCount = count("bulkOut"),
            interruptInCount = count("interruptIn"),
            interruptOutCount = count("interruptOut"),
            isocCount = count("isochronousIn") + count("isochronousOut"),
        )
    }

    /** Endpoint addresses grouped by transfer-type + direction, e.g. "bulkIn". */
    private fun endpointInventory(device: UsbDevice): Map<String, List<Int>> {
        val grouped = mutableMapOf<String, MutableList<Int>>()

        fun add(
            key: String,
            address: Int,
        ) {
            grouped.getOrPut(key) { mutableListOf() }.add(address)
        }
        for (index in 0 until device.interfaceCount) {
            val iface = device.getInterface(index) ?: continue
            for (epIndex in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(epIndex) ?: continue
                val dir = if ((ep.address and UsbConstants.USB_DIR_IN) != 0) "In" else "Out"
                val kind =
                    when (ep.type) {
                        UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
                        UsbConstants.USB_ENDPOINT_XFER_INT -> "interrupt"
                        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "isochronous"
                        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "control"
                        else -> "unknown"
                    }
                add(kind + dir, ep.address)
            }
        }
        return grouped
    }

    private fun endpointJson(endpoint: UsbEndpoint): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "address" to JsonNumber(endpoint.address.toString()),
                "direction" to
                    JsonString(
                        if ((endpoint.address and UsbConstants.USB_DIR_IN) != 0) "in" else "out",
                    ),
                "transferType" to JsonString(transferTypeName(endpoint.type)),
                "maxPacketSize" to JsonNumber(endpoint.maxPacketSize.toString()),
                "interval" to JsonNumber(endpoint.interval.toString()),
            ),
        )

    private fun transferTypeName(type: Int): String =
        when (type) {
            UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "control"
            UsbConstants.USB_ENDPOINT_XFER_ISOC -> "isochronous"
            UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
            UsbConstants.USB_ENDPOINT_XFER_INT -> "interrupt"
            else -> "unknown($type)"
        }

    private fun profileJson(profile: UsbProfile): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "id" to JsonString(profile.id),
                "displayName" to JsonString(profile.displayName),
                "driverStatus" to JsonString(profile.driverStatus),
                "notes" to JsonString(profile.notes),
            ),
        )

    private fun sessionJson(
        session: UsbSession,
        alreadyOpen: Boolean,
    ): JsonValue =
        JsonObject(
            LinkedHashMap<String, JsonValue>().apply {
                putAll(session.snapshot().toJson().entries)
                put("alreadyOpen", JsonBool(alreadyOpen))
            },
        )
}

/** Typed discovery row shared by the MCP JSON layer and the USB Hub UI. */
data class UsbDeviceSnapshot(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturerName: String,
    val productName: String,
    val serialNumber: String?,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val hasPermission: Boolean,
    val profileId: String,
    val profileName: String,
    val interfaceCount: Int,
    val bulkInCount: Int,
    val bulkOutCount: Int,
    val interruptInCount: Int,
    val interruptOutCount: Int,
    val isocCount: Int,
) {
    fun toJson(): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "deviceName" to JsonString(deviceName),
                "vendorId" to JsonNumber(vendorId.toString()),
                "productId" to JsonNumber(productId.toString()),
                "manufacturerName" to JsonString(manufacturerName),
                "productName" to JsonString(productName),
                "serialNumber" to (serialNumber?.let { JsonString(it) } ?: JsonNull),
                "deviceClass" to JsonNumber(deviceClass.toString()),
                "deviceSubclass" to JsonNumber(deviceSubclass.toString()),
                "deviceProtocol" to JsonNumber(deviceProtocol.toString()),
                "hasPermission" to JsonBool(hasPermission),
                "profile" to JsonString(profileId),
                "profileName" to JsonString(profileName),
                "interfaceCount" to JsonNumber(interfaceCount.toString()),
                "endpointCounts" to
                    JsonObject(
                        linkedMapOf<String, JsonValue>(
                            "bulkIn" to JsonNumber(bulkInCount.toString()),
                            "bulkOut" to JsonNumber(bulkOutCount.toString()),
                            "interruptIn" to JsonNumber(interruptInCount.toString()),
                            "interruptOut" to JsonNumber(interruptOutCount.toString()),
                            "isochronous" to JsonNumber(isocCount.toString()),
                        ),
                    ),
            ),
        )
}

/** Typed session row shared by the MCP JSON layer and the USB Hub UI. */
data class UsbSessionSnapshot(
    val sessionId: String,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val claimedInterfaces: List<Int>,
    val readerRunning: Boolean,
    val readerEndpoint: Int?,
    val rxBufferedBytes: Int,
    val rxTotalBytes: Long,
    val txTotalBytes: Long,
    val droppedBytes: Long,
    val createdAtMs: Long,
    val lastError: String?,
    val driverId: String? = null,
) {
    fun toJson(): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "deviceName" to JsonString(deviceName),
                "vendorId" to JsonNumber(vendorId.toString()),
                "productId" to JsonNumber(productId.toString()),
                "claimedInterfaces" to
                    JsonArray(
                        claimedInterfaces.map { JsonNumber(it.toString()) },
                    ),
                "readerRunning" to JsonBool(readerRunning),
                "readerEndpoint" to (
                    readerEndpoint?.let { JsonNumber(it.toString()) }
                        ?: JsonNull
                ),
                "rxBufferedBytes" to JsonNumber(rxBufferedBytes.toString()),
                "rxTotalBytes" to JsonNumber(rxTotalBytes.toString()),
                "txTotalBytes" to JsonNumber(txTotalBytes.toString()),
                "droppedBytes" to JsonNumber(droppedBytes.toString()),
                "createdAtMs" to JsonNumber(createdAtMs.toString()),
                "lastError" to (lastError?.let { JsonString(it) } ?: JsonNull),
                "driverId" to (driverId?.let { JsonString(it) } ?: JsonNull),
            ),
        )
}

/**
 * One live USB connection. Owned by [UsbCoreService]; the connection object
 * dies with the physical device, so a session never auto-reopens — clients
 * call `usb_open` again after reconnecting.
 */
internal class UsbSession(
    val id: String,
    val device: UsbDevice,
    val connection: UsbDeviceConnection,
) {
    val deviceName: String = device.deviceName ?: ""
    val vendorId: Int = device.vendorId
    val productId: Int = device.productId

    val claimedInterfaces = ConcurrentHashMap<Int, UsbInterface>()
    val rxBuffer = UsbRxBuffer()

    @Volatile
    var closed: Boolean = false

    @Volatile
    var lastError: String? = null

    @Volatile
    var readerRunning: Boolean = false

    @Volatile
    var readerEndpointAddress: Int? = null

    @Volatile
    var rxTotalBytes: Long = 0

    @Volatile
    var txTotalBytes: Long = 0

    val createdAtMs: Long = System.currentTimeMillis()

    /** Resolved driver id at open time (see UsbDrivers); null for generic devices. */
    @Volatile
    var driverId: String? = null

    var readerThread: Thread? = null

    fun readerEndpointInterfaceId(): Int? {
        val address = readerEndpointAddress ?: return null
        for ((interfaceId, iface) in claimedInterfaces) {
            for (index in 0 until iface.endpointCount) {
                if (iface.getEndpoint(index)?.address == address) return interfaceId
            }
        }
        return null
    }

    fun snapshot(): UsbSessionSnapshot =
        UsbSessionSnapshot(
            sessionId = id,
            deviceName = deviceName,
            vendorId = vendorId,
            productId = productId,
            claimedInterfaces = claimedInterfaces.keys.sorted(),
            readerRunning = readerRunning,
            readerEndpoint = readerEndpointAddress,
            rxBufferedBytes = rxBuffer.size(),
            rxTotalBytes = rxTotalBytes,
            txTotalBytes = txTotalBytes,
            droppedBytes = rxBuffer.droppedBytes,
            createdAtMs = createdAtMs,
            lastError = lastError,
            driverId = driverId,
        )
}
