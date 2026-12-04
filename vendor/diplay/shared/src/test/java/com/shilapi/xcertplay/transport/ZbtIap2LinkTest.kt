// CarLink: new test for ZbtIap2Link (see docs/VENDOR_CHANGES.md).
package com.shilapi.xcertplay.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

class ZbtIap2LinkTest {
    @Before fun freshModuleState() {
        ZbtIap2Link.missedPhoneAtMs = 0L
        ZbtIap2Link.cycledAtMs = 0L
        ZbtIap2Link.bluetoothOffMillis = 50L
    }

    @Test fun headerIsBigEndianMagicVersionIdLength() {
        assertArrayEquals(
            byteArrayOf(0, 0, -1, -1, 0, 0, 1, 1, 0, 0, 1, 5, 0, 0, 3, -64),
            ZbtIap2Link.header(ZbtIap2Link.RFCOMM_DATA, 960),
        )
    }

    @Test fun linkInfo2RoundTripsThroughTheScalarParser() {
        val name = "iPhone".toByteArray()
        val body = ZbtIap2Link.varintField(1, ZbtIap2Link.LINK_INFO2) + ZbtIap2Link.varintField(3, 1) +
            byteArrayOf((8 shl 3 or 2).toByte(), name.size.toByte()) + name
        val fields = ZbtIap2Link.parse(body)!!
        assertEquals(ZbtIap2Link.LINK_INFO2.toLong(), fields.varints[1])
        assertEquals(1L, fields.varints[3])
        assertEquals("iPhone", fields.strings[8])
        // A length running past the end is refused rather than guessed.
        assertNull(ZbtIap2Link.parse(byteArrayOf((8 shl 3 or 2).toByte(), 9, 1)))
    }

    @Test fun moduleAddressGetsColons() {
        assertEquals("E8:48:B8:C8:20:00", ZbtIap2Link.withColons("e848b8c82000"))
        assertEquals("E8:48:B8:C8:20:00", ZbtIap2Link.withColons("E8:48:B8:C8:20:00"))
    }

    @Test fun aSilentPhoneIsAskedAgainAFewTimes() {
        // 2026-11-04: one RequestReconn per attempt; a phone that ignored it waited for a whole retry.
        val reconnects = AtomicInteger()
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val daemon = Thread {
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val header = ByteArray(ZbtIap2Link.HEADER_SIZE)
                    runCatching {
                        while (true) {
                            input.readFully(header)
                            val id = java.nio.ByteBuffer.wrap(header, 8, 4).int
                            input.readFully(ByteArray(java.nio.ByteBuffer.wrap(header, 12, 4).int))
                            if (id == ZbtIap2Link.REQUEST_INIT) {
                                val body = ZbtIap2Link.varintField(1, ZbtIap2Link.INIT_INFO)
                                client.getOutputStream().write(ZbtIap2Link.header(ZbtIap2Link.INIT_INFO, body.size) + body)
                            }
                            if (id == ZbtIap2Link.REQUEST_RECONN) reconnects.incrementAndGet()
                        }
                    }
                }
            }.apply { start() }
            ZbtIap2Link.open("127.0.0.1", server.localPort).use { link ->
                assertFalse(link.awaitPhone(timeoutMillis = 1_000, rewakeMillis = 100))
            }
            daemon.join(2_000)
        }
        assertEquals(1 + ZbtIap2Link.MAX_REWAKES, reconnects.get())
    }

    /** A daemon that answers RequestInit and never reports a phone; records each RequestReconn's is_bt_enable. */
    private fun silentDaemon(server: ServerSocket, btEnables: MutableList<Long>) = Thread {
        while (!server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            client.use {
                val input = DataInputStream(client.getInputStream())
                val header = ByteArray(ZbtIap2Link.HEADER_SIZE)
                runCatching {
                    while (true) {
                        input.readFully(header)
                        val id = java.nio.ByteBuffer.wrap(header, 8, 4).int
                        val body = ByteArray(java.nio.ByteBuffer.wrap(header, 12, 4).int).also { input.readFully(it) }
                        if (id == ZbtIap2Link.REQUEST_INIT) {
                            val reply = ZbtIap2Link.varintField(1, ZbtIap2Link.INIT_INFO)
                            client.getOutputStream().write(ZbtIap2Link.header(ZbtIap2Link.INIT_INFO, reply.size) + reply)
                        }
                        if (id == ZbtIap2Link.REQUEST_RECONN) synchronized(btEnables) { btEnables += ZbtIap2Link.parse(body)!!.varints[2]!! }
                    }
                }
            }
        }
    }.apply { isDaemon = true; start() }

    @Test fun theAttemptAfterAMissSwitchesTheModulesBluetoothOffAndOnOnce() {
        // 2026-12-04: the module never reported the iPhone for 13 attempts; only a stereo restart helped.
        val btEnables = mutableListOf<Long>()
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            silentDaemon(server, btEnables)
            fun attempt(): List<Long> {
                synchronized(btEnables) { btEnables.clear() }
                ZbtIap2Link.open("127.0.0.1", server.localPort).use { assertFalse(it.awaitPhone(300, 1_000)) }
                Thread.sleep(100)
                return synchronized(btEnables) { btEnables.toList() }
            }
            assertEquals(listOf(1L), attempt())          // first miss: no off/on yet
            assertEquals(listOf(1L, 0L, 1L), attempt())  // the retry: off, then on
            assertEquals(listOf(1L), attempt())          // not again within 10 minutes
        }
    }
}
