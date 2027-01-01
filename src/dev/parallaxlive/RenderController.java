package dev.parallaxlive;

import android.app.KeyguardManager;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Drives one wallpaper engine from a dedicated render thread: scene selection, frame pacing, sensors,
 * power state and renderer fallback. Public methods may be called from the main thread; they post to
 * the render thread, which owns all mutable state.
 */
final class RenderController {
    private static final String TAG = "ParallaxLive";
    private static final long ACTIVE_FRAME_NS = 14_000_000L; // ~60 fps cap synced to display VSync
    private static final long REDUCED_FRAME_NS = 30_000_000L; // ~30 fps cap in reduced-motion / battery saver
    private static final int MAX_DRAW_FAILURES = 3;

    private final Context context;
    private final HandlerThread thread = new HandlerThread("parallax-render", android.os.Process.THREAD_PRIORITY_DISPLAY);
    private final Handler handler;

    // Everything below belongs to the render thread.
    private final RenderSettings settings = new RenderSettings();
    private final FrameState frame = new FrameState();
    private final Set<String> failedSources = new HashSet<>();
    private MotionController motion;
    private SceneRenderer renderer;
    private Choreographer choreographer;
    private SharedPreferences prefs;
    private PowerManager powerManager;
    private KeyguardManager keyguard;
    private DisplayManager displays;
    private SurfaceHolder holder;
    private String homeId;
    private String lockId;
    private int width, height;
    private int wallpaperFlags;
    private int drawFailures;
    private boolean keyguardLocked;
    private boolean visible, screenOff, powerSave, framePosted, attached, glUnavailable;
    private long lastRenderNs;
    private final long startMs = SystemClock.uptimeMillis();
    private long lastFrameMs = startMs;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            framePosted = false;
            if (!visible) return;
            long minNs = lowPower() ? REDUCED_FRAME_NS : ACTIVE_FRAME_NS;
            if (lastRenderNs == 0L || (frameTimeNanos - lastRenderNs) >= minNs) {
                lastRenderNs = frameTimeNanos;
                renderFrame();
            }
            scheduleNextFrame();
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            String action = intent != null ? intent.getAction() : null;
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                goToSleep();
            } else if (Intent.ACTION_USER_PRESENT.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                screenOff = false;
                readKeyguard();
                if (visible) {
                    motion.reset();
                    motion.register(lowPower());
                }
                drawNow();
            } else if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(action)) {
                readPowerSave();
                restartSensors();
            }
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                    // Preference callbacks arrive on the main thread.
                    handler.post(() -> onPreference(key));
                }
            };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {}

        @Override
        public void onDisplayRemoved(int displayId) {}

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY) readRotation();
        }
    };

    RenderController(Context context, int initialWallpaperFlags) {
        this.context = context;
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> init(initialWallpaperFlags));
    }

    private void init(int flags) {
        wallpaperFlags = flags;
        choreographer = Choreographer.getInstance();
        powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        keyguard = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        displays = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        prefs = context.getSharedPreferences(LiveService.PREFS_NAME, Context.MODE_PRIVATE);
        settings.load(prefs);
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        motion = new MotionController((SensorManager) context.getSystemService(Context.SENSOR_SERVICE),
                handler, settings);
        readPowerSave();
        readRotation();
        if (displays != null) displays.registerDisplayListener(displayListener, handler);
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(receiver, filter, null, handler);
        }
    }

    // ---- entry points from the engine (main thread) ----

    void surfaceChanged(SurfaceHolder surfaceHolder, int w, int h) {
        handler.post(() -> {
            holder = surfaceHolder;
            width = w;
            height = h;
            readRotation();
            readKeyguard();
            attach();
            drawNow();
        });
    }

    /** Blocks until one frame is on the surface, so the system never shows an empty wallpaper. */
    void redrawNow() {
        runAndWait(this::renderFrame);
    }

    /** Blocks until the render thread has let go of the surface, as SurfaceHolder.Callback requires. */
    void surfaceDestroyed() {
        runAndWait(() -> {
            stopFrameLoop();
            // A new surface starts clean: free the renderer and give OpenGL ES another chance.
            if (renderer != null) renderer.release();
            renderer = null;
            glUnavailable = false;
            drawFailures = 0;
            attached = false;
            holder = null;
        });
    }

    void visibilityChanged(boolean isVisible) {
        handler.post(() -> {
            visible = isVisible;
            stopFrameLoop();
            if (visible) {
                lastFrameMs = SystemClock.uptimeMillis();
                lastRenderNs = 0L;
                screenOff = powerManager != null && !powerManager.isInteractive();
                readPowerSave();
                readKeyguard();
                motion.reset();
                if (!screenOff) motion.register(lowPower());
                loadScenes();
                drawNow();
            } else {
                motion.unregister();
                drawLockPreview();
            }
        });
    }

    void wallpaperFlagsChanged(int flags) {
        handler.post(() -> {
            wallpaperFlags = flags;
            readKeyguard();
            loadScenes();
            drawNow();
        });
    }

    void offsetsChanged(float x, float step) {
        handler.post(() -> {
            motion.offsets(x, step);
            // Launcher offsets mean the home screen is showing, in case the unlock broadcast is late.
            if (keyguardLocked) readKeyguard();
        });
    }

    void touch(int action, float x) {
        handler.post(() -> motion.touch(action, x, width));
    }

    void command(String action) {
        handler.post(() -> {
            if ("android.wallpaper.goingtosleep".equals(action)) {
                goToSleep();
            } else if ("android.wallpaper.wakingup".equals(action)) {
                screenOff = false;
                readKeyguard();
                motion.wake(1f);
                if (visible) {
                    restartSensors();
                    drawNow();
                }
            } else if (WallpaperManager.COMMAND_TAP.equals(action)) {
                motion.wake(0.5f);
            }
        });
    }

    void destroy() {
        runAndWait(() -> {
            stopFrameLoop();
            motion.unregister();
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
            if (displays != null) displays.unregisterDisplayListener(displayListener);
            try {
                context.unregisterReceiver(receiver);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
            if (renderer != null) renderer.release();
            renderer = null;
            attached = false;
        });
        thread.quitSafely();
    }

    private void runAndWait(Runnable task) {
        CountDownLatch done = new CountDownLatch(1);
        if (!handler.post(() -> {
            try {
                task.run();
            } finally {
                done.countDown();
            }
        })) {
            return;
        }
        try {
            if (!done.await(3, TimeUnit.SECONDS)) Log.w(TAG, "render thread is slow to respond");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- render thread ----

    private void onPreference(String key) {
        boolean wasReduced = settings.reducedMotion;
        boolean wasGl = settings.gl;
        settings.load(prefs);
        if (wasReduced != settings.reducedMotion) restartSensors();
        if (wasGl != settings.gl) {
            glUnavailable = false;
            if (renderer != null) renderer.release();
            renderer = null;
            attached = false;
            attach();
        } else if (key == null
                || LiveService.PREF_HOME_SCENE.equals(key)
                || LiveService.PREF_LOCK_SCENE.equals(key)
                || LiveService.PREF_SCENES_REV.equals(key)) {
            if (LiveService.PREF_SCENES_REV.equals(key)) failedSources.clear();
            loadScenes();
        }
        drawNow();
    }

    /** Creates or re-binds the renderer, falling back to Canvas when OpenGL ES cannot be used. */
    private void attach() {
        if (holder == null || width <= 0 || height <= 0) return;
        if (renderer == null) {
            renderer = settings.gl && !glUnavailable ? new GlRenderer() : new CanvasRenderer();
            homeId = null;
            lockId = null;
        }
        attached = renderer.attach(holder, width, height);
        if (!attached && renderer instanceof GlRenderer) {
            fallBackToCanvas();
            return;
        }
        Log.i(TAG, "renderer: " + renderer.name() + " " + width + "x" + height);
        loadScenes();
    }

    private void fallBackToCanvas() {
        Log.w(TAG, "switching to the Canvas renderer");
        glUnavailable = true;
        if (renderer != null) renderer.release();
        renderer = new CanvasRenderer();
        homeId = null;
        lockId = null;
        drawFailures = 0;
        attached = holder != null && renderer.attach(holder, width, height);
        if (attached) loadScenes();
    }

    private void loadScenes() {
        if (!attached) return;
        try {
            homeId = loadSlot("home");
            lockId = loadSlot("lock");
        } catch (GlRenderer.GpuException e) {
            // The bundle is fine but the GPU path is not, so keep the scene and change renderer.
            Log.e(TAG, "GPU upload failed", e);
            fallBackToCanvas();
            return;
        }
        Set<String> keep = new HashSet<>();
        if (homeId != null) keep.add(homeId);
        if (lockId != null) keep.add(lockId);
        renderer.retain(keep);
    }

    /** Loads the scene chosen for a slot, falling back to the built-in one if it cannot be used. */
    private String loadSlot(String slot) {
        for (int attempt = 0; attempt < 2; attempt++) {
            LiveService.BundleSource source = resolveSource(slot);
            try {
                renderer.prepare(source);
                return source.identifier();
            } catch (GlRenderer.GpuException e) {
                throw e;
            } catch (Exception | OutOfMemoryError e) {
                Log.e(TAG, "failed loading " + slot + " from " + source.identifier(), e);
                if (!(source instanceof LiveService.FileBundleSource)) return null;
                failedSources.add(source.identifier());
            }
        }
        return null;
    }

    private LiveService.BundleSource resolveSource(String wanted) {
        boolean lock = wanted.equals("lock");
        String chosen = prefs.getString(lock ? LiveService.PREF_LOCK_SCENE : LiveService.PREF_HOME_SCENE, null);
        if (chosen == null && lock) chosen = prefs.getString(LiveService.PREF_HOME_SCENE, null);
        if (LiveService.BUILTIN_ANIME.equals(chosen)) {
            AssetManager assets = context.getAssets();
            try {
                String[] have = assets.list("anime");
                if (have != null && have.length > 0) {
                    return new LiveService.AssetBundleSource(assets, "anime");
                }
            } catch (IOException ignored) {}
        }
        if (chosen != null && !chosen.isEmpty() && !"default".equals(chosen) && !LiveService.BUILTIN_ANIME.equals(chosen)) {
            File scenesDir = context.getExternalFilesDir("scenes");
            if (scenesDir != null) {
                File dir = new File(scenesDir, chosen);
                if (dir.isDirectory() && LiveService.hasRequiredAssets(dir)) {
                    LiveService.BundleSource source = new LiveService.FileBundleSource(dir);
                    if (!failedSources.contains(source.identifier())) return source;
                }
            }
        }
        AssetManager assets = context.getAssets();
        try {
            String[] have = assets.list(wanted);
            if (have == null || have.length == 0) wanted = "home";
        } catch (IOException e) {
            wanted = "home";
        }
        return new LiveService.AssetBundleSource(assets, wanted);
    }

    private String activeSlot() {
        if (screenOff) return "lock";
        if (Build.VERSION.SDK_INT >= 34) {
            boolean lock = (wallpaperFlags & WallpaperManager.FLAG_LOCK) != 0;
            boolean system = (wallpaperFlags & WallpaperManager.FLAG_SYSTEM) != 0;
            if (lock && !system) return "lock";
            if (system && !lock) return "home";
        }
        return keyguardLocked ? "lock" : "home";
    }

    /** Asking the keyguard is a cross-process call, so it happens on events and not on every frame. */
    private void readKeyguard() {
        keyguardLocked = keyguard != null && keyguard.isKeyguardLocked();
    }

    private void goToSleep() {
        screenOff = true;
        keyguardLocked = true;
        stopFrameLoop();
        motion.unregister();
        drawLockPreview();
    }

    /** Leaves the lock scene on the surface so it is already there when the screen turns on. */
    private void drawLockPreview() {
        if (!attached || lockId == null) return;
        boolean wasOff = screenOff;
        screenOff = true;
        renderFrame();
        screenOff = wasOff;
    }

    private void drawNow() {
        if (!visible && !screenOff) return;
        stopFrameLoop();
        renderFrame();
        if (visible && !screenOff) {
            lastRenderNs = 0L;
            scheduleNextFrame();
        }
    }

    private void renderFrame() {
        if (!attached) return;
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) return;
        long now = SystemClock.uptimeMillis();
        float dt = Math.min(0.1f, (now - lastFrameMs) / 1000f);
        lastFrameMs = now;
        motion.step((now - startMs) / 1000f, dt, lowPower(), frame);
        String id = "lock".equals(activeSlot()) ? lockId : homeId;
        if (id == null) id = homeId != null ? homeId : lockId;
        if (renderer.draw(id, frame)) {
            drawFailures = 0;
            return;
        }
        // Lost context or surface: rebuild from scratch, and give up on GL if that keeps failing.
        drawFailures++;
        if (!(renderer instanceof GlRenderer)) return;
        if (drawFailures >= MAX_DRAW_FAILURES) {
            fallBackToCanvas();
        } else {
            renderer.release();
            renderer = null;
            attached = false;
            attach();
        }
    }

    private void scheduleNextFrame() {
        if (!visible || screenOff || framePosted || !attached) return;
        framePosted = true;
        choreographer.postFrameCallback(frameCallback);
    }

    private void stopFrameLoop() {
        if (framePosted) choreographer.removeFrameCallback(frameCallback);
        framePosted = false;
    }

    private void restartSensors() {
        motion.unregister();
        if (visible && !screenOff) motion.register(lowPower());
    }

    private boolean lowPower() {
        return settings.reducedMotion || powerSave;
    }

    private void readPowerSave() {
        powerSave = powerManager != null && powerManager.isPowerSaveMode();
    }

    private void readRotation() {
        Display display = displays != null ? displays.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (display != null) motion.setDisplayRotation(display.getRotation());
    }
}
