package com.obdpi.trainer

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** In params_json, only when there was something the car did not report. */
internal const val CONFIRMED_BY_INSTRUCTOR = "confirmed_by_instructor"

internal class AttemptStore(context: Context) : SQLiteOpenHelper(context, "trainer.db", null, 5) {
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
                score_json TEXT,
                learner_id TEXT
            )
        """.trimIndent())
        db.execSQL(CREATE_LEARNERS)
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
        if (oldVersion < 5) {
            // Attempts made before learners existed have none, which makes them the guest's.
            db.execSQL("ALTER TABLE practice_attempts ADD COLUMN learner_id TEXT")
            db.execSQL(CREATE_LEARNERS)
        }
    }

    /** Every person on the list, and the guest (null) with the attempts that belong to nobody. */
    fun learners(): List<LearnerSummary> = readableDatabase.rawQuery("""
        SELECT NULL, NULL, COUNT(*), MAX(ended_at_ms) FROM practice_attempts WHERE learner_id IS NULL
        UNION ALL
        SELECT l.id, l.name, COUNT(a.id), MAX(a.ended_at_ms)
        FROM learners l LEFT JOIN practice_attempts a ON a.learner_id = l.id GROUP BY l.id, l.name
    """.trimIndent(), null).use { rows ->
        buildList {
            while (rows.moveToNext()) add(LearnerSummary(
                if (rows.isNull(0)) null else Learner(rows.getString(0), rows.getString(1)),
                rows.getInt(2), if (rows.isNull(3)) null else rows.getLong(3),
            ))
        }
    }

    fun learnerName(id: String): String? = readableDatabase.query(
        "learners", arrayOf("name"), "id = ?", arrayOf(id), null, null, null,
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun addLearner(learner: Learner) {
        writableDatabase.insertOrThrow("learners", null, ContentValues().apply {
            put("id", learner.id)
            put("name", learner.name)
        })
    }

    fun renameLearner(learner: Learner) {
        val values = ContentValues().apply { put("name", learner.name) }
        writableDatabase.update("learners", values, "id = ?", arrayOf(learner.id))
    }

    /** Also deletes everything the person did, so no data about them stays behind. */
    fun deleteLearner(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("practice_attempts", "learner_id = ?", arrayOf(id))
            db.delete("learners", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** One learner's attempts, or the guest's when [learnerId] is null. */
    fun list(learnerId: String?): List<AttemptSummary> = readableDatabase.query(
        "practice_attempts", SUMMARY_COLUMNS,
        if (learnerId == null) "learner_id IS NULL" else "learner_id = ?", learnerId?.let { arrayOf(it) },
        null, null, "ended_at_ms DESC, rowid DESC",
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
            put("source", result.source)
            put("rule_version", ruleVersion(result.exercise))
            put("score_json", result.score?.encode())
            put("learner_id", result.learnerId)
            put("params_json", parameters(result.exercise).apply {
                if (result.confirmed.isNotEmpty()) put(CONFIRMED_BY_INSTRUCTOR, JSONArray(result.confirmed.sorted()))
            }.toString())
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
        Exercise.STEERING -> JSONObject()
            .put("hold_ms", STEER_HOLD_MS).put("attempt_ms", STEER_ATTEMPT_MS)
            .put("steer_deg", STEER_ANGLE).put("steer_tolerance_deg", STEER_TOLERANCE)
    }

    private companion object {
        const val CREATE_LEARNERS = "CREATE TABLE learners (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)"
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
