package com.fruitfly.brain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SensoryFrameTest {
    private static SensoryFrame.VisualObject object(float azimuth, float size, float expansion, boolean fly) {
        return new SensoryFrame.VisualObject(azimuth, 0, size, expansion, 0, fly);
    }

    @Test
    void aCloseFlyDoesNotHideAnApproachingPlayer() {
        SensoryFrame f = new SensoryFrame();
        SensoryFrame.VisualObject player = object(90, 30, 60, false);
        f.objects.add(object(-90, 60, 300, true));
        f.objects.add(player);
        f.objects.add(object(-45, 70, 400, true));
        assertSame(player, f.strongestLoom(30));
        assertTrue(player.isThreat(30));
    }

    @Test
    void aBigSlowObjectDoesNotHideAFastOne() {
        SensoryFrame f = new SensoryFrame();
        SensoryFrame.VisualObject fast = object(0, 15, 60, false);
        f.objects.add(object(180, 100, 25, false));
        f.objects.add(fast);
        assertSame(fast, f.strongestLoom(30));
    }

    @Test
    void aLowerThresholdTurnsASlowPursuerIntoAThreat() {
        SensoryFrame f = new SensoryFrame();
        f.objects.add(object(180, 34, 18, false));
        assertFalse(f.strongestLoom(30).isThreat(30));
        assertTrue(f.strongestLoom(15).isThreat(15));
    }

    @Test
    void recedingObjectsAndFliesAreNoThreat() {
        SensoryFrame f = new SensoryFrame();
        f.objects.add(object(0, 80, -50, false));
        assertNull(f.strongestLoom(30));
        f.objects.add(object(0, 60, 300, true));
        assertFalse(f.strongestLoom(30).isThreat(30));
    }
}
