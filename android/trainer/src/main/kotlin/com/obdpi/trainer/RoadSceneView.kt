package com.obdpi.trainer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// The scene is drawn in units of a 1280 x 800 frame, scaled to the view.
private const val CENTER = 640f
private const val BOTTOM = 780f
private const val TILE = 1600
private const val PER_PERCENT = 16f
private const val CAR_HALF = 130f
private const val FRAME_EDGE = 6f
private const val WHEELS_BOTTOM = 706f

/** Speed of the road when no pedal decides it. */
private const val CRUISE = 420f

/** Where the crossing first shows, and where the car stops in front of it. */
private const val CROSSING_AHEAD = 1060f
private const val CROSSING_NEAR = 900f

/** What a small picture has to show, the car and what is ahead of it. */
private const val CLOSE_UP_WIDTH = 480f
private const val CLOSE_UP_HEIGHT = 280f

/** Where the middle of the car is for a pedal position. */
internal fun carX(percent: Double): Float =
    (CENTER + (percent - (ACCEL_TARGET_MIN + ACCEL_TARGET_MAX) / 2.0).toFloat() * PER_PERCENT).coerceIn(390f, 900f)

/** The frame on the road holds the whole car exactly while the pedal is in the target band. */
internal val frameLeft = carX(ACCEL_TARGET_MIN.toDouble()) - CAR_HALF - FRAME_EDGE
internal val frameRight = carX(ACCEL_TARGET_MAX.toDouble()) + CAR_HALF + FRAME_EDGE

/**
 * The road the learner's car drives on. Holding the accelerator keeps it behind a truck, holding the brake lets
 * someone cross in front of it, and the reaction exercise has nothing on the road that could announce the cue.
 * Without an exercise the road is empty and the car simply does what the pedals say.
 */
class RoadSceneView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    /** One strip of scenery, [parallax] times as fast as the road. Drawn once per size, then only moved. */
    private class Layer(val drawable: Int, var top: Float, val heightUnits: Int, val parallax: Float) {
        var bitmap: Bitmap? = null
    }

    private val clouds = Layer(R.drawable.scene_clouds, 80f, 170, 0.04f)
    private val hillsFar = Layer(R.drawable.scene_hills_far, 360f, 240, 0.1f)
    private val hillsNear = Layer(R.drawable.scene_hills_near, 450f, 150, 0.2f)
    private val city = Layer(R.drawable.scene_city, 336f, 270, 0.4f)
    private val roadside = Layer(R.drawable.scene_roadside, 368f, 240, 1f)
    private val grass = Layer(R.drawable.scene_grass, 728f, 34, 1.35f)

    private val car = context.getDrawable(R.drawable.scene_car)!!.apply { setBounds(0, 0, 262, 106) }
    private val wheel = context.getDrawable(R.drawable.scene_wheel)!!.apply { setBounds(-23, -23, 23, 23) }
    private val truck = context.getDrawable(R.drawable.scene_truck)!!.apply { setBounds(-5, -48, 299, 126) }
    private val walker = context.getDrawable(R.drawable.scene_walker)!!.apply { setBounds(-27, -105, 39, 1) }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sky = Paint()
    private val wheelLine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        color = context.getColor(R.color.scene_target)
    }
    private val corners = Path().apply {
        for ((edge, inward) in listOf(frameLeft + 4 to 24f, frameRight - 4 to -24f)) {
            moveTo(edge + inward, 614f)
            quadTo(edge, 614f, edge, 628f)
            lineTo(edge, 722f)
            quadTo(edge, 736f, edge + inward, 736f)
        }
    }
    private val beamShape = Path().apply { moveTo(246f, 68f); lineTo(520f, 30f); lineTo(520f, 122f); lineTo(246f, 80f); close() }
    private val beam = context.getColor(R.color.scene_beam).let { color ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(246f, 0f, 520f, 0f, withAlpha(color, 0.75f), withAlpha(color, 0f), Shader.TileMode.CLAMP)
        }
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(10f, 72f, 46f, 0xD9FF5A3C.toInt(), 0x00FF5A3C, Shader.TileMode.CLAMP)
    }
    private val colors = listOf(
        R.color.scene_sun, R.color.scene_star, R.color.scene_kerb, R.color.scene_road, R.color.scene_road_edge,
        R.color.scene_marking, R.color.scene_grass, R.color.scene_target,
    ).associateWith(context::getColor)

    private val moves = ValueAnimator.areAnimatorsEnabled()
    private var scale = 1f
    private var lastFrame = 0L
    private var distance = 0f
    private var speed = 0f
    private var lean = 0f
    private var x = CENTER
    private var crossingX = CROSSING_AHEAD
    private var walked = 0f

    /** Setting it starts the scene from the beginning. */
    internal var exercise: Exercise? = null
        set(value) {
            field = value
            x = if (value == Exercise.ACCEL_HOLD) carX(0.0) else CENTER
            speed = if (value == Exercise.ACCEL_HOLD || value == null) 0f else CRUISE
            crossingX = CROSSING_AHEAD
            walked = 0f
            invalidate()
        }

    /** Fills a small view with the car and what is ahead of it, instead of the whole street. */
    var closeUp = false

    /** Off where text would run across it. */
    var showsSun = true

    /** Height in pixels to keep free below the car, for buttons that stand on the grass. */
    var reservedBottom = 0
    private var verge = 0f
    private val bottom get() = BOTTOM + verge
    private val middle get() = when {
        !closeUp || exercise == Exercise.BRAKE_REACTION || exercise == Exercise.STEERING -> CENTER
        exercise == Exercise.BRAKE_HOLD -> 735f
        else -> 730f
    }

    /** Pedal position in percent. */
    var accel = 0.0
        set(value) { if (field != value) { field = value; invalidate() } }
    /** Steering angle in degrees, positive to the left. Only the small picture of the steering exercise shows it. */
    var steer = 0.0
        set(value) { if (field != value) { field = value; invalidate() } }
    var braking = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** How much of the brake hold is done, from 0 to 1. The walker is that far across. */
    var held = 0f
        set(value) { if (field != value) { field = value; invalidate() } }

    /** A paused scene stands still where it was. */
    var running = true
        set(value) { if (field != value) { field = value; lastFrame = 0L; invalidate() } }

    /** Puts everything where the pedals say at once, for a picture that doesn't move. */
    fun settle() {
        place()
        invalidate()
    }

    private fun place() {
        if (exercise == Exercise.ACCEL_HOLD) x = carX(accel)
        crossingX = CROSSING_NEAR
        walked = held
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (width == 0 || height == 0) return
        // Upright screens have the pedals below the road, so it needs less room to the sides.
        scale = if (closeUp) min(width / CLOSE_UP_WIDTH, height / CLOSE_UP_HEIGHT)
        else min(width / if (width > height) 1280f else 860f, height / 600f)
        verge = max(0f, reservedBottom / scale - (BOTTOM - WHEELS_BOTTOM))
        sky.shader = LinearGradient(
            0f, bottom - height / scale, 0f, 600f,
            context.getColor(R.color.scene_sky_top), context.getColor(R.color.scene_sky_bottom), Shader.TileMode.CLAMP,
        )
        clouds.top = max(80f, bottom - height / scale)
        for (layer in listOf(clouds, hillsFar, hillsNear, city, roadside, grass)) {
            val bitmap = Bitmap.createBitmap(
                ceil(TILE * scale).toInt(), ceil(layer.heightUnits * scale).toInt(), Bitmap.Config.ARGB_8888,
            )
            context.getDrawable(layer.drawable)!!.apply { setBounds(0, 0, bitmap.width, bitmap.height) }.draw(Canvas(bitmap))
            layer.bitmap = bitmap
        }
    }

    override fun onDraw(canvas: Canvas) {
        advance()
        canvas.translate(width / 2f, height.toFloat())
        canvas.scale(scale, scale)
        canvas.translate(-middle, -bottom)
        val left = middle - width / 2f / scale
        val right = middle + width / 2f / scale
        val top = bottom - height / scale

        canvas.drawRect(left, top, right, 602f, sky)
        fill.color = colors.getValue(R.color.scene_star)
        for (star in 0 until 24) {
            val across = star * 0.618f % 1 * (right - left)
            canvas.drawCircle(left + across, top + star * star * 0.37f % 1 * 300, 1f + star % 3 * 0.7f, fill)
        }
        fill.color = colors.getValue(R.color.scene_sun)
        if (showsSun) canvas.drawCircle(min(right - 190, CENTER + 440), top + 110, 42f, fill)
        for (layer in listOf(clouds, hillsFar, hillsNear, city)) draw(canvas, layer, left, right)

        band(canvas, R.color.scene_kerb, left, 598f, right, 608f)
        band(canvas, R.color.scene_road, left, 608f, right, 722f)
        band(canvas, R.color.scene_road_edge, left, 722f, right, 744f)
        fill.color = colors.getValue(R.color.scene_marking)
        var dash = left - (left + distance).mod(160f)
        while (dash < right) {
            canvas.drawRoundRect(dash, 666f, dash + 86, 675f, 2f, 2f, fill)
            dash += 160
        }
        if (exercise == Exercise.ACCEL_HOLD) {
            fill.color = withAlpha(colors.getValue(R.color.scene_target), 0.5f)
            canvas.drawRoundRect(frameLeft, 614f, frameRight, 736f, 14f, 14f, fill)
            canvas.drawPath(corners, outline)
        }
        if (exercise == Exercise.BRAKE_HOLD) drawCrossing(canvas)
        draw(canvas, roadside, left, right)

        if (exercise == Exercise.ACCEL_HOLD) drawTruck(canvas)
        if (exercise == Exercise.BRAKE_HOLD) drawWalker(canvas)
        // From the side a car doesn't show how it is steered.
        if (closeUp && exercise == Exercise.STEERING) context.drawSteeringWheel(canvas, wheelLine, CENTER, 648f, 82f, steer, null)
        else drawCar(canvas)

        band(canvas, R.color.scene_grass, left, 744f, right, bottom)
        draw(canvas, grass, left, right)
        if (running && moves) postInvalidateOnAnimation()
    }

    private fun advance() {
        val seconds = if (lastFrame == 0L) 0f else ((drawingTime - lastFrame) / 1000f).coerceAtMost(0.05f)
        lastFrame = drawingTime
        if (!running) return
        if (!moves) {
            // Animations are off in the system settings: the position still informs, the rest stands still.
            place()
            return
        }
        val wanted = when {
            braking -> 0f
            exercise == Exercise.ACCEL_HOLD || exercise == null -> min(accel, 45.0).toFloat() * 22
            // The car rolls up to the crossing and waits there, so nobody is ever driven into.
            exercise == Exercise.BRAKE_HOLD -> if (crossingX > CROSSING_NEAR) min(CRUISE, (crossingX - CROSSING_NEAR) * 1.6f + 14) else 0f
            else -> CRUISE
        }
        val change = wanted - speed
        speed = follow(speed, wanted, if (braking) 7f else 3f, seconds)
        if (exercise == Exercise.ACCEL_HOLD) x = follow(x, carX(accel), 14f, seconds)
        if (exercise == Exercise.BRAKE_HOLD) {
            if (crossingX <= CROSSING_NEAR) speed = 0f
            crossingX = max(CROSSING_NEAR, crossingX - speed * seconds)
            walked = follow(walked, held, 12f, seconds)
        }
        lean = follow(lean, (-change / 90).coerceIn(-2f, 2.6f), 8f, seconds)
        distance = (distance + speed * seconds) % (TILE * 100)
    }

    /** Closes the gap to [target] at the same pace whatever the frame rate. */
    private fun follow(from: Float, target: Float, rate: Float, seconds: Float) = target + (from - target) * exp(-rate * seconds)

    private fun drawTruck(canvas: Canvas) {
        val truckX = max(carX(ACCEL_TARGET_MAX.toDouble()) + CAR_HALF + 26, x + CAR_HALF + 20)
        shadow(canvas, truckX - 10, 700f, truckX + 310)
        canvas.translate(truckX, 572f)
        truck.draw(canvas)
        canvas.translate(-truckX, -572f)
    }

    /** Three stripes for three seconds. Each fills while the brake is held. */
    private fun drawCrossing(canvas: Canvas) {
        val from = crossingX - 62
        fill.color = colors.getValue(R.color.scene_marking)
        canvas.drawRect(crossingX - 96, 610f, crossingX - 84, 742f, fill)
        for (stripe in 0..2) {
            val top = 618f + stripe * 42
            fill.color = colors.getValue(R.color.scene_marking)
            canvas.drawRoundRect(from, top, from + 124, top + 28, 3f, 3f, fill)
            val part = (walked * 3 - stripe).coerceIn(0f, 1f)
            fill.color = colors.getValue(R.color.scene_target)
            if (part > 0) canvas.drawRoundRect(from, top, from + 124 * part, top + 28, 3f, 3f, fill)
        }
    }

    private fun drawWalker(canvas: Canvas) {
        val step = if (moves && walked > 0.01f && walked < 0.99f) sin(walked * 56) else 0f
        canvas.save()
        canvas.translate(crossingX, 600 + walked * 146)
        canvas.scale(0.92f + walked * 0.3f, 0.92f + walked * 0.3f)
        fill.color = 0x40000000
        canvas.drawOval(-20f, -5f, 20f, 5f, fill)
        canvas.translate(0f, -abs(step) * 4)
        fill.color = 0xFF22333B.toInt()
        canvas.drawRect(-9f, -36f, -1f, -2 - max(0f, step) * 9, fill)
        canvas.drawRect(1f, -36f, 9f, -2 - max(0f, -step) * 9, fill)
        walker.draw(canvas)
        canvas.restore()
    }

    private fun drawCar(canvas: Canvas) {
        canvas.save()
        canvas.translate(x - CAR_HALF, 578f)
        shadow(canvas, 2f, 125f, 258f)
        canvas.drawPath(beamShape, beam)
        canvas.save()
        canvas.rotate(lean, CAR_HALF, 104f)
        car.draw(canvas)
        if (braking) {
            canvas.drawCircle(10f, 72f, 46f, glow)
            fill.color = 0xFFFF4B33.toInt()
            canvas.drawRoundRect(5f, 61f, 18f, 83f, 5f, 5f, fill)
        }
        canvas.restore()
        for (axle in listOf(63f, 200f)) {
            canvas.save()
            canvas.translate(axle, 102f)
            canvas.rotate(Math.toDegrees(distance / 23.0).toFloat() % 360)
            wheel.draw(canvas)
            canvas.restore()
        }
        canvas.restore()
    }

    private fun draw(canvas: Canvas, layer: Layer, left: Float, right: Float) {
        val bitmap = layer.bitmap ?: return
        var at = left - (left + distance * layer.parallax).mod(TILE.toFloat())
        while (at < right) {
            canvas.save()
            canvas.translate(at, layer.top)
            canvas.scale(TILE.toFloat() / bitmap.width, layer.heightUnits.toFloat() / bitmap.height)
            canvas.drawBitmap(bitmap, 0f, 0f, picture)
            canvas.restore()
            at += TILE
        }
    }

    private fun band(canvas: Canvas, color: Int, left: Float, top: Float, right: Float, bottom: Float) {
        fill.color = colors.getValue(color)
        canvas.drawRect(left, top, right, bottom, fill)
    }

    private fun shadow(canvas: Canvas, left: Float, middle: Float, right: Float) {
        fill.color = 0x38000000
        canvas.drawOval(left, middle - 8, right, middle + 8, fill)
    }

    private fun withAlpha(color: Int, part: Float) =
        Color.argb((Color.alpha(color) * part).toInt(), Color.red(color), Color.green(color), Color.blue(color))
}
