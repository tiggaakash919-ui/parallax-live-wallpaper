package dev.parallaxlive;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;

/**
 * The Phase 2A motion pipeline: sensor selection and fusion, display remapping, neutral tare, dead zone,
 * smoothing, idle orbit, swipe and launcher page offsets. Sensor events are delivered on the render
 * thread, so no state here needs locking.
 */
final class MotionController implements SensorEventListener {
    private static final String TAG = "ParallaxLive";
    private static final int SENSOR_MODE_NONE = 0;
    private static final int SENSOR_MODE_GAME_RV = 1;
    private static final int SENSOR_MODE_GYRO_ACCEL = 2;
    private static final int SENSOR_MODE_ACCEL_LP = 3;
    private static final float SWIPE_FULL = 0.45f;
    private static final float FOLLOW_TAU = 0.11f;
    private static final float RELEASE_TAU = 0.32f;
    private static final float WAKE_TAU = 0.45f;
    private static final float TILT_SIGN = 1f;
    private static final float TILT_FULL_ACCEL = 0.28f; // sin(tilt) fallback for accel-only mode
    private static final float NEUTRAL_TAU = 25f; // slow re-centering so held tilts stay strong
    private static final float DEAD_ZONE = 0.025f; // soft-ramped dead zone to suppress micro-jitter
    private static final float ACCEL_LP_TAU = 0.12f; // gravity low-pass time constant for accel fallback
    private static final float GYRO_COMP_ALPHA = 0.96f; // gyro weight in gyro+accel fallback filter
    private static final float IDLE_ORBIT_X = 0.12f;
    private static final float IDLE_ORBIT_Y = 0.08f;

    private final SensorManager sensors;
    private final Handler handler;
    private final RenderSettings settings;
    private Sensor gameRotationVector;
    private Sensor gyroscope;
    private Sensor accelerometer;
    private int sensorMode = SENSOR_MODE_NONE;
    private boolean sensorsRegistered = false;
    private int displayRotation = Surface.ROTATION_0;

    private final float[] rawRot = new float[9];
    private final float[] remappedRot = new float[9];
    private final float[] refRot = new float[9];
    private final float[] relRot = new float[9];

    private float tiltX = 0f, tiltY = 0f, tiltTargetX = 0f, tiltTargetY = 0f;
    private float neutralX = 0f, neutralY = 0f;
    private float gravX = 0f, gravY = 0f, gravZ = 0f;
    private boolean haveGrav = false;
    private float compX = 0f, compY = 0f;
    private float accelTiltX = 0f, accelTiltY = 0f;
    private long lastSensorNs = 0L;
    private long lastGyroNs = 0L;
    private long lastAccelNs = 0L;
    private boolean haveNeutral = false;

    private boolean touching = false;
    private float downX = 0f, travel = 0f;
    private float swipe = 0f, swipeShift = 0f, wake = 0f;
    private float xOffset = 0.5f, xStep = 0f;

    MotionController(SensorManager sensors, Handler handler, RenderSettings settings) {
        this.sensors = sensors;
        this.handler = handler;
        this.settings = settings;
        if (sensors != null) {
            gameRotationVector = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
            gyroscope = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (gameRotationVector != null) {
                sensorMode = SENSOR_MODE_GAME_RV;
            } else if (gyroscope != null && accelerometer != null) {
                sensorMode = SENSOR_MODE_GYRO_ACCEL;
            } else if (accelerometer != null) {
                sensorMode = SENSOR_MODE_ACCEL_LP;
            }
        }
        Log.i(TAG, "sensor mode selected: " + sensorMode);
    }

    void setDisplayRotation(int rotation) {
        if (rotation != displayRotation) {
            displayRotation = rotation;
            reset();
        }
    }

    /** Forgets the neutral pose so the current way of holding the phone becomes "centre". */
    void reset() {
        haveNeutral = false;
        haveGrav = false;
        lastSensorNs = 0L;
        lastGyroNs = 0L;
        lastAccelNs = 0L;
        compX = 0f;
        compY = 0f;
        accelTiltX = 0f;
        accelTiltY = 0f;
        tiltTargetX = 0f;
        tiltTargetY = 0f;
    }

    void register(boolean lowPower) {
        if (sensors == null || sensorsRegistered) return;
        int delay = lowPower ? SensorManager.SENSOR_DELAY_UI : SensorManager.SENSOR_DELAY_GAME;
        if (sensorMode == SENSOR_MODE_GAME_RV) {
            sensorsRegistered = sensors.registerListener(this, gameRotationVector, delay, handler);
        } else if (sensorMode == SENSOR_MODE_GYRO_ACCEL) {
            boolean g = sensors.registerListener(this, gyroscope, delay, handler);
            boolean a = sensors.registerListener(this, accelerometer, delay, handler);
            sensorsRegistered = g || a;
        } else if (sensorMode == SENSOR_MODE_ACCEL_LP) {
            sensorsRegistered = sensors.registerListener(this, accelerometer, delay, handler);
        }
    }

    void unregister() {
        if (sensors != null) sensors.unregisterListener(this);
        sensorsRegistered = false;
        lastSensorNs = 0L;
        lastGyroNs = 0L;
        lastAccelNs = 0L;
    }

    void touch(int action, float x, int width) {
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            downX = x;
            travel = 0f;
            touching = true;
        } else if (action == android.view.MotionEvent.ACTION_MOVE) {
            if (width > 0) travel = (x - downX) / width;
        } else if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
            touching = false;
        }
    }

    void offsets(float x, float step) {
        xOffset = x;
        xStep = step;
    }

    void wake(float strength) {
        wake = Math.max(wake, strength);
    }

    /** Advances smoothing by dt seconds and fills the motion part of the frame. */
    void step(float t, float dt, boolean lowPower, FrameState out) {
        boolean reducedMotion = settings.reducedMotion;
        double twoPi = 2.0 * Math.PI;

        // smoothing 0 -> 0.04 s (snappy), default 35 -> 0.11 s, 100 -> 0.24 s (silky)
        float tiltTau = 0.04f + (settings.smoothing / 100f) * 0.20f;
        if (reducedMotion) tiltTau = Math.max(tiltTau, 0.22f);

        float rangeMult = 0.45f + (settings.motionRange / 100f) * 1.15f; // 0.45x..1.60x
        if (reducedMotion) rangeMult *= 0.35f;

        float tau = touching ? FOLLOW_TAU : RELEASE_TAU;
        float pan = touching ? clamp(travel / SWIPE_FULL, -1f, 1f) : 0f;
        swipe = ease(swipe, Math.abs(pan), tau, dt);
        swipeShift = ease(swipeShift, pan, tau, dt);
        wake = ease(wake, 0f, WAKE_TAU, dt);
        tiltX = ease(tiltX, tiltTargetX, tiltTau, dt);
        tiltY = ease(tiltY, tiltTargetY, tiltTau, dt);

        float tiltMag = clamp((float) Math.sqrt(tiltX * tiltX + tiltY * tiltY), 0f, 1f);
        float idleScale = reducedMotion ? 0f : (1f - 0.7f * tiltMag);
        float page = xStep > 0f ? (xOffset - 0.5f) * 1.6f : 0f;

        out.t = t;
        out.dt = dt;
        out.px = clamp(tiltX - swipeShift * 0.9f + page
                + IDLE_ORBIT_X * idleScale * (float) Math.sin(twoPi * t / 17.0), -1.3f, 1.3f);
        out.py = clamp(tiltY + IDLE_ORBIT_Y * idleScale * (float) Math.sin(twoPi * t / 23.0 + 1.0), -1.3f, 1.3f);
        out.breath = reducedMotion ? 0f : 0.5f * (1f + (float) Math.sin(twoPi * t / 6.5));
        out.swipe = swipe;
        out.wake = wake;
        out.rangeMult = rangeMult;
        out.swayScale = reducedMotion ? 0.25f : 1f;
        out.depthScale = 0.5f + settings.depthStrength / 100f;
        out.relief = settings.relief;
        out.motes = settings.motes;
        out.cinematic = settings.cinematic;
        out.lowPower = lowPower;
        out.reducedMotion = reducedMotion;
    }

    private float fullTiltRadians() {
        // sensitivity 0 -> ~35 deg (0.61 rad), default 65 -> ~16.5 deg (0.29 rad), 100 -> ~10 deg (0.175 rad)
        float s = settings.sensitivity / 100f;
        float deg = 35f - s * 25f;
        return deg * (float) (Math.PI / 180.0);
    }

    private float applyDeadZone(float v, float dz) {
        float av = Math.abs(v);
        if (av <= dz) return 0f;
        float scaled = (av - dz) / (1f - dz);
        return Math.copySign(scaled, v);
    }

    private void remapForDisplay(float[] in, int rotation, float[] out) {
        int axisX = SensorManager.AXIS_X;
        int axisY = SensorManager.AXIS_Y;
        if (rotation == Surface.ROTATION_90) {
            axisX = SensorManager.AXIS_Y;
            axisY = SensorManager.AXIS_MINUS_X;
        } else if (rotation == Surface.ROTATION_180) {
            axisX = SensorManager.AXIS_MINUS_X;
            axisY = SensorManager.AXIS_MINUS_Y;
        } else if (rotation == Surface.ROTATION_270) {
            axisX = SensorManager.AXIS_MINUS_Y;
            axisY = SensorManager.AXIS_X;
        }
        if (!SensorManager.remapCoordinateSystem(in, axisX, axisY, out)) {
            System.arraycopy(in, 0, out, 0, 9);
        }
    }

    private void orthonormalize(float[] m) {
        float r0x = m[0], r0y = m[1], r0z = m[2];
        float len0 = (float) Math.sqrt(r0x * r0x + r0y * r0y + r0z * r0z);
        if (len0 < 1e-4f) return;
        r0x /= len0; r0y /= len0; r0z /= len0;

        float r1x = m[3], r1y = m[4], r1z = m[5];
        float dot01 = r0x * r1x + r0y * r1y + r0z * r1z;
        r1x -= dot01 * r0x;
        r1y -= dot01 * r0y;
        r1z -= dot01 * r0z;
        float len1 = (float) Math.sqrt(r1x * r1x + r1y * r1y + r1z * r1z);
        if (len1 < 1e-4f) return;
        r1x /= len1; r1y /= len1; r1z /= len1;

        // Row 2 = Row 0 x Row 1 keeps determinant +1
        m[0] = r0x; m[1] = r0y; m[2] = r0z;
        m[3] = r1x; m[4] = r1y; m[5] = r1z;
        m[6] = r0y * r1z - r0z * r1y;
        m[7] = r0z * r1x - r0x * r1z;
        m[8] = r0x * r1y - r0y * r1x;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (!sensorsRegistered) return;
        int rot = displayRotation;

        int type = e.sensor.getType();
        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            handleGameRotationVector(e, rot);
        } else if (type == Sensor.TYPE_GYROSCOPE) {
            handleGyroscope(e, rot);
        } else if (type == Sensor.TYPE_ACCELEROMETER) {
            handleAccelerometer(e, rot, sensorMode == SENSOR_MODE_GYRO_ACCEL);
        }
    }

    private void handleGameRotationVector(SensorEvent e, int rot) {
        float dt = lastSensorNs == 0L ? 0f : clamp((e.timestamp - lastSensorNs) / 1e9f, 0f, 0.25f);
        lastSensorNs = e.timestamp;

        SensorManager.getRotationMatrixFromVector(rawRot, e.values);
        remapForDisplay(rawRot, rot, remappedRot);

        if (!haveNeutral) {
            System.arraycopy(remappedRot, 0, refRot, 0, 9);
            haveNeutral = true;
        } else if (dt > 0f) {
            float follow = dt / (NEUTRAL_TAU + dt);
            for (int i = 0; i < 9; i++) {
                refRot[i] += (remappedRot[i] - refRot[i]) * follow;
            }
            orthonormalize(refRot);
        }

        // R_rel = R_ref^T * R_curr (relative orientation in display coordinates, gimbal-lock free)
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                relRot[r * 3 + c] =
                        refRot[r] * remappedRot[c]
                        + refRot[3 + r] * remappedRot[3 + c]
                        + refRot[6 + r] * remappedRot[6 + c];
            }
        }

        // Extract axis-angle rotation vector from antisymmetric part of R_rel
        float trace = relRot[0] + relRot[4] + relRot[8];
        float cosTheta = clamp((trace - 1f) * 0.5f, -1f, 1f);
        float theta = (float) Math.acos(cosTheta);
        float sinTheta = (float) Math.sin(theta);
        float k = sinTheta > 1e-4f ? theta / (2f * sinTheta) : 0.5f;

        float rx = (relRot[7] - relRot[5]) * k; // pitch around screen +X
        float ry = (relRot[2] - relRot[6]) * k; // turn around screen +Y
        float rz = (relRot[3] - relRot[1]) * k; // roll around screen +Z

        // Weight steering-wheel roll by how upright the phone is (0 flat on desk, 1 upright portrait)
        float upY = Math.abs(remappedRot[7]);
        float rollWeight = Math.min(1f, upY) * 0.45f;
        float rawX = ry + (-rz) * rollWeight;
        float rawY = -rx;

        float fullRad = fullTiltRadians();
        float normX = clamp(rawX / fullRad, -1f, 1f);
        float normY = clamp(rawY / fullRad, -1f, 1f);
        tiltTargetX = applyDeadZone(normX, DEAD_ZONE) * TILT_SIGN;
        tiltTargetY = applyDeadZone(normY, DEAD_ZONE) * TILT_SIGN;
    }

    private void handleGyroscope(SensorEvent e, int rot) {
        float dt = lastGyroNs == 0L ? 0f : clamp((e.timestamp - lastGyroNs) / 1e9f, 0f, 0.1f);
        lastGyroNs = e.timestamp;
        if (dt <= 0f) return;

        float wx = e.values[0];
        float wy = e.values[1];
        float wz = e.values[2];
        float dx = wx, dy = wy, dz = wz;
        if (rot == Surface.ROTATION_90) {
            dx = wy; dy = -wx;
        } else if (rot == Surface.ROTATION_180) {
            dx = -wx; dy = -wy;
        } else if (rot == Surface.ROTATION_270) {
            dx = -wy; dy = wx;
        }

        float upY = haveGrav ? clamp(Math.abs(gravY) / SensorManager.GRAVITY_EARTH, 0f, 1f) : 0.7f;
        float fullRad = fullTiltRadians();
        float stepX = (dy + (-dz) * upY * 0.45f) * dt / fullRad;
        float stepY = (-dx) * dt / fullRad;

        compX = clamp(GYRO_COMP_ALPHA * (compX + stepX) + (1f - GYRO_COMP_ALPHA) * accelTiltX, -1f, 1f);
        compY = clamp(GYRO_COMP_ALPHA * (compY + stepY) + (1f - GYRO_COMP_ALPHA) * accelTiltY, -1f, 1f);
        tiltTargetX = applyDeadZone(compX, DEAD_ZONE) * TILT_SIGN;
        tiltTargetY = applyDeadZone(compY, DEAD_ZONE) * TILT_SIGN;
    }

    private void handleAccelerometer(SensorEvent e, int rot, boolean feedComplementary) {
        float dt = lastAccelNs == 0L ? 0f : clamp((e.timestamp - lastAccelNs) / 1e9f, 0f, 0.25f);
        lastAccelNs = e.timestamp;

        float rx = e.values[0];
        float ry = e.values[1];
        float rz = e.values[2];
        float sx = rx, sy = ry;
        if (rot == Surface.ROTATION_90) {
            sx = ry; sy = -rx;
        } else if (rot == Surface.ROTATION_180) {
            sx = -rx; sy = -ry;
        } else if (rot == Surface.ROTATION_270) {
            sx = -ry; sy = rx;
        }

        if (!haveGrav) {
            gravX = sx; gravY = sy; gravZ = rz;
            haveGrav = true;
        } else if (dt > 0f) {
            float alpha = dt / (ACCEL_LP_TAU + dt);
            gravX += (sx - gravX) * alpha;
            gravY += (sy - gravY) * alpha;
            gravZ += (rz - gravZ) * alpha;
        }

        float ax = gravX / SensorManager.GRAVITY_EARTH;
        float az = gravZ / SensorManager.GRAVITY_EARTH;
        if (!haveNeutral) {
            neutralX = ax;
            neutralY = az;
            haveNeutral = true;
        } else if (dt > 0f) {
            float follow = dt / (NEUTRAL_TAU + dt);
            neutralX += (ax - neutralX) * follow;
            neutralY += (az - neutralY) * follow;
        }

        float sensScale = 0.55f + (settings.sensitivity / 100f) * 0.90f; // 0.55x..1.45x
        float fullAccel = TILT_FULL_ACCEL / sensScale;
        accelTiltX = clamp((ax - neutralX) / fullAccel, -1f, 1f);
        accelTiltY = clamp((az - neutralY) / fullAccel, -1f, 1f);

        if (!feedComplementary) {
            tiltTargetX = applyDeadZone(accelTiltX, DEAD_ZONE) * TILT_SIGN;
            tiltTargetY = applyDeadZone(accelTiltY, DEAD_ZONE) * TILT_SIGN;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float ease(float value, float target, float tau, float dt) {
        return value + (target - value) * (1f - (float) Math.exp(-dt / tau));
    }
}
