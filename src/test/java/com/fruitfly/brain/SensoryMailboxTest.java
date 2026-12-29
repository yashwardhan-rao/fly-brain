package com.fruitfly.brain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SensoryMailboxTest {
    private final AnnotatedConnectome s = new AnnotatedConnectome();
    private final int l1 = s.neuron("L1", -1, "R");
    private final int mi1 = s.neuron("Mi1", 1, "R");
    private final int[] sugar = s.neurons(4, "LB3b", 1, "", "gustatory", "");
    private final int[] head = s.neurons(4, "BM_InOm", 1, "", "mechanosensory", "");
    private final PopulationIndex pi;
    private final SensoryEncoders encoders;
    private final LifNetwork net;
    private final SensoryMailbox box = new SensoryMailbox();

    SensoryMailboxTest() {
        s.hex(mi1, 10, 10);
        s.retina(l1, "R", 10, 10, Connectome.RETINA_L1);
        Connectome c = s.build();
        pi = new PopulationIndex(c);
        encoders = new SensoryEncoders(c, pi, new RetinaGeometry(c), new SensoryEncoders.Params());
        LifConfig cfg = new LifConfig();
        cfg.dtMs = 0.5;
        net = new LifNetwork(c, cfg);
    }

    private static SensoryFrame light(float luminance) {
        SensoryFrame f = new SensoryFrame();
        f.luminance = new float[]{luminance};
        return f;
    }

    /** Spikes of {@code ids} in one brain tick after everything posted so far. */
    private int tick(int... ids) {
        box.deliver(encoders, pi, net, 50);
        net.runMs(50);
        int n = net.spikesThisTick(ids);
        net.endTick(50);
        return n;
    }

    @Test
    void aLightThatGoesOnWhileTheBrainLagsIsStillSeen() {
        box.post(light(0.1f), Map.of());
        tick(mi1);
        assertEquals(0, tick(mi1), "nothing changes, nothing posted");
        // the light goes on in the first of three frames that arrive during one slow brain tick
        for (int i = 0; i < 3; i++) box.post(light(0.9f), Map.of());
        assertTrue(tick(mi1) > 0, "ON transient");
        box.post(light(0.9f), Map.of());
        assertEquals(0, tick(mi1), "the transient lasts one tick");
    }

    @Test
    void briefEventsSurviveMergingButStatesDoNot() {
        SensoryFrame hit = light(0.5f);
        hit.damage = 1;
        hit.windLeft = 1;
        hit.addTaste("LB3b", 1);
        box.post(hit, Map.of());
        SensoryFrame after = light(0.5f);
        box.post(after, Map.of());
        assertTrue(tick(head) > 0, "the damage of the frame the brain missed");
        assertEquals(0, after.damage, "the posted frame itself is untouched");
        SensoryFrame merged = after.withEventsOf(hit);
        assertEquals(1f, merged.taste.get("LB3b"));
        assertEquals(0f, merged.windLeft);
        assertTrue(after.taste.isEmpty());
        box.post(after, Map.of());
        assertEquals(0, tick(head), "events are delivered once");
    }

    @Test
    void stimuliOverrideTheSensesAndEnd() {
        box.post(light(0.5f), Map.of("LB3b", 200.0));
        assertTrue(tick(sugar) > 0);
        box.post(light(0.5f), Map.of("LB3b", 200.0));
        box.post(light(0.5f), Map.of("LB3b", 0.0));
        assertEquals(0, tick(sugar), "the end of a stimulus is not lost");
        SensoryFrame meal = light(0.5f);
        meal.addTaste("LB3b", 1);
        box.post(meal, Map.of("LB3b", 0.0));
        assertTrue(tick(sugar) > 0, "a stimulus that ends does not silence real taste");
    }
}
