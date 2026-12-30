// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Every extra Multiview screen drawn by the GPU into one translucent Surface: one GL thread,
 * one context, one layer for the compositor. The X1's video composer, which would otherwise
 * merge the extra video planes, skips the hardware deinterlacer and paces them unevenly.
 * Here each screen is a texture; interlaced pictures are deinterlaced by blending each line
 * with the next (the other field). Drawing happens once per display frame, only when a
 * screen has a new picture.
 */
final class MultiviewCanvas {
    private static final String TAG = "X1Canvas";

    private static final String VERTEX =
            "attribute vec2 aPos;\n" +
            "uniform vec4 uRect;\n" +             // left, top, right, bottom in 0..1, top-down
            "uniform mat4 uTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  vec2 p = mix(uRect.xy, uRect.zw, aPos);\n" +
            "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);\n" +
            "  vTex = (uTex * vec4(aPos.x, 1.0 - aPos.y, 0.0, 1.0)).xy;\n" +
            "}\n";
    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uImage;\n" +
            "uniform float uLine;\n" +             // One source line in texture units; 0 = progressive.
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  vec4 c = texture2D(uImage, vTex);\n" +
            "  if (uLine > 0.0) c = 0.5 * (c + texture2D(uImage, vTex + vec2(0.0, uLine)));\n" +
            "  gl_FragColor = vec4(c.rgb, 1.0);\n" +
            "}\n";

    /** One screen: its decoder Surface and how to draw it. */
    final class Slot implements SurfaceTexture.OnFrameAvailableListener {
        final int view;
        volatile boolean interlaced;
        volatile int codedHeight = 480;
        volatile float left, top, right, bottom;   // Where on the canvas (0..1); empty = hidden
        SurfaceTexture texture;
        Surface surface;
        int textureId;
        boolean fresh, shown;
        final float[] matrix = new float[16];

        Slot(int view) { this.view = view; }

        void setInterlaced(boolean b) {
            if (b != interlaced) Log.i(TAG, "view " + view + (b ? ": interlaced, deinterlacing" : ": progressive"));
            interlaced = b;
        }

        void setCodedHeight(int h) { if (h > 0) codedHeight = h; }

        @Override public void onFrameAvailable(SurfaceTexture st) {
            fresh = true;
            schedule();
        }
    }

    private final HandlerThread thread;
    private final Handler handler;
    private final Surface output;
    private final Slot[] slots = new Slot[Engine.VIEWS + 1];
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private int program, aPos, uRect, uTex, uLine;
    private FloatBuffer quad;
    private boolean ok, scheduled, layoutChanged = true;
    private volatile boolean released;

    MultiviewCanvas(Surface output) {
        this.output = output;
        thread = new HandlerThread("X1 Multiview canvas", android.os.Process.THREAD_PRIORITY_DISPLAY);
        thread.start();
        handler = new Handler(thread.getLooper());
        ok = call(() -> { setUp(); return true; }, false);
    }

    boolean ok() { return ok; }

    /** A screen's decoder Surface, created on first use. */
    Slot open(int view) {
        return call(() -> {
            Slot s = slots[view];
            if (s != null) return s;
            s = new Slot(view);
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            s.textureId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, s.textureId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            s.texture = new SurfaceTexture(s.textureId);
            s.texture.setOnFrameAvailableListener(s, handler);
            s.surface = new Surface(s.texture);
            slots[view] = s;
            return s;
        }, null);
    }

    /** Frees a screen's texture; its area goes clear. */
    void close(int view) {
        call(() -> {
            Slot s = slots[view];
            slots[view] = null;
            if (s != null) {
                s.surface.release();
                s.texture.release();
                GLES20.glDeleteTextures(1, new int[]{s.textureId}, 0);
            }
            layoutChanged = true;
            schedule();
            return true;
        }, false);
    }

    /** Where a screen's picture goes, as fractions of the canvas (already fitted to its aspect). */
    void place(int view, float l, float t, float r, float b) {
        handler.post(() -> {
            Slot s = slots[view];
            if (s == null) return;
            if (s.left != l || s.top != t || s.right != r || s.bottom != b) {
                s.left = l; s.top = t; s.right = r; s.bottom = b;
                layoutChanged = true;
                schedule();
            }
        });
    }

    void release() {
        if (released) return;
        released = true;
        call(() -> { tearDown(); return true; }, false);
        thread.quitSafely();
    }

    // Draw at the next display frame, once, however many screens have new pictures.
    private void schedule() {
        if (scheduled || released) return;
        scheduled = true;
        Choreographer.getInstance().postFrameCallback(n -> { scheduled = false; draw(); });
    }

    private void draw() {
        if (released || window == EGL14.EGL_NO_SURFACE) return;
        boolean any = layoutChanged;
        for (Slot s : slots) {
            if (s == null || !s.fresh) continue;
            s.fresh = false;
            try {
                s.texture.updateTexImage();
                s.texture.getTransformMatrix(s.matrix);
                s.shown = true;
                any = true;
            } catch (Exception e) { Log.w(TAG, "updateTexImage", e); }
        }
        if (!any) return;
        layoutChanged = false;
        int[] size = new int[2];
        EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0);
        EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1);
        GLES20.glViewport(0, 0, size[0], size[1]);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glEnableVertexAttribArray(aPos);
        for (Slot s : slots) {
            if (s == null || !s.shown || s.right <= s.left || s.bottom <= s.top) continue;
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, s.textureId);
            GLES20.glUniform4f(uRect, s.left, s.top, s.right, s.bottom);
            GLES20.glUniformMatrix4fv(uTex, 1, false, s.matrix, 0);
            GLES20.glUniform1f(uLine, s.interlaced ? 1f / s.codedHeight : 0f);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        EGL14.eglSwapBuffers(display, window);
    }

    private void setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw new RuntimeException("eglInitialize");
        int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0) throw new RuntimeException("eglChooseConfig");
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext");
        window = EGL14.eglCreateWindowSurface(display, configs[0], output, new int[]{EGL14.EGL_NONE}, 0);
        if (window == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface");
        if (!EGL14.eglMakeCurrent(display, window, window, context)) throw new RuntimeException("eglMakeCurrent");
        EGL14.eglSwapInterval(display, 1);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(program));
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        uRect = GLES20.glGetUniformLocation(program, "uRect");
        uTex = GLES20.glGetUniformLocation(program, "uTex");
        uLine = GLES20.glGetUniformLocation(program, "uLine");
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uImage"), 0);
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{0, 1, 1, 1, 0, 0, 1, 0}).position(0);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        EGL14.eglSwapBuffers(display, window);
    }

    private static int shader(int type, String source) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private void tearDown() {
        for (int i = 0; i < slots.length; i++) {
            Slot s = slots[i];
            slots[i] = null;
            if (s != null) { s.surface.release(); s.texture.release(); }
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        }
        window = EGL14.EGL_NO_SURFACE;
        context = EGL14.EGL_NO_CONTEXT;
        display = EGL14.EGL_NO_DISPLAY;
    }

    private interface Task<T> { T run() throws Exception; }

    // Runs on the GL thread and waits; failures log and return the fallback.
    private <T> T call(Task<T> task, T fallback) {
        if (Thread.currentThread() == thread) {
            try { return task.run(); } catch (Exception e) { Log.w(TAG, "gl", e); return fallback; }
        }
        Object[] box = {fallback};
        CountDownLatch done = new CountDownLatch(1);
        if (!handler.post(() -> {
            try { box[0] = task.run(); } catch (Throwable e) { Log.w(TAG, "gl", e); }
            done.countDown();
        })) return fallback;
        try { done.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        @SuppressWarnings("unchecked") T r = (T) box[0];
        return r;
    }
}
