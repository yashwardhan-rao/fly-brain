package com.fruitfly.entity;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class FlightBoutTest {
    @Test
    void escapeOutrunsASprinterForMoreThanASecond() {
        for (int seed = 0; seed < 200; seed++) {
            Random r = new Random(seed);
            FlightBout b = new FlightBout();
            float threatYaw = r.nextFloat() * 360;
            b.startEscape(threatYaw, r);
            assertTrue(b.escaping());
            double away = 0;
            int ticks = 0;
            while (b.active()) {
                away += -Math.cos(Math.toRadians(b.headingDeg() - threatYaw)) * b.speed() * 8 / 20;
                b.step(false, r);
                ticks++;
            }
            assertTrue(ticks >= 30 && ticks <= 55, "ticks " + ticks);
            assertTrue(away > 5, "seed " + seed + " only got " + away + " blocks away");
        }
    }

    @Test
    void everyEscapeStartsAwayFromTheThreat() {
        FlightBout b = new FlightBout();
        assertFalse(b.fleeingFrom(0));
        for (int seed = 0; seed < 200; seed++) {
            b.startEscape(350, new Random(seed));
            assertTrue(b.fleeingFrom(350));
            assertTrue(b.fleeingFrom(-10));
            assertFalse(b.fleeingFrom(170), "flying into a threat ahead");
        }
        b.startCruise(180, new Random(1));
        assertFalse(b.fleeingFrom(0), "cruising is not escaping");
    }

    @Test
    void aCorneredFlyBreaksOutSidewaysAndIsNotTurnedBackIntoTheWall() {
        for (int seed = 0; seed < 200; seed++) {
            Random r = new Random(seed);
            FlightBout b = new FlightBout();
            b.startEscape(0, r);
            double leaning = Math.sin(Math.toRadians(b.headingDeg()));
            b.step(true, r);
            double sideways = Math.sin(Math.toRadians(b.headingDeg()));
            assertTrue(Math.abs(sideways) > 0.9 && sideways * leaning >= 0, "heading " + b.headingDeg());
            for (int i = 0; i < 14; i++) {
                assertTrue(b.fleeingFrom(0), "turn cut short after " + i);
                b.step(false, r);
            }
        }
    }

    @Test
    void turnTakesTheShortWayAndIsRateLimited() {
        FlightBout b = new FlightBout();
        b.startCruise(170, new Random(1));
        assertEquals(-20, b.turnFrom(190, 30), 1e-3);
        assertEquals(20, b.turnFrom(-210, 30), 1e-3);
        assertEquals(30, b.turnFrom(90, 30), 1e-3);
    }

    @Test
    void wallTurnsTheFlyAndStopEndsTheBout() {
        Random r = new Random(3);
        FlightBout b = new FlightBout();
        b.startCruise(0, r);
        b.step(true, r);
        assertTrue(Math.abs(b.headingDeg()) >= 80, "heading " + b.headingDeg());
        b.stop();
        assertFalse(b.active());
        assertEquals(0, b.speed());
    }
}
