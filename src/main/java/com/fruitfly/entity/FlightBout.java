package com.fruitfly.entity;

import java.util.Random;

/**
 * A timed flight owned by the body: where to fly and for how long once the decision to take off has been made.
 *
 * <p>Hand-built. A giant-fibre spike (or the looming reflex of {@link FlyBody}) decides <em>that</em> the fly escapes, but
 * in this model the wing-power neurons (DNg02) stay silent afterwards, so the decoder leaves flight after ~0.5 s with no forward drive.
 * Free of Minecraft types so that it can be unit-tested. Yaw convention: degrees, increasing = turning right.</p>
 */
public final class FlightBout {
    private int ticksLeft;
    private boolean escape;
    private float headingDeg, threatYawDeg;
    private int detourTicks;
    private int nextSaccade;
    private int wallCooldown;

    public boolean active() { return ticksLeft > 0; }
    public boolean escaping() { return active() && escape; }
    /**
     * Escaping, and still heading at least 120 deg away from a threat at this yaw (any less and a sprinter gains on the
     * fly) or getting around a wall, which must not be cut short or the fly would turn back into it.
     */
    public boolean fleeingFrom(float threatYawDeg) {
        return escaping() && (detourTicks > 0 || Math.cos(Math.toRadians(headingDeg - threatYawDeg)) <= -0.5);
    }
    public float headingDeg() { return headingDeg; }
    /** Fraction of the configured flight speed. */
    public double speed() { return !active() ? 0 : escape ? 1.0 : 0.45; }

    /** Flee from a threat seen at world yaw {@code threatYawDeg}: roughly straight away from it, for 1.5-2.7 s. */
    public void startEscape(float threatYawDeg, Random r) {
        escape = true;
        this.threatYawDeg = threatYawDeg;
        detourTicks = 0;
        ticksLeft = 30 + r.nextInt(25);
        headingDeg = threatYawDeg + 180 + (r.nextFloat() - 0.5f) * 80;
        nextSaccade = 8 + r.nextInt(8);
    }

    /** Spontaneous flight: straight segments separated by saccades, for 2-5 s. */
    public void startCruise(float yawDeg, Random r) {
        escape = false;
        ticksLeft = 40 + r.nextInt(60);
        headingDeg = yawDeg;
        nextSaccade = 6 + r.nextInt(12);
    }

    public void stop() { ticksLeft = 0; }

    /** Advance one game tick. */
    public void step(boolean hitWall, Random r) {
        if (!active()) return;
        ticksLeft--;
        if (wallCooldown > 0) wallCooldown--;
        if (detourTicks > 0) detourTicks--;
        if (hitWall && wallCooldown == 0) {
            wallCooldown = 5;
            if (escape && detourTicks == 0) {
                // cornered: break out sideways, to the side the fly was already leaning to
                float side = Math.sin(Math.toRadians(headingDeg - threatYawDeg)) >= 0 ? 1 : -1;
                headingDeg = threatYawDeg + side * (75 + 20 * r.nextFloat());
                detourTicks = 15;
            } else headingDeg += (r.nextBoolean() ? 1 : -1) * (80 + 80 * r.nextFloat());
        } else if (--nextSaccade <= 0) {
            nextSaccade = 8 + r.nextInt(16);
            // while fleeing only jink; a full saccade could turn the fly back into the threat
            float size = escape ? 10 + 15 * r.nextFloat() : 30 + 70 * r.nextFloat();
            headingDeg += r.nextBoolean() ? size : -size;
        }
    }

    /** Signed turn (deg) from {@code yawDeg} toward the heading, limited to {@code maxDeg}. */
    public float turnFrom(float yawDeg, float maxDeg) {
        float d = (headingDeg - yawDeg) % 360f;
        if (d > 180) d -= 360;
        if (d < -180) d += 360;
        return Math.max(-maxDeg, Math.min(maxDeg, d));
    }
}
