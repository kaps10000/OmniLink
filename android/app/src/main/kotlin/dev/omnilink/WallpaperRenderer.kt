package dev.omnilink

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaPlayer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.compose.ui.graphics.Color
import dev.omnilink.ui.Veil
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** How far the picture moves as the phone tilts, as a part of the screen; zoomed in by as much, so no edge shows. */
private const val DEPTH = 0.03f
private const val FADE_MS = 700f
/** Between frames of the mist: 30 a second is smooth for something this slow. */
private const val FRAME_MS = 33L
/** Longest side of a decoded still: the largest texture every GPU of Android 10 and later takes. */
private const val MAX_TEXTURE = 4096

/** The part of a picture (0 to 1 both ways, from the top left, after any turn) that a screen shows. */
data class Crop(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * Fills a [screenW] x [screenH] screen with a [w] x [h] picture, turned a quarter clockwise first if [side]: cropped,
 * never stretched. [x] says which part shows where there is a choice; [zoom] over 1 leaves room to move.
 */
fun crop(w: Int, h: Int, screenW: Int, screenH: Int, side: Boolean, x: Float, zoom: Float = 1f): Crop {
    val (cw, ch) = if (side) h to w else w to h
    val scale = maxOf(screenW / cw.toFloat(), screenH / ch.toFloat()) * zoom
    val width = screenW / (cw * scale)
    val height = screenH / (ch * scale)
    // A turned picture's length runs down the screen, so there the choice is up or down.
    val across = if (side) 0.5f else x
    val down = if (side) x else 0.5f
    return Crop((1 - width) * across, (1 - height) * down, width, height)
}

/**
 * How much of a picture's light to let through a veil that leaves [room] for it: a dark one keeps all of it, a bright
 * one, [level] on average, is brought down until its own light and shade fit.
 */
fun exposure(room: Float, level: Float): Float = (0.8f * room / level.coerceAtLeast(0.01f)).coerceIn(minOf(room, 1f), 1f)

/**
 * Draws a [Scene] on a surface with OpenGL: the still, or its loop once that plays, fitted by its [Look], shifted a
 * little as the phone tilts, with drifting mist, toned down by a [Veil] behind text. Everything runs on its own
 * thread; [detach] waits for it, as a surface must not be drawn on once it is gone. Holds still in battery saver and
 * with animations turned off, and does nothing while not [play]ing.
 */
class WallpaperRenderer(private val context: Context) {
    private val thread = HandlerThread("wallpaper").apply { start() }
    private val handler = Handler(thread.looper)

    // All of it touched on the thread only.
    private var scene: Scene? = null
    private var veil: Veil? = null
    private var playing = false
    private var moving = false
    private var gl: Gl? = null
    private var still: Picture? = null
    private var video: Video? = null
    private var born = 0L
    private var frameDue = false
    private val tilt = Tilt(context, handler) { if (video?.ready != true) frame() }

    /** Draws on [surface] from now on, or at its new size. */
    fun attach(surface: Surface, width: Int, height: Int) = post {
        val current = gl
        if (current != null && current.surface === surface) {
            current.width = width
            current.height = height
            return@post frame()
        }
        release()
        gl = Gl(surface, width, height)
        load()
    }

    /** The surface is going away. */
    fun detach() {
        val done = CountDownLatch(1)
        if (handler.post { try { release() } finally { done.countDown() } }) done.await(2, TimeUnit.SECONDS)
    }

    fun show(scene: Scene?, veil: Veil?) = post {
        val old = this.scene
        this.scene = scene
        this.veil = veil
        // The look and the veil only change how it is drawn.
        if (gl != null && (old?.still != scene?.still || old?.loop != scene?.loop)) load() else frame()
    }

    fun play(visible: Boolean) = post {
        playing = visible
        settle()
        frame()
    }

    fun close() {
        detach()
        thread.quitSafely()
    }

    private fun post(block: () -> Unit) {
        handler.post {
            // A device whose GL gives up must lose its wallpaper, not the app.
            try {
                block()
            } catch (e: RuntimeException) {
                Log.w("OmniLink", "the wallpaper cannot be drawn", e)
                release()
            }
        }
    }

    /** Starts or stops what moves, as battery saver and the animation setting allow. */
    private fun settle() {
        listen(playing && gl != null)
        moving = playing && gl != null && scene != null && ValueAnimator.areAnimatorsEnabled() &&
            !context.getSystemService(PowerManager::class.java).isPowerSaveMode
        video?.play(moving)
        if (moving) tilt.start() else tilt.stop()
    }

    private val saver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            settle()
            frame()
        }
    }
    private var listening = false

    /** Battery saver turning on or off counts at once, while on screen. */
    private fun listen(on: Boolean) {
        if (on == listening) return
        listening = on
        if (on) context.registerReceiver(saver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), null, handler)
        else context.unregisterReceiver(saver)
    }

    private fun load() {
        video?.release()
        video = null
        still?.release()
        still = null
        val scene = scene
        val gl = gl
        if (scene != null && gl != null) {
            still = scene.still?.let { file ->
                runCatching { Picture(decode(file, gl.width, gl.height)) }
                    .onFailure { Log.w("OmniLink", "cannot read the wallpaper", it) }.getOrNull()
            }
            video = scene.loop?.let { Video(it, handler, still == null) { frame() } }
            born = SystemClock.elapsedRealtime()
        }
        settle()
        frame()
    }

    private fun release() {
        listen(false)
        frameDue = false
        handler.removeCallbacksAndMessages(FRAME)
        tilt.stop()
        moving = false
        video?.release()
        video = null
        still?.release()
        still = null
        gl?.release()
        gl = null
    }

    /** Draws soon, once however often it is asked for. */
    private fun frame(delay: Long = 0) {
        if (frameDue || gl == null) return
        frameDue = true
        handler.postAtTime({
            frameDue = false
            try {
                draw()
            } catch (e: RuntimeException) {
                Log.w("OmniLink", "the wallpaper cannot be drawn", e)
                release()
            }
        }, FRAME, SystemClock.uptimeMillis() + delay)
    }

    private fun draw() {
        val gl = gl ?: return
        if (!playing) return
        val now = SystemClock.elapsedRealtime()
        val scene = scene
        val video = video
        video?.update()
        val (w, h) = when {
            scene == null -> 0 to 0
            video?.ready == true -> video.width to video.height
            still != null -> still!!.width to still!!.height
            else -> 0 to 0
        }
        GLES20.glViewport(0, 0, gl.width, gl.height)
        val ink = veil?.ink ?: Color.Black
        GLES20.glClearColor(ink.red, ink.green, ink.blue, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val fade = if (moving) ((now - born) / FADE_MS).coerceIn(0f, 1f) else 1f
        val mist = scene != null && scene.look.mist && scene.loop == null
        if (scene != null && w > 0) {
            val onVideo = video?.ready == true
            val program = if (onVideo) gl.video else gl.picture
            program.draw(
                texture = if (onVideo) video!!.texture else still!!.texture,
                matrix = if (onVideo) video!!.matrix else IDENTITY,
                crop = crop(w, h, gl.width, gl.height, scene.look.side, scene.look.x, 1 + 2 * DEPTH),
                side = scene.look.side,
                aspect = gl.height / gl.width.toFloat(),
                tiltX = if (moving) tilt.x else 0f,
                tiltY = if (moving) tilt.y else 0f,
                // Even a still one has its mist; it just does not drift.
                mist = if (mist) 1f else 0f,
                haze = still?.haze ?: Color.White,
                time = if (moving) (now - born) / 1000f else 0f,
                fade = fade,
                veil = veil,
                exposure = veil?.let { v -> exposure(v.room, still?.let { if (v.light) 1 - it.low else it.high } ?: 0.5f) } ?: 1f,
            )
        }
        gl.swap()
        if (moving && (fade < 1f || mist)) frame(if (fade < 1f) 16 else FRAME_MS)
    }

    private companion object {
        val FRAME = Any()
        val IDENTITY = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    }
}

/** The still, no larger than the screen needs. */
// ponytail: keeps the parts beside the screen too (about 40 MB on the GPU for a 4K one), so dragging the crop is instant.
private fun decode(file: File, screenW: Int, screenH: Int): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val (w, h) = info.size.width to info.size.height
        // Enough to fill the screen either way up.
        val scale = minOf(1f, maxOf(screenW, screenH) / minOf(w, h).toFloat(), MAX_TEXTURE / maxOf(w, h).toFloat())
        decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
    }

private class Picture(bitmap: Bitmap) {
    val width = bitmap.width
    val height = bitmap.height
    /** The colour of its brighter parts, for mist that belongs to it. */
    val haze: Color
    /** The mean of each point's strongest and weakest channel. */
    val high: Float
    val low: Float
    val texture: Int

    init {
        val small = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
        val pixels = IntArray(256).also { small.getPixels(it, 0, 16, 0, 0, 16, 16) }
        high = pixels.map(::Color).map { maxOf(it.red, it.green, it.blue) }.average().toFloat()
        low = pixels.map(::Color).map { minOf(it.red, it.green, it.blue) }.average().toFloat()
        val bright = pixels.map(::Color).sortedByDescending { it.red + it.green + it.blue }.take(64)
        haze = Color(bright.map { it.red }.average().toFloat(), bright.map { it.green }.average().toFloat(), bright.map { it.blue }.average().toFloat())
        texture = newTexture(GLES20.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
        check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "no room for the picture" }
    }

    fun release() = GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
}

/** The loop, playing without sound into a texture. [alone] without a still: then its first frame shows even when nothing may move. */
private class Video(file: File, handler: Handler, private val alone: Boolean, onFrame: () -> Unit) {
    val texture = newTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
    val matrix = FloatArray(16)
    var width = 0
        private set
    var height = 0
        private set
    /** Its first frame is on the texture. */
    var ready = false
        private set
    private var fresh = false
    private var prepared = false
    private var play = false
    private val frames = SurfaceTexture(texture)
    private val surface = Surface(frames)
    private val player = MediaPlayer()

    init {
        frames.setOnFrameAvailableListener({
            fresh = true
            onFrame()
        }, handler)
        // Created on the handler's thread, so its callbacks come there too.
        player.setOnPreparedListener {
            prepared = true
            width = it.videoWidth
            height = it.videoHeight
            if (play || alone) it.start()
        }
        player.setOnErrorListener { _, what, extra ->
            Log.w("OmniLink", "cannot play the wallpaper ($what, $extra)")
            prepared = false
            ready = false
            onFrame()
            true
        }
        try {
            player.setDataSource(file.path)
            player.setSurface(surface)
            player.isLooping = true
            player.setVolume(0f, 0f)
            player.prepareAsync()
        } catch (e: java.io.IOException) {
            Log.w("OmniLink", "cannot play the wallpaper", e)
        }
    }

    fun play(on: Boolean) {
        play = on
        if (!prepared) return
        if (on) player.start() else if (player.isPlaying && (ready || !alone)) player.pause()
    }

    fun update() {
        if (!fresh) return
        fresh = false
        frames.updateTexImage()
        frames.getTransformMatrix(matrix)
        ready = width > 0
        if (!play && prepared && player.isPlaying) player.pause()
    }

    fun release() {
        player.release()
        surface.release()
        frames.release()
        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    }
}

/** How the phone is tilted from the way it is usually held just now, -1 to 1 both ways. */
private class Tilt(context: Context, private val handler: Handler, private val onChange: () -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private var on = false
    private var restX = Float.NaN
    private var restY = Float.NaN
    private var drawnX = 0f
    private var drawnY = 0f
    var x = 0f
        private set
    var y = 0f
        private set

    fun start() {
        if (on || gravity == null) return
        on = sensors.registerListener(this, gravity, FRAME_MS.toInt() * 1000, handler)
    }

    fun stop() {
        if (on) sensors.unregisterListener(this)
        on = false
        restX = Float.NaN
    }

    override fun onSensorChanged(event: SensorEvent) {
        val (gx, gy) = event.values
        if (restX.isNaN()) {
            restX = gx
            restY = gy
        }
        // What it returns to follows the hand over a few seconds; the movement itself is smoothed over a few frames.
        restX += (gx - restX) * 0.01f
        restY += (gy - restY) * 0.01f
        x += (((gx - restX) / 4f).coerceIn(-1f, 1f) - x) * 0.15f
        y += (((gy - restY) / 4f).coerceIn(-1f, 1f) - y) * 0.15f
        if (kotlin.math.abs(x - drawnX) + kotlin.math.abs(y - drawnY) < 0.01f) return
        drawnX = x
        drawnY = y
        onChange()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

private fun newTexture(target: Int): Int {
    val id = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
    GLES20.glBindTexture(target, id)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    return id
}

/** An OpenGL context drawing on [surface], current on the thread that made it. */
private class Gl(val surface: Surface, var width: Int, var height: Int) {
    // Never terminated: the display is the whole process's, the app's own windows included.
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: EGLContext
    private val window: EGLSurface
    val picture: Program
    val video: Program

    init {
        check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "no EGL" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, IntArray(1), 0) && configs[0] != null) { "no EGL config" }
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no EGL context" }
        window = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context)) { "no EGL surface" }
        picture = Program(external = false)
        video = Program(external = true)
    }

    fun swap() {
        check(EGL14.eglSwapBuffers(display, window)) { "the surface is gone" }
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, window)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}

private const val VERTEX = """
attribute vec2 at;
varying vec2 screen;
void main() {
    screen = vec2(at.x * 0.5 + 0.5, 0.5 - at.y * 0.5);
    gl_Position = vec4(at, 0.0, 1.0);
}
"""

/** `pick` reads the picture at a point counted from its top left. */
private const val PICTURE = """
precision highp float;
uniform sampler2D picture;
vec3 pick(vec2 p) { return texture2D(picture, p).rgb; }
"""

private const val VIDEO = """#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES picture;
uniform mat4 matrix;
vec3 pick(vec2 p) { return texture2D(picture, (matrix * vec4(p.x, 1.0 - p.y, 0.0, 1.0)).xy).rgb; }
"""

private const val FRAGMENT = """
varying vec2 screen;
uniform vec4 crop;
uniform vec2 tilt;
uniform float side;
uniform float aspect;
uniform float mist;
uniform vec3 haze;
uniform float time;
uniform float fade;
uniform vec3 ink;
uniform vec2 veil; // the room a channel has (0: no veil), and 1 from black, -1 from white
uniform float exposure;

float hash(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}
float noise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}
float cloud(vec2 p) {
    return noise(p) * 0.57 + noise(p * 2.03 + 17.0) * 0.29 + noise(p * 4.01 + 31.0) * 0.14;
}
void main() {
    vec2 p = crop.xy + (screen + tilt * $DEPTH) * crop.zw;
    vec3 c = pick(side > 0.5 ? vec2(p.y, 1.0 - p.x) : p);
    if (mist > 0.0) {
        // Two banks, stretched along the ground; the near one is faster and moves more with the phone.
        vec2 q = vec2(screen.x, screen.y * aspect * 2.2);
        float far = smoothstep(0.42, 0.85, cloud(q * 1.6 + vec2(time * 0.018, 0.0) + tilt * 0.08));
        float near = smoothstep(0.46, 0.9, cloud(q * 2.3 + vec2(-time * 0.035, time * 0.004) + tilt * 0.25 + 9.0));
        float low = smoothstep(0.25, 0.75, screen.y);
        c = mix(c, haze, mist * (far * 0.45 * (0.35 + 0.65 * low) + near * 0.5 * low));
    }
    if (veil.x > 0.0) {
        // On the strongest channel alone, so no channel passes the limit and the hue stays. A light theme: the same, inverted.
        vec3 d = veil.y < 0.0 ? 1.0 - c : c;
        float top = max(max(d.r, d.g), max(d.b, 0.001));
        d *= veil.x * (1.0 - exp(-top * exposure / veil.x)) / top;
        c = veil.y < 0.0 ? 1.0 - d : d;
    }
    gl_FragColor = vec4(mix(ink, c, fade), 1.0);
}
"""

private class Program(private val external: Boolean) {
    private val id = GLES20.glCreateProgram()
    private val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).also { it.position(0) }

    init {
        attach(GLES20.GL_VERTEX_SHADER, VERTEX)
        attach(GLES20.GL_FRAGMENT_SHADER, (if (external) VIDEO else PICTURE) + FRAGMENT)
        GLES20.glLinkProgram(id)
        val ok = IntArray(1).also { GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, it, 0) }
        check(ok[0] == GLES20.GL_TRUE) { "shader: ${GLES20.glGetProgramInfoLog(id)}" }
    }

    private fun attach(type: Int, source: String) {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1).also { GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, it, 0) }
        check(ok[0] == GLES20.GL_TRUE) { "shader: ${GLES20.glGetShaderInfoLog(shader)}" }
        GLES20.glAttachShader(id, shader)
        GLES20.glDeleteShader(shader)
    }

    private fun at(name: String) = GLES20.glGetUniformLocation(id, name)

    fun draw(
        texture: Int, matrix: FloatArray, crop: Crop, side: Boolean, aspect: Float, tiltX: Float, tiltY: Float,
        mist: Float, haze: Color, time: Float, fade: Float, veil: Veil?, exposure: Float,
    ) {
        GLES20.glUseProgram(id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(at("picture"), 0)
        if (external) GLES20.glUniformMatrix4fv(at("matrix"), 1, false, matrix, 0)
        GLES20.glUniform4f(at("crop"), crop.x, crop.y, crop.width, crop.height)
        GLES20.glUniform1f(at("side"), if (side) 1f else 0f)
        GLES20.glUniform1f(at("aspect"), aspect)
        GLES20.glUniform2f(at("tilt"), tiltX, tiltY)
        GLES20.glUniform1f(at("mist"), mist)
        GLES20.glUniform3f(at("haze"), haze.red, haze.green, haze.blue)
        GLES20.glUniform1f(at("time"), time)
        GLES20.glUniform1f(at("fade"), fade)
        val ink = veil?.ink ?: Color.Black
        GLES20.glUniform3f(at("ink"), ink.red, ink.green, ink.blue)
        GLES20.glUniform2f(at("veil"), veil?.room ?: 0f, if (veil?.light == true) -1f else 1f)
        GLES20.glUniform1f(at("exposure"), exposure)
        val corner = GLES20.glGetAttribLocation(id, "at")
        GLES20.glEnableVertexAttribArray(corner)
        GLES20.glVertexAttribPointer(corner, 2, GLES20.GL_FLOAT, false, 0, corners)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
}
