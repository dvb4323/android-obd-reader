package com.obdpi.trainer

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

internal class AttemptStore(context: Context) : SQLiteOpenHelper(context, "trainer.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE practice_attempts (
                id TEXT PRIMARY KEY NOT NULL,
                exercise TEXT NOT NULL,
                outcome TEXT NOT NULL,
                reason TEXT,
                measured_ms INTEGER,
                active_ms INTEGER NOT NULL,
                pause_count INTEGER,
                started_at_ms INTEGER NOT NULL,
                ended_at_ms INTEGER NOT NULL,
                source TEXT NOT NULL,
                environment TEXT,
                profile_ref TEXT,
                rule_version INTEGER NOT NULL,
                params_json TEXT NOT NULL,
                score_json TEXT
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE practice_attempts ADD COLUMN pause_count INTEGER")
            db.execSQL("ALTER TABLE practice_attempts ADD COLUMN environment TEXT")
            db.execSQL("ALTER TABLE practice_attempts ADD COLUMN profile_ref TEXT")
        }
        if (oldVersion < 3) db.execSQL("ALTER TABLE practice_attempts ADD COLUMN reaction_json TEXT")
        if (oldVersion < 4) {
            // Every exercise has a score now. The old column stays unused: SQLite on Android 8 can't rename it.
            db.execSQL("ALTER TABLE practice_attempts ADD COLUMN score_json TEXT")
            db.execSQL("UPDATE practice_attempts SET score_json = reaction_json")
        }
    }

    fun list(): List<AttemptSummary> = readableDatabase.query(
        "practice_attempts", SUMMARY_COLUMNS, null, null, null, null, "ended_at_ms DESC, rowid DESC",
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.summary()) } }

    fun find(id: String): SavedAttempt? = readableDatabase.query(
        "practice_attempts", SUMMARY_COLUMNS + arrayOf("reason", "params_json"),
        "id = ?", arrayOf(id), null, null, null,
    ).use { row ->
        if (!row.moveToFirst()) return@use null
        SavedAttempt(
            row.summary(), row.getString(row.getColumnIndexOrThrow("reason")),
            row.getString(row.getColumnIndexOrThrow("params_json")),
        )
    }

    private fun Cursor.summary(): AttemptSummary = AttemptSummary(
        id = getString(0),
        exercise = Exercise.entries.find { it.name == getString(1) },
        outcome = PracticeOutcome.entries.find { it.name == getString(2) },
        endedAtMs = getLong(3),
        source = getString(4),
        measuredMs = if (isNull(5)) null else getLong(5),
        score = decodeScore(Exercise.entries.find { it.name == getString(1) }, getString(6)),
        ruleVersion = getInt(7),
    )

    fun save(result: PracticeResult) {
        val values = ContentValues().apply {
            put("id", result.attemptId)
            put("exercise", result.exercise.name)
            put("outcome", result.outcome.name)
            put("reason", result.reason)
            put("measured_ms", result.measuredMs)
            put("active_ms", result.activeMs)
            put("pause_count", result.pauseCount)
            put("started_at_ms", result.startedAtMs)
            put("ended_at_ms", result.endedAtMs)
            put("source", PracticeResult.SOURCE)
            put("rule_version", ruleVersion(result.exercise))
            put("score_json", result.score?.encode())
            put("params_json", parameters(result.exercise).toString())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val inserted = db.insertWithOnConflict("practice_attempts", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            if (inserted == -1L) {
                val alreadySaved = db.query(
                    "practice_attempts", arrayOf("id"), "id = ?", arrayOf(result.attemptId), null, null, null,
                ).use { it.moveToFirst() }
                if (!alreadySaved) throw SQLiteException("Could not write practice attempt")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun parameters(exercise: Exercise): JSONObject = when (exercise) {
        Exercise.BRAKE_HOLD -> JSONObject().put("hold_ms", BRAKE_HOLD_MS).put("attempt_ms", HOLD_ATTEMPT_MS)
        Exercise.BRAKE_REACTION -> JSONObject()
            .put("reaction_limit_ms", BRAKE_REACTION_MS).put("tries", REACTION_TRIES)
            .put("pass_tries", REACTION_PASS_TRIES).put("false_starts_max", REACTION_FALSE_STARTS)
            .put("anticipation_ms", ANTICIPATION_MS)
            .put("cue_delay_min_ms", CUE_DELAY_MIN_MS).put("cue_delay_max_ms", CUE_DELAY_MAX_MS)
        Exercise.ACCEL_HOLD -> JSONObject()
            .put("scored_ms", ACCEL_SCORED_MS).put("reach_ms", ACCEL_REACH_MS).put("pass_pct", ACCEL_PASS_PERCENT)
            .put("accel_min_pct", ACCEL_TARGET_MIN).put("accel_max_pct", ACCEL_TARGET_MAX)
            .put("rpm_max", SIM_RPM_LIMIT)
    }

    private companion object {
        val SUMMARY_COLUMNS = arrayOf(
            "id", "exercise", "outcome", "ended_at_ms", "source", "measured_ms", "score_json", "rule_version",
        )
    }
}

internal data class AttemptSummary(
    val id: String,
    val exercise: Exercise?,
    val outcome: PracticeOutcome?,
    val endedAtMs: Long,
    val source: String,
    val measuredMs: Long? = null,
    val score: PracticeScore? = null,
    val ruleVersion: Int = 1,
)

internal data class SavedAttempt(
    val summary: AttemptSummary,
    val reason: String?,
    val parameters: String,
)
