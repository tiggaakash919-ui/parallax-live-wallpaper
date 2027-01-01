package dev.parallaxlive;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** One decoded wallpaper bundle held in CPU memory. */
final class SceneData {
    private static final String TAG = "ParallaxLive";
    private static final int MAX_MAP_SIDE = 512;
    private static final int MAX_SOURCE_SIDE = 16384;
    private static final int MAX_META_BYTES = 64 * 1024;

    /** Single-channel depth map, 128 = on the layer plane, brighter = nearer. */
    static final class DepthMap {
        final byte[] values;
        final int width;
        final int height;

        DepthMap(byte[] values, int width, int height) {
            this.values = values;
            this.width = width;
            this.height = height;
        }
    }

    /** Colour images indexed by SceneConfig.BG, MID, FG and FX. MID and FX may be null. */
    final Bitmap[] layers = new Bitmap[SceneConfig.LAYER_COUNT];
    final DepthMap[] depth = new DepthMap[SceneConfig.LAYER_COUNT];
    Bitmap sway;
    Bitmap swing;
    Bitmap emissive;
    SceneConfig config;

    void recycle() {
        for (int i = 0; i < layers.length; i++) {
            if (layers[i] != null) layers[i].recycle();
            layers[i] = null;
        }
        if (sway != null) sway.recycle();
        if (swing != null) swing.recycle();
        if (emissive != null) emissive.recycle();
        sway = null;
        swing = null;
        emissive = null;
    }

    /**
     * Decodes a bundle. The background and subject are required; everything else is optional and a
     * damaged optional file is skipped.
     *
     * @param maxSide longest bitmap side to keep, to bound texture memory
     */
    static SceneData load(LiveService.BundleSource source, int maxSide) throws IOException {
        SceneData s = new SceneData();
        boolean ok = false;
        try {
            String bgName = source.exists("bg.jpg") ? "bg.jpg" : "bg.png";
            // Opaque JPEG background saves 50% VRAM when decoded as RGB_565.
            s.layers[SceneConfig.BG] = decode(source, bgName, maxSide, bgName.endsWith(".jpg"));
            s.layers[SceneConfig.FG] = decode(source, source.exists("fg.webp") ? "fg.webp" : "fg.png", maxSide, false);
            String mid = source.exists("mid.webp") ? "mid.webp" : source.exists("mid.png") ? "mid.png" : null;
            if (mid != null) {
                try {
                    s.layers[SceneConfig.MID] = decode(source, mid, maxSide, false);
                } catch (IOException e) {
                    Log.w(TAG, "midground skipped", e);
                }
            }
            String fx = source.exists("fx.webp") ? "fx.webp" : source.exists("fx.png") ? "fx.png" : null;
            if (fx != null) {
                try {
                    s.layers[SceneConfig.FX] = decode(source, fx, maxSide, false);
                } catch (IOException e) {
                    Log.w(TAG, "fx overlay skipped", e);
                }
            }
            s.config = SceneConfig.parse(source.exists("meta.json") ? readText(source, "meta.json") : null);
            s.loadDepth(source);
            s.loadSway(source);
            if (source.exists("emissive.png")) {
                try {
                    s.emissive = decode(source, "emissive.png", MAX_MAP_SIDE, false);
                } catch (IOException e) {
                    Log.w(TAG, "emissive map skipped", e);
                }
            }
            ok = true;
            return s;
        } finally {
            if (!ok) s.recycle();
        }
    }

    private void loadDepth(LiveService.BundleSource source) {
        // Version 1 bundles: relief.png holds foreground depth in red and background depth in green.
        if (source.exists("relief.png")) {
            try {
                Bitmap relief = decode(source, "relief.png", MAX_MAP_SIDE, false);
                depth[SceneConfig.FG] = channel(relief, 16);
                depth[SceneConfig.BG] = channel(relief, 8);
                relief.recycle();
            } catch (IOException e) {
                Log.w(TAG, "relief map skipped", e);
            }
        }
        String[] names = {"depth_bg.png", "depth_mid.png", "depth_fg.png", "depth_fx.png"};
        for (int i = 0; i < names.length; i++) {
            if (!source.exists(names[i])) continue;
            try {
                Bitmap map = decode(source, names[i], MAX_MAP_SIDE, false);
                DepthMap raw = channel(map, 16);
                map.recycle();
                depth[i] = smooth(smooth(raw));
            } catch (IOException e) {
                Log.w(TAG, names[i] + " skipped", e);
            }
        }
    }

    private void loadSway(LiveService.BundleSource source) {
        if (!source.exists("sway.png")) return;
        try {
            sway = decode(source, "sway.png", MAX_MAP_SIDE, false);
            if (source.exists("swing.png")) {
                swing = decode(source, "swing.png", MAX_MAP_SIDE, false);
                if (swing.getWidth() != sway.getWidth() || swing.getHeight() != sway.getHeight()) {
                    swing.recycle();
                    swing = null;
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "wind maps skipped", e);
        }
    }

    private static DepthMap channel(Bitmap b, int shift) {
        int w = b.getWidth(), h = b.getHeight();
        byte[] out = new byte[w * h];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            b.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) out[y * w + x] = (byte) (row[x] >> shift);
        }
        return new DepthMap(out, w, h);
    }

    /** 3x3 box blur; softens depth steps that would otherwise stretch the mesh into spikes. */
    private static DepthMap smooth(DepthMap m) {
        int w = m.width, h = m.height;
        byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int sum = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = Math.max(0, Math.min(h - 1, y + dy));
                    for (int dx = -1; dx <= 1; dx++) {
                        int xx = Math.max(0, Math.min(w - 1, x + dx));
                        sum += m.values[yy * w + xx] & 0xFF;
                    }
                }
                out[y * w + x] = (byte) (sum / 9);
            }
        }
        return new DepthMap(out, w, h);
    }

    private static Bitmap decode(LiveService.BundleSource source, String name, int maxSide, boolean preferRgb565) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = source.open(name)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || longest > MAX_SOURCE_SIDE) {
            throw new IOException("cannot use " + name + " from " + source.identifier());
        }
        Bitmap.Config targetConfig = preferRgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = targetConfig;
        opts.inSampleSize = 1;
        // Halve only while the result stays at or above the cap, then resize exactly to it.
        while (longest / (opts.inSampleSize * 2) >= maxSide) opts.inSampleSize *= 2;
        try (InputStream in = source.open(name)) {
            Bitmap bitmap = BitmapFactory.decodeStream(in, null, opts);
            if (bitmap == null) throw new IOException("cannot decode " + name);
            if (bitmap.getConfig() != targetConfig && !(preferRgb565 && bitmap.getConfig() == Bitmap.Config.ARGB_8888)) {
                Bitmap converted = bitmap.copy(targetConfig, false);
                bitmap.recycle();
                if (converted == null) throw new IOException("cannot convert " + name);
                bitmap = converted;
            }
            int side = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (side > maxSide) {
                float scale = maxSide / (float) side;
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(bitmap.getWidth() * scale)),
                        Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
                if (scaled != bitmap) bitmap.recycle();
                return scaled;
            }
            return bitmap;
        }
    }

    private static String readText(LiveService.BundleSource source, String name) throws IOException {
        try (InputStream in = source.open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (out.size() + n > MAX_META_BYTES) return null;
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
