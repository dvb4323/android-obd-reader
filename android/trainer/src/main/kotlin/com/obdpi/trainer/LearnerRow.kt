package com.obdpi.trainer

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The guest first, then by name. Names are Vietnamese whichever language is on screen, so đ always follows d. */
internal fun List<LearnerSummary>.byName(): List<LearnerSummary> {
    val names = Collator.getInstance(Locale.forLanguageTag("vi-VN"))
    return sortedWith { a, b -> names.compare(a.learner?.name.orEmpty(), b.learner?.name.orEmpty()) }
}

/** Adds one person to [rows] and returns the row. */
internal fun Activity.addLearnerRow(rows: ViewGroup, summary: LearnerSummary, icon: Int): View {
    val row = layoutInflater.inflate(R.layout.learner_row, rows, false)
    row.findViewById<TextView>(R.id.learner_name).text = summary.learner?.name ?: getString(R.string.learner_guest)
    row.findViewById<TextView>(R.id.learner_meta).text = practiceSoFar(summary)
    row.findViewById<ImageView>(R.id.learner_icon).setImageResource(icon)
    rows.addView(row)
    return row
}

private fun Context.practiceSoFar(summary: LearnerSummary): String {
    val last = summary.lastAtMs ?: return getString(
        if (summary.learner == null) R.string.learner_guest_help else R.string.history_empty,
    )
    val day = SimpleDateFormat(getString(R.string.date_day), locale)
    return getString(R.string.learner_attempts, summary.attempts, day.format(Date(last)))
}
