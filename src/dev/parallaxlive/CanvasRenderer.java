package dev.parallaxlive;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.Log;
import android.view.SurfaceHolder;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Compatibility renderer: the original Canvas/drawBitmapMesh engine. It is a 2D deformation effect,
 * used when OpenGL ES 3.0 is unavailable, fails, or is switched off in settings.
 */
final class CanvasRenderer implements SceneRenderer {
    private static final String TAG = "ParallaxLive";
    private static final float SWAY_AMP = 0.018f; // share of width a fully weighted pixel travels
    private static final float SWING_LAG_S = 0.7f; // seconds wind takes to reach the tip of a strand
    private static final float SWING_VERTICAL = 0.5f; // vertical wind share vs lateral
    private static final float BG_SHIFT = 0.030f; // background parallax at full tilt (share of width)
    private static final float FG_SHIFT = 0.013f; // foreground parallax at full tilt (share of width)
    private static final float VERTICAL_SHARE = 0.60f;
    // Per-vertex depth relief: shift = tilt * width * (BASE + RELIEF * r), r in [-1, 1].
    private static final float FG_RELIEF = 0.012f;
    private static final float BG_RELIEF = 0.010f;
    private static final int RELIEF_MESH_W = 61, RELIEF_MESH_H = 135;
    private static final float BG_ZOOM = 1.095f;
    private static final float FG_ZOOM = 1.035f;
    private static final float BREATH_ZOOM = 0.006f; // 6.5 s period
    private static final float SWIPE_ZOOM = 0.05f;
    private static final float WAKE_ZOOM = 0.05f;
    private static final int MESH_W = 20, MESH_H = 44;

    private static final class Art {
        Bitmap bg, mid, fg, fx;
        float[] sway, swingQxx, swingQxy, swingLag;
        int swayW, swayH;
        float[] reliefFg, reliefBg;
        int tint;

        void recycle() {
            bg.recycle();
            fg.recycle();
            if (mid != null) mid.recycle();
            if (fx != null) fx.recycle();
        }
    }

    private final Map<String, Art> scenes = new HashMap<>();
    private final MoteField moteField = new MoteField();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint motePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Matrix bgMatrix = new Matrix();
    private final RectF moteRect = new RectF();
    private final float[] verts = new float[(RELIEF_MESH_W + 1) * (RELIEF_MESH_H + 1) * 2];
    private final float[] bgVerts = new float[(RELIEF_MESH_W + 1) * (RELIEF_MESH_H + 1) * 2];
    private Bitmap dot;
    private String tintedFor;
    private SurfaceHolder holder;
    private int width, height;
    private boolean frameErrorLogged;

    @Override
    public String name() {
        return "canvas";
    }

    @Override
    public boolean attach(SurfaceHolder surfaceHolder, int w, int h) {
        holder = surfaceHolder;
        width = w;
        height = h;
        if (dot == null) dot = softDot(48);
        return true;
    }

    @Override
    public void prepare(LiveService.BundleSource source) throws Exception {
        if (scenes.containsKey(source.identifier())) return;
        SceneData data = SceneData.load(source, 4096);
        Art art = new Art();
        art.bg = data.layers[SceneConfig.BG];
        art.mid = data.layers[SceneConfig.MID];
        art.fg = data.layers[SceneConfig.FG];
        art.fx = data.layers[SceneConfig.FX];
        art.tint = data.config.tint;
        art.reliefBg = reliefGrid(data.depth[SceneConfig.BG]);
        art.reliefFg = reliefGrid(data.depth[SceneConfig.FG]);
        if (data.sway != null) readSway(art, data);
        if (data.sway != null) data.sway.recycle();
        if (data.swing != null) data.swing.recycle();
        if (data.emissive != null) data.emissive.recycle();
        scenes.put(source.identifier(), art);
    }

    private float[] reliefGrid(SceneData.DepthMap map) {
        if (map == null) return null;
        float[] values = new float[map.width * map.height];
        for (int i = 0; i < values.length; i++) values[i] = ((map.values[i] & 0xFF) - 128) / 127f;
        float[] grid = new float[(RELIEF_MESH_W + 1) * (RELIEF_MESH_H + 1)];
        for (int j = 0; j <= RELIEF_MESH_H; j++) {
            for (int i = 0; i <= RELIEF_MESH_W; i++) {
                grid[j * (RELIEF_MESH_W + 1) + i] = sampleMap(values, map.width, map.height,
                        i / (float) RELIEF_MESH_W, j / (float) RELIEF_MESH_H);
            }
        }
        return grid;
    }

    private void readSway(Art art, SceneData data) {
        int w = data.sway.getWidth(), h = data.sway.getHeight();
        art.swayW = w;
        art.swayH = h;
        art.sway = new float[w * h];
        art.swingQxx = new float[w * h];
        art.swingQxy = new float[w * h];
        art.swingLag = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                art.sway[i] = (data.sway.getPixel(x, y) & 0xFF) / 255f;
                if (data.swing != null) {
                    int px = data.swing.getPixel(x, y);
                    art.swingQxx[i] = ((px >> 16) & 0xFF) / 255f;
                    art.swingQxy[i] = (((px >> 8) & 0xFF) - 127.5f) / 255f;
                    art.swingLag[i] = (px & 0xFF) / 255f;
                } else {
                    art.swingQxx[i] = 1f;
                }
            }
        }
    }

    @Override
    public void retain(Set<String> sourceIds) {
        Iterator<Map.Entry<String, Art>> it = scenes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Art> entry = it.next();
            if (!sourceIds.contains(entry.getKey())) {
                entry.getValue().recycle();
                it.remove();
            }
        }
    }

    @Override
    public boolean draw(String sourceId, FrameState frame) {
        if (holder == null) return false;
        Canvas canvas = null;
        try {
            canvas = holder.lockHardwareCanvas();
            if (canvas == null) return false;
            canvas.drawColor(Color.BLACK);
            Art art = scenes.get(sourceId);
            if (art != null && width > 0 && height > 0) {
                if (!sourceId.equals(tintedFor)) {
                    tintedFor = sourceId;
                    motePaint.setColorFilter(new PorterDuffColorFilter(art.tint, PorterDuff.Mode.SRC_IN));
                }
                if (frame.motes) moteField.update(frame.t, frame.dt);
                renderArt(canvas, art, frame);
            }
            return true;
        } catch (Exception e) {
            // An invalid surface or an undrawable bitmap must not take the whole process down.
            if (!frameErrorLogged) {
                frameErrorLogged = true;
                Log.e(TAG, "frame skipped", e);
            }
            return false;
        } finally {
            if (canvas != null) {
                try {
                    holder.unlockCanvasAndPost(canvas);
                } catch (Exception ignored) {
                    // The surface went away while drawing.
                }
            }
        }
    }

    @Override
    public void detach() {
        holder = null;
    }

    @Override
    public void release() {
        for (Art art : scenes.values()) art.recycle();
        scenes.clear();
        if (dot != null) dot.recycle();
        dot = null;
        holder = null;
    }

    private void renderArt(Canvas canvas, Art art, FrameState f) {
        float t = f.t, px = f.px, py = f.py, breath = f.breath, swipe = f.swipe, wake = f.wake;
        float rangeMult = f.rangeMult, swayScale = f.swayScale;
        double twoPi = 2.0 * Math.PI;
        boolean useRelief = (art.reliefFg != null) && f.relief;
        boolean useReliefBg = (art.reliefBg != null) && f.relief;

        float bgShift = BG_SHIFT * rangeMult;
        float fgShift = FG_SHIFT * rangeMult;
        float bgReliefAmp = BG_RELIEF * rangeMult;
        float fgReliefAmp = FG_RELIEF * rangeMult;
        float vSpan = Math.min(width * VERTICAL_SHARE, height * 0.45f);

        // Dynamic overscan prevents black border clipping across all motion-range settings.
        float bgBaseZoom = Math.max(BG_ZOOM, 1f + 2f * bgShift * 1.3f + 0.01f);
        float fgBaseZoom = Math.max(FG_ZOOM, 1f + 2f * fgShift * 1.3f + 0.01f);

        // 1. Background (far plane)
        float bgCover = Math.max(width / (float) art.bg.getWidth(), height / (float) art.bg.getHeight());
        float bgScale = bgCover * (bgBaseZoom + 0.5f * SWIPE_ZOOM * swipe);
        float bgX = -px * bgShift * width;
        float bgY = -py * bgShift * vSpan;
        if (useReliefBg) {
            float bgw = art.bg.getWidth(), bgh = art.bg.getHeight();
            int bk = 0;
            for (int j = 0; j <= RELIEF_MESH_H; j++) {
                float by = j * bgh / RELIEF_MESH_H;
                for (int i = 0; i <= RELIEF_MESH_W; i++) {
                    float gain = bgShift + bgReliefAmp * art.reliefBg[j * (RELIEF_MESH_W + 1) + i];
                    bgVerts[bk++] = width / 2f + (i * bgw / RELIEF_MESH_W - bgw / 2f) * bgScale - px * gain * width;
                    bgVerts[bk++] = height / 2f + (by - bgh / 2f) * bgScale - py * gain * vSpan;
                }
            }
            canvas.drawBitmapMesh(art.bg, RELIEF_MESH_W, RELIEF_MESH_H, bgVerts, 0, null, 0, bitmapPaint);
        } else {
            bgMatrix.reset();
            bgMatrix.postScale(bgScale, bgScale);
            bgMatrix.postTranslate((width - art.bg.getWidth() * bgScale) / 2f + bgX, (height - art.bg.getHeight() * bgScale) / 2f + bgY);
            canvas.drawBitmap(art.bg, bgMatrix, bitmapPaint);
        }

        // Optional midground plate, between the two parallax speeds.
        if (art.mid != null) {
            float midShift = 0.012f * rangeMult;
            float midZoom = 1f + 2f * midShift * 1.3f + 0.03f + 0.03f * swipe;
            float midScale = Math.max(width / (float) art.mid.getWidth(), height / (float) art.mid.getHeight()) * midZoom;
            bgMatrix.reset();
            bgMatrix.postScale(midScale, midScale);
            bgMatrix.postTranslate((width - art.mid.getWidth() * midScale) / 2f - px * midShift * width,
                    (height - art.mid.getHeight() * midScale) / 2f - py * midShift * vSpan);
            canvas.drawBitmap(art.mid, bgMatrix, bitmapPaint);
        }

        // 2. Back motes (between background and subject)
        if (f.motes) {
            drawMotes(canvas, px, false, rangeMult);
        }

        // 3. Foreground subject (near plane, relief + optional wind sway)
        float fgCover = Math.max(width / (float) art.fg.getWidth(), height / (float) art.fg.getHeight());
        float fgZoom = fgBaseZoom + BREATH_ZOOM * breath + SWIPE_ZOOM * swipe + WAKE_ZOOM * wake;
        float fgScale = fgCover * fgZoom;
        float fgX = px * fgShift * width;
        float fgY = py * fgShift * vSpan;
        float bw = art.fg.getWidth(), bh = art.fg.getHeight();
        int meshW = useRelief ? RELIEF_MESH_W : MESH_W;
        int meshH = useRelief ? RELIEF_MESH_H : MESH_H;
        int k = 0;
        for (int j = 0; j <= meshH; j++) {
            float by = j * bh / meshH;
            for (int i = 0; i <= meshW; i++) {
                float bx = i * bw / meshW;
                float w = sampleSway(art.sway, art.swayW, art.swayH, bx / bw, by / bh);
                float dx = 0f, dy = 0f;
                if (w > 0.003f) {
                    float qxx = sampleSway(art.swingQxx, art.swayW, art.swayH, bx / bw, by / bh);
                    float qxy = sampleSway(art.swingQxy, art.swayW, art.swayH, bx / bw, by / bh);
                    float lag = sampleSway(art.swingLag, art.swayW, art.swayH, bx / bw, by / bh);
                    float tw = t - SWING_LAG_S * lag;
                    float gustW = 0.8f + 0.2f * (float) Math.sin(twoPi * tw / 13.0 + 0.6);
                    float lateral = gustW * (0.55f * (float) Math.sin(twoPi * tw / 4.7)
                            + 0.30f * (float) Math.sin(twoPi * tw / 7.9 + 1.7)
                            + 0.15f * (float) Math.sin(twoPi * tw / 2.9 + 3.1));
                    float vertical = gustW * SWING_VERTICAL * (0.50f * (float) Math.sin(twoPi * tw / 6.1 + 0.8)
                            + 0.30f * (float) Math.sin(twoPi * tw / 3.7 + 2.2));
                    float amp = SWAY_AMP * swayScale * bw * w;
                    dx = amp * (qxx * lateral + qxy * vertical);
                    dy = amp * (qxy * lateral + (1f - qxx) * vertical);
                }
                float shiftX = fgX, shiftY = fgY;
                if (useRelief) {
                    float gain = fgShift + fgReliefAmp * art.reliefFg[j * (RELIEF_MESH_W + 1) + i];
                    shiftX = px * gain * width;
                    shiftY = py * gain * vSpan;
                }
                verts[k++] = width / 2f + (bx + dx - bw / 2f) * fgScale + shiftX;
                verts[k++] = height / 2f + (by + dy - bh / 2f) * fgScale + shiftY;
            }
        }
        canvas.drawBitmapMesh(art.fg, meshW, meshH, verts, 0, null, 0, bitmapPaint);

        // 4. Front motes (in front of subject)
        if (f.motes) {
            drawMotes(canvas, px, true, rangeMult);
        }

        // 5. Optional foreground FX overlay (floating crystals / sparks in front of subject)
        if (art.fx != null) {
            float fxShift = 0.026f * rangeMult;
            float fxZoom = 1f + 2f * fxShift * 1.3f + 0.03f + 0.04f * swipe;
            float fxScale = Math.max(width / (float) art.fx.getWidth(), height / (float) art.fx.getHeight()) * fxZoom;
            bgMatrix.reset();
            bgMatrix.postScale(fxScale, fxScale);
            bgMatrix.postTranslate((width - art.fx.getWidth() * fxScale) / 2f + px * fxShift * width,
                    (height - art.fx.getHeight() * fxScale) / 2f + py * fxShift * vSpan);
            canvas.drawBitmap(art.fx, bgMatrix, bitmapPaint);
        }
    }

    private float sampleSway(float[] map, int mw, int mh, float u, float v) {
        if (map == null || mw <= 0 || mh <= 0) return 0f;
        return sampleMap(map, mw, mh, u, v);
    }

    private float sampleMap(float[] map, int mw, int mh, float u, float v) {
        float x = clamp(u * mw - 0.5f, 0f, Math.max(0f, mw - 1.001f));
        float y = clamp(v * mh - 0.5f, 0f, Math.max(0f, mh - 1.001f));
        int x0 = (int) x, y0 = (int) y;
        int x1 = Math.min(x0 + 1, mw - 1), y1 = Math.min(y0 + 1, mh - 1);
        float fx = x - x0, fy = y - y0;
        float a = map[y0 * mw + x0], b = map[y0 * mw + x1];
        float c = map[y1 * mw + x0], d = map[y1 * mw + x1];
        return (a * (1f - fx) + b * fx) * (1f - fy) + (c * (1f - fx) + d * fx) * fy;
    }

    private void drawMotes(Canvas canvas, float px, boolean front, float rangeMult) {
        float parallax = (front ? px * 0.022f : -px * 0.004f) * rangeMult * width;
        for (int i = 0; i < MoteField.COUNT; i++) {
            if (moteField.front[i] != front) continue;
            motePaint.setAlpha(Math.max(0, Math.min(255, (int) (255f * moteField.alpha[i]))));
            float cx = moteField.x[i] * width + parallax;
            float cy = moteField.y[i] * height;
            float r = moteField.size[i];
            moteRect.set(cx - r, cy - r, cx + r, cy + r);
            canvas.drawBitmap(dot, null, moteRect, motePaint);
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private Bitmap softDot(int size) {
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bitmap);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float r = size / 2f;
        p.setShader(new RadialGradient(r, r, r,
                new int[]{Color.argb(255, 255, 255, 255), Color.argb(120, 255, 255, 255), Color.argb(0, 255, 255, 255)},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(r, r, r, p);
        return bitmap;
    }
}
