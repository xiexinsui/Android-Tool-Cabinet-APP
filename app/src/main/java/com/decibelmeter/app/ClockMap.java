package com.decibelmeter.app;

/**
 * 播放 / 采集两侧的 (硬件帧位置, nanoTime) 观测对表，外加一个 wall↔HAL 时钟域的桥。
 *
 * AudioTrack 与 AudioRecord 的 getTimestamp 只在混合线程推进时更新，一次测量要轮询很多次。
 * 把这些对存下来，之后才能回答「第 F 帧到底是什么时刻离开喇叭 / 进入 ADC 的」——
 * 这是整个延时测量的地基：write() 返回只证明排了队，不证明声音已经出去。
 *
 * 框架语义：(P, T) 表示在单调时刻 T，流位置 P 的样本正被呈现给硬件，且 P 按硬件速率推进。
 * 因此对任意 F ≤ P 有 t(F) = T − (P − F)·1e9/rate。
 *
 * **时钟域**（真机上踩过才写下来的）：{@code AudioTimestamp.nanoTime} 与
 * {@code System.nanoTime()} 在部分设备上**不在同一个域**，实测差过五个小时。把
 * {@code System.nanoTime()} 喂给 {@link #frameAt} 会换回一个荒谬的帧号，拿去当下标直接越界。
 * 所以本类：
 * - 每次收对时顺手记 {@code wallOffset = System.nanoTime() − nanoTime}，
 *   于是 {@link #frameAtWall} 能把「现在」正确换算成帧号；
 * - {@link #setAnchorOnly} 让上层强制只用 wall 域锚点，保证一轮测量里绝不混用两个域。
 *
 * 每个实例只有一个线程写（播放 / 采集线程）、另一个线程读（相关线程、UI 线程），所以不加锁：
 * written 声明成 volatile 且一定在数组写完之后才自增，读方按它取快照就能看到完整的对。
 */
final class ClockMap {

    private static final int CAP = 64;
    /** 判断时间戳是否卡死至少要这么多对。 */
    private static final int FROZEN_MIN_SAMPLES = 4;
    private static final double NANOS_PER_SEC = 1_000_000_000.0;

    private final long[] pos = new long[CAP];
    private final long[] nan = new long[CAP];
    /** 累计写入次数，可超过 CAP；保留区间是 [written-n, written)，同时充当发布栅栏。 */
    private volatile int written;

    private int rate = 48000;
    private long baseFrame;
    private long baseNano = Long.MIN_VALUE;
    private long lastPos = -1;
    private long distinctPos;
    /**
     * 最近一次观测处 System.nanoTime() 与 HAL nanoTime 的差，用于跨域换算。
     *
     * 取的是历次观测的**最小值**而不是最新值：HAL 报的是「某个过去时刻呈现了第 P 帧」，
     * 我们只能在它之后才轮询到，所以 (wall − nano) 里混进的那段轮询延迟**只会为正**。
     * 既然偏差单侧，最小值就是最好的估计——取最新值会把读块调度的抖动原封不动灌进
     * wallOffset，真机上实测足以让预测帧在 ±16 ms 的跟踪窗里进进出出，好好的滴被判成漏检。
     */
    private volatile long wallOffset = Long.MAX_VALUE;
    /** true 时完全无视观测对，只用 wall 域锚点。 */
    private volatile boolean anchorOnly;

    void reset(int sampleRate) {
        this.rate = Math.max(1, sampleRate);
        written = 0;
        lastPos = -1;
        distinctPos = 0;
        baseNano = Long.MIN_VALUE;
        baseFrame = 0;
        wallOffset = Long.MAX_VALUE;
        anchorOnly = false;
    }

    /** 无真实观测时的兜底锚点：第 baseFrame 帧大约在 baseNano 时刻被硬件处理。 */
    void setFallbackAnchor(long baseFrame, long baseNano) {
        this.baseFrame = baseFrame;
        this.baseNano = baseNano;
    }

    /**
     * 强制只用锚点。上层在「只有一侧拿到真观测对」时必须开这个开关——那一侧的 HAL 时刻
     * 和另一侧的 wall 锚点相减会得到一个荒谬的数，不如两边都用锚点，至少自洽且可标注为估算。
     */
    void setAnchorOnly(boolean on) {
        this.anchorOnly = on;
    }

    void add(long framePosition, long nanoTime, long wallNano) {
        if (framePosition < 0 || nanoTime <= 0) {
            return;
        }
        if (framePosition != lastPos) {
            distinctPos++;
            lastPos = framePosition;
        }
        long observed = wallNano - nanoTime;
        if (observed < wallOffset) {
            wallOffset = observed;
        }
        int w = written;
        int idx = w % CAP;
        pos[idx] = framePosition;
        nan[idx] = nanoTime;
        // 必须在数组写完之后自增：读方拿这个 volatile 值当可见性边界
        written = w + 1;
    }

    /** 当前留存的对数。 */
    int observedPairs() {
        return Math.min(written, CAP);
    }

    /** 至少轮询了这么多次，位置却一次都没动过：这台设备的 HAL 时间戳是坏的。 */
    boolean frozen() {
        return written >= FROZEN_MIN_SAMPLES && distinctPos <= 1;
    }

    boolean hasExact() {
        // 先读 volatile written 建立可见性边界再看 distinctPos：distinctPos 是在 written
        // 自增之前更新的，不先过这道栅栏可能读到旧值
        return !anchorOnly && written > 0 && distinctPos > 1;
    }

    /** 观测对本身能不能用（不受 anchorOnly 开关影响），供上层决定本轮走哪个时钟域。 */
    boolean pairsUsable() {
        return written > 0 && distinctPos > 1;
    }

    /** 本侧是否真在用 HAL 观测对（而不是锚点）。 */
    boolean usingPairs() {
        return !anchorOnly && distinctPos > 1;
    }

    /**
     * 第 frame 帧被硬件呈现的时刻（单位取决于当前域）。
     * 优先取「P ≥ frame 之中最小的 P」那一对做回插，不拿未来的位置反推过去；
     * 一个都不满足就退到最新一对往前外推；没有可用观测才用锚点。
     */
    double timeOf(long frame) {
        if (!anchorOnly) {
            int w = written;
            int n = Math.min(w, CAP);
            if (n > 0) {
                int best = -1;
                for (int i = 0; i < n; i++) {
                    int idx = slot(w, i, n);
                    if (pos[idx] >= frame && (best < 0 || pos[idx] < pos[best])) {
                        best = idx;
                    }
                }
                if (best >= 0) {
                    return nan[best] - (pos[best] - frame) * NANOS_PER_SEC / rate;
                }
                int newest = slot(w, n - 1, n);
                return nan[newest] + (frame - pos[newest]) * NANOS_PER_SEC / rate;
            }
        }
        if (baseNano == Long.MIN_VALUE) {
            return Double.NaN;
        }
        return baseNano + (frame - baseFrame) * NANOS_PER_SEC / rate;
    }

    /** timeOf 的反函数：某时刻硬件大致在推进第几帧（同域）。 */
    long frameAt(double nanoTime) {
        if (!anchorOnly) {
            int w = written;
            int n = Math.min(w, CAP);
            if (n > 0) {
                int pick = -1;
                for (int i = 0; i < n; i++) {
                    int idx = slot(w, i, n);
                    if (nan[idx] <= nanoTime && (pick < 0 || nan[idx] > nan[pick])) {
                        pick = idx;
                    }
                }
                if (pick < 0) {
                    // 请求的时刻比所有观测都早，只能拿最早那对往回推
                    pick = slot(w, 0, n);
                }
                return pos[pick] + Math.round((nanoTime - nan[pick]) * rate / NANOS_PER_SEC);
            }
        }
        long anchor = baseNano == Long.MIN_VALUE ? (long) nanoTime : baseNano;
        return baseFrame + Math.round((nanoTime - anchor) * rate / NANOS_PER_SEC);
    }

    /**
     * 用 {@code System.nanoTime()} 的「现在」取当前帧号。有真观测对时先过一遍桥接偏移，
     * 没有时锚点本来就在 wall 域，直接用。
     */
    long frameAtWall(long wallNano) {
        return usingPairs() ? frameAt(wallNano - safeOffset()) : frameAt(wallNano);
    }

    /**
     * 第 frame 帧的时刻，换算到 {@code System.nanoTime()} 域。
     *
     * 必须用这个而不是 {@link #timeOf} 来做跨侧相减：真机上实测**播放侧与采集侧的 HAL
     * 时间戳彼此就不在一个域**（AudioRecord 不理会的 MONOTONIC 请求，一边 BOOTTIME
     * 一边 MONOTONIC，差的是累计休眠时间，见过五个小时）。两侧各自减去自己实测出来的
     * 桥接偏移，域的差异就被吸收掉，不用管这台设备到底各自用了什么。
     */
    double timeOfWall(long frame) {
        double t = timeOf(frame);
        if (Double.isNaN(t)) {
            return t;
        }
        return usingPairs() ? t + safeOffset() : t;
    }

    /** 当前桥接偏移（wall − HAL 的最小观测值），没有可用观测对时视为 0。仅用于日志。 */
    long wallOffset() {
        return usingPairs() ? safeOffset() : 0;
    }

    private long safeOffset() {
        return wallOffset == Long.MAX_VALUE ? 0 : wallOffset;
    }

    /**
     * 由首末观测反推硬件自己的推进速率（Hz）。与请求速率差得远说明采样率被动过，
     * 帧号换算时间的基准就不对，此时报出的绝对延时没有意义。
     *
     * 要先剥掉尾部的「位置平台」：序列放完之后排空阶段还在轮询，那几对位置不再前进而
     * nanoTime 照走，留在跨度里会把速率凭空压低一成（真机上实测报出过 43506 Hz，
     * 而这一行正是 README 让用户拿去判断时间戳链路健康度的，不能自己先失真）。
     */
    double impliedRate() {
        int w = written;
        int n = Math.min(w, CAP);
        if (n < 2) {
            return 0;
        }
        int oldest = slot(w, 0, n);
        long tailPos = pos[slot(w, n - 1, n)];
        int end = -1;
        for (int i = n - 2; i >= 0; i--) {
            int idx = slot(w, i, n);
            if (pos[idx] != tailPos) {
                end = idx;
                break;
            }
        }
        if (end < 0 || pos[end] == pos[oldest]) {
            return 0;
        }
        long spanNano = nan[end] - nan[oldest];
        long spanPos = pos[end] - pos[oldest];
        return spanNano > 0 ? spanPos * NANOS_PER_SEC / spanNano : 0;
    }

    long lastPosition() {
        int w = written;
        int n = Math.min(w, CAP);
        return n == 0 ? -1 : pos[slot(w, n - 1, n)];
    }

    /** 第 i 个（按写入先后）观测在环形数组里的下标。 */
    private static int slot(int w, int i, int n) {
        return (w - n + i) % CAP;
    }
}
