package dev.parallaxlive;

import android.view.SurfaceHolder;

import java.util.Set;

/** A drawing back end. Every method is called on the render thread. */
interface SceneRenderer {
    String name();

    /** Binds to the surface. Returns false when this back end cannot use it. */
    boolean attach(SurfaceHolder holder, int width, int height);

    /** Loads a scene unless it is already loaded. Throws when the bundle cannot be used. */
    void prepare(LiveService.BundleSource source) throws Exception;

    /** Frees every loaded scene whose source id is not listed. */
    void retain(Set<String> sourceIds);

    /** Draws one frame. Returns false when the frame could not be presented. */
    boolean draw(String sourceId, FrameState frame);

    /** Releases the surface but may keep scenes in memory. */
    void detach();

    /** Releases everything. */
    void release();
}
