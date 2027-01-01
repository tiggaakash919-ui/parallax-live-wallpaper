package dev.parallaxlive;

import android.content.SharedPreferences;

/** Snapshot of the user preferences the renderer needs. Read and written only on the render thread. */
final class RenderSettings {
    int sensitivity = LiveService.DEFAULT_SENSITIVITY;
    int smoothing = LiveService.DEFAULT_SMOOTHING;
    int motionRange = LiveService.DEFAULT_MOTION_RANGE;
    int depthStrength = LiveService.DEFAULT_DEPTH_STRENGTH;
    boolean reducedMotion = false;
    boolean relief = true;
    boolean motes = true;
    boolean cinematic = true;
    boolean gl = true;

    void load(SharedPreferences p) {
        sensitivity = percent(p.getInt(LiveService.PREF_SENSITIVITY, LiveService.DEFAULT_SENSITIVITY));
        smoothing = percent(p.getInt(LiveService.PREF_SMOOTHING, LiveService.DEFAULT_SMOOTHING));
        motionRange = percent(p.getInt(LiveService.PREF_MOTION_RANGE, LiveService.DEFAULT_MOTION_RANGE));
        depthStrength = percent(p.getInt(LiveService.PREF_DEPTH_STRENGTH, LiveService.DEFAULT_DEPTH_STRENGTH));
        reducedMotion = p.getBoolean(LiveService.PREF_REDUCED_MOTION, false);
        relief = p.getBoolean(LiveService.PREF_RELIEF, true);
        motes = p.getBoolean(LiveService.PREF_MOTES, true);
        cinematic = p.getBoolean(LiveService.PREF_CINEMATIC, true);
        gl = p.getBoolean(LiveService.PREF_GL, true);
    }

    private static int percent(int v) {
        return Math.max(0, Math.min(100, v));
    }
}
