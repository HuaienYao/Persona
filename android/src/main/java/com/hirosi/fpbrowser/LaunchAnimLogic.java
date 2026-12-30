package com.hirosi.fpbrowser;

/**
 * Pure-Java timeline math for the launch animation (v0.5.4), split out so
 * phase boundaries / easing / reduced-motion decisions are unit-testable
 * on a desktop JVM. All phases are fractions of the total duration.
 *
 * Preview v2 storyboard mapped to fractions of ~1.8s:
 *   0.00-0.50  star particles converge into a ring
 *   0.06-0.62  three cards fan out (front card 3D-flips), settle staggered
 *   0.30-0.80  fingerprint arcs draw in one by one, glow rings pulse out
 *   0.48-0.82  title rises in, shine band sweeps across it
 *   0.82-1.00  overlay fades/sinks away, home cards stagger in behind it
 */
public final class LaunchAnimLogic {
    public static final long BASE_DURATION_MS = 1800;
    public static final float REVEAL_AT = 0.82f;

    private LaunchAnimLogic() {}

    public static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** Progress of one phase [start,end] at global t, clamped to 0..1. */
    public static float phase(float t, float start, float end) {
        if (end <= start) return t >= end ? 1f : 0f;
        return clamp01((t - start) / (end - start));
    }

    /** Cubic ease-out: fast start, silk landing. */
    public static float easeOut(float v) {
        float u = 1f - clamp01(v);
        return 1f - u * u * u;
    }

    /** Ease-out with a gentle overshoot (card pop-in). */
    public static float easeOutBack(float v) {
        float u = clamp01(v) - 1f;
        float c = 1.70158f;
        return 1f + (c + 1f) * u * u * u + c * u * u;
    }

    public static float lerp(float a, float b, float v) {
        return a + (b - a) * v;
    }

    /**
     * Duration honouring the system animator scale: scale 0 (animations
     * off / reduce motion) means skip entirely (0). Otherwise scale the
     * base duration, capped so a huge system scale cannot trap the user
     * on the splash.
     */
    public static long durationMs(float animatorScale) {
        if (animatorScale <= 0f) return 0;
        float s = Math.min(animatorScale, 1.5f);
        return Math.round(BASE_DURATION_MS * s);
    }

    /** Cold start only: never replay on recreate / return from background. */
    public static boolean shouldPlay(boolean alreadyPlayedThisProcess,
                                     boolean hasSavedState,
                                     float animatorScale) {
        return !alreadyPlayedThisProcess && !hasSavedState
                && durationMs(animatorScale) > 0;
    }
}
