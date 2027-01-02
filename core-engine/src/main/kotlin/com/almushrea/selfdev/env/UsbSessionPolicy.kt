package com.almushrea.selfdev.env

/*
 * Pure USB session/disconnect and raw-tool conflict policies (Phase 2.2).
 *
 * The Android shell owns broadcasts and transfers; these pure functions own
 * the decisions so they can be unit-tested without a device: which sessions
 * a physical detach invalidates, and when raw tools must refuse to fight an
 * attached driver for the same interfaces/endpoints.
 */

/** Minimal session projection used by the detach policy. */
data class UsbSessionRef(
    val id: String,
    val deviceName: String,
    val closed: Boolean,
)

/**
 * Sessions a USB detach/attach broadcast must invalidate: every still-open
 * session bound to [deviceName]. A null/blank name (unparseable broadcast)
 * invalidates nothing — the shell must not guess-close unrelated sessions.
 * Already-closed sessions are excluded (idempotent).
 */
fun sessionsToInvalidateOnDetach(
    sessions: List<UsbSessionRef>,
    deviceName: String?,
): List<String> {
    val name = deviceName?.takeIf { it.isNotBlank() } ?: return emptyList()
    return sessions
        .filter { !it.closed && it.deviceName == name }
        .map { it.id }
}

/** USB interface class for HID (UsbConstants.USB_CLASS_HID). */
const val USB_CLASS_HID_VALUE = 3

/**
 * Refusal reason for a raw `usb_claim_interface` call, or null to allow.
 *
 * Rules: an already-claimed interface is a harmless no-op (allowed). With no
 * driver attached, claims are allowed. While a driver is attached, new claims
 * are refused — except a HID driver claiming another HID-class interface
 * (multi-interface HID devices attach per interface). Serial/MTP/Flipper
 * drivers claim their own interfaces; a raw claim racing them caused the
 * double-claim/corruption class of bugs found in the Phase 2.2 audit.
 */
fun rawClaimRefusal(
    attachedDriverId: String?,
    alreadyClaimed: Boolean,
    interfaceClass: Int,
): String? {
    if (alreadyClaimed || attachedDriverId == null) return null
    if (attachedDriverId == "hid" && interfaceClass == USB_CLASS_HID_VALUE) return null
    return "usb_claim_interface refused while driver $attachedDriverId is attached " +
        "to this session — detach it first (driver_detach) or use the driver's tools"
}

/**
 * Refusal reason for a raw transfer tool (`usb_control_transfer`,
 * `usb_bulk_read/write`, `usb_session_start`, `usb_interrupt_read`) while a
 * driver owns the session, or null to allow. Raw transfers on driver-owned
 * endpoints corrupt protocol streams (serial rx buffer, MTP containers,
 * Flipper frames); the driver tools re-export the same operations safely.
 * Typed internal transfers used by the protocol handlers are unaffected.
 */
fun rawTransferRefusal(
    attachedDriverId: String?,
    tool: String,
): String? {
    if (attachedDriverId == null) return null
    return "$tool refused while driver $attachedDriverId is attached to this " +
        "session — use the driver's tools, or driver_detach first"
}
