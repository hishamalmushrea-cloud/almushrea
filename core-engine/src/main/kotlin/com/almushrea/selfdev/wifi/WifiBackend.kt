package com.almushrea.selfdev.wifi

/**
 * Wi-Fi adapter backend model: the extensible seam for external USB Wi-Fi
 * adapters, with honest capability reporting per backend level.
 *
 * Reality on stock Android: a USB Wi-Fi adapter enumerates as a USB device
 * (see the `wireless-adapter` profile), but using it — interface control,
 * monitor mode, packet capture, injection — needs a kernel driver plus
 * privileges normal apps do not have. Monitor mode additionally needs a
 * patched driver/firmware path (e.g. Nexmon-class stacks). This model makes
 * those constraints explicit data instead of letting tools pretend:
 * every operation carries its real availability per backend level.
 *
 * Future backends (Shizuku service, Root helper) implement the same status
 * shape with real operations; the Android shell's stock implementation
 * reports the truthful blocked state today. Pure JVM, unit-tested.
 */
enum class WifiBackendKind {
    STOCK,
    SHIZUKU,
    ROOT,
}

data class WifiBackendStatus(
    val kind: WifiBackendKind,
    /** True only when this backend can actually perform operations. */
    val operational: Boolean,
    val summary: String,
    /** operation name -> human-readable availability on THIS backend. */
    val operations: Map<String, String>,
    /** What would be needed to unlock real operations. */
    val missing: List<String>,
)

object WifiBackends {
    fun stockStatus(): WifiBackendStatus =
        WifiBackendStatus(
            kind = WifiBackendKind.STOCK,
            operational = false,
            summary =
                "Stock Android: external USB Wi-Fi adapters are visible as USB " +
                    "devices only. Interface control, monitor mode, packet capture and " +
                    "injection need a privileged backend (Root or Shizuku) with a kernel " +
                    "driver for the specific chipset — neither is present in this build.",
            operations =
                mapOf(
                    "list adapters (USB enumeration)" to
                        "available via usb_devices (profile: wireless-adapter)",
                    "identify chipset" to
                        "best-effort from VID/PID only; no driver binding info on stock Android",
                    "bring interface up/down" to
                        "unavailable — needs Root/Shizuku backend",
                    "monitor mode" to
                        "unavailable — needs patched driver + privileged backend",
                    "packet capture" to
                        "unavailable — needs monitor mode + privileged backend",
                    "pcap export" to
                        "unavailable until capture exists (no fake captures are produced)",
                    "packet injection" to
                        "unavailable — needs monitor-capable driver + privileged backend",
                ),
            missing =
                listOf(
                    "a Root or Shizuku backend service shipping kernel-driver control " +
                        "for the adapter's chipset",
                    "per-chipset driver support (monitor mode is driver/firmware-specific)",
                ),
        )
}
