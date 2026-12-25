package com.obdpi.trainer

import android.content.Context
import java.text.Normalizer

internal data class Learner(val id: String, val name: String)

/** A null [learner] is the guest: practice that isn't kept under anyone's name. */
internal data class LearnerSummary(val learner: Learner?, val attempts: Int, val lastAtMs: Long?)

private val blanks = Regex("\\s+")

/** Vietnamese keyboards may send accents as separate characters, so equal-looking names are made equal first. */
internal fun cleanLearnerName(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFC).replace(blanks, " ").trim()

/** What is wrong with a cleaned name, or null. [taken] holds the names already on the list. */
internal fun learnerNameError(name: String, taken: List<String>): Int? = when {
    name.isEmpty() -> R.string.learner_name_missing
    taken.any { it.equals(name, ignoreCase = true) } -> R.string.learner_name_taken
    else -> null
}

/** Who is practising. Null is the guest. Remembered until someone else is chosen. */
internal var Context.currentLearnerId: String?
    get() = getSharedPreferences("learner", Context.MODE_PRIVATE).getString("current", null)
    set(value) = getSharedPreferences("learner", Context.MODE_PRIVATE).edit().putString("current", value).apply()
