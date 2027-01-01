package dev.parallaxlive;

/** Per-frame values handed to a renderer. One instance is reused for every frame. */
final class FrameState {
    float t;
    float dt;
    float px;
    float py;
    float breath;
    float swipe;
    float wake;
    float rangeMult;
    float swayScale;
    float depthScale;
    boolean relief;
    boolean motes;
    boolean cinematic;
    boolean lowPower;
    boolean reducedMotion;
}
