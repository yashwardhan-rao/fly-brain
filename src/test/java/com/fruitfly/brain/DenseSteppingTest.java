package com.fruitfly.brain;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Dense stepping must give the same answer as following the active list, and hand over cleanly in both directions. */
class DenseSteppingTest {
    private static final int INPUTS = 60, LAYER = 200, LAYERS = 4;

    private static LifConfig config(int denseThreshold) {
        LifConfig cfg = new LifConfig();
        cfg.dtMs = 0.5;
        cfg.threads = 1;
        cfg.idleEpsMv = 1e-4; // the list snaps neurons to rest at this distance, dense stepping does not
        cfg.denseThreshold = denseThreshold;
        return cfg;
    }

    /** Layers without feedback, so rounding differences cannot grow: every spike can be compared. */
    private static Connectome layered() {
        SyntheticConnectome s = new SyntheticConnectome();
        Random r = new Random(1);
        for (int i = 0; i < INPUTS; i++) s.neuron("in", 1, "L");
        for (int l = 0; l < LAYERS; l++) for (int i = 0; i < LAYER; i++) s.neuron("layer" + l, r.nextInt(4) == 0 ? -1 : 1, "L");
        for (int l = 0; l < LAYERS; l++) {
            int from = l == 0 ? 0 : INPUTS + (l - 1) * LAYER, size = l == 0 ? INPUTS : LAYER;
            for (int i = 0; i < LAYER; i++) for (int k = 0; k < 12; k++) s.edge(from + r.nextInt(size), INPUTS + l * LAYER + i, 10 + r.nextInt(60));
        }
        return s.build();
    }

    private static LifNetwork driven(Connectome c, int denseThreshold) {
        LifNetwork net = new LifNetwork(c, config(denseThreshold));
        int[] quarter = new int[LAYER / 2];
        for (int i = 0; i < quarter.length; i++) quarter[i] = INPUTS + LAYER + 2 * i;
        net.setPostsynapticGain(quarter, 0.25);
        for (int i = 0; i < INPUTS; i++) net.setStimulusRate(i, 120);
        for (int i = 0; i < 20; i++) net.setInjectedCurrent(INPUTS + i, 0.6);
        return net;
    }

    @Test
    void denseAndListSteppingProduceTheSameSpikes() {
        Connectome c = layered();
        LifNetwork list = driven(c, -1), dense = driven(c, 0);
        int differing = 0;
        for (int t = 0; t < 20; t++) {
            list.runMs(50);
            dense.runMs(50);
            for (int i = 0; i < c.n; i++) differing += Math.abs(list.spikesThisTick(i) - dense.spikesThisTick(i));
            list.endTick(50);
            dense.endTick(50);
        }
        assertFalse(list.isDense());
        assertTrue(dense.isDense());
        assertTrue(list.totalSpikes() > 5000, "the network must be busy: " + list.totalSpikes());
        // rounding may move a spike that only just crosses the threshold
        assertTrue(differing <= list.totalSpikes() / 1000, differing + " of " + list.totalSpikes() + " spikes differ");
    }

    @Test
    void switchingBackAndForthDoesNotChangeTheSpikes() {
        Connectome c = layered();
        LifNetwork list = driven(c, -1), switching = driven(c, 300);
        int toDense = 0, toList = 0, differing = 0;
        boolean was = false;
        for (int t = 0; t < 40; t++) {
            if (t % 10 == 0 || t % 10 == 4) { // 200 ms of input, 300 ms of silence
                for (LifNetwork net : new LifNetwork[]{list, switching}) for (int i = 0; i < INPUTS; i++) net.setStimulusRate(i, t % 10 == 0 ? 120 : 0);
            }
            for (int k = 0; k < 100; k++) {
                list.step();
                switching.step();
                if (switching.isDense() != was) {
                    was = !was;
                    if (was) toDense++; else toList++;
                }
            }
            for (int i = 0; i < c.n; i++) differing += Math.abs(list.spikesThisTick(i) - switching.spikesThisTick(i));
            list.endTick(50);
            switching.endTick(50);
        }
        assertTrue(toDense >= 3 && toList >= 3, "switched " + toDense + " times to dense, " + toList + " times back");
        assertTrue(list.totalSpikes() > 5000, "the network must be busy: " + list.totalSpikes());
        assertTrue(differing <= list.totalSpikes() / 1000, differing + " of " + list.totalSpikes() + " spikes differ");
    }

    @Test
    void theNetworkGoesIdleAfterDenseSteppingAndWakesUpAgain() {
        Connectome c = layered();
        LifNetwork net = new LifNetwork(c, config(100));
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < INPUTS; i++) net.setStimulusRate(i, 150);
            net.runMs(100);
            assertTrue(net.isDense(), "round " + round);
            net.clearStimuli();
            net.runMs(500);
            assertFalse(net.isDense(), "round " + round);
            assertEquals(0, net.activeNeurons(), "round " + round);
        }
        net.reset();
        assertEquals(-52f, net.membrane(INPUTS), 0f);
    }

    @Test
    void refractoryNeuronsStayClampedWhileDense() {
        SyntheticConnectome s = new SyntheticConnectome();
        int a = s.neuron("A", 1, "L");
        LifNetwork net = new LifNetwork(s.build(), config(0));
        net.setInjectedCurrent(a, 50.0); // 25 mV per step: fires at the first step after every refractory period
        net.runMs(200);
        assertTrue(net.isDense());
        assertEquals(400.0 / net.cfg.refractorySteps(), net.spikesThisTick(a), 1);
    }

    @Test
    void optionsThatOnlyTheListImplementsNeverRunDense() {
        Connectome c = layered();
        for (int option = 0; option < 3; option++) {
            LifConfig cfg = config(0);
            if (option == 0) cfg.synTauMs = 0;
            if (option == 1) cfg.adaptIncMv = 1;
            if (option == 2) cfg.maxJumpMv = 2;
            LifNetwork net = new LifNetwork(c, cfg);
            for (int i = 0; i < INPUTS; i++) net.setStimulusRate(i, 120);
            net.runMs(50);
            assertTrue(net.activeNeurons() > 0);
            assertFalse(net.isDense(), "option " + option);
        }
    }
}
