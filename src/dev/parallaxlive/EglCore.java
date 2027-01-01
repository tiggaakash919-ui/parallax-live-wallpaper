package dev.parallaxlive;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.view.Surface;

/** Owns the EGL display, OpenGL ES 3.0 context and window surface of one render thread. */
final class EglCore {
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;
    private EGLConfig config;

    /** Creates the context on first use. Returns false when ES 3.0 is not available. */
    boolean createContext() {
        if (context != EGL14.EGL_NO_CONTEXT) return true;
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) return false;
        int[] attributes = {
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) return false;
        config = configs[0];
        int[] contextAttributes = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttributes, 0);
        return context != EGL14.EGL_NO_CONTEXT;
    }

    boolean createSurface(Surface window) {
        destroySurface();
        if (window == null || !window.isValid()) return false;
        int[] attributes = {EGL14.EGL_NONE};
        surface = EGL14.eglCreateWindowSurface(display, config, window, attributes, 0);
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
            surface = EGL14.EGL_NO_SURFACE;
            return false;
        }
        return makeCurrent();
    }

    boolean hasSurface() {
        return surface != EGL14.EGL_NO_SURFACE;
    }

    boolean makeCurrent() {
        return hasSurface() && EGL14.eglMakeCurrent(display, surface, surface, context);
    }

    boolean swap() {
        return EGL14.eglSwapBuffers(display, surface);
    }

    void destroySurface() {
        if (surface == EGL14.EGL_NO_SURFACE) return;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, surface);
        surface = EGL14.EGL_NO_SURFACE;
    }

    void release() {
        destroySurface();
        if (context != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(display, context);
            context = EGL14.EGL_NO_CONTEXT;
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            // The display is shared by the whole process (preview and live engines), so never terminate it.
            EGL14.eglReleaseThread();
            display = EGL14.EGL_NO_DISPLAY;
        }
    }
}
