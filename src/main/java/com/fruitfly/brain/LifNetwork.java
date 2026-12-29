package com.fruitfly.brain;

import java.util.Arrays;
import java.util.SplittableRandom;

/**
 * Event-driven leaky integrate-and-fire simulation over a {@link Connectome}.
 *
 * <p>Each neuron is a point LIF unit (see {@link LifConfig}). A presynaptic spike adds
 * {@code sign * synapseCount * wSyn * gain} mV to every postsynaptic target after a fixed delay.
 * Only neurons that are away from rest, refractory, or have pending input are integrated each step ("active set"),
 * so a quiet brain is cheap and cost scales with actual activity rather than network size.</p>
 *
 * <p>Above {@link LifConfig#denseThreshold} active neurons (any fly in daylight) following a list in random order costs more
 * than visiting everyone in memory order. The network then switches to dense stepping: plain arrays, a loop the JIT
 * vectorises, and no per-synapse bookkeeping. Both follow the same equations. Dense stepping adds inputs in a different
 * order and does not snap neurons near rest, so in a chaotic network individual spikes differ while firing rates agree.</p>
 *
 * <p>Sensory input: {@link #setStimulusRate(int, double)} makes a neuron fire as a Poisson process at the given rate
 * (the neuron becomes a spike generator, as in Shiu et al. 2024); {@link #setInjectedCurrent(int, double)} adds a
 * constant depolarising drive (mV/ms) for graded inputs (e.g. lamina cells in the dark).</p>
 *
 * <p>Not thread-safe: one owner thread steps the network; observers read snapshots produced by the owner.</p>
 */
public final class LifNetwork {
    public final Connectome c;
    public final LifConfig cfg;
    public final int n;

    /**
     * Membrane state, STRIDE values per neuron side by side so that integrating one costs a single cache miss: V membrane
     * potential, G synaptic drive (mV, unused in delta-synapse mode), INJ injected mV per step, REF the step until which it
     * is refractory (int bits).
     */
    private final float[] state;
    private static final int STRIDE = 4, V = 0, G = 1, INJ = 2, REF = 3;
    /**
     * Step at which the last input on its way to a neuron arrives (0 or less = nothing sent yet), IDLE when the neuron is
     * not in the active list. One array for both, because spike delivery looks it up at every single synapse.
     */
    private final int[] lastArrival;
    private static final int IDLE = Integer.MIN_VALUE;
    private final float[][] delayBuf;     // [delaySteps+1][n]
    private final int slots;
    private final int delaySteps;
    private final int refSteps;
    private final float decay;            // exp(-dt/tau)
    private final float vRest, vThr, vReset, idleEps;
    private final float[] preScale;       // per presynaptic neuron: sign * wSyn * gain (* inhGain)
    private final float maxJump;
    private final boolean expSyn;
    private final float synDecay;         // exp(-dt/tauSyn)
    private final float synCoupling;      // exact contribution of g to v over one step
    private float[] inScale;              // per postsynaptic neuron input scaling (null = off)
    private final float[] thrAdd;         // adaptive threshold increment (mV)
    private final float adaptInc, adaptDecay;
    private final boolean adapt;

    private int[] activeList;
    private int activeCount;                // in dense stepping: refreshed every DENSE_RECOUNT_STEPS

    /** Neurons per block in dense stepping, so that integrating and scanning a block stays in the L1 cache. */
    private static final int BLOCK = 2048;
    private static final int DENSE_RECOUNT_STEPS = 50;
    /** Added and subtracted to flush values that would decay into (very slow) subnormal floats. */
    private static final float TINY = 1e-6f;
    private final int denseOn, denseOff;    // active neurons above / below which stepping switches (hysteresis)
    private boolean dense;
    private float[] dv, dg;                 // membrane and synaptic drive while dense; state[] keeps INJ and REF
    private int[] refList;                  // refractory neurons while dense ...
    private float[] refG;                   // ... and their frozen synaptic drive
    private int refCount;
    private int[] scaled;                   // neurons with an input scaling other than 1 (null = recompute)
    private int denseSteps;

    private final int nWorkers;
    private final int parallelThreshold;
    private final int[][] spikeBuf;       // per worker spike collection buffers
    private final int[] spikeCount;

    private final float[] stimProb;       // per-step spike probability for Poisson-driven neurons (0 = off)
    private int[] stimList = new int[256];
    private int stimCount;
    private final boolean[] inStim;

    private int[] injectList = new int[64];
    private int injectCount;
    private final boolean[] inInject;

    private final int[] spikeCountTick;   // spikes since the last tick boundary
    private final float[] rateEma;        // Hz
    private final int[] spikeLogNeuron;
    private final int[] spikeLogStep;
    private int spikeLogCount;
    private long totalSpikes;
    private long tickSpikeBase;            // totalSpikes at the last tick boundary (for reservoir sampling)
    private long stepIndex;
    private long lastTickStep;
    private double simTimeMs;

    private final SplittableRandom rng;

    public LifNetwork(Connectome c, LifConfig cfg) {
        this.c = c;
        this.cfg = cfg.copy();
        this.n = c.n;
        this.state = new float[n * STRIDE];
        this.lastArrival = new int[n];
        Arrays.fill(lastArrival, IDLE);
        this.delaySteps = this.cfg.delaySteps();
        this.slots = delaySteps + 1;
        this.delayBuf = new float[slots][n];
        this.refSteps = this.cfg.refractorySteps();
        this.decay = (float) Math.exp(-this.cfg.dtMs / this.cfg.tauMs);
        this.vRest = (float) this.cfg.vRest;
        this.vThr = (float) this.cfg.vThreshold;
        this.vReset = (float) this.cfg.vReset;
        this.idleEps = (float) this.cfg.idleEpsMv;
        this.maxJump = (float) this.cfg.maxJumpMv;
        this.preScale = new float[n];
        for (int i = 0; i < n; i++) {
            int s = c.ntSign[i];
            double scale = s * this.cfg.wSynMv * this.cfg.gain;
            if (s < 0) scale *= this.cfg.inhibitoryGain;
            preScale[i] = (float) scale;
        }
        if (this.cfg.inputNormSynapses > 0) {
            long[] totalIn = new long[n];
            for (int i = 0; i < n; i++) {
                for (int k = c.rowPtr[i]; k < c.rowPtr[i + 1]; k++) totalIn[c.postIdx[k]] += c.weight[k] & 0xFFFF;
            }
            inScale = new float[n];
            double K = this.cfg.inputNormSynapses;
            for (int j = 0; j < n; j++) inScale[j] = (float) (totalIn[j] > K ? K / totalIn[j] : 1.0);
        } else {
            inScale = null;
        }
        this.expSyn = this.cfg.synTauMs > 0;
        if (expSyn) {
            double tau = this.cfg.synTauMs, tm = this.cfg.tauMs, dt = this.cfg.dtMs;
            this.synDecay = (float) Math.exp(-dt / tau);
            // exact solution of dv/dt=(v0-v+g)/tm, dg/dt=-g/tau over one step: v += g * coupling
            if (Math.abs(tm - tau) < 1e-9) this.synCoupling = (float) ((dt / tm) * Math.exp(-dt / tm));
            else this.synCoupling = (float) ((tau / (tm - tau)) * (Math.exp(-dt / tm) - Math.exp(-dt / tau)));
        } else {
            this.synDecay = 0f;
            this.synCoupling = 0f;
        }
        this.adapt = this.cfg.adaptIncMv > 0;
        this.thrAdd = adapt ? new float[n] : null;
        this.adaptInc = (float) this.cfg.adaptIncMv;
        this.adaptDecay = (float) Math.exp(-this.cfg.dtMs / Math.max(1e-3, this.cfg.adaptTauMs));
        for (int i = 0; i < n; i++) state[i * STRIDE + V] = vRest;
        this.activeList = new int[Math.max(1024, n / 16)];
        boolean canDense = this.cfg.denseThreshold >= 0 && expSyn && !adapt && maxJump <= 0f && vThr > vRest;
        this.denseOn = canDense ? this.cfg.denseThreshold : Integer.MAX_VALUE;
        this.denseOff = canDense ? (int) (0.7 * denseOn) : 0;
        // below the dense threshold the hand-over to other threads costs more than it saves
        int auto = canDense ? 1 : Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() - 2));
        int threads = this.cfg.threads > 0 ? this.cfg.threads : auto;
        this.nWorkers = Math.max(1, threads);
        this.parallelThreshold = Math.max(64, this.cfg.parallelThreshold);
        this.spikeBuf = new int[nWorkers][];
        for (int t = 0; t < nWorkers; t++) spikeBuf[t] = new int[1024];
        this.spikeCount = new int[nWorkers];
        this.stimProb = new float[n];
        this.inStim = new boolean[n];
        this.inInject = new boolean[n];
        this.spikeCountTick = new int[n];
        this.rateEma = new float[n];
        int cap = Math.max(0, this.cfg.spikeLogCapacity);
        this.spikeLogNeuron = new int[cap];
        this.spikeLogStep = new int[cap];
        this.rng = new SplittableRandom(this.cfg.seed);
    }

    // ------------------------------------------------------------------ stimulation

    /** Drive neuron i as a Poisson spike generator at {@code hz} spikes/s (0 removes the drive). */
    public void setStimulusRate(int i, double hz) {
        float p = (float) Math.min(1.0, Math.max(0.0, hz) * cfg.dtMs / 1000.0);
        if (p > 0f) {
            stimProb[i] = p;
            if (!inStim[i]) {
                inStim[i] = true;
                if (stimCount == stimList.length) stimList = Arrays.copyOf(stimList, stimCount * 2);
                stimList[stimCount++] = i;
            }
        } else if (inStim[i]) {
            stimProb[i] = 0f;
            // lazily removed at next compaction
        }
    }

    /** Set the same Poisson rate on every neuron of a population. */
    public void setStimulusRate(int[] neurons, double hz) {
        for (int i : neurons) setStimulusRate(i, hz);
    }

    /** Remove all Poisson drives. */
    public void clearStimuli() {
        for (int k = 0; k < stimCount; k++) {
            int i = stimList[k];
            stimProb[i] = 0f;
            inStim[i] = false;
        }
        stimCount = 0;
    }

    /** Constant depolarising drive in mV per ms (negative allowed = hyperpolarising). 0 removes it. */
    public void setInjectedCurrent(int i, double mvPerMs) {
        float perStep = (float) (mvPerMs * cfg.dtMs);
        if (perStep != 0f) {
            state[i * STRIDE + INJ] = perStep;
            if (!inInject[i]) {
                inInject[i] = true;
                if (injectCount == injectList.length) injectList = Arrays.copyOf(injectList, injectCount * 2);
                injectList[injectCount++] = i;
            }
            activate(i);
        } else if (inInject[i]) {
            state[i * STRIDE + INJ] = 0f;
        }
    }

    public void clearInjectedCurrents() {
        for (int k = 0; k < injectCount; k++) {
            int i = injectList[k];
            state[i * STRIDE + INJ] = 0f;
            inInject[i] = false;
        }
        injectCount = 0;
    }

    /** Force a spike now (e.g. a mechanosensory tap). */
    public void forceSpike(int i) {
        emitSpike(i);
    }

    /**
     * Multiply all synaptic input to the given neurons by {@code gain} (composes with in-degree normalisation).
     * Used for documented per-cell-type corrections such as the high spike threshold of Kenyon cells.
     */
    public void setPostsynapticGain(int[] ids, double gain) {
        if (inScale == null) {
            inScale = new float[n];
            Arrays.fill(inScale, 1f);
        }
        for (int i : ids) inScale[i] *= (float) gain;
        scaled = null;
    }

    /** Current postsynaptic input scaling of neuron i (1 = literal). */
    public float postsynapticGain(int i) { return inScale == null ? 1f : inScale[i]; }

    // ------------------------------------------------------------------ stepping

    /** Advance one integration step (cfg.dtMs). */
    public void step() {
        if (dense) {
            if (++denseSteps % DENSE_RECOUNT_STEPS == 0) {
                activeCount = countActive();
                if (activeCount < denseOff) leaveDense();
            }
        } else if (activeCount > denseOn) {
            enterDense();
        }
        if (dense) stepDense(); else stepSparse();
        stepIndex++;
        simTimeMs += cfg.dtMs;
    }

    private void stepSparse() {
        final int step = (int) stepIndex;
        final int readSlot = (int) (stepIndex % slots);
        final float[] in = delayBuf[readSlot];

        // Poisson-driven neurons: spike generators
        if (stimCount > 0) {
            int w = 0;
            for (int k = 0; k < stimCount; k++) {
                int i = stimList[k];
                float p = stimProb[i];
                if (p <= 0f) { inStim[i] = false; continue; }
                stimList[w++] = i;
                if (rng.nextFloat() < p) {
                    emitSpike(i);
                    state[i * STRIDE + V] = vReset;
                    state[i * STRIDE + REF] = Float.intBitsToFloat(step + refSteps);
                    activate(i);
                }
            }
            stimCount = w;
        }
        // injected currents
        if (injectCount > 0) {
            int w = 0;
            for (int k = 0; k < injectCount; k++) {
                int i = injectList[k];
                if (state[i * STRIDE + INJ] == 0f) { inInject[i] = false; continue; }
                injectList[w++] = i;
                activate(i);
            }
            injectCount = w;
        }

        // Integrate active neurons. Each neuron's state is touched only by the worker owning its segment of the
        // active list; spikes are collected per worker and delivered afterwards on the calling thread (delivery
        // appends newly activated neurons and may reallocate activeList).
        final int count = activeCount;
        int w;
        if (count >= parallelThreshold && nWorkers > 1) {
            final int T = nWorkers;
            final int chunk = (count + T - 1) / T;
            final int[] newCounts = new int[T];
            java.util.stream.IntStream.range(0, T).parallel().forEach(t -> {
                int s = t * chunk, e = Math.min(count, s + chunk);
                newCounts[t] = e > s ? integrateSegment(s, e, step, in, t) - s : 0;
            });
            w = 0;
            for (int t = 0; t < T; t++) {
                int s = t * chunk, c = newCounts[t];
                if (c > 0 && s != w) System.arraycopy(activeList, s, activeList, w, c);
                w += c;
            }
            activeCount = w;
            for (int t = 0; t < T; t++) {
                int[] sb = spikeBuf[t];
                for (int k = 0, n = spikeCount[t]; k < n; k++) emitSpike(sb[k]);
                spikeCount[t] = 0;
            }
        } else {
            w = integrateSegment(0, count, step, in, 0);
            activeCount = w;
            int[] sb = spikeBuf[0];
            for (int k = 0, n = spikeCount[0]; k < n; k++) emitSpike(sb[k]);
            spikeCount[0] = 0;
        }
    }

    /**
     * Integrate neurons activeList[s..e), compacting survivors in place from index s; spikes are appended to
     * spikeBuf[worker]. Returns the index one past the last survivor.
     */
    private int integrateSegment(final int s, final int e, final int step, final float[] in, final int worker) {
        int[] sb = spikeBuf[worker];
        int sc = 0;
        int w = s;
        final int[] list = activeList;
        final float[] st = state;
        final float[] norm = maxJump > 0f ? null : inScale; // with a cap the scaling is applied per synapse, see emitSpike
        for (int k = s; k < e; k++) {
            final int i = list[k];
            float input = in[i];
            in[i] = 0f;
            if (norm != null) input *= norm[i];
            final int o = i * STRIDE;
            float vi = st[o + V];
            final float inj = st[o + INJ];
            boolean refractory = step < Float.floatToRawIntBits(st[o + REF]);
            float ta = 0f;
            if (adapt) {
                ta = thrAdd[i] * adaptDecay;
                thrAdd[i] = ta;
            }
            float gi = 0f;
            boolean spiked = false;
            if (expSyn) {
                // Shiu et al. 2024 formulation: inputs add to g; g drives v and decays; both frozen while refractory
                gi = st[o + G] + input;
                if (refractory) {
                    vi = vReset;
                } else {
                    vi = vRest + (vi - vRest) * decay + gi * synCoupling + inj;
                    gi *= synDecay;
                    if (vi >= vThr + ta) {
                        spiked = true;
                        vi = vReset;
                        gi = 0f;
                    }
                }
                st[o + G] = gi;
            } else if (refractory) {
                vi = vReset; // clamp during refractory period; inputs arriving now are dropped
            } else {
                vi = vRest + (vi - vRest) * decay + input + inj;
                if (vi >= vThr + ta) {
                    spiked = true;
                    vi = vReset;
                }
            }
            if (spiked) {
                st[o + REF] = Float.intBitsToFloat(step + refSteps);
                refractory = true;
                if (adapt) thrAdd[i] = ta + adaptInc;
                if (sc == sb.length) sb = spikeBuf[worker] = Arrays.copyOf(sb, sc * 2);
                sb[sc++] = i;
            }
            st[o + V] = vi;
            boolean keep = refractory || inj != 0f || Math.abs(vi - vRest) > idleEps
                    || Math.abs(gi) > idleEps || (adapt && thrAdd[i] > idleEps) || (lastArrival[i] > step && inputPending(i));
            if (keep) {
                list[w++] = i;
            } else {
                st[o + V] = vRest;
                lastArrival[i] = IDLE;
            }
        }
        spikeCount[worker] = sc;
        return w;
    }

    /** Whether any input is on its way; excitation and inhibition arriving together can cancel exactly. */
    private boolean inputPending(int i) {
        for (float[] slot : delayBuf) if (slot[i] != 0f) return true;
        return false;
    }

    // ------------------------------------------------------------------ dense stepping

    /** True while every neuron is integrated in memory order instead of following the active list. */
    public boolean isDense() { return dense; }

    private void enterDense() {
        if (dv == null) {
            dv = new float[n];
            dg = new float[n];
            refList = new int[n];
            refG = new float[n];
        }
        final int step = (int) stepIndex;
        refCount = 0;
        for (int i = 0, o = 0; i < n; i++, o += STRIDE) {
            dv[i] = state[o + V];
            dg[i] = lastArrival[i] == IDLE ? 0f : state[o + G];
            if (step < Float.floatToRawIntBits(state[o + REF])) refList[refCount++] = i;
        }
        denseSteps = 0;
        dense = true;
    }

    /** Back to the active list: everyone away from rest, refractory, driven or with input on its way. */
    private void leaveDense() {
        dense = false;
        final int step = (int) stepIndex;
        activeCount = 0;
        for (int i = 0, o = 0; i < n; i++, o += STRIDE) {
            boolean active = step < Float.floatToRawIntBits(state[o + REF]) || state[o + INJ] != 0f
                    || Math.abs(dv[i] - vRest) > idleEps || Math.abs(dg[i]) > idleEps || inputPending(i);
            state[o + V] = active ? dv[i] : vRest;
            state[o + G] = active ? dg[i] : 0f;
            lastArrival[i] = active ? step + delaySteps - 1 : IDLE; // the latest that input already sent can arrive
            if (active) append(i);
        }
    }

    private int countActive() {
        int k = 0;
        for (int i = 0; i < n; i++) if (Math.abs(dv[i] - vRest) > idleEps || Math.abs(dg[i]) > idleEps) k++;
        return k;
    }

    /** The same update as {@link #integrateSegment}, with the rare cases handled outside the loop over all neurons. */
    private void stepDense() {
        final int step = (int) stepIndex;
        final float[] in = delayBuf[(int) (stepIndex % slots)], v = dv, g = dg;

        int w = 0;
        for (int k = 0; k < stimCount; k++) {
            int i = stimList[k];
            float p = stimProb[i];
            if (p <= 0f) { inStim[i] = false; continue; }
            stimList[w++] = i;
            if (rng.nextFloat() < p) {
                emitSpike(i);
                v[i] = vReset;
                startRefractory(i, step);
            }
        }
        stimCount = w;

        if (inScale != null) {
            if (scaled == null) scaled = java.util.stream.IntStream.range(0, n).filter(i -> inScale[i] != 1f).toArray();
            for (int i : scaled) in[i] *= inScale[i];
        }
        w = 0;
        for (int k = 0; k < injectCount; k++) {
            int i = injectList[k];
            float inj = state[i * STRIDE + INJ];
            if (inj == 0f) { inInject[i] = false; continue; }
            injectList[w++] = i;
            v[i] += inj / decay; // the update below multiplies by decay
        }
        injectCount = w;
        // refractory: v is clamped and g only collects input, so take them out of the update and put them back afterwards
        w = 0;
        for (int k = 0; k < refCount; k++) {
            int i = refList[k];
            if (step >= Float.floatToRawIntBits(state[i * STRIDE + REF])) continue;
            refList[w] = i;
            refG[w++] = g[i] + in[i];
            v[i] = vRest;
            g[i] = 0f;
            in[i] = 0f;
        }
        refCount = w;

        int[] sb = spikeBuf[0];
        int sc = 0;
        for (int s = 0; s < n; s += BLOCK) {
            final int e = Math.min(n, s + BLOCK);
            integrateBlock(v, g, in, s, e, vRest, decay, synCoupling, synDecay);
            Arrays.fill(in, s, e, 0f);
            if (sc + BLOCK > sb.length) sb = spikeBuf[0] = Arrays.copyOf(sb, sb.length * 2 + BLOCK);
            sc = collectSpikes(v, s, e, vThr, sb, sc);
        }

        for (int k = 0; k < refCount; k++) {
            int i = refList[k];
            v[i] = vReset;
            g[i] = refG[k];
        }
        for (int k = 0; k < sc; k++) {
            int i = sb[k];
            v[i] = vReset;
            g[i] = 0f;
            startRefractory(i, step);
        }
        for (int k = 0; k < sc; k++) emitSpike(sb[k]);
    }

    private void startRefractory(int i, int step) {
        int o = i * STRIDE + REF;
        if (step >= Float.floatToRawIntBits(state[o])) refList[refCount++] = i; // otherwise it is listed already
        state[o] = Float.intBitsToFloat(step + refSteps);
    }

    // Small static loops over plain arrays: this is the shape C2 vectorises.

    private static void integrateBlock(float[] v, float[] g, float[] in, int s, int e, float rest, float decay, float coupling, float synDecay) {
        for (int i = s; i < e; i++) {
            float gi = g[i] + in[i];
            v[i] = rest + (v[i] - rest) * decay + gi * coupling;
            g[i] = (gi * synDecay + TINY) - TINY;
        }
    }

    private static int collectSpikes(float[] v, int s, int e, float threshold, int[] out, int count) {
        for (int i = s; i < e; i++) if (v[i] >= threshold) out[count++] = i;
        return count;
    }

    /** Run for approximately {@code ms} milliseconds of simulated time. */
    public void runMs(double ms) {
        int steps = (int) Math.round(ms / cfg.dtMs);
        for (int s = 0; s < steps; s++) step();
    }

    private void activate(int i) {
        if (!dense && lastArrival[i] == IDLE) {
            lastArrival[i] = 0;
            append(i);
        }
    }

    private void append(int i) {
        if (activeCount == activeList.length) activeList = Arrays.copyOf(activeList, activeCount * 2);
        activeList[activeCount++] = i;
    }

    private void emitSpike(int i) {
        totalSpikes++;
        spikeCountTick[i]++;
        // reservoir sample of this tick's spikes (uniform over the whole tick, not just the first spikes)
        final int logCap = spikeLogNeuron.length;
        if (logCap > 0) {
            if (spikeLogCount < logCap) {
                spikeLogNeuron[spikeLogCount] = i;
                spikeLogStep[spikeLogCount] = (int) (stepIndex - lastTickStep);
                spikeLogCount++;
            } else {
                long seen = totalSpikes - tickSpikeBase; // spikes so far this tick, including this one
                long j = rng.nextLong(seen);
                if (j < logCap) {
                    spikeLogNeuron[(int) j] = i;
                    spikeLogStep[(int) j] = (int) (stepIndex - lastTickStep);
                }
            }
        }
        final float scale = preScale[i];
        if (scale == 0f) return; // neuromodulatory / unknown transmitter: no fast synaptic effect
        final int writeSlot = (int) ((stepIndex + delaySteps) % slots);
        final float[] out = delayBuf[writeSlot];
        final int[] post = c.postIdx;
        final short[] wgt = c.weight;
        final int a = c.rowPtr[i], b = c.rowPtr[i + 1];
        if (dense) {
            for (int k = a; k < b; k++) out[post[k]] += scale * (wgt[k] & 0xFFFF);
            return;
        }
        final float cap = maxJump;
        final float[] norm = cap > 0f ? inScale : null; // without a cap the input is scaled once, on arrival
        final int arrival = (int) stepIndex + delaySteps;
        final int[] last = lastArrival;
        for (int k = a; k < b; k++) {
            final int j = post[k];
            float jump = scale * (wgt[k] & 0xFFFF);
            if (cap > 0f) {
                if (norm != null) jump *= norm[j];
                if (jump > cap) jump = cap; else if (jump < -cap) jump = -cap;
            }
            out[j] += jump;
            final int before = last[j];
            if (before != arrival) {
                last[j] = arrival;
                if (before == IDLE) append(j);
            }
        }
    }

    // ------------------------------------------------------------------ observation

    /** Number of spikes of neuron i since the last {@link #endTick(double)}. */
    public int spikesThisTick(int i) { return spikeCountTick[i]; }

    /** Smoothed firing rate (Hz) of neuron i, updated at tick boundaries. */
    public float rateHz(int i) { return rateEma[i]; }

    public float membrane(int i) { return dense ? dv[i] : state[i * STRIDE + V]; }
    /** Neurons away from rest or with pending input (refreshed twice per 50 ms at dt 0.5 while {@link #isDense()}). */
    public int activeNeurons() { return activeCount; }
    public long totalSpikes() { return totalSpikes; }
    public long stepIndex() { return stepIndex; }
    public double simTimeMs() { return simTimeMs; }
    public int spikeLogCount() { return spikeLogCount; }
    public int spikeLogNeuron(int k) { return spikeLogNeuron[k]; }
    /** Step offset (from tick start) of the k-th logged spike. */
    public int spikeLogStep(int k) { return spikeLogStep[k]; }

    /** Sum of spikes this tick over a population. */
    public int spikesThisTick(int[] pop) {
        int s = 0;
        for (int i : pop) s += spikeCountTick[i];
        return s;
    }

    /** Mean firing rate (Hz) of a population over the elapsed tick window of {@code windowMs}. */
    public double populationRateHz(int[] pop, double windowMs) {
        if (pop.length == 0 || windowMs <= 0) return 0;
        return spikesThisTick(pop) * 1000.0 / (pop.length * windowMs);
    }

    /** Mean smoothed rate (Hz) of a population. */
    public double populationEmaHz(int[] pop) {
        if (pop.length == 0) return 0;
        double s = 0;
        for (int i : pop) s += rateEma[i];
        return s / pop.length;
    }

    /**
     * Close the current observation window: update EMA rates from the spike counts of the elapsed {@code tickMs},
     * then reset the per-tick counters and the spike log. Call once per game tick after stepping.
     */
    public void endTick(double tickMs) {
        double alpha = 1.0 - Math.exp(-tickMs / cfg.rateEmaMs);
        float a = (float) alpha, b = 1f - a;
        float toHz = (float) (1000.0 / tickMs);
        // only neurons that spiked have non-zero counts; but EMA must decay for all -> vectorised loop
        for (int i = 0; i < n; i++) {
            float r = rateEma[i] * b;
            int s = spikeCountTick[i];
            if (s != 0) {
                r += a * s * toHz;
                spikeCountTick[i] = 0;
            }
            rateEma[i] = r;
        }
        spikeLogCount = 0;
        lastTickStep = stepIndex;
        tickSpikeBase = totalSpikes;
    }

    /** Reset all state (membranes, pending input, counters), keeping stimuli configuration cleared. */
    public void reset() {
        Arrays.fill(state, 0f);
        for (int i = 0; i < n; i++) state[i * STRIDE + V] = vRest;
        Arrays.fill(lastArrival, IDLE);
        for (float[] s : delayBuf) Arrays.fill(s, 0f);
        if (thrAdd != null) Arrays.fill(thrAdd, 0f);
        activeCount = 0;
        dense = false;
        clearStimuli();
        clearInjectedCurrents();
        Arrays.fill(spikeCountTick, 0);
        Arrays.fill(rateEma, 0f);
        spikeLogCount = 0;
        totalSpikes = 0;
        tickSpikeBase = 0;
        stepIndex = 0;
        lastTickStep = 0;
        simTimeMs = 0;
    }
}
