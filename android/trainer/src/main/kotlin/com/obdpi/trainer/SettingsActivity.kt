package com.obdpi.trainer

import android.app.AlertDialog
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.GridLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Theme, language, sound, and the list of people who practise. */
class SettingsActivity : TrainerActivity() {
    private val scope = MainScope()
    private lateinit var rows: GridLayout
    private var learners = emptyList<LearnerSummary>()
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showPage(R.layout.settings, getString(R.string.settings))
        rows = findViewById(R.id.learner_rows)
        findViewById<View>(R.id.learner_add).setOnClickListener { editName(null) }
        val current = displaySettings
        choice(R.id.settings_theme, current.theme, mapOf(
            R.id.settings_theme_light to ScreenTheme.LIGHT, R.id.settings_theme_dark to ScreenTheme.DARK,
        )) { copy(theme = it) }
        choice(R.id.settings_language, current.language, mapOf(
            R.id.settings_language_vi to Language.VIETNAMESE, R.id.settings_language_en to Language.ENGLISH,
        )) { copy(language = it) }
        choice(R.id.settings_sound, current.sound, mapOf(
            R.id.settings_sound_on to true, R.id.settings_sound_off to false,
        )) { copy(sound = it) }
        showThemePicture(R.id.settings_theme_light, ScreenTheme.LIGHT)
        showThemePicture(R.id.settings_theme_dark, ScreenTheme.DARK)
        change {}
    }

    /** Shows the road by day or by night above the name of the theme. */
    private fun showThemePicture(id: Int, theme: ScreenTheme) {
        val button = findViewById<RadioButton>(id)
        // The button's width is known only once it is laid out.
        button.post {
            val width = button.width - button.paddingStart - button.paddingEnd
            val height = resources.getDimensionPixelSize(R.dimen.theme_picture_height)
            if (width <= 0) return@post
            val scene = RoadSceneView(createConfigurationContext(displaySettings.copy(theme = theme).configuration()), null)
            scene.closeUp = true
            scene.running = false
            scene.layout(0, 0, width, height)
            val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val corner = resources.getDimension(R.dimen.theme_picture_corner)
            val canvas = Canvas(picture)
            canvas.clipPath(Path().apply { addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corner, corner, Path.Direction.CW) })
            scene.draw(canvas)
            button.setCompoundDrawablesWithIntrinsicBounds(null, BitmapDrawable(resources, picture), null, null)
        }
    }

    /** Checks the button for [chosen]. Picking another one saves it and redraws this screen with it. */
    private fun <T> choice(group: Int, chosen: T, options: Map<Int, T>, apply: DisplaySettings.(T) -> DisplaySettings) {
        findViewById<RadioGroup>(group).apply {
            check(options.entries.first { it.value == chosen }.key)
            setOnCheckedChangeListener { _, id ->
                displaySettings = displaySettings.apply(options.getValue(id))
                recreate()
            }
        }
    }

    /** Applies [action] to the store, then shows the list as it now is. */
    private fun change(done: () -> Unit = {}, action: (AttemptStore) -> Unit) {
        scope.launch {
            try {
                learners = withContext(Dispatchers.IO) {
                    AttemptStore(applicationContext).use {
                        action(it)
                        it.learners()
                    }
                }
            } catch (error: SQLiteException) {
                Log.w("TrainerSettings", "Could not read or change learners", error)
                Toast.makeText(this@SettingsActivity, R.string.learner_error, Toast.LENGTH_LONG).show()
                return@launch
            }
            done()
            show()
        }
    }

    private fun show() {
        rows.removeAllViews()
        // The guest has no name to change and nothing to delete.
        val people = learners.filter { it.learner != null }.byName()
        findViewById<View>(R.id.settings_learners_empty).visibility = if (people.isEmpty()) View.VISIBLE else View.GONE
        for (summary in people) addLearnerRow(rows, summary, R.drawable.ic_edit).apply {
            findViewById<View>(R.id.learner_icon).contentDescription =
                getString(R.string.learner_edit_named, summary.learner?.name)
            setOnClickListener { editName(summary) }
        }
    }

    /** Adds a learner, or renames the one in [summary]. */
    private fun editName(summary: LearnerSummary?) {
        val learner = summary?.learner
        val content = layoutInflater.inflate(R.layout.learner_name, null)
        val input = content.findViewById<EditText>(R.id.learner_input)
        val problem = content.findViewById<TextView>(R.id.learner_problem)
        input.setText(learner?.name.orEmpty())
        input.setSelection(input.length())
        val editor = AlertDialog.Builder(this)
            .setTitle(if (learner == null) R.string.learner_add else R.string.learner_edit)
            .setView(content)
            .setPositiveButton(R.string.learner_save, null)
            .setNegativeButton(R.string.learner_cancel, null)
            .apply { if (learner != null) setNeutralButton(R.string.learner_delete) { _, _ -> confirmDelete(summary) } }
            .create()
        dialog = editor
        editor.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        editor.show()
        // Without focus the keyboard stays closed and the first key only moves the focus here.
        input.requestFocus()
        // Set here rather than in the builder, so a name that can't be used keeps the dialog open.
        val save = editor.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val name = cleanLearnerName(input.text.toString())
            val others = learners.mapNotNull { it.learner }.filter { it.id != learner?.id }.map { it.name }
            val error = learnerNameError(name, others + getString(R.string.learner_guest))
            if (error != null) {
                problem.setText(error)
                problem.visibility = View.VISIBLE
                return@setOnClickListener
            }
            save.isEnabled = false
            editor.dismiss()
            if (learner == null) {
                val added = Learner(UUID.randomUUID().toString(), name)
                // A new person is added in order to practise, so they are chosen right away.
                change({ currentLearnerId = added.id }) { it.addLearner(added) }
            } else change { it.renameLearner(learner.copy(name = name)) }
        }
        input.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_NULL).also { if (it && save.isEnabled) save.performClick() }
        }
    }

    private fun confirmDelete(summary: LearnerSummary) {
        val learner = summary.learner ?: return
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.learner_delete_title, learner.name))
            .setMessage(
                if (summary.attempts == 0) getString(R.string.learner_delete_empty)
                else getString(R.string.learner_delete_attempts, summary.attempts),
            )
            .setPositiveButton(R.string.learner_delete) { _, _ ->
                change({ if (currentLearnerId == learner.id) currentLearnerId = null }) { it.deleteLearner(learner.id) }
            }
            .setNegativeButton(R.string.learner_cancel, null)
            .show()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }
}
