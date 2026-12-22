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
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

// The scene is drawn in units of a 1280 x 800 frame, scaled to the view.
private const val CENTER = 640f
private const val BOTTOM = 780f
private const val TILE = 1600
private const val PER_PERCENT = 16f
private const val CAR_HALF = 130f
private const val FRAME_EDGE = 6f

/** Where the middle of the car is for a pedal position. */
internal fun carX(percent: Double): Float =
    (CENTER + (percent - (ACCEL_TARGET_MIN + ACCEL_TARGET_MAX) / 2.0).toFloat() * PER_PERCENT).coerceIn(390f, 900f)

/** The frame on the road holds the whole car exactly while the pedal is in the target band. */
internal val frameLeft = carX(ACCEL_TARGET_MIN.toDouble()) - CAR_HALF - FRAME_EDGE
internal val frameRight = carX(ACCEL_TARGET_MAX.toDouble()) + CAR_HALF + FRAME_EDGE

/** The learner's car behind a truck. The pedals drive both the speed of the road and the gap to the truck. */
class RoadSceneView(context: Context, attrs: AttributeSet) : View(context, attrs) {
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

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sky = Paint()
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
    private var x = carX(0.0)

    /** Pedal position in percent. */
    var accel = 0.0
        set(value) { if (field != value) { field = value; invalidate() } }
    var braking = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** A paused scene stands still where it was. */
    var running = true
        set(value) { if (field != value) { field = value; lastFrame = 0L; invalidate() } }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (width == 0 || height == 0) return
        // Upright screens have the pedals below the road, so it needs less room to the sides.
        scale = min(width / if (width > height) 1280f else 860f, height / 600f)
        sky.shader = LinearGradient(
            0f, BOTTOM - height / scale, 0f, 600f,
            context.getColor(R.color.scene_sky_top), context.getColor(R.color.scene_sky_bottom), Shader.TileMode.CLAMP,
        )
        clouds.top = max(80f, BOTTOM - height / scale)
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
        canvas.translate(-CENTER, -BOTTOM)
        val left = CENTER - width / 2f / scale
        val right = CENTER + width / 2f / scale
        val top = BOTTOM - height / scale

        canvas.drawRect(left, top, right, 602f, sky)
        fill.color = colors.getValue(R.color.scene_star)
        for (star in 0 until 24) {
            val across = star * 0.618f % 1 * (right - left)
            canvas.drawCircle(left + across, top + star * star * 0.37f % 1 * 300, 1f + star % 3 * 0.7f, fill)
        }
        fill.color = colors.getValue(R.color.scene_sun)
        canvas.drawCircle(min(right - 190, CENTER + 440), top + 110, 42f, fill)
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
        fill.color = withAlpha(colors.getValue(R.color.scene_target), 0.5f)
        canvas.drawRoundRect(frameLeft, 614f, frameRight, 736f, 14f, 14f, fill)
        canvas.drawPath(corners, outline)
        draw(canvas, roadside, left, right)

        val truckX = max(carX(ACCEL_TARGET_MAX.toDouble()) + CAR_HALF + 26, x + CAR_HALF + 20)
        shadow(canvas, truckX - 10, 700f, truckX + 310)
        canvas.translate(truckX, 572f)
        truck.draw(canvas)
        canvas.translate(-truckX, -572f)
        drawCar(canvas)

        band(canvas, R.color.scene_grass, left, 744f, right, BOTTOM)
        draw(canvas, grass, left, right)
        if (running && moves) postInvalidateOnAnimation()
    }

    private fun advance() {
        val seconds = if (lastFrame == 0L) 0f else ((drawingTime - lastFrame) / 1000f).coerceAtMost(0.05f)
        lastFrame = drawingTime
        if (!running) return
        if (!moves) {
            // Animations are off in the system settings: the position still informs, the rest stands still.
            x = carX(accel)
            return
        }
        val wanted = if (braking) 0f else min(accel, 45.0).toFloat() * 22
        val change = wanted - speed
        speed = follow(speed, wanted, if (braking) 7f else 3f, seconds)
        x = follow(x, carX(accel), 14f, seconds)
        lean = follow(lean, (-change / 90).coerceIn(-2f, 2.6f), 8f, seconds)
        distance = (distance + speed * seconds) % (TILE * 100)
    }

    /** Closes the gap to [target] at the same pace whatever the frame rate. */
    private fun follow(from: Float, target: Float, rate: Float, seconds: Float) = target + (from - target) * exp(-rate * seconds)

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
