package com.obdpi.trainer.bench

import com.obdpi.client.VehicleClient
import com.obdpi.client.VehicleSnapshot
import com.obdpi.core.Gateway
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.elm.ByteLink
import com.obdpi.core.elm.LinkFactory
import com.obdpi.trainer.Exercise
import com.obdpi.trainer.PracticeOutcome
import com.obdpi.trainer.PracticeSession
import com.obdpi.trainer.R
import com.obdpi.trainer.acceptsSource
import com.obdpi.trainer.preparationStatus
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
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
    private class ViosVgate(
        private val steer: () -> Double = { -4.5 },
        private val pedal: () -> Double = { 16.08 },
        private val rpm: () -> Double = { 778.75 },
        private val brake: () -> Boolean,
    ) : ByteLink {
        private val out = StringBuilder()
        private val line = StringBuilder()
        private var header = "7DF"
        val asked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        @Volatile var inDrive = false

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
                header == "7B0" && cmd.startsWith("2106") -> "7B805610680%04X".format(0x8000 + (steer() * 10).roundToInt())
                cmd.startsWith("0100") -> "7E8064100BE1FA813"
                cmd.startsWith("010C") -> "7E804410C%04X".format((rpm() * 4).roundToInt())
                cmd.startsWith("010D") -> "7E803410D00"
                cmd.startsWith("0149") -> "7E8034149%02X".format((pedal() * 2.55).roundToInt())
                cmd.startsWith("0165") -> if (inDrive) "7E80441650202" else "7E80441650200"
                else -> "NO DATA"
            }).append("\r\r>")
        }

        override fun read(timeoutS: Double): ByteArray {
            Thread.sleep(5)
            return synchronized(this) { out.toString().toByteArray().also { out.clear() } }
        }
    }

    /** Shows the cue on a received state and starts the recording: listening only after the cue could miss a state, which pauses. */
    private fun CoroutineScope.practise(
        session: PracticeSession, client: VehicleClient, startedAt: AtomicLong, each: (VehicleSnapshot) -> Unit = {},
    ) = launch {
        session.arm()
        client.statePackets.collect {
            if (startedAt.get() == Long.MAX_VALUE) {
                session.cueShown(it.receivedAtMs, it)
                startedAt.set(System.currentTimeMillis())
            } else {
                each(it)
                session.accept(it)
            }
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
            while ((client.latest()?.brakeOn == null || client.latest()?.interlock?.manual?.canConfirm.isNullOrEmpty()) && System.currentTimeMillis() < giveUp) Thread.sleep(10)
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
        assertEquals("nobody confirmed, so the lock never opened",
            setOf(R.string.prep_confirm), blockers.toSet())
        assertTrue(vgate.asked.filter { it.startsWith("7B0") }.toSet() == setOf("7B0 211F", "7B0 2106"))
    }

    /** The presses and taps of the second recording, from one second before the 7.4 s press. */
    @Test fun recordedPressPassesOnceTheInstructorHasConfirmed() {
        val all = File("src/test/resources/vios_presses_and_taps.csv").readLines().drop(2).map { it.split(",") }
            .map { it[0].toLong() to (it[3] == "True") }
        val edges = all.zipWithNext().filter { (a, b) -> !a.second && b.second }.map { it.second.first }
        val from = edges.first { start -> all.filter { it.first in start..start + 4_000 }.all { it.second } } - 1_000
        val startedAt = AtomicLong(Long.MAX_VALUE)
        val vgate = ViosVgate {
            val at = from + System.currentTimeMillis() - startedAt.get()
            startedAt.get() != Long.MAX_VALUE && all.lastOrNull { it.first <= at }?.second ?: false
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
        fun blocker(exercise: Exercise = Exercise.BRAKE_HOLD) =
            preparationStatus(exercise, client.connection.value, client.hello.value, client.latest()).blocker
        fun waitFor(expected: Int?) {
            val giveUp = System.currentTimeMillis() + 10_000
            while (blocker() != expected && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            assertEquals(expected, blocker())
        }
        fun confirm(item: String, on: Any = true) = client.requestBlocking("confirm_manual", mapOf("item" to item, "on" to on)).ok
        try {
            waitFor(R.string.prep_confirm)
            assertTrue(!confirm("gear", "true") && !confirm("speed_kph"))
            assertTrue(confirm("gear"))
            Thread.sleep(1_300) // longer than the lock needs to settle
            assertEquals("one confirmation is not enough", R.string.prep_confirm, blocker())
            assertTrue(confirm("parking_brake"))
            waitFor(null)
            assertEquals(null, blocker(Exercise.ACCEL_HOLD))

            val session = PracticeSession(Exercise.BRAKE_HOLD)
            val lockOpen = CopyOnWriteArrayList<Boolean>()
            val scoring = scope.practise(session, client, startedAt) { lockOpen += it.interlockOk }
            val giveUp = System.currentTimeMillis() + 10_000
            while (session.outcome == null && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            scoring.cancel()
            assertEquals(PracticeOutcome.PASSED, session.outcome)
            assertTrue("${session.measuredMs}", session.measuredMs in 3_000L..3_200L)
            assertTrue("the lock stayed open for the whole attempt", lockOpen.all { it })

            vgate.inDrive = true
            waitFor(R.string.prep_gear_neutral)
            assertEquals(emptyList<String>(), client.latest()!!.interlock.manual.confirmed)
            assertTrue(!confirm("gear"))
            vgate.inDrive = false
            waitFor(R.string.prep_confirm)
        } finally {
            scope.cancel()
            client.close()
            gateway.stop()
        }
    }

    /** The recorded turn to both sides, read with the request and the decoding the real car needs. */
    @Test fun recordedTurnsPassTheSteeringExercise() {
        val rows = File("src/test/resources/vios_steering.csv").readLines().drop(2).map { it.split(",") }
            .map { it[0].toLong() to it[2].toDouble() }
        val from = 1_000L
        val startedAt = AtomicLong(Long.MAX_VALUE)
        val vgate = ViosVgate(steer = {
            val at = if (startedAt.get() == Long.MAX_VALUE) from else from + System.currentTimeMillis() - startedAt.get()
            rows.last { it.first <= at }.second
        }) { false }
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
        fun waitFor(expected: Int?) {
            fun blocker() = preparationStatus(Exercise.STEERING, client.connection.value, client.hello.value, client.latest()).blocker
            val giveUp = System.currentTimeMillis() + 10_000
            while (blocker() != expected && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            assertEquals(expected, blocker())
        }
        try {
            waitFor(R.string.prep_confirm)
            for (item in listOf("gear", "parking_brake")) {
                assertTrue(client.requestBlocking("confirm_manual", mapOf("item" to item, "on" to true)).ok)
            }
            waitFor(null)
            val session = PracticeSession(Exercise.STEERING)
            scope.practise(session, client, startedAt)
            val giveUp = System.currentTimeMillis() + 20_000
            while (session.outcome == null && session.pauseReason == null && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            assertEquals("${session.phase} ${session.steering}", PracticeOutcome.PASSED, session.outcome)
            assertEquals(setOf("7B0 211F", "7B0 2106"), vgate.asked.filter { it.startsWith("7B0") }.toSet())
        } finally {
            scope.cancel()
            client.close()
            gateway.stop()
        }
    }

    /** A light press held on the real car, read with the shipped scale: it has to reach the zone and stay below the RPM limit. */
    @Test fun recordedPedalPassesTheAcceleratorExercise() {
        val rows = File("src/test/resources/vios_accelerator.csv").readLines().drop(2).map { it.split(",") }
        val startedAt = AtomicLong(Long.MAX_VALUE)
        fun row(): List<String> {
            // Cue 5 s into the recording, before the pedal reaches the zone.
            val at = if (startedAt.get() == Long.MAX_VALUE) 0 else 5_000 + System.currentTimeMillis() - startedAt.get()
            return rows.lastOrNull { it[0].toLong() <= at } ?: rows.first()
        }
        val vgate = ViosVgate(pedal = { row()[2].toDouble() }, rpm = { row()[3].toDouble() }) { false }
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
        fun waitFor(expected: Int?) {
            fun blocker() = preparationStatus(Exercise.ACCEL_HOLD, client.connection.value, client.hello.value, client.latest()).blocker
            val giveUp = System.currentTimeMillis() + 10_000
            while (blocker() != expected && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            assertEquals(expected, blocker())
        }
        try {
            waitFor(R.string.prep_confirm)
            for (item in listOf("gear", "parking_brake")) {
                assertTrue(client.requestBlocking("confirm_manual", mapOf("item" to item, "on" to true)).ok)
            }
            waitFor(null)
            assertEquals("released", 0.0, client.latest()!!.accelPct!!, 0.01)
            val session = PracticeSession(Exercise.ACCEL_HOLD)
            scope.practise(session, client, startedAt)
            val giveUp = System.currentTimeMillis() + 20_000
            while (session.outcome == null && session.pauseReason == null && System.currentTimeMillis() < giveUp) Thread.sleep(10)
            assertEquals("${session.phase} ${session.score}", PracticeOutcome.PASSED, session.outcome)
        } finally {
            scope.cancel()
            client.close()
            gateway.stop()
        }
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
            assertTrue(acceptsSource(R.string.source_elm, client.hello.value))
        } finally {
            client.close()
            gateway.stop()
        }
    }
}
