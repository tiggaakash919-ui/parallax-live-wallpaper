package dev.parallaxlive;

import android.content.res.AssetManager;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.service.wallpaper.WallpaperService;
import android.view.MotionEvent;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Layered 3D parallax live wallpaper.
 *
 * A scene bundle contains:
 *  - bg.jpg (or bg.png): clean background plate with the subject removed / inpainted;
 *  - mid.webp (or mid.png), optional: midground cutout with alpha;
 *  - fg.webp (or fg.png): subject cutout with alpha transparency;
 *  - depth_bg.png, depth_mid.png, depth_fg.png, optional: grayscale depth, 128 = layer plane, brighter = nearer;
 *  - relief.png, optional (version 1): R = foreground depth, G = background depth, centred at 128;
 *  - sway.png / swing.png, optional: wind weight and direction maps for the subject;
 *  - meta.json, optional: mote tint and the "scene" block read by {@link SceneConfig}.
 *
 * This class only adapts Android's wallpaper callbacks; {@link RenderController} does the work.
 */
public class LiveService extends WallpaperService {
    static final String PREFS_NAME = "live_prefs";
    static final String PREF_HOME_SCENE = "home_scene";
    static final String PREF_LOCK_SCENE = "lock_scene";
    static final String PREF_RELIEF = "relief_enabled";
    static final String PREF_MOTES = "motes_enabled";
    static final String PREF_SCENES_REV = "scenes_rev";
    static final String PREF_SENSITIVITY = "motion_sensitivity";
    static final String PREF_SMOOTHING = "motion_smoothing";
    static final String PREF_MOTION_RANGE = "motion_range";
    static final String PREF_REDUCED_MOTION = "reduced_motion";

    static final String PREF_DEPTH_STRENGTH = "depth_strength";
    static final String PREF_CINEMATIC = "cinematic_fx";
    static final String PREF_GL = "renderer_gl";
    static final String BUILTIN_ANIME = "builtin:anime";

    static final int DEFAULT_DEPTH_STRENGTH = 50;
    static final int DEFAULT_SENSITIVITY = 65;
    static final int DEFAULT_SMOOTHING = 35;
    static final int DEFAULT_MOTION_RANGE = 75;

    interface BundleSource {
        InputStream open(String name) throws IOException;
        boolean exists(String name);
        String identifier();
    }

    static final class AssetBundleSource implements BundleSource {
        private final AssetManager assets;
        private final String prefix;

        AssetBundleSource(AssetManager assets, String prefix) {
            this.assets = assets;
            this.prefix = prefix;
        }

        @Override
        public InputStream open(String name) throws IOException {
            return assets.open(prefix + "/" + name);
        }

        @Override
        public boolean exists(String name) {
            try (InputStream in = open(name)) {
                return in != null;
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public String identifier() {
            return "asset:" + prefix;
        }
    }

    static final class FileBundleSource implements BundleSource {
        private final File dir;

        FileBundleSource(File dir) {
            this.dir = dir;
        }

        @Override
        public InputStream open(String name) throws IOException {
            File f = new File(dir, name);
            if (!f.exists()) throw new IOException("File not found: " + f);
            return new FileInputStream(f);
        }

        @Override
        public boolean exists(String name) {
            return new File(dir, name).exists();
        }

        @Override
        public String identifier() {
            // The modification time makes a re-imported scene with the same name look like a new source.
            return "file:" + dir.getName() + "@" + dir.lastModified();
        }
    }

    static File pickFile(File dir, String first, String second) {
        File a = new File(dir, first);
        return a.exists() ? a : new File(dir, second);
    }

    static boolean hasRequiredAssets(File dir) {
        boolean hasBg = new File(dir, "bg.jpg").exists() || new File(dir, "bg.png").exists();
        boolean hasFg = new File(dir, "fg.webp").exists() || new File(dir, "fg.png").exists();
        return hasBg && hasFg;
    }

    private static boolean isDecodableImage(File f) {
        if (!f.isFile()) return false;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        return o.outWidth > 0 && o.outHeight > 0;
    }

    private static boolean isAbsentOrDecodable(File f) {
        return !f.exists() || isDecodableImage(f);
    }

    /** Like {@link #hasRequiredAssets} but also checks that the files the engine will load are real images. */
    static boolean hasDecodableAssets(File dir) {
        return hasRequiredAssets(dir)
                && isDecodableImage(pickFile(dir, "bg.jpg", "bg.png"))
                && isDecodableImage(pickFile(dir, "fg.webp", "fg.png"))
                && isAbsentOrDecodable(pickFile(dir, "mid.webp", "mid.png"))
                && isAbsentOrDecodable(pickFile(dir, "fx.webp", "fx.png"));
    }

    @Override
    public Engine onCreateEngine() {
        return new LiveEngine();
    }

    private final class LiveEngine extends Engine {
        private RenderController controller;

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            setTouchEventsEnabled(true);
            int flags = Build.VERSION.SDK_INT >= 34 ? getWallpaperFlags() : 0;
            controller = new RenderController(LiveService.this, flags);
        }

        @Override
        public void onDestroy() {
            controller.destroy();
            super.onDestroy();
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            controller.surfaceChanged(holder, width, height);
        }

        @Override
        public void onSurfaceRedrawNeeded(SurfaceHolder holder) {
            super.onSurfaceRedrawNeeded(holder);
            controller.redrawNow();
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            controller.surfaceDestroyed();
            super.onSurfaceDestroyed(holder);
        }

        @Override
        public void onVisibilityChanged(boolean visible) {
            controller.visibilityChanged(visible);
        }

        @Override
        public void onWallpaperFlagsChanged(int which) {
            super.onWallpaperFlagsChanged(which);
            controller.wallpaperFlagsChanged(which);
        }

        @Override
        public void onOffsetsChanged(float x, float y, float xStep, float yStep, int xPixels, int yPixels) {
            controller.offsetsChanged(x, xStep);
        }

        @Override
        public void onTouchEvent(MotionEvent e) {
            super.onTouchEvent(e);
            // The event is recycled after this method returns, so copy the values out now.
            controller.touch(e.getActionMasked(), e.getX());
        }

        @Override
        public Bundle onCommand(String action, int x, int y, int z, Bundle extras, boolean resultRequested) {
            controller.command(action);
            return null;
        }
    }
}
