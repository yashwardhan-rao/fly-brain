package com.fruitfly.gametest;

import com.fruitfly.FruitFlyMod;
import com.fruitfly.brain.MotorDecoder;
import com.fruitfly.entity.FlyEntity;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Whole-loop test on a real server: world -> senses -> connectome -> decoder -> body. A player-sized mob without AI runs
 * at a fly and the resulting movement is measured. The headless benches stop at the decoded mode and cannot see a fly
 * that "escapes" without going anywhere.
 *
 * <p>Lanes run side by side, far enough apart not to sense each other. The game-test server ticks as fast as it can, so
 * tests with brains pace it to 20 ticks/s: the brains run in wall-clock time.</p>
 */
public final class FlyBehaviourGameTest implements FabricGameTest {
    private static final int SETTLE = 50, SPRINT_TICKS = 70, CHASE_TICKS = 180;

    private enum Kind { CHASE, INDOORS, SPRINT, SNEAK, STAND, ALONE, SUGAR }

    private static final class Lane {
        final Kind kind;
        final Vec3 origin;
        final boolean brain;
        FlyEntity fly;
        Zombie threat;
        int t, trial, launchTick, airTicks, startles;
        double launchDist, minDist;
        Vec3 last;
        double path;
        boolean wasFlying;
        final Map<MotorDecoder.Mode, Integer> modes = new EnumMap<>(MotorDecoder.Mode.class);
        int trials, escaped, launchedEarly;
        int flightTicks, flights, feedTicks, ticks, wallTicks;

        Lane(Kind kind, Vec3 origin, boolean brain) { this.kind = kind; this.origin = origin; this.brain = brain; }
    }

    private static void log(String f, Object... a) { FruitFlyMod.LOGGER.info("[flytest] " + String.format(Locale.ROOT, f, a)); }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 2000, batch = "behaviour")
    public void behaviour(GameTestHelper h) {
        // the last lane is the fly that found no free brain
        run(h, 28, 650, 5, Kind.SPRINT, Kind.SNEAK, Kind.STAND, Kind.ALONE, Kind.SUGAR, Kind.SPRINT);
    }

    /** The pursuer keeps running for 9 s, well past the end of the first escape flight. */
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 2000, batch = "chase")
    public void sustainedChase(GameTestHelper h) {
        run(h, 64, 290, 4, Kind.CHASE, Kind.CHASE, Kind.CHASE, Kind.CHASE, Kind.CHASE);
    }

    /**
     * The same chase over a hundred times for flies without a brain, which catches the rare failures that a handful of
     * trials misses. Nothing here runs in wall-clock time, so it is not paced.
     */
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 3000, batch = "brainless")
    public void brainlessChase(GameTestHelper h) {
        Kind[] kinds = new Kind[16];
        Arrays.fill(kinds, Kind.CHASE);
        run(h, 64, 1900, 0, kinds);
    }

    /** Chased toward a wall under a low roof, with only the sides open: the fly must turn along the wall, not press into it. */
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 3000, batch = "indoors")
    public void indoorChase(GameTestHelper h) {
        Kind[] kinds = new Kind[16];
        Arrays.fill(kinds, Kind.INDOORS);
        run(h, 64, 1900, 0, kinds);
    }

    private static void run(GameTestHelper h, int half, int total, int brains, Kind... kinds) {
        ServerLevel level = h.getLevel();
        FruitFlyMod.BRAIN.preload().join();
        BlockPos base = h.absolutePos(new BlockPos(0, 1, 0)).offset(kinds[0] == Kind.INDOORS ? 600 : 200, 0, 200); // its walls must not stand in the other arenas
        List<Lane> lanes = new ArrayList<>();
        for (int i = 0; i < kinds.length; i++) {
            BlockPos c = base.offset(0, 0, i * (2 * half + 26));
            for (int x = -half; x <= half; x++) for (int z = -half; z <= half; z++) {
                BlockPos p = c.offset(x, -1, z);
                if ((p.getX() & 15) == 0 && (p.getZ() & 15) == 0 || Math.abs(x) == half || Math.abs(z) == half) level.setChunkForced(p.getX() >> 4, p.getZ() >> 4, true);
                level.setBlockAndUpdate(p, (kinds[i] == Kind.SUGAR ? Blocks.HONEY_BLOCK : Blocks.GRASS_BLOCK).defaultBlockState());
            }
            if (kinds[i] == Kind.INDOORS) {
                for (int z = -12; z <= 12; z++) {
                    for (int y = 0; y < 3; y++) level.setBlockAndUpdate(c.offset(-6, y, z), Blocks.STONE.defaultBlockState());
                    for (int x = -6; x <= 12; x++) level.setBlockAndUpdate(c.offset(x, 3, z), Blocks.STONE.defaultBlockState());
                }
            }
            lanes.add(new Lane(kinds[i], Vec3.atBottomCenterOf(c), i < brains));
        }
        FruitFlyMod.CONFIG.maxBrains = brains;
        long[] deadline = {System.nanoTime()};
        int[] tick = {0};
        h.onEachTick(() -> {
            if (tick[0] > total) return;
            long wait = deadline[0] - System.nanoTime();
            if (brains > 0 && wait > 0) {
                try { Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            deadline[0] = Math.max(deadline[0], System.nanoTime() - 50_000_000L) + 50_000_000L;
            for (Lane l : lanes) step(level, l);
            if (tick[0]++ == total) finish(h, lanes);
        });
    }

    private static void step(ServerLevel level, Lane l) {
        if (l.fly == null) begin(level, l);
        FlyEntity fly = l.fly;
        if (l.brain && fly.brain() == null) return; // waiting for its connectome
        l.t++;
        l.ticks++;
        l.modes.merge(fly.getMode(), 1, Integer::sum);
        boolean flying = fly.isFlyingState();
        if (flying) l.flightTicks++;
        if (flying && fly.horizontalCollision) l.wallTicks++;
        if (flying && !l.wasFlying) l.flights++;
        if (fly.getMode() == MotorDecoder.Mode.FEED) l.feedTicks++;
        Vec3 pos = fly.position();
        if (l.last != null) l.path += pos.distanceTo(l.last);
        l.last = pos;

        boolean longChase = l.kind == Kind.CHASE || l.kind == Kind.INDOORS;
        boolean chase = longChase || l.kind == Kind.SPRINT || l.kind == Kind.SNEAK;
        if (chase && l.t > SETTLE) {
            double speed = l.kind == Kind.SNEAK ? 0.065 : 0.28;
            Vec3 rel = pos.subtract(l.threat.position()).multiply(1, 0, 1);
            double d = rel.length();
            // the chase counts the gap to the pursuer's body, so that passing overhead is not a catch
            l.minDist = Math.min(l.minDist, longChase ? Math.sqrt(l.threat.getBoundingBox().distanceToSqr(pos)) : d);
            if (l.launchTick < 0 && flying && !l.wasFlying) { l.launchTick = l.t; l.launchDist = d; }
            if (flying) l.airTicks++;
            if (d > 0.3) {
                Vec3 p = l.threat.position().add(rel.scale(speed / d));
                l.threat.moveTo(p.x, l.origin.y, p.z, 0, 0);
            }
            int len = l.kind == Kind.SPRINT ? SPRINT_TICKS : longChase ? CHASE_TICKS : 150;
            if (l.t == SETTLE + len) {
                boolean ok = l.airTicks > 0 && l.minDist > 0.8 && (d > 2 || longChase);
                l.trials++;
                if (ok) l.escaped++;
                log("%s brain=%b trial %d: launch at %.1f blocks, airborne %d ticks, closest %.1f, separation at end %.1f, modes %s, rt %.2f -> %s", l.kind, l.brain, l.trial,
                        l.launchTick < 0 ? -1 : l.launchDist, l.airTicks, l.minDist, d, l.modes, fly.brain() == null ? 0 : fly.brain().realTimeFactor(), ok ? "escaped" : "CAUGHT");
                if (l.launchDist > 5) l.launchedEarly++;
                fly.discard();
                l.threat.discard();
                l.fly = null;
                l.trial++;
            }
        }
        l.wasFlying = flying;
    }

    private static void begin(ServerLevel level, Lane l) {
        l.t = 0; l.launchTick = -1; l.launchDist = 0; l.airTicks = 0; l.minDist = 1e9; l.last = null; l.wasFlying = false;
        if (l.kind == Kind.CHASE || l.kind == Kind.INDOORS || l.kind == Kind.SPRINT || l.kind == Kind.SNEAK) l.modes.clear();
        FlyEntity fly = FruitFlyMod.FRUIT_FLY.create(level);
        fly.moveTo(l.origin.x, l.origin.y, l.origin.z, l.trial * 77f, 0);
        if (!l.brain) fly.disableBrain();
        level.addFreshEntity(fly);
        l.fly = fly;
        double dist = switch (l.kind) { case CHASE, INDOORS, SPRINT -> 9; case SNEAK -> 6; case STAND -> 2.5; default -> -1; };
        if (dist > 0) {
            Zombie z = EntityType.ZOMBIE.create(level);
            z.setNoAi(true);
            z.setInvulnerable(true);
            z.moveTo(l.origin.x + dist, l.origin.y, l.origin.z, 0, 0);
            level.addFreshEntity(z);
            l.threat = z;
        }
    }

    private static void finish(GameTestHelper h, List<Lane> lanes) {
        List<String> bad = new ArrayList<>();
        for (Lane l : lanes) {
            log("SUMMARY %s brain=%b: trials %d escaped %d early %d | ticks %d airborne %d wall %d flights %d path %.1f feed %d modes %s", l.kind, l.brain, l.trials, l.escaped, l.launchedEarly,
                    l.ticks, l.flightTicks, l.wallTicks, l.flights, l.path, l.feedTicks, l.modes);
            if (l.kind == Kind.SPRINT && (l.trials < 3 || l.escaped < l.trials)) bad.add("a sprinting player caught the fly (brain=" + l.brain + ") " + (l.trials - l.escaped) + "/" + l.trials);
            if (l.kind == Kind.CHASE && (l.trials < 1 || l.escaped < l.trials)) bad.add("a persistent pursuer caught the fly (brain=" + l.brain + ")");
            if (l.kind == Kind.SUGAR && l.feedTicks < 20) bad.add("no feeding on honey");
            if ((l.kind == Kind.ALONE || l.kind == Kind.STAND) && l.path < 8) bad.add("fly sat still: " + l.kind);
            if (l.fly != null) l.fly.discard();
            if (l.threat != null) l.threat.discard();
        }
        // cornered flies do get caught: 64-78 % escaped per run when this was written, so this only catches a clear regression
        int indoor = lanes.stream().filter(l -> l.kind == Kind.INDOORS).mapToInt(l -> l.trials).sum();
        int indoorEscaped = lanes.stream().filter(l -> l.kind == Kind.INDOORS).mapToInt(l -> l.escaped).sum();
        if (indoorEscaped < 0.5 * indoor) bad.add("only " + indoorEscaped + "/" + indoor + " flies escaped indoors");
        if (bad.isEmpty()) h.succeed(); else h.fail(String.join("; ", bad));
    }
}
