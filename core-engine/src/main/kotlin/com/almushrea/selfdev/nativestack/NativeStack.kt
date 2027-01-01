package com.almushrea.selfdev.nativestack

/**
 * Design model for the native (JNI) USB stacks — RTL-SDR, HackRF, UVC.
 *
 * This is an engineering specification in code, NOT a working implementation:
 * no JNI library ships in this build, and every entry here honestly reports
 * `BLOCKED` with the concrete missing pieces. The value is that the Kotlin ↔
 * native boundary, library choices, versions and transmit policy are pinned
 * down in one testable place instead of being hand-waved in docs prose.
 *
 * Transmit policy: radio transmission is disabled by default and requires an
 * explicit, per-call authorization flag ([TxPolicy.requireAuthorized]) plus
 * knowledge that local radio regulations permit it. RX-only paths never need
 * authorization. Nothing in this file transmits anything.
 */
enum class NativeStackStatus {
    /** Library + JNI built and loadable (none today). */
    AVAILABLE,

    /** Cannot work in this build; [NativeStackSpec.blockers] says why. */
    BLOCKED,
}

enum class NativeCapability {
    DISCOVER,
    DEVICE_INFO,
    SET_FREQUENCY,
    SET_GAIN,
    SET_SAMPLE_RATE,
    RX_STREAM,
    TX_STREAM,
    VIDEO_CAPTURE,
}

data class NativeStackSpec(
    val id: String,
    val displayName: String,
    val status: NativeStackStatus,
    /** Upstream project + pinned version the JNI build would use. */
    val library: String,
    val license: String,
    /** Concrete reasons this stack is unavailable (empty when AVAILABLE). */
    val blockers: List<String>,
    /** Kotlin-side interface the JNI layer would implement (design contract). */
    val kotlinBoundary: String,
    val capabilities: List<NativeCapability>,
    /** RX and TX are always listed separately; TX requires authorization. */
    val receiveCapable: Boolean,
    val transmitCapable: Boolean,
)

object TxPolicy {
    /**
     * Transmit gate: returns an error string when transmission must be
     * refused, null when allowed. Callers must pass [authorized] only after
     * an explicit per-operation user/agent decision; there is no default-on.
     */
    fun refusalReason(
        authorized: Boolean,
        operation: String,
    ): String? =
        when {
            !authorized ->
                "transmit operation '$operation' refused: TX requires " +
                    "explicit authorization (acknowledgeDangerous) and a lawful, " +
                    "licensed purpose; RX-only operations do not need it"
            else -> null
        }
}

object NativeStacks {
    val specs: List<NativeStackSpec> =
        listOf(
            NativeStackSpec(
                id = "rtl-sdr",
                displayName = "RTL-SDR (RTL2832U + tuner)",
                status = NativeStackStatus.BLOCKED,
                library = "librtlsdr (osmocom) — would pin a specific release tag at JNI build time",
                license = "GPL-2.0 (librtlsdr); tuner drivers as upstream",
                blockers =
                    listOf(
                        "no NDK toolchain in the build environment used for this app",
                        "librtlsdr requires a libusb-1.0-style backend; Android's public " +
                            "USB host API is not libusb — integration needs a USB backend " +
                            "shim over UsbDeviceConnection (bulk transfer) compiled via NDK",
                        "no JNI .so is shipped in this build",
                    ),
                kotlinBoundary =
                    "RtlSdrNative: open(vid,pid,serial): Long handle; " +
                        "setCenterFreq(handle, hz); setSampleRate(handle, hz); " +
                        "setTunerGain(handle, tenthDb); readAsync(handle, callback: (ByteArray)->Unit); " +
                        "close(handle). IQ samples are interleaved uint8 I/Q.",
                capabilities =
                    listOf(
                        NativeCapability.DISCOVER,
                        NativeCapability.DEVICE_INFO,
                        NativeCapability.SET_FREQUENCY,
                        NativeCapability.SET_GAIN,
                        NativeCapability.SET_SAMPLE_RATE,
                        NativeCapability.RX_STREAM,
                    ),
                receiveCapable = true,
                transmitCapable = false,
            ),
            NativeStackSpec(
                id = "hackrf",
                displayName = "HackRF One (receive + transmit)",
                status = NativeStackStatus.BLOCKED,
                library = "libhackrf (greatscottgadgets) — would pin a specific release tag at JNI build time",
                license = "GPL-2.0 (libhackrf)",
                blockers =
                    listOf(
                        "no NDK toolchain in the build environment used for this app",
                        "needs the same libusb-style Android backend shim as RTL-SDR",
                        "no JNI .so is shipped in this build",
                    ),
                kotlinBoundary =
                    "HackRfNative: open(): Long; setFreq(hz); " +
                        "setSampleRate(hz); setGain(db); setLnaGain(db); setVgaGain(db); " +
                        "startRx(callback) / startTx(source) gated by TxPolicy; stop(); close().",
                capabilities =
                    listOf(
                        NativeCapability.DISCOVER,
                        NativeCapability.DEVICE_INFO,
                        NativeCapability.SET_FREQUENCY,
                        NativeCapability.SET_GAIN,
                        NativeCapability.SET_SAMPLE_RATE,
                        NativeCapability.RX_STREAM,
                        NativeCapability.TX_STREAM,
                    ),
                receiveCapable = true,
                transmitCapable = true,
            ),
            NativeStackSpec(
                id = "uvc",
                displayName = "UVC camera",
                status = NativeStackStatus.BLOCKED,
                library = "libuvc (pointgreyresearch) via JNI — would pin a specific commit at build time",
                license = "BSD-3-Clause (libuvc)",
                blockers =
                    listOf(
                        "no NDK toolchain in the build environment used for this app",
                        "Android's public USB API exposes no isochronous transfers, which " +
                            "most UVC streaming modes require; the JNI backend would need " +
                            "the same UsbDeviceConnection bulk shim and would only work " +
                            "for bulk-transfer UVC modes",
                        "no JNI .so is shipped in this build",
                    ),
                kotlinBoundary =
                    "UvcNative: open(deviceName); listFormats(): List<Format>; " +
                        "startStream(format, callback: (frame: ByteArray, w,h)->Unit); stop(); close().",
                capabilities =
                    listOf(
                        NativeCapability.DISCOVER,
                        NativeCapability.DEVICE_INFO,
                        NativeCapability.VIDEO_CAPTURE,
                    ),
                receiveCapable = true,
                transmitCapable = false,
            ),
        )

    fun byId(id: String): NativeStackSpec? = specs.firstOrNull { it.id == id }
}
