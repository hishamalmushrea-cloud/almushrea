package com.yugahashimoto.andcode.feature.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber

/**
 * Thin wrapper over the library's default [UsbSerialProber] so the rest of
 * the feature talks to one seam (and tests/mocks have a single place to
 * stub if that ever becomes necessary).
 */
class UsbSerialProberCompat {

    private val prober: UsbSerialProber = UsbSerialProber.getDefaultProber()

    fun findAllDrivers(manager: UsbManager): List<UsbSerialDriver> =
        prober.findAllDrivers(manager)

    fun probeDevice(device: UsbDevice): UsbSerialDriver? =
        prober.probeDevice(device)
}
