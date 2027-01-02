package io.github.cfraz89.slipstream.aa

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AapWriteDeadlineTest {
    @Test
    fun finishedWriteCannotCloseLaterConnection() {
        val aborted = CountDownLatch(1)
        val deadline = AapWriteDeadline(100) { aborted.countDown() }
        assertTrue(deadline.write {})
        assertFalse(aborted.await(250, TimeUnit.MILLISECONDS))
        assertTrue(deadline.write {})
        assertFalse(aborted.await(250, TimeUnit.MILLISECONDS))
    }

    @Test
    fun stalledLoopbackWriteUnblocksOtherOrderedWritesWhenSocketCloses() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket().use { client ->
                client.sendBufferSize = 4096
                client.connect(server.localSocketAddress)
                client.soTimeout = 20 // Read timeout is unrelated to writes.
                server.accept().use { peer ->
                    peer.receiveBufferSize = 4096
                    val aborts = AtomicInteger()
                    val writer = AapWriteDeadline(200) {
                        aborts.incrementAndGet()
                        client.close()
                    }
                    val monitor = Any()
                    fun send(bytes: ByteArray) = synchronized(monitor) {
                        try {
                            writer.write { client.getOutputStream().write(bytes) }
                        } catch (_: IOException) {
                            false
                        }
                    }
                    val pool = Executors.newFixedThreadPool(2)
                    try {
                        val entered = CountDownLatch(1)
                        val stalled = pool.submit<Boolean> {
                            synchronized(monitor) {
                                entered.countDown()
                                send(ByteArray(8 * 1024 * 1024))
                            }
                        }
                        assertTrue(entered.await(1, TimeUnit.SECONDS))
                        val following = pool.submit<Boolean> { send(ByteArray(16)) }
                        assertFalse(stalled.get(3, TimeUnit.SECONDS))
                        assertFalse(following.get(3, TimeUnit.SECONDS))
                        assertEquals(1, aborts.get())
                    } finally {
                        client.close()
                        pool.shutdownNow()
                    }
                }
            }
        }
    }
}
