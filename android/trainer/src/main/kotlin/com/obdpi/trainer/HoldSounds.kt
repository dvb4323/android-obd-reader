package com.obdpi.trainer

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool

/** Giữ phanh only. The reaction exercise stays silent, so a sound can never give its cue away. */
internal class HoldSounds(context: Context) {
    private val pool = SoundPool.Builder().setAudioAttributes(
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build(),
    ).build()
    private val done = pool.load(context, R.raw.hold_done, 1)
    private val released = pool.load(context, R.raw.hold_released, 1)

    fun heldLongEnough() = play(done)
    fun releasedEarly() = play(released)
    fun close() = pool.release()

    private fun play(sound: Int) {
        pool.play(sound, 1f, 1f, 1, 0, 1f)
    }
}
