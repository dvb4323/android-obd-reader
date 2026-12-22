package com.obdpi.trainer

import android.database.sqlite.SQLiteException
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A screen of saved attempts. While there is nothing to show, history_state says why. */
abstract class SavedActivity : TrainerActivity() {
    private val scope = MainScope()

    internal fun <T> load(query: (AttemptStore) -> T, show: (T) -> Unit) {
        showState(R.string.history_loading)
        scope.launch {
            val found = try {
                withContext(Dispatchers.IO) { AttemptStore(applicationContext).use(query) }
            } catch (error: SQLiteException) {
                Log.w("TrainerHistory", "Could not read saved attempts", error)
                showState(R.string.history_error, action = R.string.history_retry) { load(query, show) }
                return@launch
            }
            findViewById<View>(R.id.history_state).visibility = View.GONE
            show(found)
        }
    }

    internal fun showState(message: Int, description: Int? = null, action: Int? = null, onAction: () -> Unit = {}) {
        findViewById<View>(R.id.history_state).visibility = View.VISIBLE
        findViewById<TextView>(R.id.history_message).setText(message)
        showOptional(R.id.history_description, description?.let(::getString))
        findViewById<Button>(R.id.history_action).apply {
            visibility = if (action == null) View.GONE else View.VISIBLE
            action?.let(::setText)
            setOnClickListener { onAction() }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
