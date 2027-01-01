package dev.parallaxlive;

import java.util.Random;

/** Simulation of the ambient floating motes, shared by both renderers. */
final class MoteField {
    static final int COUNT = 46;

    final float[] x = new float[COUNT];
    final float[] y = new float[COUNT];
    final float[] size = new float[COUNT];
    final float[] alpha = new float[COUNT];
    final boolean[] front = new boolean[COUNT];
    private final float[] speed = new float[COUNT];
    private final float[] phase = new float[COUNT];
    private final float[] twinkle = new float[COUNT];

    MoteField() {
        Random random = new Random(7);
        for (int i = 0; i < COUNT; i++) {
            front[i] = i % 3 == 0;
            x[i] = random.nextFloat();
            y[i] = random.nextFloat();
            size[i] = front[i] ? 9f + random.nextFloat() * 13f : 4f + random.nextFloat() * 8f;
            speed[i] = (front[i] ? 0.020f : 0.011f) + random.nextFloat() * 0.012f;
            phase[i] = random.nextFloat() * 6.2832f;
            twinkle[i] = 0.5f + random.nextFloat() * 1.4f;
        }
    }

    void update(float t, float dt) {
        for (int i = 0; i < COUNT; i++) {
            y[i] -= speed[i] * dt;
            x[i] += (float) Math.sin(t * 0.45f + phase[i]) * 0.012f * dt;
            if (y[i] < -0.03f) {
                y[i] = 1.03f;
                x[i] = (x[i] * 7.3f + phase[i]) % 1f;
            }
            if (x[i] < 0f) x[i] += 1f;
            if (x[i] > 1f) x[i] -= 1f;
            float glow = 0.55f + 0.45f * (float) Math.sin(t * twinkle[i] + phase[i]);
            // Smooth fade-in at spawn (y~1) and fade-out at top exit (y~0) avoids abrupt popping
            float edgeFade = Math.max(0f, Math.min(1f, Math.min(y[i] / 0.12f, (1f - y[i]) / 0.12f)));
            alpha[i] = (front[i] ? 0.55f : 0.40f) * glow * edgeFade;
        }
    }
}
