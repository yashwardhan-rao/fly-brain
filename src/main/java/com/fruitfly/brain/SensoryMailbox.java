package com.fruitfly.brain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Hands the senses from the game thread to the brain thread. Holds one frame: when the brain lags, frames it did not get to
 * are merged instead of queued. Encoding several frames before a single brain tick would erase whatever only shows in
 * the difference between two frames (a light going on or off), because the last frame overwrites the rates.
 */
public final class SensoryMailbox {
    private SensoryFrame frame;
    private Map<String, Double> stimuli = new LinkedHashMap<>();

    /**
     * Game thread: leave the senses of this game tick. The frame must not be modified afterwards.
     *
     * @param stimuli population spec to rate (Hz) driven on top of the senses, 0 = the stimulus has ended
     */
    public synchronized void post(SensoryFrame latest, Map<String, Double> stimuli) {
        frame = frame == null ? latest : latest.withEventsOf(frame);
        this.stimuli.putAll(stimuli);
    }

    /** Brain thread: apply what was posted since the last call, if anything, before stepping one tick of {@code tickMs}. */
    public void deliver(SensoryEncoders encoders, PopulationIndex populations, LifNetwork net, double tickMs) {
        SensoryFrame f;
        Map<String, Double> stim;
        synchronized (this) {
            if (frame == null) return;
            f = frame;
            stim = stimuli;
            frame = null;
            stimuli = new LinkedHashMap<>();
        }
        // ended stimuli first, so that they do not silence neurons the senses drive
        stim.forEach((spec, hz) -> { if (hz <= 0) net.setStimulusRate(populations.resolve(spec), 0); });
        encoders.apply(f, net, tickMs);
        stim.forEach((spec, hz) -> { if (hz > 0) net.setStimulusRate(populations.resolve(spec), hz); });
    }
}
