package dev.parallaxlive;

import android.graphics.Color;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Optional scene settings from meta.json. Every value is clamped, and anything missing or malformed
 * falls back to a default, so version 1 bundles keep working unchanged.
 *
 * <pre>
 * "tint": [r, g, b],
 * "scene": {
 *   "layers": { "bg": {"z": -1.4, "relief": 0.18}, "mid": {...}, "fg": {...} },
 *   "camera": { "fov": 40, "parallax": 1.0 },
 *   "atmosphere": { "fogColor": [r, g, b], "fog": 0.16, "vignette": 0.25 },
 *   "light": { "strength": 0.25, "rim": 0.25, "color": [r, g, b] },
 *   "shadow": 0.35
 * }
 * </pre>
 */
final class SceneConfig {
    static final int BG = 0;
    static final int MID = 1;
    static final int FG = 2;
    static final int FX = 3;
    static final int LAYER_COUNT = 4;
    private static final String[] LAYER_NAMES = {"bg", "mid", "fg", "fx"};
    /** Allowed z range per layer. The ranges do not overlap, so draw order never changes. */
    private static final float[][] Z_RANGE = {
            {-2.5f, -0.9f}, {-0.8f, -0.2f}, {0f, 0.45f}, {0.48f, 0.78f}
    };

    final float[] z = {-1.4f, -0.55f, 0.30f, 0.58f};
    final float[] relief = {0.18f, 0.10f, 0.16f, 0.08f};
    float fovDegrees = 40f;
    float parallax = 1f;
    int tint = Color.rgb(255, 247, 232);
    int fogColor = Color.rgb(112, 130, 176);
    float fog = 0f;
    float vignette = 0.22f;
    float lightStrength = 0.22f;
    float rimStrength = 0.20f;
    int lightColor = Color.rgb(190, 220, 255);
    int rimColorLeft = 0; // optional split dual-tone rim color for left edge (0 = disabled)
    float filmic = 0f; // optional soft highlight rolloff [0..1]
    float sigilStrength = 0f; // optional procedural rotating geometric sigil behind warrior
    float sigilZ = -1.18f;
    float sigilCenterX = 0.50f;
    float sigilCenterY = 0.34f;
    int sigilColorA = Color.rgb(72, 232, 255);
    int sigilColorB = Color.rgb(255, 58, 152);
    float crystalGlint = 0f; // optional tilt-reactive prismatic glint on fx shards [0..1]
    float shadow = 0f; // opt-in: a scene whose background is open sky must not receive one
    boolean midAdditive = false;
    boolean fxAdditive = false;
    float midSpin = 0f; // optional degrees/sec rotation for mid energy sigil
    float midFlow = 0f; // optional UV flow warp strength for mid energy ribbons
    float midPulse = 0f; // optional traveling luminance wave amplitude for mid energy ribbons
    float emissive = 0f; // opt-in emissive mask glow strength
    float pulseSpeed = 0.85f; // gentle idle pulse speed (rad/sec * factor)
    int[] sparkColors = null; // optional 3-band RGB tint overrides for motes/sparks
    final List<FxShard> fxShards = new ArrayList<>();

    static final class FxShard {
        final float u, v, w, h;
        final float z;
        final float speed;
        final float amp;
        final float rotDeg;
        final float phase;

        FxShard(float u, float v, float w, float h, float z, float speed, float amp, float rotDeg, float phase) {
            this.u = u;
            this.v = v;
            this.w = w;
            this.h = h;
            this.z = z;
            this.speed = speed;
            this.amp = amp;
            this.rotDeg = rotDeg;
            this.phase = phase;
        }
    }

    static SceneConfig parse(String json) {
        SceneConfig c = new SceneConfig();
        if (json == null) return c;
        try {
            JSONObject meta = new JSONObject(json);
            c.tint = color(meta.optJSONArray("tint"), c.tint);
            JSONObject scene = meta.optJSONObject("scene");
            if (scene == null) return c;
            JSONObject layers = scene.optJSONObject("layers");
            if (layers != null) {
                for (int i = 0; i < LAYER_COUNT; i++) {
                    JSONObject layer = layers.optJSONObject(LAYER_NAMES[i]);
                    if (layer == null) continue;
                    c.z[i] = number(layer, "z", c.z[i], Z_RANGE[i][0], Z_RANGE[i][1]);
                    c.relief[i] = number(layer, "relief", c.relief[i], 0f, 0.2f);
                }
            }
            JSONObject camera = scene.optJSONObject("camera");
            if (camera != null) {
                c.fovDegrees = number(camera, "fov", c.fovDegrees, 25f, 60f);
                c.parallax = number(camera, "parallax", c.parallax, 0.25f, 1.75f);
            }
            JSONObject air = scene.optJSONObject("atmosphere");
            if (air != null) {
                c.fogColor = color(air.optJSONArray("fogColor"), c.fogColor);
                c.fog = number(air, "fog", c.fog, 0f, 0.5f);
                c.vignette = number(air, "vignette", c.vignette, 0f, 0.6f);
            }
            JSONObject light = scene.optJSONObject("light");
            if (light != null) {
                c.lightStrength = number(light, "strength", c.lightStrength, 0f, 0.6f);
                c.rimStrength = number(light, "rim", c.rimStrength, 0f, 0.6f);
                c.lightColor = color(light.optJSONArray("color"), c.lightColor);
                c.rimColorLeft = color(light.optJSONArray("rimLeft"), c.rimColorLeft);
            }
            c.filmic = number(scene, "filmic", c.filmic, 0f, 1f);
            c.crystalGlint = number(scene, "crystalGlint", c.crystalGlint, 0f, 1f);
            JSONObject sigil = scene.optJSONObject("sigil");
            if (sigil != null) {
                c.sigilStrength = number(sigil, "strength", c.sigilStrength, 0f, 0.8f);
                c.sigilZ = number(sigil, "z", c.sigilZ, -2.0f, -0.7f);
                c.sigilCenterX = number(sigil, "cx", c.sigilCenterX, 0.1f, 0.9f);
                c.sigilCenterY = number(sigil, "cy", c.sigilCenterY, 0.1f, 0.9f);
                c.sigilColorA = color(sigil.optJSONArray("colorA"), c.sigilColorA);
                c.sigilColorB = color(sigil.optJSONArray("colorB"), c.sigilColorB);
            }
            c.shadow = number(scene, "shadow", c.shadow, 0f, 0.7f);
            c.midAdditive = "additive".equalsIgnoreCase(scene.optString("midBlend", ""));
            c.fxAdditive = "additive".equalsIgnoreCase(scene.optString("fxBlend", ""));
            c.midSpin = number(scene, "midSpin", c.midSpin, -12f, 12f);
            c.midFlow = number(scene, "midFlow", c.midFlow, 0f, 0.04f);
            c.midPulse = number(scene, "midPulse", c.midPulse, 0f, 0.5f);
            c.emissive = number(scene, "emissive", c.emissive, 0f, 0.8f);
            c.pulseSpeed = number(scene, "pulseSpeed", c.pulseSpeed, 0f, 2.5f);
            JSONArray sparks = scene.optJSONArray("sparkColors");
            if (sparks != null && sparks.length() == 3) {
                int[] parsed = new int[3];
                boolean allOk = true;
                for (int i = 0; i < 3; i++) {
                    int col = color(sparks.optJSONArray(i), -1);
                    if (col == -1) {
                        allOk = false;
                        break;
                    }
                    parsed[i] = col;
                }
                if (allOk) c.sparkColors = parsed;
            }
            JSONArray shards = scene.optJSONArray("fxShards");
            if (shards != null) {
                int limit = Math.min(16, shards.length());
                for (int i = 0; i < limit; i++) {
                    JSONObject sh = shards.optJSONObject(i);
                    if (sh == null) continue;
                    float u = number(sh, "u", -1f, 0f, 1f);
                    float v = number(sh, "v", -1f, 0f, 1f);
                    float w = number(sh, "w", 0f, 0.01f, 1f);
                    float h = number(sh, "h", 0f, 0.01f, 1f);
                    if (u < 0f || v < 0f || u + w > 1.001f || v + h > 1.001f) continue;
                    float z = number(sh, "z", 0.58f, 0.44f, 0.80f);
                    float speed = number(sh, "speed", 0.7f, 0.1f, 2.5f);
                    float amp = number(sh, "amp", 0.018f, 0f, 0.06f);
                    float rot = number(sh, "rot", 4f, -15f, 15f);
                    float phase = number(sh, "phase", i * 1.1f, -20f, 20f);
                    c.fxShards.add(new FxShard(u, v, w, h, z, speed, amp, rot, phase));
                }
            }
        } catch (Exception ignored) {
            // A broken meta.json must never stop the images from being shown.
        }
        return c;
    }

    private static float number(JSONObject o, String key, float fallback, float lo, float hi) {
        double v = o.optDouble(key, fallback);
        if (Double.isNaN(v) || Double.isInfinite(v)) return fallback;
        return Math.max(lo, Math.min(hi, (float) v));
    }

    private static int color(JSONArray rgb, int fallback) {
        if (rgb == null || rgb.length() != 3) return fallback;
        int r = rgb.optInt(0, -1), g = rgb.optInt(1, -1), b = rgb.optInt(2, -1);
        if (r < 0 || r > 255 || g < 0 || g > 255 || b < 0 || b > 255) return fallback;
        return Color.rgb(r, g, b);
    }
}
