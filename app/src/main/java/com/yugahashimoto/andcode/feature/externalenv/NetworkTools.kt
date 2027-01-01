package com.yugahashimoto.andcode.feature.externalenv

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * LAN-facing tools implemented with plain sockets (no root, no extra
 * permissions beyond INTERNET): host discovery (ARP table + TCP probes),
 * port scanning, reachability checks, Wake-on-LAN, and bonded-Bluetooth
 * listing. Executed on HTTP handler threads, so blocking IO is fine here.
 */
class NetworkTools(private val context: Context) {
    fun scan(): JsonValue {
        val local =
            localIpv4()
                ?: throw IllegalArgumentException("no IPv4 network interface found")
        val base = local.substringBeforeLast('.')
        val arp = arpTable()
        val probePorts = listOf(5555, 22, 80, 443, 8080, 8443, 53)
        val pool = Executors.newFixedThreadPool(48)
        try {
            val futures =
                (1..254).map { last ->
                    val ip = "$base.$last"
                    pool.submit<List<Int>> {
                        probePorts.filter { port -> isOpen(ip, port, 300) }
                    }
                }
            val hosts =
                futures.withIndex().mapNotNull { (index, future) ->
                    val ip = "$base.${index + 1}"
                    val open = runCatching { future.get(15, TimeUnit.SECONDS) }.getOrDefault(emptyList())
                    scanHostRow(ip, open, arp[ip])
                }
            return JsonObject(
                linkedMapOf<String, JsonValue>(
                    "localIp" to JsonString(local),
                    "hosts" to JsonArray(hosts),
                ),
            )
        } finally {
            pool.shutdownNow()
        }
    }

    /** Builds one scan result row, or null when the host showed nothing. */
    private fun scanHostRow(
        ip: String,
        openPorts: List<Int>,
        mac: String?,
    ): JsonObject? {
        if (openPorts.isEmpty() && mac == null) return null
        val fields =
            linkedMapOf<String, JsonValue>(
                "ip" to JsonString(ip),
                "openPorts" to JsonArray(openPorts.map { JsonNumber(it.toString()) }),
            )
        if (mac != null) fields["mac"] = JsonString(mac)
        return JsonObject(fields)
    }

    fun portScan(
        host: String,
        portsArg: String,
    ): JsonValue {
        val ports = parsePorts(portsArg)
        val pool = Executors.newFixedThreadPool(32)
        try {
            val futures = ports.map { port -> pool.submit<Pair<Int, Boolean>> { port to isOpen(host, port, 600) } }
            val open =
                futures.mapNotNull { runCatching { it.get(20, TimeUnit.SECONDS) }.getOrNull() }
                    .filter { it.second }.map { it.first }.sorted()
            return JsonObject(
                linkedMapOf<String, JsonValue>(
                    "host" to JsonString(host),
                    "openPorts" to JsonArray(open.map { JsonNumber(it.toString()) }),
                    "scannedPorts" to JsonNumber(ports.size.toString()),
                ),
            )
        } finally {
            pool.shutdownNow()
        }
    }

    fun ping(host: String): JsonValue {
        val address =
            try {
                InetAddress.getByName(host)
            } catch (e: Exception) {
                throw IllegalArgumentException("unknown host: $host")
            }
        val started = System.currentTimeMillis()
        val reachable = runCatching { address.isReachable(2000) }.getOrDefault(false)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "host" to JsonString(address.hostAddress ?: host),
                "reachable" to JsonBool(reachable),
                "latencyMs" to JsonNumber((System.currentTimeMillis() - started).toString()),
            ),
        )
    }

    fun wakeOnLan(mac: String): JsonValue {
        val macBytes = parseMac(mac)
        val packet = ByteArray(102)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (i in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6)
        }
        val targets = mutableListOf<String>()
        DatagramSocket().use { socket ->
            socket.broadcast = true

            fun sendTo(ip: String) {
                val datagram = DatagramPacket(packet, packet.size, InetAddress.getByName(ip), 9)
                socket.send(datagram)
                targets.add("$ip:9")
            }
            sendTo("255.255.255.255")
            localIpv4()?.let { ip ->
                val directed = ip.substringBeforeLast('.') + ".255"
                if (directed != "255.255.255.255") sendTo(directed)
            }
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sent" to JsonBool(true),
                "mac" to JsonString(mac),
                "targets" to JsonArray(targets.map { JsonString(it) }),
            ),
        )
    }

    fun bluetoothDevices(): JsonValue {
        val required =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Manifest.permission.BLUETOOTH_CONNECT
            } else {
                Manifest.permission.BLUETOOTH
            }
        if (context.checkSelfPermission(required) != PackageManager.PERMISSION_GRANTED) {
            return JsonString(
                "error: Bluetooth permission not granted. In Android Settings → Apps → " +
                    "AndCode → Permissions, allow 'Devices nearby', then retry.",
            )
        }
        @Suppress("DEPRECATION")
        val adapter =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } else {
                android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            } ?: return JsonString("error: no Bluetooth adapter on this device")
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        return JsonArray(
            bonded.map { device ->
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "name" to JsonString(runCatching { device.name }.getOrNull() ?: ""),
                        "address" to JsonString(device.address ?: ""),
                        "type" to JsonNumber(device.type.toString()),
                        "bondState" to JsonNumber(device.bondState.toString()),
                    ),
                )
            },
        )
    }

    private fun parsePorts(spec: String): List<Int> {
        val trimmed = spec.trim()
        if (trimmed.isBlank()) return COMMON_PORTS
        if ('-' in trimmed) {
            val parts = trimmed.split('-', limit = 2)
            val from = parts[0].trim().toIntOrNull()
            val to = parts.getOrNull(1)?.trim()?.toIntOrNull()
            val (lo, hi) = validPortRange(from, to, spec)
            require(hi - lo + 1 <= MAX_PORTS) {
                "port range too large (max $MAX_PORTS ports per scan)"
            }
            return (lo..hi).toList()
        }
        val ports =
            trimmed.split(',').mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..65535 }.distinct()
        require(ports.isNotEmpty()) { "no valid ports in: $spec" }
        require(ports.size <= MAX_PORTS) { "too many ports (max $MAX_PORTS per scan)" }
        return ports
    }

    /** Validates both range ends; returns the checked (from, to) pair. */
    private fun validPortRange(
        from: Int?,
        to: Int?,
        spec: String,
    ): Pair<Int, Int> {
        val lo =
            from?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("invalid port range: $spec")
        val hi =
            to?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("invalid port range: $spec")
        require(hi >= lo) { "invalid port range: $spec" }
        return lo to hi
    }

    private fun parseMac(mac: String): ByteArray {
        val parts = mac.split(':', '-').filter { it.isNotBlank() }
        require(parts.size == 6) { "invalid MAC address: $mac" }
        val bytes = ByteArray(6)
        for (index in parts.indices) {
            val value =
                requireNotNull(
                    parts[index].toIntOrNull(16)?.takeIf { it in 0..255 },
                ) { "invalid MAC address: $mac" }
            bytes[index] = value.toByte()
        }
        return bytes
    }

    private fun isOpen(
        host: String,
        port: Int,
        timeoutMs: Int,
    ): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)

    /** First up, non-loopback IPv4 address (e.g. the Wi-Fi/ethernet address). */
    private fun localIpv4(): String? {
        val interfaces =
            runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
                .getOrDefault(emptyList())
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (address in iface.inetAddresses.toList()) {
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    return address.hostAddress
                }
            }
        }
        return null
    }

    /** Neighbour table from /proc/net/arp (IP → MAC), readable without permissions. */
    private fun arpTable(): Map<String, String> {
        val result = mutableMapOf<String, String>()
        runCatching {
            File("/proc/net/arp").readLines().drop(1).forEach { line ->
                val fields = line.trim().split(Regex("\\s+"))
                if (fields.size >= 4 && fields[3] != "00:00:00:00:00:00") {
                    result[fields[0]] = fields[3]
                }
            }
        }
        return result
    }

    private companion object {
        const val MAX_PORTS = 256
        val COMMON_PORTS = listOf(21, 22, 23, 53, 80, 443, 5555, 8000, 8080, 8443, 9000, 27017)
    }
}
