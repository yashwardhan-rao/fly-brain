package com.fruitfly.entity;

import com.fruitfly.FruitFlyConfig;
import com.fruitfly.brain.MotorDecoder;
import com.fruitfly.brain.SensoryEncoders;
import com.fruitfly.brain.SensoryFrame;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;

import java.util.Random;

/**
 * The fly's "spinal cord and biomechanics": turns a decoded {@link MotorDecoder.MotorCommand} into motion.
 *
 * <p>Everything here is hand-built (see docs/research/embodied-precedents.md §11): absolute speed gains, flight
 * physics, hysteresis, and an optional reflex layer: odor taxis, exploration and collision avoidance, which only act
 * when the brain issues no locomotor command, and a looming reflex that backs up the giant fibre. The HUD shows when the reflex layer is driving.</p>
 */
public final class FlyBody {
    /** Ticks a looming threat may last before the reflex layer jumps for a brain that has not (0.25 s, ~1.5 blocks of sprint). */
    private static final int BRAIN_HEAD_START_TICKS = 5;

    public static final class State {
        public boolean flying;
        public double hoverY;
        public boolean reflexDriving;
        public int escapeTicks;
        public int collisionTurnTicks;
        public double collisionTurnSign = 1;
        public double exploreTimer, boutForward, boutYaw;
        public float proboscis;
        public final FlightBout bout = new FlightBout();
        /** The current escape was started by the reflex layer, not by the giant fibre. */
        public boolean reflexEscape;
        /** How long a threat has been looming, in ticks (capped just above the head start). */
        public int loomTicks;
        public double smoothedForward, smoothedYaw;
        final Random random = new Random();
    }

    private FlyBody() {}

    public static void travel(FlyEntity fly, MotorDecoder.MotorCommand cmd, SensoryFrame frame, FruitFlyConfig cfg, State st) {
        final double dt = 0.05;
        MotorDecoder.Mode mode = cmd == null ? MotorDecoder.Mode.IDLE : cmd.mode;
        double fwd = cmd == null ? 0 : cmd.forward;
        double yaw = cmd == null ? 0 : cmd.yaw;
        double bwd = cmd == null ? 0 : cmd.backward;
        boolean brainPresent = fly.brain() != null;
        st.reflexDriving = false;

        // ---------------- reflex layer (hand-built fallback) ----------------
        boolean spontaneousTakeoff = false;
        // IDLE means the decoder found every channel below threshold; what is left in them is diffuse noise
        boolean locomotorSilence = mode == MotorDecoder.Mode.IDLE || (fwd < 0.05 && Math.abs(yaw) < 0.05 && bwd < 0.05);
        boolean stationaryMode = mode == MotorDecoder.Mode.FEED || mode == MotorDecoder.Mode.GROOM || mode == MotorDecoder.Mode.SONG
                || mode == MotorDecoder.Mode.HALT || mode == MotorDecoder.Mode.BRAKE || mode == MotorDecoder.Mode.ESCAPE
                || mode == MotorDecoder.Mode.LANDING;
        if (cfg.reflexLayer && locomotorSilence && !stationaryMode && !st.flying && frame != null) {
            float[] val = WorldSenses.odorValence(frame);
            double good = val[0], bad = val[1];
            if (st.collisionTurnTicks > 0) {
                st.collisionTurnTicks--;
                yaw = 0.8 * st.collisionTurnSign;
                fwd = 0.1;
                st.reflexDriving = true;
            } else if (!Float.isNaN(frame.odorBearingDeg) && good > 0.08 && good > bad) {
                // chemotaxis: turn toward the odor bearing, walk when roughly aligned
                double b = frame.odorBearingDeg;
                yaw = Mth.clamp(b / 45.0, -1, 1) * 0.7;
                fwd = Math.abs(b) < 60 ? 0.35 * Math.min(1, good * 2) : 0.05;
                st.reflexDriving = true;
            } else if (bad > 0.3 && !Float.isNaN(frame.odorBearingDeg)) {
                // aversion: turn away and walk
                double b = frame.odorBearingDeg;
                yaw = -Math.signum(b == 0 ? 1 : b) * 0.7;
                fwd = 0.3;
                st.reflexDriving = true;
            } else if (!brainPresent || mode == MotorDecoder.Mode.IDLE) {
                // exploration bouts: real flies alternate walking bouts and pauses
                st.exploreTimer -= dt;
                if (st.exploreTimer <= 0) {
                    double choice = st.random.nextDouble();
                    boolean walk = choice < 0.5;
                    spontaneousTakeoff = choice > 0.65 && cfg.flightEnabled;
                    st.boutForward = walk ? 0.2 + 0.3 * st.random.nextDouble() : 0;
                    st.boutYaw = walk ? (st.random.nextDouble() - 0.5) * 0.9 : (st.random.nextDouble() < 0.3 ? (st.random.nextDouble() - 0.5) : 0);
                    st.exploreTimer = 0.8 + 2.5 * st.random.nextDouble();
                }
                fwd = st.boutForward;
                yaw = st.boutYaw;
                st.reflexDriving = fwd > 0 || yaw != 0;
            }
        }
        if (fly.horizontalCollision && st.collisionTurnTicks <= 0 && !st.flying) {
            st.collisionTurnTicks = 8;
            st.collisionTurnSign = st.random.nextBoolean() ? 1 : -1;
        }

        // ---------------- mode arbitration on top of channels ----------------
        // a pursuer closes in slowly on a fly that already flies away from it, so an airborne fly reacts to half the expansion
        double minExpansion = SensoryEncoders.LOOM_MIN_EXPANSION_DEG_PER_S * (st.flying ? 0.5 : 1);
        SensoryFrame.VisualObject loom = frame == null ? null : frame.strongestLoom(minExpansion);
        float bodyYaw = fly.getYRot();
        float threatYaw = loom == null ? bodyYaw : bodyYaw + loom.azimuthDeg;
        boolean threatened = loom != null && loom.isThreat(minExpansion);
        st.loomTicks = threatened ? Math.min(st.loomTicks + 1, BRAIN_HEAD_START_TICKS + 1) : Math.max(0, st.loomTicks - 1);
        // looming reflex: turns a fly that is already airborne away from its pursuer, and makes a grounded one jump if it
        // has no brain (beyond maxBrains) or if its giant fibre (ESCAPE below) is late: brains lag on a busy machine
        boolean dodge = cfg.reflexLayer && threatened && !st.bout.fleeingFrom(threatYaw);
        boolean jumpNow = dodge && !st.flying && (cfg.flightEnabled || fly.onGround())
                && (!brainPresent || st.loomTicks > BRAIN_HEAD_START_TICKS);
        if (jumpNow) st.reflexDriving = true;
        switch (mode) {
            case ESCAPE -> {
                // a late spike must not restart an escape in progress: the threat may be behind the fly by now
                if (st.escapeTicks == 0 && !st.bout.escaping()) jumpNow = true;
                st.escapeTicks++;
                fwd = 0;
                yaw = 0;
            }
            case BRAKE -> { fwd = 0; yaw = 0; }
            case HALT -> { fwd *= 0.2; yaw *= 0.1; }
            case BACKWARD -> { fwd = -0.5 * Math.max(bwd, 0.3); }
            case FEED, GROOM, SONG -> { fwd = 0; yaw *= 0.3; }
            default -> { }
        }
        if (mode != MotorDecoder.Mode.ESCAPE) st.escapeTicks = 0;

        // smooth commands (DN → behaviour lag ~150 ms already consumed by the decoder; this removes tick jitter)
        st.smoothedForward += 0.35 * (fwd - st.smoothedForward);
        st.smoothedYaw += 0.35 * (yaw - st.smoothedYaw);
        double f = st.smoothedForward, yw = st.smoothedYaw;

        // ---------------- flight state ----------------
        // the brain decides to take off; the bout supplies the heading and duration it does not encode (see FlightBout)
        boolean wantFly = cfg.flightEnabled && (mode == MotorDecoder.Mode.FLYING || jumpNow || spontaneousTakeoff);
        boolean launch = false;
        if (jumpNow && cfg.flightEnabled) {
            st.reflexEscape = mode != MotorDecoder.Mode.ESCAPE;
            st.bout.startEscape(threatYaw, st.random);
            st.hoverY = fly.getY() + 1.8 + 1.2 * st.random.nextDouble();
        } else if (dodge && cfg.flightEnabled && (st.flying || wantFly)) {
            // still being chased while airborne: dodge again instead of sinking or cruising into the pursuer. The giant
            // fibre cannot ask for this, its jump refractory runs in brain time and a loaded machine stretches it to 3-5 s
            launch = !st.flying;
            st.reflexEscape = true;
            st.bout.startEscape(threatYaw, st.random);
            st.hoverY = Math.max(st.hoverY, fly.getY() + 1);
        } else if (wantFly && !st.flying) {
            st.bout.startCruise(bodyYaw, st.random);
            st.hoverY = fly.getY() + 1.2 + 1.5 * st.random.nextDouble();
            launch = true;
        }
        if (wantFly) st.flying = true;
        if (!cfg.flightEnabled || (mode == MotorDecoder.Mode.LANDING && !st.bout.escaping())) st.bout.stop();
        if (!jumpNow && !launch) st.bout.step(fly.horizontalCollision, st.random);
        boolean bout = st.bout.active();
        if (bout && (st.reflexEscape || !st.bout.escaping())) st.reflexDriving = true;
        if ((mode == MotorDecoder.Mode.LANDING && !bout) || (st.flying && !cfg.flightEnabled)) {
            if (fly.onGround() || fly.isInWater()) {
                st.flying = false;
                if (fly.decoder() != null) fly.decoder().setFlying(false);
            }
        }
        if (st.flying && !bout && mode != MotorDecoder.Mode.FLYING && mode != MotorDecoder.Mode.LANDING && mode != MotorDecoder.Mode.ESCAPE
                && (fly.onGround() || fly.isInWater())) {
            st.flying = false;
            if (fly.decoder() != null) fly.decoder().setFlying(false);
        }

        // ---------------- rotation ----------------
        double turnRate = st.flying ? cfg.flightTurnRateDegPerS : cfg.turnRateDegPerS;
        float newYaw = bout ? bodyYaw + st.bout.turnFrom(bodyYaw, (float) (turnRate * dt)) : bodyYaw + (float) (yw * turnRate * dt);
        fly.setYRot(newYaw);
        fly.yBodyRot = newYaw;
        fly.yHeadRot = newYaw;
        fly.setXRot(0);

        // ---------------- translation ----------------
        Vec3 forward = WorldSenses.forward(newYaw);
        double scale = fly.getFlyScale();
        double speedPerTick = (st.flying ? cfg.flightSpeedBlocksPerS : cfg.walkSpeedBlocksPerS) * scale / 20.0;
        // flies sideslip: during a bout the velocity follows the heading at once while the body is still turning
        Vec3 target = bout ? WorldSenses.forward(st.bout.headingDeg()).scale(st.bout.speed() * speedPerTick) : forward.scale(f * speedPerTick);
        Vec3 v = fly.getDeltaMovement();
        if (jumpNow) {
            // giant-fibre escape: ~30 ms jump backwards/upwards, then flight if enabled
            Vec3 away = bout ? WorldSenses.forward(st.bout.headingDeg()) : WorldSenses.forward(threatYaw).scale(-1);
            v = new Vec3(away.x * 0.35 * scale, 0.42 * scale, away.z * 0.35 * scale);
        } else if (st.flying) {
            fly.setNoGravity(true);
            double vy;
            boolean decoderAirborne = bout || mode == MotorDecoder.Mode.FLYING || mode == MotorDecoder.Mode.ESCAPE;
            if (!decoderAirborne) {
                // the decoder has left flight (LANDING, or the FLYING->IDLE exit once wing power is gone, or no brain):
                // descend until onGround/isInWater clears st.flying above; hovering forever would deadlock the body
                vy = -0.09;
            } else {
                double err = st.hoverY - fly.getY();
                vy = Mth.clamp(err * 0.15, -0.08, st.bout.escaping() ? 0.2 : 0.08) + 0.01 * Math.sin(fly.tickCount * 0.6);
                if (launch) vy = 0.25;
                else if (err > 0) vy = Math.max(vy, v.y * 0.8); // keep the momentum of the jump
                if (fly.verticalCollision && !fly.verticalCollisionBelow && err > 0) st.hoverY = fly.getY();
            }
            v = new Vec3(v.x * 0.75 + target.x * 0.25, vy, v.z * 0.75 + target.z * 0.25);
            if (fly.horizontalCollision && decoderAirborne) st.hoverY = fly.getY() + 0.5;
        } else {
            fly.setNoGravity(false);
            double vy = v.y - fly.getGravity();
            if (fly.onGround() && vy < 0) vy = -0.02;
            double friction = fly.onGround() ? 0.55 : 0.9;
            v = new Vec3(v.x * friction + target.x * (1 - friction), vy, v.z * friction + target.z * (1 - friction));
            if (fly.onGround() && f > 0.05 && fly.horizontalCollision && fly.tickCount % 4 == 0) v = v.add(0, 0.25 * scale, 0); // step up
        }
        fly.setDeltaMovement(v);
        fly.move(MoverType.SELF, fly.getDeltaMovement());

        // ---------------- animation state ----------------
        float targetProb = mode == MotorDecoder.Mode.FEED ? (float) Mth.clamp(cmd.feed * 1.5, 0.7, 1) : 0;
        st.proboscis += (targetProb - st.proboscis) * 0.3f;
    }
}
