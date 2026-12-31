package com.yugahashimoto.andcode.feature.selfdev

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import com.almushrea.selfdev.agent.WorkspaceHostPrimitives
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.runtime.HostPrimitives
import com.almushrea.selfdev.workspace.DevWorkspace

/**
 * Android implementation of the dynamic-feature host primitives. Confined-workspace
 * file operations delegate to the shared [WorkspaceHostPrimitives]; the
 * unrestricted-tier operations route to the guest workspace (the directory bind-
 * mounted at /workspace, where OpenCode and friends actually work) and to device
 * APIs the PRoot guest cannot reach: battery/build/storage info, USB enumeration
 * via UsbManager, and launching installed apps via PackageManager intents.
 *
 * Boundaries that remain even with full permissions on: USB *control* (opening a
 * device and speaking its protocol) is not offered — enumeration and metadata only,
 * since arbitrary device classes need per-device permission grants and drivers this
 * app does not have. Everything here is still mediated by the manifest-declared
 * permission of the calling tool; features cannot widen their own access.
 */
class AndroidHostPrimitives(
    private val context: Context,
    engineWorkspace: DevWorkspace,
    guestWorkspace: DevWorkspace
) : HostPrimitives by WorkspaceHostPrimitives(engineWorkspace) {

    private val guestPrimitives = WorkspaceHostPrimitives(guestWorkspace)

    override fun guestFilesList(path: String, filter: String, sort: String): JsonValue =
        guestPrimitives.filesList(path, filter, sort)

    override fun guestFilesRead(path: String): JsonValue = guestPrimitives.filesRead(path)

    override fun guestFilesWrite(path: String, content: String): JsonValue =
        guestPrimitives.filesWrite(path, content)

    override fun guestFilesCopy(from: String, to: String): JsonValue =
        guestPrimitives.filesCopy(from, to)

    override fun guestFilesMove(from: String, to: String): JsonValue =
        guestPrimitives.filesMove(from, to)

    override fun guestFilesDelete(path: String): JsonValue = guestPrimitives.filesDelete(path)

    override fun deviceInfo(): JsonValue {
        val fields = linkedMapOf<String, JsonValue>(
            "manufacturer" to JsonString(Build.MANUFACTURER ?: ""),
            "model" to JsonString(Build.MODEL ?: ""),
            "device" to JsonString(Build.DEVICE ?: ""),
            "brand" to JsonString(Build.BRAND ?: ""),
            "androidVersion" to JsonString(Build.VERSION.RELEASE ?: ""),
            "sdkInt" to JsonNumber(Build.VERSION.SDK_INT.toString())
        )
        runCatching {
            val battery = context.getSystemService(BatteryManager::class.java)
            val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (level in 0..100) fields["batteryPercent"] = JsonNumber(level.toString())
        }
        runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            fields["storageTotalBytes"] = JsonNumber(stat.totalBytes.toString())
            fields["storageFreeBytes"] = JsonNumber(stat.availableBytes.toString())
        }
        runCatching {
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
            if (!version.isNullOrBlank()) fields["appVersion"] = JsonString(version)
        }
        return JsonObject(fields)
    }

    override fun usbList(): JsonValue {
        val manager = context.getSystemService(UsbManager::class.java)
            ?: return JsonString("error: USB service unavailable")
        val devices = manager.deviceList.values.map { device ->
            JsonObject(
                linkedMapOf<String, JsonValue>(
                    "deviceName" to JsonString(device.deviceName ?: ""),
                    "vendorId" to JsonNumber(device.vendorId.toString()),
                    "productId" to JsonNumber(device.productId.toString()),
                    "deviceClass" to JsonNumber(device.deviceClass.toString()),
                    "deviceSubclass" to JsonNumber(device.deviceSubclass.toString()),
                    "deviceProtocol" to JsonNumber(device.deviceProtocol.toString()),
                    "manufacturerName" to JsonString(device.manufacturerName ?: ""),
                    "productName" to JsonString(device.productName ?: ""),
                    "hasPermission" to JsonBool(manager.hasPermission(device))
                )
            )
        }
        return JsonArray(devices)
    }

    override fun openApp(packageName: String): JsonValue {
        val pkg = packageName.trim()
        if (pkg.isBlank()) return JsonString("error: package is required")
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return JsonString("error: no launchable app for package $pkg")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            JsonObject(
                linkedMapOf<String, JsonValue>(
                    "launched" to JsonBool(true),
                    "package" to JsonString(pkg)
                )
            )
        } catch (e: Exception) {
            JsonString("error: ${e.message}")
        }
    }
}
