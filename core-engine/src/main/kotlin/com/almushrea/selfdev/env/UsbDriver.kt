package com.almushrea.selfdev.env

/**
 * Executable driver framework on top of [UsbDriverRegistry] profiles.
 *
 * A *profile* says what a device probably is. A *driver* says what this app
 * can actually do with it. The two are deliberately separate: matching a
 * profile never implies protocol support, and every driver here states its
 * real status — no driver exists without either a real handler behind it or
 * an honest [UsbDriverStatus] explaining the blocker.
 *
 * Driver lifecycle (Android shell, `feature/usb`): a driver is *resolved*
 * against a discovered device ([driverFor]), *attached* when a session opens,
 * and *detached* when the session closes. Capability discovery = the driver's
 * [UsbDriverDescriptor.operations] intersected with the device's actual
 * endpoints (computed in the Android shell from descriptors). Adding a new
 * device family means: one profile entry (optional) + one driver object here
 * + its handler in the Android shell — the USB core transport never changes.
 *
 * Pure JVM: matching and descriptors unit-test on desktop.
 */
enum class UsbDriverStatus {
    /** A real protocol handler executes this family's protocol today. */
    IMPLEMENTED,

    /** Identified correctly, but no protocol handler exists yet. */
    IDENTIFICATION_ONLY,

    /** Support requires a native library (JNI) that this build does not ship. */
    BLOCKED_NATIVE,

    /** Support requires a privileged backend (Root/Shizuku) not present in this build. */
    BLOCKED_PRIVILEGE,
}

data class UsbDriverDescriptor(
    val id: String,
    val displayName: String,
    /** [UsbDriverRegistry] profile id this driver serves ("flipper" matches by name). */
    val profileId: String,
    val status: UsbDriverStatus,
    /** MCP tool names this driver backs (empty when nothing executable exists). */
    val operations: List<String>,
    /** Where the handler lives / lifecycle note, e.g. "session-attached via serial_open". */
    val lifecycle: String,
    val notes: String,
    /** Endpoint kinds the handler needs present on the device to operate. */
    val requiredEndpoints: List<EndpointKind> = emptyList(),
)

enum class EndpointKind {
    BULK_IN,
    BULK_OUT,
    INTERRUPT_IN,
    INTERRUPT_OUT,
}

/** Pure endpoint snapshot (address/direction/type) used for capability math. */
data class EndpointInfo(
    val address: Int,
    val kind: EndpointKind,
    val maxPacketSize: Int = 0,
)

fun missingEndpointRequirements(
    driver: UsbProtocolDriver,
    endpoints: List<EndpointInfo>,
): List<EndpointKind> {
    val present = endpoints.map { it.kind }.toSet()
    return driver.descriptor.requiredEndpoints.filter { it !in present }
}

/** Operations actually runnable on this device instance (empty when blocked). */
fun availableOperations(
    driver: UsbProtocolDriver,
    endpoints: List<EndpointInfo>,
): List<String> =
    if (missingEndpointRequirements(driver, endpoints).isEmpty()) {
        driver.descriptor.operations
    } else {
        emptyList()
    }

interface UsbProtocolDriver {
    val descriptor: UsbDriverDescriptor

    fun matches(info: UsbIdInfo): Boolean
}

private fun profileDriver(
    id: String,
    displayName: String,
    profileId: String,
    status: UsbDriverStatus,
    operations: List<String>,
    lifecycle: String,
    notes: String,
    requiredEndpoints: List<EndpointKind> = emptyList(),
): UsbProtocolDriver =
    object : UsbProtocolDriver {
        override val descriptor =
            UsbDriverDescriptor(
                id,
                displayName,
                profileId,
                status,
                operations,
                lifecycle,
                notes,
                requiredEndpoints,
            )

        override fun matches(info: UsbIdInfo): Boolean = UsbDriverRegistry.match(info).id == profileId
    }

private val SERIAL_OPS =
    listOf(
        "serial_ports",
        "serial_open",
        "serial_configure",
        "serial_read",
        "serial_write",
        "serial_close",
    )
private const val SERIAL_LIFECYCLE =
    "attached via UsbDriverManager (serial_open/driver_attach) on a core session; " +
        "detach closes the port; one driver per session (conflicts refused)"
private val BULK_RW = listOf(EndpointKind.BULK_IN, EndpointKind.BULK_OUT)
private val FLIPPER_OPS =
    listOf(
        "flipper_ping",
        "flipper_device_info",
        "flipper_protobuf_version",
        "flipper_storage_info",
        "flipper_storage_list",
        "flipper_storage_stat",
        "flipper_storage_read",
    )

object UsbDrivers {
    val drivers: List<UsbProtocolDriver> =
        listOf(
            profileDriver(
                "serial-cdc",
                "USB serial — CDC-ACM",
                "cdc-serial",
                UsbDriverStatus.IMPLEMENTED,
                SERIAL_OPS,
                SERIAL_LIFECYCLE,
                "CDC-ACM setLineCoding/DTR/RTS via usb-serial-for-android (Apache-2.0: " +
                    "mik3y/usb-serial-for-android). Covers most native-USB serial devices.",
                BULK_RW,
            ),
            profileDriver(
                "serial-arduino",
                "USB serial — Arduino native USB",
                "arduino",
                UsbDriverStatus.IMPLEMENTED,
                SERIAL_OPS,
                SERIAL_LIFECYCLE,
                "Arduino boards with native USB present as CDC-ACM; handled by the CDC " +
                    "driver inside usb-serial-for-android.",
                BULK_RW,
            ),
            profileDriver(
                "serial-esp32",
                "USB serial — ESP32 native USB",
                "esp32-native-usb",
                UsbDriverStatus.IMPLEMENTED,
                SERIAL_OPS,
                SERIAL_LIFECYCLE,
                "ESP32-S2/S3/P4 native USB CDC ports via the library's CDC driver. " +
                    "(UART-bridge chips on dev boards match serial-ftdi/cp210x/ch34x.)",
                BULK_RW,
            ),
            profileDriver(
                "serial-ftdi",
                "USB serial — FTDI",
                "ftdi-serial",
                UsbDriverStatus.IMPLEMENTED,
                SERIAL_OPS,
                SERIAL_LIFECYCLE,
                "FTDI MPSSE-uart mode (reset, baud divisor, latencies, flow control) " +
                    "implemented by usb-serial-for-android's FtdiSerialDriver.",
                BULK_RW,
            ),
            profileDriver(
                "serial-cp210x",
                "USB serial — CP210x",
                "cp210x-serial",
                UsbDriverStatus.IMPLEMENTED,
                SERIAL_OPS,
                SERIAL_LIFECYCLE,
                "Silicon Labs CP210x vendor control protocol via Cp2102SerialDriver " +
                    "in usb-serial-for-android.",
                BULK_RW,
            ),
            profileDriver(
                "serial-ch34x",
                "USB serial — CH34x",
                "ch34x-serial",
                UsbDriverStatus.IMPLEMENTED,
                SERIAL_OPS,
                SERIAL_LIFECYCLE,
                "WCH CH340/CH341/CH9102 register protocol via Ch34xSerialDriver in " +
                    "usb-serial-for-android.",
                BULK_RW,
            ),
            profileDriver(
                "hid",
                "USB HID",
                "hid",
                UsbDriverStatus.IMPLEMENTED,
                listOf("hid_inspect", "hid_read", "hid_write", "hid_get_report", "hid_set_report"),
                "session-bound: claim the HID interface, then interrupt/control reports",
                "Report-descriptor parsing (pure, in :core-engine) + interrupt IN reads " +
                    "via the core session reader + GET/SET_REPORT control transfers. " +
                    "Sizes are validated against the parsed descriptor when known.",
            ),
            profileDriver(
                "mtp",
                "MTP/PTP (subset)",
                "mtp",
                UsbDriverStatus.IMPLEMENTED,
                listOf(
                    "mtp_open",
                    "mtp_storage",
                    "mtp_list",
                    "mtp_info",
                    "mtp_pull",
                    "mtp_push",
                    "mtp_close",
                ),
                "attached via UsbDriverManager (mtp_open/driver_attach): claims the " +
                    "class-06 interface and opens one MTP session per core session",
                "Implemented over raw bulk transfers (pure protocol in :core-engine): " +
                    "OpenSession, GetStorageIDs, GetObjectHandles, GetObjectInfo, " +
                    "GetObject (streamed to a workspace file, size-verified), " +
                    "SendObjectInfo+SendObject (streamed push), CloseSession. " +
                    "Transaction ids are verified; failed pulls delete the partial file.",
                BULK_RW,
            ),
            profileDriver(
                "rtl-sdr",
                "RTL-SDR (RTL2832U)",
                "rtl-sdr",
                UsbDriverStatus.BLOCKED_NATIVE,
                emptyList(),
                "none — no handler in this build",
                "Needs the native librtlsdr stack on a libusb-style Android backend " +
                    "(JNI + NDK build, none available in this environment). Detection " +
                    "and bulk-endpoint inventory work today via usb_devices/usb_inspect; " +
                    "tuning and IQ streaming do not exist yet and are not faked.",
            ),
            profileDriver(
                "hackrf",
                "HackRF",
                "hackrf",
                UsbDriverStatus.BLOCKED_NATIVE,
                emptyList(),
                "none — no handler in this build",
                "Needs native libhackrf on a libusb-style Android backend (JNI + NDK). " +
                    "Identification only today.",
            ),
            profileDriver(
                "flipper",
                "Flipper Zero",
                "flipper",
                UsbDriverStatus.IMPLEMENTED,
                FLIPPER_OPS,
                "attached via UsbDriverManager (driver_attach or flipper_* tools open " +
                    "the CDC serial port through the usb-serial library first)",
                "Real Flipper RPC subset over the CDC serial port: delimited-protobuf " +
                    "framing (PB_Main), command-id matching, has_next streaming — " +
                    "system ping/device-info/protobuf-version and storage " +
                    "info/list/stat/read. Framing/session logic is unit-tested " +
                    "against a mock device; live-device behavior still needs " +
                    "hardware verification. Storage write/delete are future work.",
            ),
            profileDriver(
                "uvc",
                "UVC camera",
                "uvc-camera",
                UsbDriverStatus.BLOCKED_NATIVE,
                emptyList(),
                "none — no handler in this build",
                "Needs a UVC stack (e.g. libuvc via JNI) and Android's public API has no " +
                    "isochronous transfers, which most UVC modes require. Identification only.",
            ),
            profileDriver(
                "mass-storage",
                "USB mass storage",
                "mass-storage",
                UsbDriverStatus.IDENTIFICATION_ONLY,
                emptyList(),
                "none — use Android-mounted volumes instead",
                "Block-device access over raw USB would need SCSI + a filesystem parser; " +
                    "Android already mounts such volumes and exposes them through normal " +
                    "storage paths. No raw operations are offered.",
            ),
            profileDriver(
                "wifi-adapter",
                "USB Wi-Fi adapter",
                "wireless-adapter",
                UsbDriverStatus.BLOCKED_PRIVILEGE,
                listOf("wifi_backend_status", "wifi_interfaces"),
                "status-only on stock Android; control needs a Root/Shizuku backend",
                "Chipset/driver awareness is limited to VID/PID/class identification. " +
                    "Monitor mode, packet capture and injection require kernel driver " +
                    "support via a privileged backend that this build does not ship; " +
                    "the wifi_* tools report that honestly instead of pretending.",
            ),
        )

    /** Driver serving a device's matched profile, or null for generic/unknown devices. */
    fun driverFor(info: UsbIdInfo): UsbProtocolDriver? {
        val profile = UsbDriverRegistry.match(info)
        return drivers.firstOrNull { it.descriptor.profileId == profile.id }
    }

    fun byId(id: String): UsbProtocolDriver? = drivers.firstOrNull { it.descriptor.id == id }
}

/**
 * Executable driver lifecycle (Phase 2.1). Pure state machine — the Android
 * shell supplies real attach/detach actions; this class enforces transitions,
 * single-driver-per-session conflicts and error visibility.
 *
 * States: DETACHED --attach()--> ATTACHING --> ATTACHED --detach()-->
 * DETACHING --> DETACHED. Attach failure lands in ERROR (detach() still works
 * from ERROR and resets to DETACHED). detach() is idempotent.
 */
enum class DriverState {
    DETACHED,
    ATTACHING,
    ATTACHED,
    DETACHING,
    ERROR,
}

/** Live attachment resource (e.g. an open serial port). close() releases it. */
interface DriverHandle {
    fun close()
}

class DriverAttachment(
    val driver: UsbProtocolDriver,
    private val onAttach: () -> DriverHandle,
) {
    var state: DriverState = DriverState.DETACHED
        private set

    var lastError: String? = null
        private set

    private var handle: DriverHandle? = null

    @Synchronized
    fun attach(): DriverHandle {
        check(state == DriverState.DETACHED) {
            "driver ${driver.descriptor.id} cannot attach from state $state"
        }
        state = DriverState.ATTACHING
        return try {
            val created = onAttach()
            handle = created
            state = DriverState.ATTACHED
            lastError = null
            created
        } catch (e: Throwable) {
            state = DriverState.ERROR
            lastError = e.message
            throw e
        }
    }

    @Synchronized
    fun detach() {
        if (state == DriverState.DETACHED) return
        state = DriverState.DETACHING
        try {
            handle?.close()
        } catch (e: Throwable) {
            lastError = e.message
        } finally {
            handle = null
            state = DriverState.DETACHED
        }
    }

    @Synchronized
    fun isAttached(): Boolean = state == DriverState.ATTACHED

    /**
     * Phase 2.2: the underlying resource died outside detach() (e.g. the
     * serial port hit an IO error and closed itself). Marks ERROR and drops
     * the handle WITHOUT closing it (the caller already released it), so the
     * guard stops reporting this driver as attached and a later detach()
     * cannot double-close. The reason stays visible via [lastError] until
     * the guard replaces or detaches this attachment.
     */
    @Synchronized
    fun markError(message: String) {
        if (state == DriverState.DETACHED) return
        handle = null
        state = DriverState.ERROR
        lastError = message
    }
}

/**
 * Per-session single-driver guard: at most one driver attached to a USB
 * session at a time. Attaching a second (different) driver is a conflict and
 * is refused with a descriptive error; re-attaching the same driver is a
 * no-op returning the existing attachment.
 */
class SessionDriverGuard {
    private var current: DriverAttachment? = null

    @Synchronized
    fun attach(
        driver: UsbProtocolDriver,
        onAttach: () -> DriverHandle,
    ): DriverAttachment {
        val existing = current
        if (existing != null && existing.isAttached()) {
            if (existing.driver.descriptor.id == driver.descriptor.id) return existing
            throw IllegalArgumentException(
                "driver ${existing.driver.descriptor.id} is already attached to this " +
                    "session; detach it first (driver_detach) before attaching " +
                    driver.descriptor.id,
            )
        }
        val attachment = DriverAttachment(driver, onAttach)
        attachment.attach()
        current = attachment
        return attachment
    }

    @Synchronized
    fun detach(): DriverAttachment? {
        val existing = current ?: return null
        existing.detach()
        current = null
        return existing
    }

    @Synchronized
    fun attached(): DriverAttachment? = current?.takeIf { it.isAttached() }

    /** Current attachment even in ERROR (callers surface its lastError). */
    @Synchronized
    fun current(): DriverAttachment? = current

    /**
     * Phase 2.2: invalidate the live attachment after an out-of-band resource
     * failure (serial IO error, physical disconnect of just the port, ...).
     * The attachment transitions to ERROR (visible, not "attached") and the
     * handle is dropped un-closed; a subsequent attach creates a fresh
     * attachment, and detach() remains a safe no-op for the resource.
     */
    @Synchronized
    fun invalidate(message: String): DriverAttachment? {
        val existing = current ?: return null
        existing.markError(message)
        return existing
    }

    @Synchronized
    fun onSessionClosed() {
        current?.detach()
        current = null
    }
}
