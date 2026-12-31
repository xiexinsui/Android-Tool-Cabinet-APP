package com.decibelmeter.app;

/**
 * 「滴滴滴」序列：把间隔 / 时长 / 频率三个参数展开成一段可直接写进 AudioTrack 的样本，
 * 同时交代每一滴从第几帧开始，以及互相关要用的同相 / 正交参考。
 *
 * 刻意不 import 任何 Android 类：自检要拿它和相关算法对拍（参考自己跟自己相关必须落在
 * burstStart 上），这件事不该需要插上麦克风才能验。
 */
final class BeepSequence {

    static final int MIN_BURST_MS = 4;
    static final int MIN_INTERVAL_MS = 60;
    static final int MIN_FREQ_HZ = 300;
    static final int MAX_FREQ_HZ = 8000;
    /**
     * 间隔与单滴的上限。不是随手取的：整条流受 {@link #MAX_STREAM_BYTES} 约束，而构造器里
     * interval 还会被抬到 4×burst，所以这两个数决定了「滴数最多能塞下几条」。
     * 1000 / 200 之下，200 ms 单滴 + 1000 ms 间隔 + 300 ms 前导 ≈ 4.5 MB，还放得下两滴。
     */
    static final int MAX_INTERVAL_MS = 1000;
    static final int MAX_BURST_MS = 200;
    /** 第一滴之前的静音，免得被测到的是 play() 启动瞬间的杂音。 */
    static final int LEAD_MS = 300;
    private static final long MAX_STREAM_BYTES = 8L << 20;
    private static final double AMP = 0.8 * 32767.0;

    final int rate;
    final int burstFrames;
    final int intervalFrames;
    final int leadFrames;
    final int beepCount;
    /** 取整周期之后的实际频率，界面显示它而不是用户填的那个数。 */
    final double frequencyHz;
    final short[] stream;
    /** burstStart[k] = 第 k 滴第 0 个样本在 stream 中的下标，也就是它在输出流里的帧号。 */
    final long[] burstStart;
    /** 参考波形，逐位等于播出内容（含 Hann 窗）。相关用的必须就是它，不能另算一遍正弦。 */
    final double[] ref;
    /** 同包络、相位 +90° 的参考。与 ref 一起构成相位无关的模长检测。 */
    final double[] refQuad;
    /** sqrt(Σ ref²)，归一化互相关用。 */
    final double refNorm;

    BeepSequence(int rate, int intervalMs, int burstMs, int freqHz, int requestedBeeps) {
        this.rate = Math.max(8000, rate);
        int burst = msToFrames(Math.max(MIN_BURST_MS, burstMs), this.rate);
        // 间隔必须远大于单滴长度，否则跟踪窗口会够到上一滴的尾巴。
        int interval = msToFrames(Math.max(MIN_INTERVAL_MS, intervalMs), this.rate);
        interval = Math.max(interval, 4 * burst);
        int lead = msToFrames(LEAD_MS, this.rate);

        int beeps = Math.max(1, requestedBeeps);
        long total;
        do {
            total = (long) lead + (long) (beeps - 1) * interval + burst;
            if (total * 2 <= MAX_STREAM_BYTES) {
                break;
            }
            beeps = Math.max(1, beeps / 2);
        } while (true);

        this.burstFrames = burst;
        this.intervalFrames = interval;
        this.leadFrames = lead;
        this.beepCount = beeps;

        // 整周期：让同相与正交两路严格正交，模长才真的与相位无关。
        int cycles = Math.max(1, (int) Math.round(freqHz * (double) burst / this.rate));
        this.frequencyHz = cycles * (double) this.rate / burst;

        this.ref = new double[burst];
        this.refQuad = new double[ref.length];
        double step = 2.0 * Math.PI * cycles / burst;
        double energy = 0;
        for (int i = 0; i < burst; i++) {
            // 整窗 Hann。矩形窗的自相关顶点是折角，抛物线插值在折角处有偏且 p→1 发散。
            double env = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (burst - 1));
            double c = AMP * env * Math.cos(step * i);
            ref[i] = c;
            refQuad[i] = AMP * env * Math.sin(step * i);
            energy += c * c;
        }
        this.refNorm = Math.sqrt(energy);

        this.stream = new short[(int) total];
        this.burstStart = new long[beeps];
        for (int k = 0; k < beeps; k++) {
            int from = lead + k * interval;
            burstStart[k] = from;
            for (int i = 0; i < burst; i++) {
                stream[from + i] = (short) Math.round(ref[i]);
            }
        }
    }

    /**
     * 这组间隔 / 单滴参数下，{@link #MAX_STREAM_BYTES} 还塞得下几滴。
     *
     * 构造器遇到放不下时会把滴数一路减半，用户要 20 滴却只拿到 1 滴、且没有任何提示。
     * 调用方拿这个数先把请求夹到可行范围并说明原因，别让减半发生在没人看着的地方。
     */
    static int maxFeasibleBeeps(int rate, int intervalMs, int burstMs) {
        int r = Math.max(8000, rate);
        int interval = Math.max(msToFrames(Math.max(MIN_INTERVAL_MS, intervalMs), r),
                4 * msToFrames(Math.max(MIN_BURST_MS, burstMs), r));
        long lead = msToFrames(LEAD_MS, r);
        long budget = MAX_STREAM_BYTES / 2;
        if (budget < lead + interval) {
            return 1;
        }
        return (int) Math.max(1, (budget - lead) / interval + 1);
    }

    /** 输出总时长（ms），界面拿它算进度与预计耗时。 */
    long durationMs() {
        return stream.length * 1000L / rate;
    }

    /** 第 k 滴在输出流里第 0 个样本的帧号。 */
    long emitFrame(int k) {
        return burstStart[k];
    }

    private static int msToFrames(int ms, int rate) {
        // 先夹到 long 再取整：ms 大到 2^31/rate 以上时 ms*rate 会溢出 int，
        // 直接 (int) 会绕成一个负数或任意值，进而让 new short[...] 抛 OutOfMemoryError。
        long frames = Math.round(ms * (double) rate / 1000.0);
        return (int) Math.max(1, Math.min(frames, Integer.MAX_VALUE));
    }
}
