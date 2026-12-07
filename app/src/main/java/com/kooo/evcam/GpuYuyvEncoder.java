package com.kooo.evcam;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Single-lane GPU YUYV->RGB renderer feeding a MediaCodec input Surface. */
final class GpuYuyvEncoder {
    private static final String TAG = "GpuYuyvEncoder";

    private static final String VERTEX =
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main(){ gl_Position=aPos; vTex=aTex; }\n";

    private static final String FRAGMENT =
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform sampler2D uOverlay;\n" +
            "uniform vec2 uResolution;\n" +
            "uniform vec4 uOverlayRect;\n" +
            "uniform float uHasOverlay;\n" +
            "void main(){\n" +
            "  vec4 p = texture2D(uTex, vec2(vTex.x, 1.0 - vTex.y));\n" +
            "  float y = mod(floor(gl_FragCoord.x), 2.0) < 0.5 ? p.r : p.b;\n" +
            "  float u = p.g - 128.0/255.0;\n" +
            "  float v = p.a - 128.0/255.0;\n" +
            "  float yy = (y - 16.0/255.0) * 1.164;\n" +
            "  vec3 rgb = vec3(yy + 1.596*v, yy - 0.391*u - 0.813*v, yy + 2.018*u);\n" +
            "  rgb = clamp(rgb, 0.0, 1.0);\n" +
            "  if (uHasOverlay > 0.5) {\n" +
            "    vec2 pos = vec2(gl_FragCoord.x, uResolution.y - gl_FragCoord.y);\n" +
            "    if (pos.x >= uOverlayRect.x && pos.x < uOverlayRect.x + uOverlayRect.z &&\n" +
            "        pos.y >= uOverlayRect.y && pos.y < uOverlayRect.y + uOverlayRect.w) {\n" +
            "      vec2 ouv = (pos - uOverlayRect.xy) / vec2(uOverlayRect.z, uOverlayRect.w);\n" +
            // 水印位图由 GLUtils 按 top-down 上传；pos 已转换成左上角坐标，
            // 不能再翻转 Y，否则文字会上下倒置（GPU 直送路径）。
            "      vec4 o = texture2D(uOverlay, ouv);\n" +
            "      rgb = mix(rgb, o.rgb, o.a);\n" +
            "    }\n" +
            "  }\n" +
            "  gl_FragColor = vec4(rgb, 1.0);\n" +
            "}\n";

    private final int width;
    private final int height;
    private final ByteBuffer upload;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig config;

    private int program;
    private int aPos;
    private int aTex;
    private int uTex;
    private int uOverlay;
    private int uResolution;
    private int uOverlayRect;
    private int uHasOverlay;
    private int yuyvTexture;
    private boolean yuyvTextureAllocated;
    private int overlayTexture;
    private FloatBuffer vertexBuffer;
    private FloatBuffer texBuffer;

    private Bitmap overlayBitmap;
    private int overlayW;
    private int overlayH;
    private int overlayX;
    private int overlayY;
    private long overlaySecond = -1;
    private long frameCount;
    private boolean loggedCurrent;

    GpuYuyvEncoder(Surface surface, int width, int height) throws Exception {
        this.width = width;
        this.height = height;
        this.upload = ByteBuffer.allocateDirect(width * height * 2)
                .order(ByteOrder.nativeOrder());
        initEgl(surface);
        initGl();
    }

    private void initEgl(Surface surface) throws Exception {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }
        int[] attrib = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attrib, 0, configs, 0, 1, count, 0)
                || count[0] == 0) {
            throw new IllegalStateException("eglChooseConfig failed");
        }
        config = configs[0];
        int[] ctxAttrib = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttrib, 0);
        if (context == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext failed");
        int[] surfAttrib = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, surfAttrib, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("eglCreateWindowSurface failed err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
        }
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            throw new IllegalStateException("eglMakeCurrent failed");
        }
    }

    private void initGl() throws Exception {
        program = link(VERTEX, FRAGMENT);
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTex = GLES20.glGetUniformLocation(program, "uTex");
        uOverlay = GLES20.glGetUniformLocation(program, "uOverlay");
        uResolution = GLES20.glGetUniformLocation(program, "uResolution");
        uOverlayRect = GLES20.glGetUniformLocation(program, "uOverlayRect");
        uHasOverlay = GLES20.glGetUniformLocation(program, "uHasOverlay");

        vertexBuffer = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f);
        texBuffer = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f);

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        yuyvTexture = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuyvTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        GLES20.glGenTextures(1, tex, 0);
        overlayTexture = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glViewport(0, 0, width, height);
    }

    void render(byte[] yuyv, long ptsUs, TimeWatermark.Overlay overlay) {
        if (yuyv == null || yuyv.length < width * height * 2) return;
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            if (!loggedCurrent) {
                loggedCurrent = true;
                AppLog.w(TAG, "eglMakeCurrent failed err=0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            return;
        }

        upload.clear();
        upload.put(yuyv, 0, width * height * 2);
        upload.position(0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuyvTexture);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        if (!yuyvTextureAllocated) {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    width / 2, height, 0, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, upload);
            yuyvTextureAllocated = true;
        } else {
            // 尺寸固定，后续用 subImage 更新，避免每帧重新分配纹理存储。
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0,
                    width / 2, height, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, upload);
        }
        int errUpload = GLES20.glGetError();
        if (frameCount < 3) {
            AppLog.i(TAG, "gpu upload err=0x" + Integer.toHexString(errUpload));
        }

        boolean hasOverlay = false;
        if (overlay != null && overlay.pixels != null
                && overlay.width > 0 && overlay.height > 0) {
            if (overlay.second != overlaySecond || overlayBitmap == null
                    || overlayBitmap.getWidth() != overlay.width
                    || overlayBitmap.getHeight() != overlay.height) {
                overlaySecond = overlay.second;
                overlayW = overlay.width;
                overlayH = overlay.height;
                overlayX = overlay.x;
                overlayY = overlay.y;
                if (overlayBitmap != null) overlayBitmap.recycle();
                overlayBitmap = Bitmap.createBitmap(overlay.pixels, overlayW, overlayH,
                        Bitmap.Config.ARGB_8888);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexture);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlayBitmap, 0);
            }
            hasOverlay = true;
        }

        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuyvTexture);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexture);
        GLES20.glUniform1i(uOverlay, 1);
        GLES20.glUniform2f(uResolution, width, height);
        GLES20.glUniform1f(uHasOverlay, hasOverlay ? 1f : 0f);
        if (hasOverlay) {
            GLES20.glUniform4f(uOverlayRect, overlayX, overlayY, overlayW, overlayH);
        }

        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        int errDraw = GLES20.glGetError();
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);

        EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsUs * 1000L);
        boolean swapped = EGL14.eglSwapBuffers(display, eglSurface);
        if (frameCount < 3) {
            AppLog.i(TAG, "gpu frame=" + frameCount + " pts=" + ptsUs
                    + " drawErr=0x" + Integer.toHexString(errDraw)
                    + " swap=" + swapped + " eglErr=0x"
                    + Integer.toHexString(EGL14.eglGetError())
                    + " glErr=0x" + Integer.toHexString(GLES20.glGetError()));
        }
        frameCount++;
    }

    void release() {
        try {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
        } catch (Throwable ignored) {
        }
        try {
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface);
        } catch (Throwable ignored) {
        }
        try {
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        } catch (Throwable ignored) {
        }
        try {
            if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display);
        } catch (Throwable ignored) {
        }
        eglSurface = EGL14.EGL_NO_SURFACE;
        context = EGL14.EGL_NO_CONTEXT;
        display = EGL14.EGL_NO_DISPLAY;
        if (overlayBitmap != null) {
            overlayBitmap.recycle();
            overlayBitmap = null;
        }
    }

    private static FloatBuffer floats(float... values) {
        FloatBuffer b = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(values).position(0);
        return b;
    }

    private static int link(String vertexSrc, String fragmentSrc) throws Exception {
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertexSrc);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSrc);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new IllegalStateException("program link failed: " + log);
        }
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return p;
    }

    private static int compile(int type, String src) throws Exception {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(s);
            GLES20.glDeleteShader(s);
            throw new IllegalStateException("shader compile failed: " + log);
        }
        return s;
    }
}
