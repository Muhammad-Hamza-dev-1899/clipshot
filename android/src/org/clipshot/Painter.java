package org.clipshot;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Stands between the phone's screen and the video encoder. Without it, the encoder would get every picture the moment it
 * appears; with it, a picture is passed on when there is room for one, and the same one can be passed on again.
 * Belongs to one thread; the handler is only told that there is a new picture.
 */
final class Painter {
    private static final int RECORDABLE = 0x3142; // EGL_RECORDABLE_ANDROID: works with a video encoder
    private static final String VERTEX = "attribute vec2 at; uniform mat4 turn; varying vec2 from;"
            + "void main() { gl_Position = vec4(at * 2.0 - 1.0, 0.0, 1.0); from = (turn * vec4(at, 0.0, 1.0)).xy; }";
    private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying highp vec2 from; uniform samplerExternalOES screen;"
            + "void main() { gl_FragColor = texture2D(screen, from); }";

    /** The phone's screen goes in here. */
    final Surface input;
    private final EGLDisplay display;
    private final EGLContext context;
    private final EGLConfig config;
    private final EGLSurface nowhere;
    private EGLSurface output;
    private final SurfaceTexture screen;
    private final FloatBuffer corners;
    private final float[] matrix = new float[16];
    private final int program;
    private int width, height;
    private boolean fresh, any; // a picture has arrived that hasn't been taken; one has been taken at all

    Painter(Handler handler) throws IOException {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2], count = new int[1];
        check(EGL14.eglInitialize(display, version, 0, version, 1), "start");
        EGLConfig[] configs = new EGLConfig[1];
        check(EGL14.eglChooseConfig(display, new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, RECORDABLE, 1,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE},
                0, configs, 0, 1, count, 0) && count[0] > 0, "configuration");
        config = configs[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        nowhere = EGL14.eglCreatePbufferSurface(display, config, new int[] {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        check(EGL14.eglMakeCurrent(display, nowhere, nowhere, context), "context");
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        check(linked[0] != 0, "program");
        int[] texture = new int[1];
        GLES20.glGenTextures(1, texture, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture[0]);
        for (int which : new int[] {GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER}) {
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, which, GLES20.GL_LINEAR);
        }
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        corners.put(new float[] {0, 0, 1, 0, 0, 1, 1, 1}).position(0);
        screen = new SurfaceTexture(texture[0]);
        screen.setOnFrameAvailableListener(s -> {
            synchronized (this) {
                fresh = true;
                notifyAll();
            }
        }, handler);
        input = new Surface(screen);
    }

    private static void check(boolean ok, String what) throws IOException {
        if (!ok) throw new IOException("graphics: " + what + " failed, " + Integer.toHexString(EGL14.eglGetError()));
    }

    private static int shader(int type, String text) throws IOException {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, text);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        check(ok[0] != 0, GLES20.glGetShaderInfoLog(s));
        return s;
    }

    /** From now on pictures of this size go to this encoder. Null: to none, before the encoder is closed. */
    void to(Surface encoder, int width, int height) throws IOException {
        check(EGL14.eglMakeCurrent(display, nowhere, nowhere, context), "context");
        if (output != null) EGL14.eglDestroySurface(display, output);
        output = null;
        if (encoder == null) return;
        if (width != this.width || height != this.height) { // the phone was turned: what there is would look stretched
            take(0);
            any = false;
        }
        this.width = width;
        this.height = height;
        screen.setDefaultBufferSize(width, height);
        output = EGL14.eglCreateWindowSurface(display, config, encoder, new int[] {EGL14.EGL_NONE}, 0);
        check(output != null && output != EGL14.EGL_NO_SURFACE, "encoder's surface");
        check(EGL14.eglMakeCurrent(display, output, output, context), "encoder's context");
    }

    /** Takes the newest picture of the screen. False when it hasn't changed for this long. */
    boolean take(long ms) {
        synchronized (this) {
            if (!fresh && ms > 0) {
                try {
                    wait(ms);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!fresh) return false;
            fresh = false;
        }
        screen.updateTexImage();
        screen.getTransformMatrix(matrix);
        return any = true;
    }

    /** False until the screen has been seen for the first time. */
    boolean any() { return any; }

    /** Passes the picture taken last to the encoder, as if at this time. */
    void draw(long nanos) throws IOException {
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(program);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "turn"), 1, false, matrix, 0);
        int at = GLES20.glGetAttribLocation(program, "at");
        GLES20.glEnableVertexAttribArray(at);
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, corners);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        EGLExt.eglPresentationTimeANDROID(display, output, nanos);
        check(EGL14.eglSwapBuffers(display, output), "drawing");
    }

    void close() {
        input.release();
        screen.release();
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (output != null) EGL14.eglDestroySurface(display, output);
        EGL14.eglDestroySurface(display, nowhere);
        EGL14.eglDestroyContext(display, context);
        EGL14.eglReleaseThread();
    }
}
