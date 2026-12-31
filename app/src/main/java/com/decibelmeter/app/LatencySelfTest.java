package com.decibelmeter.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 延时测量的自检：不碰任何音频硬件，纯拿假数据验数学。
 *
 * 仓库没有测试源集（app/src 下只有 main），为一个工具引 JUnit 不值，就把验证放进应用里，
 * 顺便让用户也能自己跑一遍确认这台机器的算法没跑偏。三条各有分工：
 *
 * 1. 参考自相关——守「两端锚点一致」这条规矩。谁以后只给播放侧加了淡入而忘了参考，
 *    测出的数会凭空多出一段，而这一项会立刻不通过。
 * 2. ClockMap 插值——时间戳对反推时刻的算术，外加「位置从不推进必须报 frozen，
 *    而不是给一个像样的数」。
 * 3. 注入回声——已知偏移的假录音加噪声与反相，端到端验相关、亚样本修正与模长的反相免疫。
 */
final class LatencySelfTest {

    private static final int RATE = 48000;
    private static final int TOTAL_CHECKS = 5;

    private LatencySelfTest() {
    }

    /** 每项返回若干行日志；全部通过时第一行是「自检通过」。 */
    static List<String> run() {
        List<String> out = new ArrayList<>();
        int failed = 0;
        failed += checkReferenceSelfCorrelation(out);
        failed += checkClockMap(out);
        failed += checkInjectedEcho(out);
        failed += checkDirectAndReflection(out);
        failed += checkDominantFrequency(out);
        out.add(0, failed == 0 ? "自检通过（" + TOTAL_CHECKS + " 项）"
                : "自检有 " + failed + " 项不通过");
        return out;
    }

    /** 参考波形跟自己相关，每滴的峰必须正好落在 burstStart 上、亚样本修正接近 0。 */
    private static int checkReferenceSelfCorrelation(List<String> out) {
        BeepSequence s = new BeepSequence(RATE, 400, 25, 3000, 6);
        double[] win = new double[s.stream.length];
        for (int i = 0; i < win.length; i++) {
            win[i] = s.stream[i];
        }
        int worst = 0;
        double worstSub = 0;
        // 整段窗口只报最早峰，所以逐滴单独开窗：每窗长度 = 间隔，下一滴被排除在窗外
        for (int k = 0; k < s.beepCount; k++) {
            int from = (int) s.burstStart[k];
            int lags = Math.min(s.intervalFrames, win.length - from - s.burstFrames);
            if (lags <= 0) {
                continue;
            }
            double[] slice = new double[lags + s.burstFrames];
            System.arraycopy(win, from, slice, 0, slice.length);
            LatencyEngine.Hit h = LatencyEngine.match(
                    slice, lags, s.burstFrames, s.ref, s.refQuad, s.refNorm);
            if (h == null) {
                out.add("自检 1: 第 " + (k + 1) + " 滴算不出相关峰");
                worst++;
                continue;
            }
            if (h.peakLag != 0) {
                out.add("自检 1: 第 " + (k + 1) + " 滴峰在 " + h.peakLag + "，应为 0");
                worst++;
            }
            worstSub = Math.max(worstSub, Math.abs(h.subFrame));
            if (k == 0 && h.nccf < 0.999) {
                out.add("自检 1: 自相关 nccf 只有 " + fmt(h.nccf, 3) + "，参考与播出内容不一致");
                worst++;
            }
        }
        if (worstSub > 0.05) {
            // Hann 整窗的目的就是让峰真正是二次的；这条超了说明窗形或插值被改坏了
            out.add("自检 1: 亚样本偏差最大 " + fmt(worstSub, 3) + " 帧（应 < 0.05）");
            worst++;
        }
        out.add("自检 1 参考自相关: " + (worst == 0 ? "通过" : "不通过")
                + "，最大亚样本偏差 " + fmt(worstSub, 4) + " 帧");
        return worst == 0 ? 0 : 1;
    }

    /** 观测对落在完美直线上时，回插必须精确；位置卡死必须报 frozen。 */
    private static int checkClockMap(List<String> out) {
        ClockMap map = new ClockMap();
        map.reset(RATE);
        final long t0 = 1_000_000_000_000L;
        final int step = 4800;   // 100 ms 一对，跟真机上「每写一块采一次」的量级一致
        for (int i = 0; i < 8; i++) {
            long p = (long) i * step;
            long n = nanoForFrame(p, t0);
            // 这一组故意让 wall 与 HAL 重合（偏移 0），单独测回插算术
            map.add(p, n, n);
        }
        int bad = 0;
        double expect = nanoForFrame(3L * step, t0);
        double got = map.timeOf(3L * step);
        if (Math.abs(got - expect) > 1.0) {
            out.add("自检 2: 恰在观测对上取时刻差了 " + fmt(got - expect, 3) + " ns");
            bad++;
        }
        // 往回 1 帧：48 kHz 下一帧就是 20.8 µs，这条卡的是「只回插不外推」的算法本身
        long frame = 3L * step - 1;
        double back = map.timeOf(frame);
        double want = expect - 1_000_000_000.0 / RATE;
        if (Math.abs(back - want) > 0.01) {
            out.add("自检 2: 回退 1 帧差了 " + fmt(back - want, 3) + " ns");
            bad++;
        }
        // 落在两对观测之间
        long aheadFrame = 5L * step + 2400;
        double ahead = map.timeOf(aheadFrame);
        double aheadWant = nanoForFrame(aheadFrame, t0);
        if (Math.abs(ahead - aheadWant) > 1.0) {
            out.add("自检 2: 两对观测之间插值差了 " + fmt(ahead - aheadWant, 3) + " ns");
            bad++;
        }
        long roundTrip = map.frameAt(aheadWant);
        if (Math.abs(roundTrip - aheadFrame) > 1) {
            out.add("自检 2: 时刻反算帧号偏了 " + (roundTrip - aheadFrame) + " 帧");
            bad++;
        }
        double implied = map.impliedRate();
        if (Math.abs(implied - RATE) > 1) {
            out.add("自检 2: 由观测反推速率 " + fmt(implied, 1) + " Hz，应为 " + RATE);
            bad++;
        }
        // 排空阶段位置停住而时间照走，这些对不能把反推速率拉低（真机上曾报出 43506 Hz）
        ClockMap drained = new ClockMap();
        drained.reset(RATE);
        for (int i = 0; i < 8; i++) {
            long p = (long) i * step;
            long n = nanoForFrame(p, t0);
            drained.add(p, n, n);
        }
        for (int i = 0; i < 20; i++) {
            long stalled = 7L * step;
            drained.add(stalled, nanoForFrame(stalled, t0) + (i + 1) * 10_000_000L,
                    nanoForFrame(stalled, t0) + (i + 1) * 10_000_000L);
        }
        double drainedRate = drained.impliedRate();
        if (Math.abs(drainedRate - RATE) > 1) {
            out.add("自检 2: 排空尾部把反推速率拉到了 " + fmt(drainedRate, 1) + " Hz");
            bad++;
        }
        ClockMap stuck = new ClockMap();
        stuck.reset(RATE);
        for (int i = 0; i < 8; i++) {
            long n = t0 + i * 20_000_000L;
            stuck.add(12345L, n, n);
        }
        if (!stuck.frozen()) {
            out.add("自检 2: 帧位置从不推进却没报 frozen");
            bad++;
        }
        if (stuck.hasExact()) {
            out.add("自检 2: 卡死的时间戳被当成了有效时钟");
            bad++;
        }
        ClockMap empty = new ClockMap();
        empty.reset(RATE);
        if (!Double.isNaN(empty.timeOf(0))) {
            out.add("自检 2: 一个锚点都没有时不该给数，应返回 NaN 让上层标估算");
            bad++;
        }
        empty.setFallbackAnchor(0, t0);
        if (Math.abs(empty.timeOf(RATE) - (t0 + 1_000_000_000.0)) > 1.0) {
            out.add("自检 2: 兜底锚点的线性外推不对");
            bad++;
        }
        // wall↔HAL 桥：真机上 AudioTimestamp.nanoTime 与 System.nanoTime() 实测差过五个小时，
        // 少了这个桥，frameAtWall 会换回一个九位数帧号，拿去当下标直接越界
        ClockMap bridged = new ClockMap();
        bridged.reset(RATE);
        long skew = 5L * 3600L * 1_000_000_000L;
        for (int i = 0; i < 8; i++) {
            long p = (long) i * step;
            bridged.add(p, nanoForFrame(p, t0), nanoForFrame(p, t0) + skew);
        }
        long probe = 2L * step + 960;
        long wall = nanoForFrame(probe, t0) + skew;
        long gotFrame = bridged.frameAtWall(wall);
        if (Math.abs(gotFrame - probe) > 1) {
            out.add("自检 2: 跨域桥接后帧号差 " + (gotFrame - probe) + "，桥没生效");
            bad++;
        }
        // 模拟真机那台的样子：同一个物理事件，播放侧与采集侧的 HAL 各按自己的纪元报数
        // （差的就是累计休眠时间），但两侧各自桥接之后必须落回同一个 wall 时刻——
        // 延时是两侧相减得来的，这个「落回同一点」就是相减有意义的前提
        long xFrame = 2L * step + 960;
        long xWall = nanoForFrame(xFrame, t0) + skew;
        // frameAtWall 与 timeOfWall 必须互逆，否则预测窗与结果换算各说各话
        if (Math.abs(bridged.frameAtWall(xWall) - xFrame) > 1) {
            out.add("自检 2: frameAtWall 没把 wall 时刻换回正确帧号");
            bad++;
        }
        if (Math.abs(bridged.timeOfWall(xFrame) - xWall) > 2.0) {
            out.add("自检 2: timeOfWall 与 frameAtWall 不互逆");
            bad++;
        }
        ClockMap second = new ClockMap();
        second.reset(RATE);
        long otherSkew = 12_345_678_901L;   // 采集侧另一个纪元
        for (int i = 0; i < 8; i++) {
            long p = (long) i * step;
            long w = nanoForFrame(p, t0) + skew;
            second.add(p, w - otherSkew, w);
        }
        double deltaWall = second.timeOfWall(xFrame) - bridged.timeOfWall(xFrame);
        if (Math.abs(deltaWall) > 2.0) {
            out.add("自检 2: 两侧换到 wall 域后同一事件仍差 " + fmt(deltaWall / 1e6, 3) + " ms");
            bad++;
        }
        // 不桥接直接相减就是这个 bug 的原样：报出的「延时」其实是两侧的纪元差
        long rawDelta = (long) (second.timeOf(xFrame) - bridged.timeOf(xFrame));
        if (Math.abs(rawDelta) < 1000L) {
            out.add("自检 2: 未桥接的两侧相减居然接近 0，测试没有区分度");
            bad++;
        }
        out.add("自检 2 时钟映射: " + (bad == 0 ? "通过" : "不通过")
                + "（含 wall↔HAL 跨域桥，纪元差 " + fmt(skew / 1e9, 0) + " s）");
        return bad == 0 ? 0 : 1;
    }

    /**
     * 主音频率读数：这是新暴露给用户的一个数字，错了没人看得出来，所以拿已知正弦验一遍。
     * 顺带确认静音不会报出一个假频率（返回 NaN 才对）。
     */
    private static int checkDominantFrequency(List<String> out) {
        final int fft = 2048;
        SpectrumAnalyzer analyzer = new SpectrumAnalyzer(fft, RATE);
        short[] tone = new short[fft];
        int bad = 0;
        int[] targets = {500, 1000, 3000};
        for (int hz : targets) {
            for (int i = 0; i < fft; i++) {
                tone[i] = (short) Math.round(12000.0 * Math.sin(2 * Math.PI * hz * i / RATE));
            }
            double got = analyzer.dominantHz(tone, fft);
            // 分辨率 = 48000/2048 ≈ 23.4 Hz，容差给半个频点再加一点余量
            if (Double.isNaN(got) || Math.abs(got - hz) > 12) {
                out.add("自检 5: 给 " + hz + " Hz 读出 "
                        + (Double.isNaN(got) ? "NaN" : fmt(got, 1) + " Hz"));
                bad++;
            }
        }
        // 纯噪声与全静音都不该报频率，否则界面上会出现一个凭空的「1023 Hz」
        short[] silence = new short[fft];
        if (!Double.isNaN(analyzer.dominantHz(silence, fft))) {
            out.add("自检 5: 静音报出了频率");
            bad++;
        }
        Random rnd = new Random(4242L);
        short[] hiss = new short[fft];
        for (int i = 0; i < fft; i++) {
            hiss[i] = (short) (rnd.nextGaussian() * 4000.0);
        }
        if (!Double.isNaN(analyzer.dominantHz(hiss, fft))) {
            out.add("自检 5: 白噪声被当成了单音");
            bad++;
        }
        out.add("自检 5 主音频率: " + (bad == 0 ? "通过" : "不通过")
                + "（分辨率 " + fmt(RATE / (double) fft, 1) + " Hz）");
        return bad == 0 ? 0 : 1;
    }

    /** 第 f 帧在该直线上的时刻：t0 + f / rate。 */
    private static long nanoForFrame(long f, long t0) {
        return t0 + Math.round(f * 1_000_000_000.0 / RATE);
    }

    /** 已知偏移的假录音（含衰减、白噪、反相）里能不能把偏移原样拿回来。 */
    private static int checkInjectedEcho(List<String> out) {
        BeepSequence s = new BeepSequence(RATE, 400, 25, 3000, 4);
        int m = s.burstFrames;
        // 分辨率有物理下限：25 ms 的窄带突发用相位无关的模长检测时，相关峰在几十帧内
        // 几乎是平的，亚毫秒级的偏移本来就分不出来。所以容差给 0.3 ms，并把实测最差误差
        // 打出来让人看见——工具真正的精度就是这个数，测 30–400 ms 的延时绰绰有余。
        double toleranceMs = 0.3;
        int[] offsets = {18, 77, 403};
        int bad = 0;
        double worst = 0;
        Random rnd = new Random(20261203L);
        for (int oi = 0; oi < offsets.length; oi++) {
            int shift = offsets[oi];
            for (int sign = 1; sign >= -1; sign -= 2) {
                // 衰减到约 -25 dBFS：真实回路经过空气与音量衰减之后就是这个量级
                double gain = sign * 0.056;
                double[] rec = new double[shift + s.burstFrames * 3];
                for (int i = 0; i < rec.length; i++) {
                    rec[i] = rnd.nextGaussian() * 300.0;
                }
                for (int j = 0; j < s.burstFrames; j++) {
                    rec[shift + j] += s.ref[j] * gain;
                }
                int lags = shift + s.burstFrames;
                if (lags + m > rec.length) {
                    lags = rec.length - m;
                }
                LatencyEngine.Hit h = LatencyEngine.match(
                        rec, lags, m, s.ref, s.refQuad, s.refNorm);
                String tag = "偏移 " + fmtMs(shift) + " ms " + (sign > 0 ? "同相" : "反相");
                if (h == null) {
                    out.add("自检 3: " + tag + " 没找到峰");
                    bad++;
                    continue;
                }
                double got = (h.peakLag + h.subFrame) * 1000.0 / RATE;
                double err = Math.abs(got - fmtMs(shift));
                worst = Math.max(worst, err);
                if (err > toleranceMs) {
                    out.add("自检 3: " + tag + " 还原成 " + fmt(got, 3) + " ms，误差超 "
                            + fmt(toleranceMs, 1) + " ms");
                    bad++;
                } else if (h.nccf < 0.5) {
                    out.add("自检 3: " + tag + " nccf 只有 " + fmt(h.nccf, 3));
                    bad++;
                }
            }
        }
        // 纯噪声里不该检出东西：阈值太松会让「没听到」显示成一个像样的延时
        double[] noise = new double[8000];
        for (int i = 0; i < noise.length; i++) {
            noise[i] = rnd.nextGaussian() * 8000.0;
        }
        int lags = noise.length - s.burstFrames;
        LatencyEngine.Hit h = LatencyEngine.match(
                noise, lags, m, s.ref, s.refQuad, s.refNorm);
        if (h != null && h.nccf >= LatencyEngine.MIN_NCCF) {
            out.add("自检 3: 白噪声里 nccf 达到 " + fmt(h.nccf, 3) + "，阈值太松");
            bad++;
        }
        out.add("自检 3 注入回声: " + (bad == 0 ? "通过" : "不通过")
                + "，最差误差 " + fmt(worst, 3) + " ms（含反相与 −25 dBFS 衰减）");
        return bad == 0 ? 0 : 1;
    }

    /**
     * 直达 + 更强的反射：最早峰规则存在的唯一理由就是这里。反射比直达响是常态，
     * 取全局最大峰会把延时算成反射的路径，取「80% 以内最早的局部极大值」才对。
     */
    private static int checkDirectAndReflection(List<String> out) {
        BeepSequence s = new BeepSequence(RATE, 400, 25, 3000, 4);
        int m = s.burstFrames;
        int direct = (int) Math.round(0.004 * RATE / 1000.0);   // 4 ms，约 1.4 m 的额外距离
        int echo = (int) Math.round(0.014 * RATE / 1000.0);     // 14 ms 的反射，且更响
        double[] rec = new double[echo + m * 3];
        Random rnd = new Random(77213L);
        for (int i = 0; i < rec.length; i++) {
            rec[i] = rnd.nextGaussian() * 300.0;
        }
        for (int j = 0; j < m; j++) {
            rec[direct + j] += s.ref[j] * 0.05;
            rec[echo + j] += s.ref[j] * 0.09;
        }
        int lags = rec.length - m;
        LatencyEngine.Hit h = LatencyEngine.match(
                rec, lags, m, s.ref, s.refQuad, s.refNorm);
        int bad = 0;
        if (h == null) {
            out.add("自检 4: 双峰场景没找到峰");
            bad++;
        } else {
            double got = (h.peakLag + h.subFrame) * 1000.0 / RATE;
            double want = direct * 1000.0 / RATE;
            double echoMs = echo * 1000.0 / RATE;
            if (Math.abs(got - want) > 0.15) {
                out.add("自检 4: 还原成 " + fmt(got, 3) + " ms，既不是直达 " + fmt(want, 3)
                        + " 也不是反射 " + fmt(echoMs, 3) + " ms");
                bad++;
            } else if (Math.abs(got - echoMs) < Math.abs(got - want)) {
                // 锁到反射上就是「取全局最大峰」的老毛病，这条正是为了拦住它
                out.add("自检 4: 锁到了更强的反射（" + fmt(got, 3) + " ms）而不是直达声");
                bad++;
            }
        }
        out.add("自检 4 直达与反射: " + (bad == 0 ? "通过" : "不通过") + "（反射比直达响 1.8 倍）");
        return bad == 0 ? 0 : 1;
    }

    private static double fmtMs(int frames) {
        return frames * 1000.0 / RATE;
    }

    private static String fmt(double v, int digits) {
        return String.format(java.util.Locale.US, "%." + digits + "f", v);
    }
}
