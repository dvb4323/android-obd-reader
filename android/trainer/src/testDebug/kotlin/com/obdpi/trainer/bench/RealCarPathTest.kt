package com.obdpi.trainer.bench

import com.obdpi.client.VehicleClient
import com.obdpi.core.Gateway
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.elm.ByteLink
import com.obdpi.core.elm.LinkFactory
import com.obdpi.trainer.Exercise
import com.obdpi.trainer.R
import com.obdpi.trainer.acceptsSource
import com.obdpi.trainer.preparationStatus
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recorded brake pedal over the whole path: a Vgate that answers like the Vios did, then the shipped driver,
 * vehicle profile, interlock, WebSocket and SDK, up to the Trainer rules.
 */
class RealCarPathTest {
    /** [brake] is asked on every read of the brake module. */
    private class ViosVgate(private val brake: () -> Boolean) : ByteLink {
        private val out = StringBuilder()
        private val line = StringBuilder()
        private var header = "7DF"
        val asked: MutableSet<String> = ConcurrentHashMap.newKeySet()

        override fun open() = Unit
        override fun close() = Unit
        override fun describe() = "fake://vios"

        @Synchronized override fun write(data: ByteArray) {
            for (c in String(data, Charsets.US_ASCII)) if (c == '\r') answer(line.toString().trim()).also { line.clear() } else line.append(c)
        }

        private fun answer(cmd: String) {
            if (cmd.startsWith("ATSH")) header = cmd.drop(4)
            if (!cmd.startsWith("AT") && !cmd.startsWith("ST")) asked += "$header ${if (cmd.length % 2 == 0) cmd else cmd.dropLast(1)}"
            out.append(when {
                cmd == "ATZ" || cmd == "ATI" -> "ELM327 v2.3"
                cmd == "ATDPN" -> "6"
                cmd.startsWith("AT") -> "OK"
                cmd.startsWith("ST") -> "?"
                header == "7B0" && cmd.startsWith("211F") -> if (brake()) "7B805611FC02000" else "7B805611F400000"
                header == "7B0" && cmd.startsWith("2106") -> "7B8056106807FD3"
                cmd.startsWith("0100") -> "7E8064100BE1FA813"
                cmd.startsWith("010C") -> "7E804410C0C2B"
                cmd.startsWith("010D") -> "7E803410D00"
                cmd.startsWith("0149") -> "7E803414929"
                cmd.startsWith("0165") -> "7E80441650200"
                else -> "NO DATA"
            }).append("\r\r>")
        }

        override fun read(timeoutS: Double): ByteArray {
            Thread.sleep(5)
            return synchronized(this) { out.toString().toByteArray().also { out.clear() } }
        }
    }

    @Test fun recordedPressesReachTheTrainerWhileTheLockStaysClosed() {
        // The last four presses of the recording, about 20 seconds.
        val rows = File("src/test/resources/vios_five_presses.csv").readLines().drop(2).map { it.split(",") }
            .map { it[0].toLong() to (it[3] == "True") }.filter { it.first in 20_000L..41_000L }
        val startedAt = AtomicLong(Long.MAX_VALUE)
        val vgate = ViosVgate {
            val at = 20_000 + System.currentTimeMillis() - startedAt.get()
            rows.lastOrNull { it.first <= at }?.second ?: false
        }
        val root = File("../..")
        val config = ConfigLoader.load(File(root, "config/vgate_icar_pro_2s.yaml"), File(root, "vehicles/toyota_vios_obd.yaml")).apply {
            publisher.host = "127.0.0.1"
            publisher.port = 0
            logging.candump = false
            logging.signalsCsv = false
        }
        val gateway = Gateway(config, linkFactory = LinkFactory { vgate }, platform = "test").also { it.start() }
        val client = VehicleClient("ws://127.0.0.1:${gateway.port}").start()
        val scope = CoroutineScope(Dispatchers.IO)
        val brake = CopyOnWriteArrayList<Boolean>()
        val blockers = ConcurrentHashMap.newKeySet<Int>()
        try {
            val giveUp = System.currentTimeMillis() + 10_000
            while (client.latest()?.brakeOn == null && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            scope.launch {
                client.statePackets.collect { sample ->
                    sample.brakeOn?.takeIf { sample.isValid("brake_on") && it != brake.lastOrNull() }?.let(brake::add)
                    for (exercise in Exercise.entries) {
                        blockers += preparationStatus(exercise, client.connection.value, client.hello.value, sample).blocker ?: 0
                    }
                }
            }
            startedAt.set(System.currentTimeMillis())
            Thread.sleep(21_000)
        } finally {
            scope.cancel()
            client.close()
            gateway.stop()
        }
        assertEquals("presses seen", 4, brake.count { it })
        assertEquals("the lock is the only thing in the way, and it never opened", setOf(R.string.prep_gear_unknown), blockers.toSet())
        assertTrue(vgate.asked.filter { it.startsWith("7B0") }.toSet() == setOf("7B0 211F", "7B0 2106"))
    }

    @Test fun shippedProfileNameIsTheOneTheTrainerTrusts() {
        val root = File("../..")
        val config = ConfigLoader.load(File(root, "config/vgate_icar_pro_2s.yaml"), File(root, "vehicles/toyota_vios_obd.yaml")).apply {
            publisher.host = "127.0.0.1"
            publisher.port = 0
            logging.candump = false
            logging.signalsCsv = false
        }
        val gateway = Gateway(config, linkFactory = LinkFactory { ViosVgate { false } }, platform = "test").also { it.start() }
        val client = VehicleClient("ws://127.0.0.1:${gateway.port}").start()
        try {
            val giveUp = System.currentTimeMillis() + 8_000
            while (client.hello.value == null && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            assertTrue(acceptsSource(Exercise.BRAKE_HOLD, R.string.source_elm, client.hello.value))
            assertTrue(acceptsSource(Exercise.BRAKE_REACTION, R.string.source_elm, client.hello.value))
        } finally {
            client.close()
            gateway.stop()
        }
    }
}
