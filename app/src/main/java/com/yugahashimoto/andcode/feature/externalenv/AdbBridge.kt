package com.yugahashimoto.andcode.feature.externalenv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * RSA keypair + self-signed certificate for ADB authentication, generated once and
 * persisted in app-private storage so the target device's "Allow USB debugging?"
 * authorization survives across service restarts. The certificate is generated
 * with BouncyCastle (already on the classpath via sshj/libadb) — sun.security.x509
 * is absent from android.jar, so the README's sun-based example cannot compile here.
 */
private object EnvAdbKeys {
    fun loadOrCreate(dir: File): Pair<PrivateKey, Certificate> {
        val keyFile = File(dir, "adb_private_key.der")
        val certFile = File(dir, "adb_cert.der")
        if (keyFile.isFile && certFile.isFile) {
            try {
                val key =
                    KeyFactory.getInstance("RSA")
                        .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cert =
                    CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                return key to cert
            } catch (e: Exception) {
                // Corrupt/part-written key material: regenerate below rather than brick ADB.
            }
        }
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom.getInstance("SHA1PRNG"))
        val keyPair = generator.generateKeyPair()
        val publicKey = keyPair.public
        val privateKey = keyPair.private
        if (Security.getProvider("BC") == null) {
            Security.addProvider(BouncyCastleProvider())
        }
        val subject = X500Name("CN=AndCode External Bridge")
        val notBefore = Date()
        // Ten years: ADB certs are long-lived device authorizations.
        val notAfter = Date(System.currentTimeMillis() + 10L * 365 * 24 * 60 * 60 * 1000)
        val serial = BigInteger.valueOf(1L + (Random().nextInt() and 0x7FFFFFFF))
        val keyIdentifier = MessageDigest.getInstance("SHA-1").digest(publicKey.encoded)
        val ski = SubjectKeyIdentifier(keyIdentifier)
        val builder =
            JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                publicKey,
            )
        builder.addExtension(Extension.subjectKeyIdentifier, false, ski)
        builder.addExtension(Extension.keyUsage, false, KeyUsage(KeyUsage.digitalSignature))
        builder.addExtension(Extension.basicConstraints, false, BasicConstraints(true))
        val signer = JcaContentSignerBuilder("SHA512withRSA").setProvider("BC").build(privateKey)
        val cert =
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(builder.build(signer).encoded))
        dir.mkdirs()
        keyFile.writeBytes(privateKey.encoded)
        certFile.writeBytes(cert.encoded)
        return privateKey to cert
    }
}

/** One libadb connection manager per endpoint, all sharing the persisted keypair. */
private class EnvAdbManager(
    private val privateKey: PrivateKey,
    private val certificate: Certificate,
) : AbsAdbConnectionManager() {
    init {
        setApi(Build.VERSION.SDK_INT)
    }

    override fun getPrivateKey(): PrivateKey = privateKey

    override fun getCertificate(): Certificate = certificate

    override fun getDeviceName(): String = "AndCode External Bridge"
}

/**
 * ADB client operations for the external-environment bridge, over TCP/WiFi only
 * (Wireless Debugging or adbd on port 5555). Transport is the in-process
 * libadb-android protocol implementation — no `adb` binary, no root. The sync
 * file-transfer protocol (SEND/DATA/DONE, RECV) is implemented here over the
 * library's stream API.
 *
 * The router's capability switches gate every operation; within the enabled ADB
 * capability the agent acts autonomously (this class is only reached then).
 * Pairing/connecting still requires the target user's presence (pairing code or
 * the "Allow USB debugging?" prompt on the target device).
 */
class AdbBridge(context: Context) {
    private val appContext = context.applicationContext
    private val keyDir = File(appContext.filesDir, "external-env").apply { mkdirs() }
    private val keyCert: Pair<PrivateKey, Certificate> by lazy { EnvAdbKeys.loadOrCreate(keyDir) }
    private val connections = ConcurrentHashMap<String, EnvAdbManager>()
    private val deviceInfo = ConcurrentHashMap<String, Pair<String, String>>()

    fun devices(): JsonValue {
        val connected =
            connections.keys.sorted().map { endpoint ->
                val (model, serial) = deviceInfo[endpoint] ?: ("" to "")
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "endpoint" to JsonString(endpoint),
                        "model" to JsonString(model),
                        "serial" to JsonString(serial),
                        "connected" to JsonBool(true),
                    ),
                )
            }
        val discovered =
            discoverWirelessDebugging().map { (name, host, port) ->
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "name" to JsonString(name),
                        "host" to JsonString(host),
                        "port" to JsonNumber(port.toString()),
                        "endpoint" to JsonString("$host:$port"),
                        "connected" to JsonBool(connections.containsKey("$host:$port")),
                    ),
                )
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "connected" to JsonArray(connected),
                "discovered" to JsonArray(discovered),
            ),
        )
    }

    fun connect(
        host: String,
        port: Int,
    ): JsonValue {
        val endpoint = "$host:$port"
        val manager = connections.getOrPut(endpoint) { newManager() }
        try {
            manager.connect(host, port)
        } catch (e: Exception) {
            connections.remove(endpoint)
            throw IllegalArgumentException(
                "connect to $endpoint failed: ${e.message}. Enable Wireless debugging " +
                    "on the target, pair with adb_pair if asked, accept the debugging " +
                    "prompt on the target, then retry.",
            )
        }
        val model =
            runCatching { exec(manager, "getprop ro.product.model").trim() }
                .getOrDefault("")
        val serial =
            runCatching { exec(manager, "getprop ro.serialno").trim() }
                .getOrDefault("")
        deviceInfo[endpoint] = model to serial
        return deviceJson(endpoint, model, serial)
    }

    fun pair(
        host: String,
        port: Int,
        code: String,
    ): JsonValue {
        val manager = newManager()
        try {
            manager.pair(host, port, code)
        } catch (e: Exception) {
            throw IllegalArgumentException("pairing with $host:$port failed: ${e.message}")
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "paired" to JsonBool(true),
                "host" to JsonString(host),
                "port" to JsonNumber(port.toString()),
            ),
        )
    }

    fun disconnect(endpoint: String): JsonValue {
        val manager = connections.remove(endpoint)
        deviceInfo.remove(endpoint)
        try {
            manager?.disconnect()
        } catch (e: Exception) {
            // Already gone; disconnect is best-effort.
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "disconnected" to JsonBool(true),
                "endpoint" to JsonString(endpoint),
            ),
        )
    }

    fun shell(
        endpoint: String,
        command: String,
    ): JsonValue = JsonString(exec(managerFor(endpoint), command))

    fun push(
        endpoint: String,
        localFile: File,
        remotePath: String,
    ): JsonValue {
        syncSend(managerFor(endpoint), localFile, remotePath)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "pushed" to JsonBool(true),
                "remotePath" to JsonString(remotePath),
                "bytes" to JsonNumber(localFile.length().toString()),
            ),
        )
    }

    fun pull(
        endpoint: String,
        remotePath: String,
        localFile: File,
    ): JsonValue {
        val bytes = syncReceive(managerFor(endpoint), remotePath)
        localFile.parentFile?.mkdirs()
        localFile.writeBytes(bytes)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "pulled" to JsonBool(true),
                "localPath" to JsonString(localFile.name),
                "bytes" to JsonNumber(bytes.size.toString()),
            ),
        )
    }

    fun install(
        endpoint: String,
        localFile: File,
    ): JsonValue {
        val manager = managerFor(endpoint)
        val remote = "/data/local/tmp/andcode-env-${localFile.name}"
        syncSend(manager, localFile, remote)
        val output =
            try {
                exec(manager, "pm install -r $remote")
            } finally {
                runCatching { exec(manager, "rm -f $remote") }
            }
        val trimmed = output.trim()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "endpoint" to JsonString(endpoint),
                "installed" to JsonBool(trimmed.contains("Success", ignoreCase = true)),
                "output" to JsonString(trimmed.take(2000)),
            ),
        )
    }

    fun input(
        endpoint: String,
        command: String,
    ): JsonValue {
        val output = exec(managerFor(endpoint), command).trim()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sent" to JsonBool(true),
                "output" to JsonString(output.take(500)),
            ),
        )
    }

    private fun newManager(): EnvAdbManager {
        val (key, cert) = keyCert
        return EnvAdbManager(key, cert)
    }

    private fun managerFor(endpoint: String): EnvAdbManager =
        connections[endpoint]
            ?: throw IllegalArgumentException("not connected to $endpoint; call adb_connect first")

    private fun deviceJson(
        endpoint: String,
        model: String,
        serial: String,
    ): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "endpoint" to JsonString(endpoint),
                "model" to JsonString(model),
                "serial" to JsonString(serial),
                "connected" to JsonBool(true),
            ),
        )

    /** One-shot command via the exec: service; reads to EOF with a hard timeout. */
    private fun exec(
        manager: EnvAdbManager,
        command: String,
    ): String {
        val stream: AdbStream = manager.openStream("exec:$command")
        try {
            return readStreamText(stream.openInputStream(), EXEC_TIMEOUT_SECONDS)
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun readStreamText(
        input: InputStream,
        timeoutSeconds: Long,
    ): String {
        val buffer = ByteArrayOutputStream()
        val reader =
            Thread {
                try {
                    val chunk = ByteArray(8192)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        buffer.write(chunk, 0, n)
                    }
                } catch (e: Exception) {
                    // Stream closed by timeout path below.
                }
            }
        reader.isDaemon = true
        reader.start()
        reader.join(TimeUnit.SECONDS.toMillis(timeoutSeconds))
        if (reader.isAlive) {
            runCatching { input.close() }
            reader.join(1_000)
        }
        return buffer.toString(Charsets.UTF_8.name())
    }

    // --- ADB sync protocol (SEND/DATA/DONE, RECV) over the sync: service ---

    private fun syncSend(
        manager: EnvAdbManager,
        localFile: File,
        remotePath: String,
    ) {
        val stream: AdbStream = manager.openStream("sync:")
        try {
            val out = stream.openOutputStream()
            val header = "$remotePath,33188" // 33188 = 0o100644
            out.write("SEND".toByteArray(Charsets.US_ASCII))
            writeLengthLE(out, header.toByteArray(Charsets.UTF_8).size)
            out.write(header.toByteArray(Charsets.UTF_8))
            localFile.inputStream().use { input -> copyToSyncStream(input, out) }
            out.write("DONE".toByteArray(Charsets.US_ASCII))
            writeLengthLE(out, (System.currentTimeMillis() / 1000).toInt())
            out.flush()
            val input = stream.openInputStream()
            val response = readFully(input, 4).toString(Charsets.US_ASCII)
            require(response != "FAIL") {
                val len = readLengthLE(input)
                "device rejected push: ${readFully(input, len).toString(Charsets.UTF_8)}"
            }
            require(response == "OKAY") { "unexpected sync response: $response" }
        } finally {
            runCatching { stream.close() }
        }
    }

    /** Streams [input] to the sync output as DATA chunks until end of stream. */
    private fun copyToSyncStream(
        input: InputStream,
        out: OutputStream,
    ) {
        val chunk = ByteArray(SYNC_CHUNK_BYTES)
        var n = input.read(chunk)
        while (n >= 0) {
            if (n > 0) {
                out.write("DATA".toByteArray(Charsets.US_ASCII))
                writeLengthLE(out, n)
                out.write(chunk, 0, n)
                out.flush()
            }
            n = input.read(chunk)
        }
    }

    private fun syncReceive(
        manager: EnvAdbManager,
        remotePath: String,
    ): ByteArray {
        val stream: AdbStream = manager.openStream("sync:")
        try {
            val out = stream.openOutputStream()
            val input = stream.openInputStream()
            out.write("RECV".toByteArray(Charsets.US_ASCII))
            writeLengthLE(out, remotePath.toByteArray(Charsets.UTF_8).size)
            out.write(remotePath.toByteArray(Charsets.UTF_8))
            out.flush()
            val collected = ByteArrayOutputStream()
            while (true) {
                val id = readFully(input, 4).toString(Charsets.US_ASCII)
                when (id) {
                    "DATA" -> {
                        val len = readLengthLE(input)
                        collected.write(readFully(input, len))
                    }
                    "DONE" -> return collected.toByteArray()
                    "FAIL" -> {
                        val len = readLengthLE(input)
                        throw IllegalArgumentException(
                            "device refused pull: ${readFully(input, len).toString(Charsets.UTF_8)}",
                        )
                    }
                    else -> throw IllegalArgumentException("unexpected sync id: $id")
                }
            }
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun writeLengthLE(
        out: OutputStream,
        value: Int,
    ) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun readLengthLE(input: InputStream): Int {
        val b = readFully(input, 4)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)
    }

    private fun readFully(
        input: InputStream,
        length: Int,
    ): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(result, offset, length - offset)
            require(n >= 0) { "adb stream ended early" }
            offset += n
        }
        return result
    }

    /** mDNS discovery of `_adb-tls-connect._tcp` (Wireless Debugging) services. */
    private fun discoverWirelessDebugging(): List<Triple<String, String, Int>> {
        val nsd = appContext.getSystemService(NsdManager::class.java) ?: return emptyList()
        val wifi = appContext.getSystemService(WifiManager::class.java)
        val lock =
            wifi?.createMulticastLock("andcode-env-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        try {
            val found = CopyOnWriteArrayList<NsdServiceInfo>()
            val listener =
                object : NsdManager.DiscoveryListener {
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        found.add(serviceInfo)
                    }

                    override fun onStartDiscoveryFailed(
                        serviceType: String,
                        errorCode: Int,
                    ) = Unit

                    override fun onStopDiscoveryFailed(
                        serviceType: String,
                        errorCode: Int,
                    ) = Unit

                    override fun onDiscoveryStarted(serviceType: String) = Unit

                    override fun onDiscoveryStopped(serviceType: String) = Unit

                    override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
                }
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            Thread.sleep(DISCOVERY_WINDOW_MS)
            runCatching { nsd.stopServiceDiscovery(listener) }

            val resolved = CopyOnWriteArrayList<Triple<String, String, Int>>()
            val latch = CountDownLatch(found.size)
            val handler = Handler(Looper.getMainLooper())
            @Suppress("DEPRECATION")
            for (info in found) {
                @Suppress("DEPRECATION")
                nsd.resolveService(
                    info,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(
                            serviceInfo: NsdServiceInfo,
                            errorCode: Int,
                        ) {
                            latch.countDown()
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = serviceInfo.host?.hostAddress ?: ""
                            handler.post {
                                if (host.isNotBlank() && serviceInfo.port > 0) {
                                    resolved.add(
                                        Triple(serviceInfo.serviceName ?: "", host, serviceInfo.port),
                                    )
                                }
                                latch.countDown()
                            }
                        }
                    },
                )
            }
            latch.await(3, TimeUnit.SECONDS)
            return resolved
        } finally {
            runCatching { lock?.release() }
        }
    }

    private companion object {
        const val EXEC_TIMEOUT_SECONDS = 30L
        const val SYNC_CHUNK_BYTES = 32 * 1024
        const val DISCOVERY_WINDOW_MS = 4_000L
        const val SERVICE_TYPE = "_adb-tls-connect._tcp"
    }
}
