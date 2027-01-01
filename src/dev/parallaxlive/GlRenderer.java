package dev.parallaxlive;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.util.Log;
import android.view.SurfaceHolder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * OpenGL ES 3.0 renderer. Each layer is a subdivided mesh placed at its own depth and displaced by its
 * depth map, seen through an off-axis perspective camera: the plane z = 0 stays pinned to the screen
 * while nearer geometry moves against the camera and farther geometry moves with it.
 */
final class GlRenderer implements SceneRenderer {
    private static final String TAG = "ParallaxLive";
    private static final int MESH_W = 72;
    private static final int MESH_H = 160;
    private static final float EYE_X = 0.11f; // camera travel at full tilt and 1.0x range
    private static final float EYE_Y = 0.075f;
    private static final float MAX_PAN = 1.3f;
    private static final float NEAR = 0.5f;
    private static final float FAR = 20f;
    private static final float SWAY_AMP = 0.018f;
    private static final float[] MOTE_Z = {-1.0f, -0.25f, 0.55f}; // behind mid, behind subject, in front

    /** A failure of the graphics driver or GPU memory, as opposed to a damaged bundle. */
    static final class GpuException extends RuntimeException {
        GpuException(String message) {
            super(message);
        }
    }

    private static final class GpuScene {
        final int[] color = new int[SceneConfig.LAYER_COUNT];
        final int[] depth = new int[SceneConfig.LAYER_COUNT];
        final float[][] depthTexel = new float[SceneConfig.LAYER_COUNT][2];
        final float[][] texel = new float[SceneConfig.LAYER_COUNT][2];
        final float[] aspect = new float[SceneConfig.LAYER_COUNT];
        int sway;
        int swing;
        int emissive;
        SceneConfig config;
    }

    private final EglCore egl = new EglCore();
    private final Map<String, GpuScene> scenes = new HashMap<>();
    private final MoteField moteField = new MoteField();
    private final float[] halfSize = new float[2];
    private final float[] projection = new float[16];
    private final float[] viewProjection = new float[16];
    private final FloatBuffer moteData = ByteBuffer.allocateDirect(MoteField.COUNT * 5 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    private int width;
    private int height;
    private int maxTextureSize = 2048;
    private boolean resourcesReady;

    private int layerProgram;
    private int moteProgram;
    private int sigilProgram;
    private int meshVao;
    private int shardVao;
    private int moteVao;
    private final int[] buffers = new int[4]; // mesh vertices, mesh indices, motes, shard quad
    private int indexCount;
    private int flatTexture;
    private int blackTexture;

    private int uViewProj, uHalf, uOffset, uZ, uRelief, uDistance, uTime, uSway, uHasSwing, uSpin, uUvRect;
    private int uDepthTexel, uTexel, uResolution, uLight, uLightStrength, uRimColor, uRimColorLeft, uRimSplit, uRimStrength;
    private int uFilmic, uGlint, uTilt;
    private int uEmissiveStrength, uPulse, uMidFlow, uMidPulse, uFragTime;
    private int uFogColor, uFog, uVignette, uBlur, uShadow, uReceiverHalf;
    private int uMoteViewProj, uMoteTint;
    private int uSigilViewProj, uSigilCenter, uSigilRadius, uSigilZ, uSigilDist, uSigilTime, uSigilStrength, uSigilA, uSigilB;

    @Override
    public String name() {
        return "gles3";
    }

    @Override
    public boolean attach(SurfaceHolder holder, int w, int h) {
        width = w;
        height = h;
        try {
            if (!egl.createContext()) return false;
            if (!egl.createSurface(holder.getSurface())) return false;
            if (!resourcesReady) createResources();
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "OpenGL ES set-up failed", e);
            return false;
        }
    }

    private void createResources() {
        int[] value = new int[1];
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, value, 0);
        maxTextureSize = Math.max(2048, value[0]);

        layerProgram = program(Shaders.LAYER_VERTEX, Shaders.LAYER_FRAGMENT);
        moteProgram = program(Shaders.MOTE_VERTEX, Shaders.MOTE_FRAGMENT);
        sigilProgram = program(Shaders.SIGIL_VERTEX, Shaders.SIGIL_FRAGMENT);
        uViewProj = location("u_viewProj");
        uHalf = location("u_half");
        uOffset = location("u_offset");
        uZ = location("u_z");
        uRelief = location("u_relief");
        uDistance = location("u_distance");
        uTime = location("u_time");
        uSway = location("u_sway");
        uHasSwing = location("u_hasSwing");
        uSpin = location("u_spin");
        uUvRect = location("u_uvRect");
        uDepthTexel = location("u_depthTexel");
        uTexel = location("u_texel");
        uResolution = location("u_resolution");
        uLight = location("u_light");
        uLightStrength = location("u_lightStrength");
        uRimColor = location("u_rimColor");
        uRimColorLeft = location("u_rimColorLeft");
        uRimSplit = location("u_rimSplit");
        uRimStrength = location("u_rimStrength");
        uFilmic = location("u_filmic");
        uGlint = location("u_glint");
        uTilt = location("u_tilt");
        uEmissiveStrength = location("u_emissiveStrength");
        uPulse = location("u_pulse");
        uMidFlow = location("u_midFlow");
        uMidPulse = location("u_midPulse");
        uFragTime = location("u_fragTime");
        uFogColor = location("u_fogColor");
        uFog = location("u_fog");
        uVignette = location("u_vignette");
        uBlur = location("u_blur");
        uShadow = location("u_shadow");
        uReceiverHalf = location("u_receiverHalf");
        uMoteViewProj = GLES30.glGetUniformLocation(moteProgram, "u_viewProj");
        uMoteTint = GLES30.glGetUniformLocation(moteProgram, "u_tint");
        uSigilViewProj = GLES30.glGetUniformLocation(sigilProgram, "u_viewProj");
        uSigilCenter = GLES30.glGetUniformLocation(sigilProgram, "u_center");
        uSigilRadius = GLES30.glGetUniformLocation(sigilProgram, "u_radius");
        uSigilZ = GLES30.glGetUniformLocation(sigilProgram, "u_z");
        uSigilDist = GLES30.glGetUniformLocation(sigilProgram, "u_distance");
        uSigilTime = GLES30.glGetUniformLocation(sigilProgram, "u_time");
        uSigilStrength = GLES30.glGetUniformLocation(sigilProgram, "u_strength");
        uSigilA = GLES30.glGetUniformLocation(sigilProgram, "u_colorA");
        uSigilB = GLES30.glGetUniformLocation(sigilProgram, "u_colorB");
        GLES30.glUseProgram(layerProgram);
        GLES30.glUniform1i(location("u_texture"), 0);
        GLES30.glUniform1i(location("u_depth"), 1);
        GLES30.glUniform1i(location("u_swayMap"), 2);
        GLES30.glUniform1i(location("u_swingMap"), 3);
        GLES30.glUniform1i(location("u_receiver"), 4);
        GLES30.glUniform1i(location("u_emissive"), 5);

        createMesh();
        createShardQuad();
        createMoteBuffer();
        flatTexture = dataTexture(new byte[]{(byte) 128}, 1, 1);
        blackTexture = dataTexture(new byte[]{0}, 1, 1);
        resourcesReady = true;
    }

    private int location(String name) {
        return GLES30.glGetUniformLocation(layerProgram, name);
    }

    private void createMesh() {
        FloatBuffer vertices = ByteBuffer.allocateDirect((MESH_W + 1) * (MESH_H + 1) * 2 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        for (int j = 0; j <= MESH_H; j++) {
            for (int i = 0; i <= MESH_W; i++) {
                vertices.put(i / (float) MESH_W).put(j / (float) MESH_H);
            }
        }
        vertices.flip();
        indexCount = MESH_W * MESH_H * 6;
        ShortBuffer indices = ByteBuffer.allocateDirect(indexCount * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        for (int j = 0; j < MESH_H; j++) {
            for (int i = 0; i < MESH_W; i++) {
                int a = j * (MESH_W + 1) + i;
                int b = a + MESH_W + 1;
                indices.put((short) a).put((short) b).put((short) (a + 1));
                indices.put((short) (a + 1)).put((short) b).put((short) (b + 1));
            }
        }
        indices.flip();

        int[] vao = new int[1];
        GLES30.glGenVertexArrays(1, vao, 0);
        meshVao = vao[0];
        GLES30.glGenBuffers(4, buffers, 0);
        GLES30.glBindVertexArray(meshVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.capacity() * 4, vertices, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[1]);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indexCount * 2, indices, GLES30.GL_STATIC_DRAW);
        GLES30.glBindVertexArray(0);
    }

    private void createShardQuad() {
        FloatBuffer quad = ByteBuffer.allocateDirect(6 * 2 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(0f).put(0f).put(0f).put(1f).put(1f).put(0f)
                .put(1f).put(0f).put(0f).put(1f).put(1f).put(1f);
        quad.flip();
        int[] vao = new int[1];
        GLES30.glGenVertexArrays(1, vao, 0);
        shardVao = vao[0];
        GLES30.glBindVertexArray(shardVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[3]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.capacity() * 4, quad, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
        GLES30.glBindVertexArray(0);
    }

    private void createMoteBuffer() {
        int[] vao = new int[1];
        GLES30.glGenVertexArrays(1, vao, 0);
        moteVao = vao[0];
        GLES30.glBindVertexArray(moteVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[2]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, MoteField.COUNT * 5 * 4, null, GLES30.GL_DYNAMIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, 12);
        GLES30.glBindVertexArray(0);
    }

    @Override
    public void prepare(LiveService.BundleSource source) throws Exception {
        if (scenes.containsKey(source.identifier())) return;
        if (!egl.makeCurrent()) throw new GpuException("no GL surface");
        // Enough resolution for the screen plus overscan, without holding oversized textures.
        int maxSide = Math.min(maxTextureSize, Math.max(1024, Math.round(Math.max(width, height) * 1.35f)));
        SceneData data = SceneData.load(source, Math.min(4096, maxSide));
        GpuScene scene = new GpuScene();
        boolean ok = false;
        try {
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                // Discard stale errors so the check below only reports this upload.
            }
            scene.config = data.config;
            for (int i = 0; i < SceneConfig.LAYER_COUNT; i++) {
                Bitmap bitmap = data.layers[i];
                if (bitmap == null) continue;
                scene.color[i] = colorTexture(bitmap);
                scene.aspect[i] = bitmap.getWidth() / (float) bitmap.getHeight();
                scene.texel[i][0] = 1f / bitmap.getWidth();
                scene.texel[i][1] = 1f / bitmap.getHeight();
                SceneData.DepthMap map = data.depth[i];
                if (map != null) {
                    scene.depth[i] = dataTexture(map.values, map.width, map.height);
                    scene.depthTexel[i][0] = 1.5f / map.width;
                    scene.depthTexel[i][1] = 1.5f / map.height;
                }
            }
            if (data.sway != null) scene.sway = colorTexture(data.sway);
            if (data.swing != null) scene.swing = colorTexture(data.swing);
            if (data.emissive != null) scene.emissive = colorTexture(data.emissive);
            int error = GLES30.glGetError();
            if (error != GLES30.GL_NO_ERROR) throw new GpuException("texture upload failed: " + error);
            scenes.put(source.identifier(), scene);
            ok = true;
        } finally {
            data.recycle(); // the pixels now live in GPU memory
            if (!ok) delete(scene);
        }
    }

    private static int newTexture(int minFilter) {
        int[] id = new int[1];
        GLES30.glGenTextures(1, id, 0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id[0]);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return id[0];
    }

    private static int colorTexture(Bitmap bitmap) {
        int id = newTexture(GLES30.GL_LINEAR_MIPMAP_LINEAR);
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);
        return id;
    }

    private static int dataTexture(byte[] values, int w, int h) {
        int id = newTexture(GLES30.GL_LINEAR);
        ByteBuffer pixels = ByteBuffer.allocateDirect(values.length);
        pixels.put(values).flip();
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, w, h, 0,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, pixels);
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4);
        return id;
    }

    @Override
    public void retain(Set<String> sourceIds) {
        if (!egl.makeCurrent()) return;
        Iterator<Map.Entry<String, GpuScene>> it = scenes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, GpuScene> entry = it.next();
            if (!sourceIds.contains(entry.getKey())) {
                delete(entry.getValue());
                it.remove();
            }
        }
    }

    private static void delete(GpuScene s) {
        int[] ids = {
                s.color[0], s.color[1], s.color[2], s.color[3],
                s.depth[0], s.depth[1], s.depth[2], s.depth[3],
                s.sway, s.swing, s.emissive
        };
        GLES30.glDeleteTextures(ids.length, ids, 0);
    }

    @Override
    public boolean draw(String sourceId, FrameState f) {
        if (!egl.makeCurrent()) return false;
        GLES30.glViewport(0, 0, width, height);
        GLES30.glClearColor(0f, 0f, 0f, 1f);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
        GpuScene s = scenes.get(sourceId);
        if (s != null && width > 0 && height > 0) drawScene(s, f);
        return egl.swap();
    }

    private void drawScene(GpuScene s, FrameState f) {
        SceneConfig c = s.config;
        float screenAspect = width / (float) height;
        float distance = 1f / (float) Math.tan(Math.toRadians(c.fovDegrees) / 2.0);
        float travel = f.rangeMult * c.parallax;
        float eyeX = -f.px * EYE_X * travel;
        float eyeY = f.py * EYE_Y * travel;
        // A very slow dolly keeps the scene alive; the z = 0 window itself does not move.
        float eyeZ = distance * (f.reducedMotion ? 1f : 1f + 0.018f * (float) Math.sin(f.t * 0.42f));

        float k = NEAR / eyeZ;
        Matrix.frustumM(projection, 0, (-screenAspect - eyeX) * k, (screenAspect - eyeX) * k,
                (-1f - eyeY) * k, (1f - eyeY) * k, NEAR, FAR);
        Matrix.translateM(viewProjection, 0, projection, 0, -eyeX, -eyeY, -eyeZ);

        boolean effects = f.cinematic && !f.lowPower;

        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST); // layers are drawn back to front

        if (f.motes) moteField.update(f.t, f.dt);
        boolean hasMid = s.color[SceneConfig.MID] != 0;
        boolean hasFx = s.color[SceneConfig.FX] != 0;

        drawLayer(s, SceneConfig.BG, f, distance, screenAspect, effects, travel, false);
        if (!hasMid && effects) drawShadow(s, SceneConfig.BG, f, distance, screenAspect, travel);
        if (c.sigilStrength > 0f && f.cinematic) {
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE);
            drawSigil(s, f, distance, screenAspect);
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        }
        if (f.motes) drawMotes(s, 0, f, distance, screenAspect);
        if (hasMid) {
            if (c.midAdditive) GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE);
            drawLayer(s, SceneConfig.MID, f, distance, screenAspect, effects, travel, c.midAdditive);
            if (c.midAdditive) GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
            if (!c.midAdditive && effects) drawShadow(s, SceneConfig.MID, f, distance, screenAspect, travel);
        }
        if (f.motes) drawMotes(s, 1, f, distance, screenAspect);
        drawLayer(s, SceneConfig.FG, f, distance, screenAspect, effects, travel, false);
        if (f.motes) drawMotes(s, 2, f, distance, screenAspect);
        if (hasFx) {
            if (c.fxAdditive) GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE);
            if (!c.fxShards.isEmpty()) {
                drawFxShards(s, f, distance, screenAspect, travel, c.fxAdditive);
            } else {
                drawLayer(s, SceneConfig.FX, f, distance, screenAspect, effects, travel, c.fxAdditive);
            }
            if (c.fxAdditive) GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        }
        GLES30.glBindVertexArray(0);
    }

    /** Half size on the z = 0 plane that covers the screen with enough margin for the largest camera move. */
    private void computeHalfSize(GpuScene s, int layer, FrameState f, float distance, float screenAspect, float travel) {
        float z = s.config.z[layer] * f.depthScale;
        float relief = f.relief && s.depth[layer] != 0 ? s.config.relief[layer] * f.depthScale : 0f;
        float farthest = z - relief;
        float nearest = Math.min(distance - 0.15f, z + relief);
        float shift = Math.max(Math.abs(farthest) / Math.max(0.15f, distance - farthest),
                Math.abs(nearest) / Math.max(0.15f, distance - nearest));
        float zoomX = 1f + MAX_PAN * EYE_X * travel * shift / screenAspect;
        float zoomY = 1f + MAX_PAN * EYE_Y * travel * shift;
        float zoom = Math.max(1.02f, Math.max(zoomX, zoomY) + 0.01f);
        if (layer == SceneConfig.FX) {
            zoom += 0.004f * f.breath + 0.055f * f.swipe + 0.05f * f.wake;
        } else if (layer == SceneConfig.FG) {
            zoom += 0.006f * f.breath + 0.05f * f.swipe + 0.05f * f.wake;
        } else if (layer == SceneConfig.MID) {
            zoom += 0.003f * f.breath + 0.03f * f.swipe + 0.02f * f.wake;
        } else {
            zoom += 0.025f * f.swipe;
        }
        float aspect = s.aspect[layer];
        float halfW = aspect > screenAspect ? aspect : screenAspect;
        float halfH = aspect > screenAspect ? 1f : screenAspect / aspect;
        halfSize[0] = halfW * zoom;
        halfSize[1] = halfH * zoom;
    }

    private void bindLayer(GpuScene s, int layer, FrameState f, float distance) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.color[layer]);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.depth[layer] != 0 ? s.depth[layer] : flatTexture);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.sway != 0 ? s.sway : flatTexture);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.swing != 0 ? s.swing : flatTexture);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.emissive != 0 ? s.emissive : blackTexture);
        GLES30.glUniformMatrix4fv(uViewProj, 1, false, viewProjection, 0);
        GLES30.glUniform1f(uDistance, distance);
        GLES30.glUniform1f(uTime, f.t);
        GLES30.glUniform1f(uSway, layer == SceneConfig.FG && s.sway != 0 ? SWAY_AMP * f.swayScale : 0f);
        GLES30.glUniform1f(uHasSwing, s.swing != 0 ? 1f : 0f);
        GLES30.glUniform1f(uSpin, 0f);
        GLES30.glUniform4f(uUvRect, 0f, 0f, 1f, 1f);
        GLES30.glUniform1f(uMidFlow, 0f);
        GLES30.glUniform1f(uMidPulse, 0f);
        GLES30.glUniform1f(uFragTime, f.t);
        GLES30.glUniform1f(uFilmic, 0f);
        GLES30.glUniform1f(uGlint, 0f);
        GLES30.glUniform1f(uRimSplit, 0f);
        GLES30.glUniform2f(uTilt, f.px, f.py);
        GLES30.glUniform2f(uTexel, s.texel[layer][0], s.texel[layer][1]);
        GLES30.glUniform2f(uResolution, width, height);
    }

    private void drawSigil(GpuScene s, FrameState f, float distance, float screenAspect) {
        SceneConfig c = s.config;
        GLES30.glUseProgram(sigilProgram);
        GLES30.glBindVertexArray(shardVao);
        GLES30.glUniformMatrix4fv(uSigilViewProj, 1, false, viewProjection, 0);
        float cx = (c.sigilCenterX - 0.5f) * 2f * screenAspect;
        float cy = (0.5f - c.sigilCenterY) * 2f;
        float radius = Math.min(screenAspect, 1f) * 1.18f;
        float sigTime = (f.reducedMotion || f.lowPower) ? 0f : f.t;
        GLES30.glUniform2f(uSigilCenter, cx, cy);
        GLES30.glUniform1f(uSigilRadius, radius);
        GLES30.glUniform1f(uSigilZ, c.sigilZ * f.depthScale);
        GLES30.glUniform1f(uSigilDist, distance);
        GLES30.glUniform1f(uSigilTime, sigTime);
        GLES30.glUniform1f(uSigilStrength, c.sigilStrength * (f.lowPower ? 0.65f : 1f));
        setColor(uSigilA, c.sigilColorA);
        setColor(uSigilB, c.sigilColorB);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
    }

    private void drawLayer(GpuScene s, int layer, FrameState f, float distance, float screenAspect,
                           boolean effects, float travel, boolean additive) {
        SceneConfig c = s.config;
        GLES30.glUseProgram(layerProgram);
        GLES30.glBindVertexArray(meshVao);
        bindLayer(s, layer, f, distance);
        computeHalfSize(s, layer, f, distance, screenAspect, travel);
        GLES30.glUniform2f(uHalf, halfSize[0], halfSize[1]);
        GLES30.glUniform2f(uReceiverHalf, halfSize[0], halfSize[1]);
        boolean hasDepth = s.depth[layer] != 0;
        GLES30.glUniform1f(uZ, c.z[layer] * f.depthScale);
        GLES30.glUniform1f(uRelief, f.relief && hasDepth ? c.relief[layer] * f.depthScale : 0f);
        boolean animate = !f.reducedMotion && !f.lowPower;
        if (layer == SceneConfig.MID) {
            if (c.midSpin != 0f && animate) {
                GLES30.glUniform1f(uSpin, (float) Math.toRadians(c.midSpin * f.t));
            }
            if (animate && c.midFlow > 0f) GLES30.glUniform1f(uMidFlow, c.midFlow);
            if (animate && c.midPulse > 0f) GLES30.glUniform1f(uMidPulse, c.midPulse);
        }
        GLES30.glUniform2f(uOffset, 0f, 0f);
        GLES30.glUniform1f(uShadow, 0f);
        GLES30.glUniform2f(uDepthTexel, s.depthTexel[layer][0], s.depthTexel[layer][1]);
        GLES30.glUniform3f(uLight, -0.45f - f.px * 0.5f, 0.6f + f.py * 0.4f, 0.75f);
        GLES30.glUniform1f(uLightStrength, effects && hasDepth && !additive ? c.lightStrength : 0f);
        setColor(uRimColor, c.lightColor);
        boolean splitRim = c.rimColorLeft != 0;
        if (splitRim) setColor(uRimColorLeft, c.rimColorLeft);
        GLES30.glUniform1f(uRimSplit, splitRim ? 1f : 0f);
        GLES30.glUniform1f(uRimStrength, effects && layer == SceneConfig.FG ? c.rimStrength : 0f);
        GLES30.glUniform1f(uFilmic, f.cinematic && !additive ? c.filmic : 0f);
        float pulse = f.reducedMotion ? 0.8f : (0.78f + 0.22f * (float) Math.sin(f.t * c.pulseSpeed * 2.0));
        GLES30.glUniform1f(uEmissiveStrength, effects && layer == SceneConfig.FG && s.emissive != 0 ? c.emissive : 0f);
        GLES30.glUniform1f(uPulse, pulse);
        setColor(uFogColor, c.fogColor);
        float haze = layer == SceneConfig.BG ? 1f : layer == SceneConfig.MID ? 0.45f : 0f;
        GLES30.glUniform1f(uFog, f.cinematic && !additive ? c.fog * haze : 0f);
        GLES30.glUniform1f(uVignette, f.cinematic && !additive ? c.vignette : 0f);
        // A slight mip bias on the far plane reads as depth of field.
        GLES30.glUniform1f(uBlur, effects && layer == SceneConfig.BG && c.fog > 0f ? 0.6f : 0f);
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_SHORT, 0);
    }

    /** Renders individual crystal shard quads from fx.webp with slow independent float and rotation. */
    private void drawFxShards(GpuScene s, FrameState f, float distance, float screenAspect,
                              float travel, boolean additive) {
        SceneConfig c = s.config;
        GLES30.glUseProgram(layerProgram);
        GLES30.glBindVertexArray(shardVao);
        bindLayer(s, SceneConfig.FX, f, distance);
        computeHalfSize(s, SceneConfig.FX, f, distance, screenAspect, travel);
        float fullW = halfSize[0], fullH = halfSize[1];
        boolean animate = !f.reducedMotion && !f.lowPower;

        GLES30.glUniform1f(uRelief, 0f);
        GLES30.glUniform1f(uShadow, 0f);
        GLES30.glUniform1f(uLightStrength, 0f);
        GLES30.glUniform1f(uRimStrength, 0f);
        GLES30.glUniform1f(uEmissiveStrength, 0f);
        GLES30.glUniform1f(uFog, 0f);
        GLES30.glUniform1f(uVignette, 0f);
        GLES30.glUniform1f(uBlur, 0f);
        GLES30.glUniform1f(uFilmic, f.cinematic ? c.filmic * 0.6f : 0f);
        GLES30.glUniform1f(uGlint, (f.cinematic && !f.lowPower) ? c.crystalGlint : 0f);
        GLES30.glUniform2f(uReceiverHalf, fullW, fullH);

        for (int i = 0; i < c.fxShards.size(); i++) {
            SceneConfig.FxShard sh = c.fxShards.get(i);
            float cu = sh.u + sh.w * 0.5f;
            float cv = sh.v + sh.h * 0.5f;
            float cx = (cu - 0.5f) * 2f * fullW;
            float cy = (0.5f - cv) * 2f * fullH;
            float bobX = animate ? (float) Math.sin(f.t * sh.speed * 0.65f + sh.phase) * sh.amp * 0.45f : 0f;
            float bobY = animate ? (float) Math.cos(f.t * sh.speed + sh.phase) * sh.amp : 0f;
            float angle = animate ? (float) Math.toRadians(sh.rotDeg * Math.sin(f.t * sh.speed * 0.52f + sh.phase)) : 0f;
            float z = sh.z * f.depthScale;
            GLES30.glUniform1f(uZ, z);
            GLES30.glUniform2f(uHalf, sh.w * fullW, sh.h * fullH);
            GLES30.glUniform2f(uOffset, cx + bobX, cy + bobY);
            GLES30.glUniform1f(uSpin, angle);
            GLES30.glUniform4f(uUvRect, sh.u, sh.v, sh.w, sh.h);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
        }
    }

    /** Soft shadow of the subject projected onto the layer behind it. */
    private void drawShadow(GpuScene s, int receiver, FrameState f, float distance, float screenAspect,
                            float travel) {
        SceneConfig c = s.config;
        if (c.shadow <= 0f) return;
        GLES30.glUseProgram(layerProgram);
        GLES30.glBindVertexArray(meshVao);
        bindLayer(s, SceneConfig.FG, f, distance);
        computeHalfSize(s, receiver, f, distance, screenAspect, travel);
        GLES30.glUniform2f(uReceiverHalf, halfSize[0], halfSize[1]);
        computeHalfSize(s, SceneConfig.FG, f, distance, screenAspect, travel);
        GLES30.glUniform2f(uHalf, halfSize[0], halfSize[1]);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, s.color[receiver]);
        float gap = (c.z[SceneConfig.FG] - c.z[receiver]) * f.depthScale;
        GLES30.glUniform1f(uZ, c.z[receiver] * f.depthScale);
        GLES30.glUniform1f(uRelief, 0f);
        GLES30.glUniform2f(uOffset, 0.045f * gap, -0.06f * gap);
        GLES30.glUniform1f(uShadow, c.shadow);
        GLES30.glUniform1f(uEmissiveStrength, 0f);
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_SHORT, 0);
    }

    private void drawMotes(GpuScene s, int band, FrameState f, float distance, float screenAspect) {
        float z = MOTE_Z[band] * f.depthScale;
        float perspective = (distance - z) / distance * 1.1f;
        float pixels = height / 1600f * (distance / (distance - z));
        moteData.clear();
        int count = 0;
        for (int i = 0; i < MoteField.COUNT; i++) {
            // Front motes go in the near band; the rest split between the two far bands.
            int wanted = moteField.front[i] ? 2 : (i % 2);
            if (wanted != band) continue;
            moteData.put((moteField.x[i] - 0.5f) * 2f * screenAspect * perspective);
            moteData.put((0.5f - moteField.y[i]) * 2f * perspective);
            moteData.put(z);
            moteData.put(moteField.size[i] * 2f * pixels);
            moteData.put(moteField.alpha[i]);
            count++;
        }
        if (count == 0) return;
        moteData.flip();
        GLES30.glUseProgram(moteProgram);
        GLES30.glBindVertexArray(moteVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[2]);
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, count * 5 * 4, moteData);
        GLES30.glUniformMatrix4fv(uMoteViewProj, 1, false, viewProjection, 0);
        int moteColor = (s.config.sparkColors != null) ? s.config.sparkColors[band] : s.config.tint;
        setColor(uMoteTint, moteColor);
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, count);
    }

    private static void setColor(int location, int color) {
        GLES30.glUniform3f(location, Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f);
    }

    private static int program(String vertex, String fragment) {
        int vs = shader(GLES30.GL_VERTEX_SHADER, vertex);
        int fs = shader(GLES30.GL_FRAGMENT_SHADER, fragment);
        int id = GLES30.glCreateProgram();
        GLES30.glAttachShader(id, vs);
        GLES30.glAttachShader(id, fs);
        GLES30.glLinkProgram(id);
        int[] status = new int[1];
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, status, 0);
        GLES30.glDeleteShader(vs);
        GLES30.glDeleteShader(fs);
        if (status[0] == 0) throw new IllegalStateException("link failed: " + GLES30.glGetProgramInfoLog(id));
        return id;
    }

    private static int shader(int type, String source) {
        int id = GLES30.glCreateShader(type);
        GLES30.glShaderSource(id, source);
        GLES30.glCompileShader(id);
        int[] status = new int[1];
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) throw new IllegalStateException("compile failed: " + GLES30.glGetShaderInfoLog(id));
        return id;
    }

    @Override
    public void detach() {
        egl.destroySurface();
    }

    @Override
    public void release() {
        // Destroying the context frees every texture, buffer and program it owns.
        scenes.clear();
        resourcesReady = false;
        egl.release();
    }
}
