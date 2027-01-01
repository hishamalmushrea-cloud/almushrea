package com.almushrea.selfdev.env

/**
 * USB device identification: a small, extensible registry mapping descriptor
 * facts (VID/PID/classes/names) to a device *profile* — "what kind of thing is
 * this, and how (if at all) can this app talk to it. Executable support lives in UsbDrivers:
 * a profile says what a device probably is, a driver says what this app
 * can actually do with it.
 *
 * Profiles are identification only: matching a profile never implies a working
 * protocol stack. [UsbProfile.driverStatus] says exactly what support exists.
 * Future protocol handlers (serial, SDR, ...) register against profile ids
 * here without touching the USB core transport — adding a device family means
 * adding one registry entry plus its handler in the Android shell.
 *
 * Pure JVM (no Android types) so matching unit-tests on desktop.
 */
data class UsbIdInfo(
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val manufacturerName: String = "",
    val productName: String = "",
)

data class UsbProfile(
    val id: String,
    val displayName: String,
    /** Honesty label: what support actually exists for this family today. */
    val driverStatus: String,
    val notes: String,
    val match: (UsbIdInfo) -> Boolean,
)

object UsbDriverRegistry {
    // USB class codes (USB-IF): 0x02 CDC, 0x03 HID, 0x06 still-image (MTP),
    // 0x08 mass storage, 0x09 hub, 0x0E video (UVC), 0xE0 wireless, 0xFF vendor-specific.
    // Android gadget functions announce as 0xFF/0x42 with protocol 0x01 = ADB, 0x03 = fastboot.

    val profiles: List<UsbProfile> =
        listOf(
            UsbProfile(
                "rtl-sdr",
                "RTL-SDR (RTL2832U)",
                "identification only — needs librtlsdr/libusb native stack (future)",
                "Realtek RTL2832U + R820T-class tuner dongles. Raw bulk streaming exists " +
                    "at the USB layer, but tuning/demodulation needs the native driver.",
                { it.vendorId == 0x0BDA && it.productId == 0x2832 },
            ),
            UsbProfile(
                "hackrf",
                "HackRF",
                "identification only — needs libhackrf native stack (future)",
                "Great Scott Gadgets HackRF transceiver (VID 1d50, PID 6085).",
                { it.vendorId == 0x1D50 && it.productId == 0x6085 },
            ),
            UsbProfile(
                "flipper",
                "Flipper Zero",
                "identification; transport via CDC serial (serial_* tools) once its CDC port opens — Flipper RPC protocol handler is future work",
                "Flipper Zero exposes a CDC-ACM serial interface (protobuf RPC over " +
                    "serial). Matched by product/manufacturer name — its USB VID/PID are " +
                    "shared STM32 CDC values, so name matching is the reliable signal.",
                {
                    it.productName.contains("flipper", ignoreCase = true) ||
                        it.manufacturerName.contains("flipper", ignoreCase = true)
                },
            ),
            UsbProfile(
                "arduino",
                "Arduino (native USB)",
                "driver serial-arduino (CDC-ACM, IMPLEMENTED) — see driver_status",
                "Arduino SA boards with native USB-CDC (VID 2341). Talks CDC-ACM serial " +
                    "once a serial handler exists; raw bulk endpoints are reachable today.",
                { it.vendorId == 0x2341 },
            ),
            UsbProfile(
                "esp32-native-usb",
                "ESP32 native USB (Espressif)",
                "driver serial-esp32 (CDC-ACM, IMPLEMENTED) — see driver_status",
                "Espressif VID 303A: ESP32-S2/S3/P4 native USB, CDC/JTAG composites.",
                { it.vendorId == 0x303A },
            ),
            UsbProfile(
                "ftdi-serial",
                "FTDI USB-serial adapter",
                "driver serial-ftdi (IMPLEMENTED via usb-serial-for-android) — see driver_status",
                "FTDI FT232/FT2232-class adapters (VID 0403). Vendor-specific bulk " +
                    "protocol; not CDC, so raw access alone cannot speak serial yet.",
                { it.vendorId == 0x0403 },
            ),
            UsbProfile(
                "cp210x-serial",
                "Silicon Labs CP210x USB-serial adapter",
                "driver serial-cp210x (IMPLEMENTED via usb-serial-for-android) — see driver_status",
                "CP2102/CP2104-class adapters (VID 10C4).",
                { it.vendorId == 0x10C4 },
            ),
            UsbProfile(
                "ch34x-serial",
                "WCH CH340/CH9102 USB-serial adapter",
                "driver serial-ch34x (IMPLEMENTED via usb-serial-for-android) — see driver_status",
                "WCH adapters (VID 1A86), common on ESP8266/ESP32 dev boards.",
                { it.vendorId == 0x1A86 },
            ),
            UsbProfile(
                "adb-over-usb",
                "Android ADB (USB transport)",
                "identification only — this app's ADB transport is TCP/Wi-Fi (libadb), USB-ADB not wired",
                "Android gadget ADB function (class FF, subclass 42, protocol 01). The " +
                    "TCP ADB tools do not use this USB endpoint.",
                {
                    (it.deviceClass == 0xFF && it.deviceSubclass == 0x42 && it.deviceProtocol == 0x01) ||
                        it.vendorId == 0x18D1 && it.deviceProtocol == 0x01 && it.deviceSubclass == 0x42
                },
            ),
            UsbProfile(
                "fastboot",
                "Android fastboot bootloader",
                "identification only — fastboot protocol not implemented",
                "Bootloader interface (class FF, subclass 42, protocol 03).",
                { it.deviceClass == 0xFF && it.deviceSubclass == 0x42 && it.deviceProtocol == 0x03 },
            ),
            UsbProfile(
                "cdc-serial",
                "CDC-ACM serial device",
                "driver serial-cdc (IMPLEMENTED) — see driver_status",
                "USB Communications Device Class (class 02): most native-USB serial " +
                    "devices (Arduino/MicroPython/ESP32) present this way.",
                { it.deviceClass == 0x02 },
            ),
            UsbProfile(
                "hid",
                "USB HID device",
                "driver hid (IMPLEMENTED: descriptor parse, interrupt + GET/SET_REPORT) — see driver_status",
                "Human Interface Device (class 03): keyboards, mice, gamepads, sensors.",
                { it.deviceClass == 0x03 },
            ),
            UsbProfile(
                "mtp",
                "Still-image / MTP device",
                "driver mtp (IMPLEMENTED subset: open/list/pull) — see driver_status",
                "Still Image class (06), used by MTP cameras/phones-as-cameras.",
                { it.deviceClass == 0x06 },
            ),
            UsbProfile(
                "mass-storage",
                "USB mass storage",
                "identification only — USB API cannot safely expose block devices; use mounted volumes instead",
                "Class 08 (SCSI transparent command set).",
                { it.deviceClass == 0x08 },
            ),
            UsbProfile(
                "usb-hub",
                "USB hub",
                "identification (hubs are managed by the Android USB stack itself)",
                "Class 09 hub.",
                { it.deviceClass == 0x09 },
            ),
            UsbProfile(
                "uvc-camera",
                "UVC camera",
                "identification only — isochronous video is not supported by Android's public USB API",
                "Video class (0E) USB Video Class cameras.",
                { it.deviceClass == 0x0E },
            ),
            UsbProfile(
                "wireless-adapter",
                "Wireless adapter (Wi-Fi/Bluetooth/radio)",
                "identification only — drivers and monitor modes need kernel support/root, out of scope",
                "Wireless class (E0) devices such as USB Wi-Fi/Bluetooth adapters.",
                { it.deviceClass == 0xE0 },
            ),
            UsbProfile(
                "vendor-specific",
                "Vendor-specific device",
                "raw USB access available (open/claim/transfers); meaning of the protocol is device-specific",
                "Class FF: proprietary protocol. Usable through raw transfers once a " +
                    "per-device protocol handler exists.",
                { it.deviceClass == 0xFF },
            ),
        )

    val generic =
        UsbProfile(
            "generic",
            "Generic USB device",
            "raw USB access available (open/claim/transfers)",
            "No VID/PID or class profile matched; treat as an unknown device and work " +
                "from its descriptors (usb_inspect).",
            { false }, // fallback returned directly by match(); never pattern-matched
        )

    /** First matching profile wins (specific VID/PID entries are listed first). */
    fun match(info: UsbIdInfo): UsbProfile = profiles.firstOrNull { it.match(info) } ?: generic
}
