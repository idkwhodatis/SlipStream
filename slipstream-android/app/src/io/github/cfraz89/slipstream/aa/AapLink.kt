// Adapted from OpenCfMoto and headunit-revived (AGPL-3.0): connection/SocketAccessoryConnection.kt,
// aap/AapSslContext.kt, ssl/SingleKeyKeyManager.kt, aap/AapReadSingleMessage.kt.
package io.github.cfraz89.slipstream.aa

import android.content.Context
import android.util.Base64
import io.github.cfraz89.slipstream.R
import java.io.DataInputStream
import java.io.IOException
import java.io.PushbackInputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.X509TrustManager

internal fun validAapCiphertextLength(length: Int): Boolean = length in 1..0xffff

internal fun completeAapWrap(result: SSLEngineResult, plaintextSize: Int): Boolean =
    result.status == Status.OK && result.bytesConsumed() == plaintextSize &&
        validAapCiphertextLength(result.bytesProduced())

/** AAP over TCP, with TLS carried in ENCAPSULATED_SSL messages; the head unit is the TLS client. */
class AapLink(private val socket: Socket, context: Context) {
    private companion object {
        const val READ_TIMEOUT_MS = 15_000
        private const val WRITE_TIMEOUT_MS = 5_000L
        /** Between asks of handshake's waiting. */
        const val VERSION_TIMEOUT_MS = 3_000
        const val HANDSHAKE_TIMEOUT_MS = 15_000L
        const val TYPE_ENCAPSULATED_SSL = 3
        const val TYPE_VERSION_RESPONSE = 2
        /** Fragment flags. */
        const val FLAG_ENCRYPTED = 0x08
    }

    /** Lets the version reply's first byte be read on its own, so a timeout can't split a message. */
    private val pushback = PushbackInputStream(socket.getInputStream())
    private val input = DataInputStream(pushback)
    private val output = socket.getOutputStream()
    private val writeDeadline = AapWriteDeadline(WRITE_TIMEOUT_MS) {
        close()
        AaLog.w("Android Auto write timed out; closing this socket")
    }
    private val engine: SSLEngine = sslContext(context).createSSLEngine("android-auto", 5277).apply {
        useClientMode = true
    }
    private val netBuffer = ByteBuffer.allocateDirect(engine.session.packetBufferSize)
    private val appBuffer = ByteBuffer.allocateDirect(maxOf(AapMessage.BUFFER_LENGTH, engine.session.applicationBufferSize + 50))
    private val header = ByteArray(4)
    private val body = ByteArray(4 * 1024 * 1024)
    private val extended = ByteArray(4)

    init {
        socket.tcpNoDelay = true
        socket.keepAlive = true
    }

    /** Version exchange, TLS, auth complete; waits on the version reply while [waiting]. */
    fun handshake(waiting: () -> Boolean): Boolean {
        if (!send(AapMessage.VERSION_REQUEST, AapMessage.VERSION_REQUEST.size)) return false
        if (!awaitReply(waiting)) return false
        val response = readPlain() ?: return false
        if (response.first != TYPE_VERSION_RESPONSE) {
            AaLog.e("Expected a version response, got type ${response.first}")
            return false
        }
        engine.beginHandshake()
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        var pending = ByteArray(0)
        while (engine.handshakeStatus != HandshakeStatus.FINISHED &&
            engine.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING
        ) {
            if (System.currentTimeMillis() > deadline) {
                AaLog.e("TLS handshake timed out")
                return false
            }
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_WRAP -> {
                    netBuffer.clear()
                    val result = engine.wrap(ByteBuffer.allocate(0), netBuffer)
                    runTasks()
                    val out = ByteArray(result.bytesProduced())
                    netBuffer.flip()
                    netBuffer.get(out)
                    val message = AapMessage.raw(0, 3, TYPE_ENCAPSULATED_SSL, out)
                    if (!send(message, message.size)) return false
                }
                HandshakeStatus.NEED_UNWRAP -> {
                    if (pending.isEmpty()) pending = readPlain()?.second ?: return false
                    appBuffer.clear()
                    val data = ByteBuffer.wrap(pending)
                    val result = engine.unwrap(data, appBuffer)
                    runTasks()
                    when (result.status) {
                        Status.OK -> pending = ByteArray(data.remaining()).also { data.get(it) }
                        Status.BUFFER_UNDERFLOW -> pending += readPlain()?.second ?: return false
                        else -> {
                            AaLog.e("TLS unwrap failed: ${result.status}")
                            return false
                        }
                    }
                }
                HandshakeStatus.NEED_TASK -> runTasks()
                else -> {
                    AaLog.e("TLS handshake stuck at ${engine.handshakeStatus}")
                    return false
                }
            }
        }
        if (!send(AapMessage.AUTH_COMPLETE, AapMessage.AUTH_COMPLETE.size)) return false
        AaLog.i("Handshake done")
        return true
    }

    /** Asks [waiting] after each [VERSION_TIMEOUT_MS] of silence. */
    private fun awaitReply(waiting: () -> Boolean): Boolean {
        while (true) {
            try {
                socket.soTimeout = VERSION_TIMEOUT_MS
                val first = pushback.read()
                if (first < 0) return false
                pushback.unread(first)
                return true
            } catch (e: SocketTimeoutException) {
                if (!waiting()) return false
            } catch (e: IOException) {
                return false
            }
        }
    }

    private fun readPlain(timeoutMs: Int = READ_TIMEOUT_MS): Pair<Int, ByteArray>? {
        val head = ByteArray(6)
        if (!readFully(head, 6, timeoutMs)) return null
        val length = AapMessage.getShort(head, 2) - AapMessage.TYPE_SIZE
        if (length < 0 || length > AapMessage.BUFFER_LENGTH) {
            AaLog.e("Bad plaintext length $length")
            return null
        }
        val payload = ByteArray(length)
        if (!readFully(payload, length)) return null
        return AapMessage.getShort(head, 4) to payload
    }

    private fun runTasks() {
        while (true) (engine.delegatedTask ?: return).run()
    }

    @Synchronized
    private fun send(buf: ByteArray, length: Int): Boolean = try {
        writeDeadline.write {
            output.write(buf, 0, length)
            output.flush()
        }
    } catch (e: IOException) {
        AaLog.e("Send failed", e)
        false
    }

    /** Held through the write: records must arrive in the order they're numbered. */
    @Synchronized
    fun sendEncrypted(message: AapMessage): Boolean {
        val encrypted = synchronized(engine) {
            netBuffer.clear()
            val plain = ByteBuffer.wrap(message.data, AapMessage.HEADER_SIZE, message.size - AapMessage.HEADER_SIZE)
            val plaintextSize = plain.remaining()
            val result = try {
                engine.wrap(plain, netBuffer)
            } catch (e: IOException) {
                AaLog.e("Encrypt failed", e)
                close()
                return false
            }
            if (!completeAapWrap(result, plaintextSize)) {
                AaLog.e("Incomplete encrypted write: ${result.status}, consumed=${result.bytesConsumed()} of $plaintextSize")
                close()
                return false
            }
            val out = ByteArray(AapMessage.HEADER_SIZE + result.bytesProduced())
            netBuffer.flip()
            netBuffer.get(out, AapMessage.HEADER_SIZE, result.bytesProduced())
            out
        }
        encrypted[0] = message.data[0]
        encrypted[1] = message.data[1]
        AapMessage.putShort(encrypted.size - AapMessage.HEADER_SIZE, 2, encrypted)
        return send(encrypted, encrypted.size).also { if (!it) close() }
    }

    /** Asked once per silence between messages, e.g. to ping; false gives the connection up. */
    var onQuiet: () -> Boolean = { false }

    /** Android Auto falls silent while it waits on the phone's user, such as for a permission. */
    private fun awaitHeader(): Boolean {
        var asked = false
        while (true) {
            try {
                socket.soTimeout = READ_TIMEOUT_MS
                val first = input.read()
                if (first < 0) return false
                header[0] = first.toByte()
                // Once any header byte arrived, a timeout in the remaining three bytes makes
                // the TCP stream ambiguous. Never read a new header at the partial offset.
                return try {
                    input.readFully(header, 1, 3)
                    true
                } catch (e: IOException) {
                    AaLog.w("Incomplete Android Auto frame header")
                    false
                }
            } catch (e: SocketTimeoutException) {
                if (asked || !onQuiet()) {
                    AaLog.w("Android Auto went quiet")
                    return false
                }
                asked = true
            } catch (e: IOException) {
                return false
            }
        }
    }

    /** Null when the connection is gone; unreadable messages are skipped. */
    fun read(): AapMessage? {
        while (true) {
            if (!awaitHeader()) return null
            val channel = header[0].toInt() and 0xff
            val flags = header[1].toInt() and 0xff
            val length = AapMessage.getShort(header, 2)
            if (!validAapCiphertextLength(length) || length > body.size) {
                AaLog.e("Invalid Android Auto frame length $length")
                return null
            }
            // The extended total is in the plaintext domain; length below is ciphertext.
            val total = if (flags and AapMessage.FRAME_MASK == AapMessage.FRAME_FIRST) {
                if (!readFully(extended, 4)) return null
                AapMessage.getUnsignedInt(extended, 0)
            } else null
            if (!readFully(body, length)) return null
            if (flags and FLAG_ENCRYPTED == 0) {
                AaLog.w("Unencrypted message on channel $channel, skipped")
                continue
            }
            val plain = synchronized(engine) {
                appBuffer.clear()
                val encrypted = ByteBuffer.wrap(body, 0, length)
                try {
                    while (encrypted.hasRemaining()) {
                        val result = engine.unwrap(encrypted, appBuffer)
                        if (result.status != Status.OK || result.bytesConsumed() == 0) {
                            AaLog.e("Incomplete encrypted frame: ${result.status}, remaining=${encrypted.remaining()}")
                            return null
                        }
                    }
                } catch (e: IOException) {
                    AaLog.e("Decrypt failed", e)
                    return null
                }
                ByteArray(appBuffer.position()).also {
                    appBuffer.flip()
                    appBuffer.get(it)
                }
            }
            return AapMessage.decrypted(channel, flags, plain, total)
        }
    }

    private fun readFully(buf: ByteArray, length: Int, timeoutMs: Int = READ_TIMEOUT_MS): Boolean = try {
        socket.soTimeout = timeoutMs
        input.readFully(buf, 0, length)
        true
    } catch (e: SocketTimeoutException) {
        AaLog.w("Android Auto went quiet")
        false
    } catch (e: IOException) {
        false
    }

    fun close() {
        try {
            socket.close()
        } catch (ignored: IOException) {
        }
    }

    /** Presents the shared open-source head unit certificate; trusts any phone. */
    private fun sslContext(context: Context): SSLContext {
        val cert = context.resources.openRawResource(R.raw.aa_cert).use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        val pem = context.resources.openRawResource(R.raw.aa_privkey).bufferedReader().use { it.readText() }
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\n", "")
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT)))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setKeyEntry("headunit", key, charArrayOf(), arrayOf(cert))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, charArrayOf())
        }
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(trustAll), null) }
    }
}
