package com.obdpi.trainer

import com.obdpi.client.ConnectionState.CONNECTED
import com.obdpi.client.Hello
import com.obdpi.client.VehicleSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Both brake exercises over what the gateway recorded on the real Vios on 24-12-2026. */
class RealCarRecordingTest {
    private class Row(val ms: Long, val seq: Long, val link: String, val brake: Boolean?, val rpm: String, val speed: String,
        val ok: Boolean, val reasons: List<String>)

    private class Press(val start: Long, val end: Long)

    private val brakes = listOf(Exercise.BRAKE_HOLD, Exercise.BRAKE_REACTION)

    private fun recording(name: String) = javaClass.getResource("/$name")!!.readText().lines()
        .drop(2).filter { it.isNotEmpty() }.map { line ->
            val c = line.split(",")
            Row(c[0].toLong(), c[1].toLong(), c[2], c[3].lowercase().toBooleanStrictOrNull(), c[4], c[5],
                c[6] == "True", c[7].split("|"))
        }

    private fun hello(profile: String?) = Hello(Json.parseToJsonElement(
        """{"v":1,"vehicle":{"profile":{"id":${profile?.let { "\"$it\"" }}}}}""").jsonObject)

    /** [passInterlock] pretends the gateway knew gear N and the parking brake, which this car does not report. */
    private fun Row.snapshot(at: Long = ms, seq: Long = this.seq, passInterlock: Boolean = false, source: String = "elm") =
        VehicleSnapshot(Json.parseToJsonElement("""
            {"v":1,"seq":$seq,"link":{"type":"$source","state":"$link"},
             "brake_on":$brake,"rpm":${rpm.ifEmpty { null }},"speed_kph":${speed.ifEmpty { null }},
             "valid":{"brake_on":${brake != null},"rpm":${rpm.isNotEmpty()},"speed_kph":${speed.isNotEmpty()}},
             "interlock":{"ok":${passInterlock || ok},
              "reasons":[${if (passInterlock) "" else reasons.joinToString(",") { "\"$it\"" }}]}}
        """).jsonObject, at)

    /** The log keeps about every fourth state, so the ones between repeat the last, as the gateway's own do. */
    private fun List<Row>.states(): List<VehicleSnapshot> = zipWithNext().flatMap { (a, b) ->
        (a.seq until b.seq).map { seq ->
            a.snapshot(a.ms + (b.ms - a.ms) * (seq - a.seq) / (b.seq - a.seq), seq, passInterlock = true)
        }
    }

    private fun List<Row>.presses(): List<Press> {
        val known = filter { it.brake != null }
        val edges = known.zipWithNext().filter { (a, b) -> a.brake != b.brake }
        val starts = edges.filter { it.second.brake == true }.map { it.second.ms }
        return starts.map { start -> Press(start, edges.first { it.first.brake == true && it.second.ms > start }.second.ms) }
    }

    @Test fun safetyLockNeverOpensOnTheRealCar() {
        for (name in listOf("vios_five_presses.csv", "vios_presses_and_taps.csv")) {
            val rows = recording(name)
            assertTrue(rows.count { it.reasons.size == 2 } > rows.size * 0.8)
            for (exercise in Exercise.entries) for (row in rows) {
                val status = preparationStatus(exercise, CONNECTED, hello("toyota_vios_obd"), row.snapshot())
                assertNotNull("$name ${row.ms} ms $exercise", status.blocker)
                // At the start of a recording the speed and engine speed are still on their way.
                if (row.reasons == listOf("gear_unknown", "parking_brake_unknown")) {
                    assertEquals(R.string.prep_gear_unknown, status.blocker)
                }
            }
        }
    }

    @Test fun onlyTheCheckedCarIsAcceptedAndOnlyForTheBrake() {
        val released = recording("vios_five_presses.csv").first { it.brake == false }.snapshot(passInterlock = true)
        for (exercise in brakes) {
            val status = preparationStatus(exercise, CONNECTED, hello("toyota_vios_obd"), released)
            assertEquals(null, status.blocker)
            assertTrue(status.accepted)
            for (other in listOf(hello("toyota_vios"), hello("bmw_fg"), hello("generic"), hello(null), null)) {
                assertEquals(R.string.prep_profile_unconfirmed, preparationStatus(exercise, CONNECTED, other, released).blocker)
            }
            val replayed = recording("vios_five_presses.csv").first { it.brake == false }
                .snapshot(passInterlock = true, source = "replay")
            assertEquals(R.string.prep_profile_unconfirmed,
                preparationStatus(exercise, CONNECTED, hello("toyota_vios_obd"), replayed).blocker)
        }
        assertEquals(false, acceptsSource(Exercise.ACCEL_HOLD, R.string.source_elm, hello("toyota_vios_obd")))
    }

    @Test fun brakeHoldScoresRecordedPresses() {
        val rows = recording("vios_presses_and_taps.csv")
        val presses = rows.presses()
        assertEquals(7, presses.size)
        // Cue one second before the first press. The first two are under three seconds, the third is long enough.
        val states = rows.states()
        val session = PracticeSession(Exercise.BRAKE_HOLD)
        val cueAt = presses[0].start - 1_000
        session.arm()
        session.cueShown(cueAt, states.last { it.receivedAtMs <= cueAt })
        states.filter { it.receivedAtMs > cueAt }.forEach(session::accept)
        assertEquals(PracticeOutcome.PASSED, session.outcome)
        assertEquals(BrakeHoldScore(2), session.score)
        assertTrue("${session.measuredMs}", session.measuredMs in 3_000L..3_100L)
    }

    @Test fun reactionCatchesEveryRecordedPressIncludingQuickTaps() {
        val rows = recording("vios_presses_and_taps.csv")
        val states = rows.states()
        val session = PracticeSession(Exercise.BRAKE_REACTION)
        // Presses 2 to 6 hold the three taps. The cue comes 400 ms before each, while the brake is up.
        for (press in rows.presses().subList(1, 6)) {
            val cueAt = press.start - 400
            session.arm()
            session.cueShown(cueAt, states.last { it.receivedAtMs <= cueAt })
            states.filter { it.receivedAtMs > cueAt }.forEach(session::accept)
        }
        assertEquals(PracticeOutcome.PASSED, session.outcome)
        assertEquals(5, session.series.inTime)
        assertTrue("${session.series.triesMs}", session.series.triesMs.all { it!! in 400L..440L })
    }
}
