package com.blatant.music

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Draws an unpacked decoration offscreen to PNGs, outside the app (ColorOS freezes the app in the
 * background): `CLASSPATH=<base.apk> app_process /system/bin com.blatant.music.AioCli <dir> <out prefix>
 * [w h times switchAt]` from adb shell.
 */
object AioCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args[0])
        val prefix = args[1]
        val w = args.getOrNull(2)?.toInt() ?: 540
        val h = args.getOrNull(3)?.toInt() ?: 1200
        val times = (args.getOrNull(4) ?: "0.5,2,4").split(',').map { it.toFloat() }.sorted()
        val switchAt = args.getOrNull(5)?.toFloat() ?: -1f
        // MediaPlayer and SurfaceTexture send their events to the main looper
        // and MediaPlayer wants an application context: the system one, made on that looper
        Thread {
            Looper.prepareMainLooper()
            runCatching { Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null) }.onFailure { println("systemMain: $it") }
            Looper.loop()
        }.apply { isDaemon = true; start() }
        Thread.sleep(300)
        while (Looper.getMainLooper() == null) Thread.sleep(5)

        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        EGL14.eglInitialize(dpy, v, 0, v, 1)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
        val ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, surf, surf, ctx)

        val r = AioRenderer(AioPack(dir))
        r.playing = true
        r.duration = 200f
        r.shownAt = android.os.SystemClock.uptimeMillis()
        r.cover(cover(0), 1)
        val start = System.nanoTime()
        var next = 0
        var switched = false
        while (next < times.size) {
            val s = (System.nanoTime() - start) / 1e9f
            r.position = s
            if (switchAt >= 0 && !switched && s >= switchAt) { r.cover(cover(1), 1); switched = true }
            r.draw(w, h)
            GLES20.glFinish()
            if (s >= times[next]) {
                save(w, h, File("${prefix}_${"%.1f".format(times[next])}.png"))
                println("saved ${times[next]}")
                next++
            }
            Thread.sleep(20)
        }
        r.release()
        System.exit(0)
    }

    /** A stand-in album cover: a gradient with a white bar, easy to see turning. */
    private fun cover(k: Int): Bitmap {
        val b = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint()
        p.shader = LinearGradient(0f, 0f, 480f, 480f, if (k == 0) 0xFFE8A33D.toInt() else 0xFF3DB8E8.toInt(), if (k == 0) 0xFF8E2DE2.toInt() else 0xFF2DE28E.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 480f, 480f, p)
        p.shader = null
        p.color = 0xFFFFFFFF.toInt()
        c.drawRect(200f, 40f, 280f, 240f, p)
        return b
    }

    private fun save(w: Int, h: Int, f: File) {
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        b.copyPixelsFromBuffer(buf)
        val up = Bitmap.createBitmap(b, 0, 0, w, h, android.graphics.Matrix().apply { preScale(1f, -1f) }, false)
        f.outputStream().use { up.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
