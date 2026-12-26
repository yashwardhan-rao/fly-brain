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
