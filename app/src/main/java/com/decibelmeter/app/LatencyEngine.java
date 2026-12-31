package com.decibelmeter.app;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 声音回路延时测量：往选定的输出设备播「滴滴滴」，同时从选定的输入设备录，
 * 用互相关在录音里定位每一滴，报出「这一滴真正离开输出硬件」到「真正被输入硬件采到」
 * 之间的耗时。
 *
 * 三件事决定了这个类为什么长这样：
 *
 * 1. {@code AudioTrack.write()} 返回只证明数据排进了缓冲，不证明声音已经出去。所以播放侧
 *    不拿 write 的时刻当发射时刻，而是持续轮询 getTimestamp 收集 (帧位置, nanoTime) 观测对，
 *    事后由 {@link ClockMap} 反推第 F 帧的呈现时刻。采集侧对称。
 * 2. 相关必须拿「实际播出的那一段样本」当参考（含 Hann 窗）。两端都锚在突发的第 0 个样本上，
 *    起振斜坡、窗形、突发长度全部自动抵消，什么都不用减。
 * 3. 检测用同相 / 正交两路的模长，而不是带符号的相关值：实值音调突发的相关在音调频率上振荡、
 *    真峰处甚至过零；模长与相位无关，顺带吃掉喇叭或麦克风反相。归一化之后音量、距离、增益
 *    也一并抵消——所以音量只影响检出率，不影响测出来的数。
 *
 * 全程不调 {@code AudioManager.setMode}：要拿蓝牙麦克风就得进通话模式，而通话模式的回声消除
 * 本职工作就是减掉我们刚播的测试音，一轮下来会变成全漏检。代价是蓝牙回路不支持，界面上交代。
 *
 * 形状刻意与 {@link NoiseMeter} 一致（具名裸线程 + volatile running + join(500) + 主线程回调），
 * 但不复用那个类：它的 Listener 只递 dBFS 和频段，没有地方放帧号与时间戳。
 */
public class LatencyEngine implements ScopeView.Source {

    public interface Listener {
        /** 诊断信息，主线程。 */
        void onLog(String line);

        /**
         * 检出一滴。
         *
         * @param index      滴号，从 1 开始；第 1 滴只定窗不计统计
         * @param latencyMs  回路延时；exact=false 时绝对值不可信，只有散布有意义
         * @param confidence 归一化相关峰值（0..1），越高越像真的滴声
         */
        void onBeep(int index, double latencyMs, double confidence, boolean exact);

        void onMiss(int index, double confidence);

        /**
         * 一次读块上的实时指标：两侧各自的 RMS 电平（dBFS）与主音频率（Hz）。
         * 频率在窗口里没有明显单频成分时为 NaN（滴声之间的静音段就是这种）。
         */
        void onLevels(double outDbfs, double outHz, double inDbfs, double inHz);

        void onProgress(int resolved, int total);

        void onFinished();

        void onFailed(String message);
    }

    /** 两侧都按 48 kHz 请求；框架会重采样到硬件速率，但应用可见的一直是我们请求的这个。 */
    static final int REQUEST_RATE = 48000;
    /** 单次运行的滴数上限，同时用来卡缓冲大小。 */
    static final int MAX_BEEPS = 240;

    private static final int CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO;
    private static final int CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;
    private static final int READ_FRAMES = 4096;
    /** 实时电平与主音频率的分析窗（2 的幂，喂 SpectrumAnalyzer 的 FFT）。48 kHz 下约 43 ms。 */
    private static final int METRIC_FRAMES = 2048;
    /** 第一滴的搜索半径：A2DP 最坏能到 400 ms 以上，留出余量。 */
    private static final int PROBE_WINDOW_MS = 1500;
    /** 后续滴围绕预测位置的搜索半径。 */
    private static final int TRACK_WINDOW_MS = 16;
    /** 时钟不确信时放宽跟踪半径：估算锚点本身就有几十毫秒偏差。 */
    private static final int TRACK_WINDOW_UNSURE_MS = 64;
    /** 归一化相关低于这个值就当没听到，宁可计成漏检也不报一个假数。自检也拿它当门限。 */
    static final double MIN_NCCF = 0.20;
    /** 峰值要明显高过窗口里的噪声底。仅在窗口足够宽时才判这项。 */
    private static final double MIN_FLOOR_RATIO = 3.0;
    /** 直达声总是最早到，混响房间里最强峰未必是直达，所以取 80% 以内最早的那个。 */
    private static final double EARLY_PEAK_RATIO = 0.8;
    /** 峰落在搜索窗最外侧这些比例里，说明窗口把真峰截断了，不接受。 */
    private static final double EDGE_REJECT_FROM = 0.85;

    // AudioRecord.getTimestamp(AudioTimestamp, int) 的 returnReference，取 AudioTimestamp 的
    // 公开常量（API 23 起可用，本工程 minSdk 24）。注意两者的字面值与名字顺序相反：
    // MONOTONIC 是 0、BOOTTIME 是 1。首选 MONOTONIC：播放侧的 nanoTime 本来就是
    // CLOCK_MONOTONIC，用 BOOTTIME 相减会把开机以来的休眠时间算进去，得到一个荒谬的负数。
    private static final int RECORD_REF_BOOTTIME = AudioTimestamp.TIMEBASE_BOOTTIME;
    private static final int RECORD_REF_MONOTONIC = AudioTimestamp.TIMEBASE_MONOTONIC;
    /** 连续这么多次拒绝 MONOTONIC 才认定本机不支持，改走 BOOTTIME。 */
    private static final int RECORD_REF_SWITCH_AFTER = 8;

    private static final int[] RECORD_SOURCES = {
            // UNPROCESSED 绕过 AGC 与回声消除，测试音才不会被自己的音效链吃掉
            MediaRecorder.AudioSource.UNPROCESSED,
            // 文档定位是「供分析用而非录音」，通常也不走音效链
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
    };

    private static final Listener NOOP = new Listener() {
        @Override
        public void onLog(String line) {
        }

        @Override
        public void onBeep(int index, double latencyMs, double confidence, boolean exact) {
        }

        @Override
        public void onMiss(int index, double confidence) {
        }

        @Override
        public void onLevels(double outDbfs, double outHz, double inDbfs, double inHz) {
        }

        @Override
        public void onProgress(int resolved, int total) {
        }

        @Override
        public void onFinished() {
        }

        @Override
        public void onFailed(String message) {
        }
    };

    private final AudioManager audioManager;
    /**
     * 申请与归还焦点用同一个 request 对象。
     *
     * API 26 起的 overload 收的是 {@link AudioFocusRequest}（不是 AudioAttributes），
     * 而 abandonAudioFocusRequest 是按这个对象匹配注册的——各自新建一个会对不上，
     * 焦点就还不回去。
     */
    private final AudioFocusRequest focusRequest =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new AudioFocusRequest.Builder(
                            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                    .build())
                            .build()
                    : null;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ClockMap playClock = new ClockMap();
    private final ClockMap recordClock = new ClockMap();

    private volatile Listener listener = NOOP;
    private volatile AudioTrack track;
    private volatile AudioRecord record;
    private volatile Thread playThread;
    private volatile Thread recordThread;
    private volatile ExecutorService correlator;
    private volatile boolean running;
    private volatile BeepSequence seq;
    /** 本轮占着的音频焦点；没拿到就是 null，stop 时据此判断要不要还。 */
    private volatile boolean audioFocusHeld;

    private volatile int recordRate = REQUEST_RATE;
    private volatile int activeSource = -1;
    /** BOOTTIME 观测换算到 MONOTONIC 域要减掉的常量：测量期间不休眠，这个差是恒定的。 */
    private volatile long bootToMonoOffsetNs;
    private volatile boolean useBootTimeRef;
    private int recordRefFailures;

    /** 采集环形缓冲：采集线程写，相关线程只读不超过 framesReady 的下标。 */
    private volatile short[] ring;
    private volatile long framesReady;
    /** 下一个待判定的滴号，只在相关线程推进；另一个副本给播放线程看。 */
    private int resolved;
    private volatile int resolvedVisible;
    private volatile double lastLatencyNs = Double.NaN;
    /** 窗口落空 / 相关退化只解释一次，免得 20 滴刷 20 行同样的数字。 */
    private volatile boolean windowDiagDone;
    /** 本轮是否已经退到「两侧同用 wall 锚点」的估算域。 */
    private volatile boolean estimateAuthorized;
    /** 最近一次检出的滴在 wall 域的发射时刻，0 表示还没有，波形靠它做触发。 */
    private volatile long lastEmitWallNs;
    /** 相关任务的排他标记，避免一块数据排一次队。 */
    private volatile boolean correlationQueued;

    private int chunkFrames;
    private int outBufferFrames;
    private volatile int underrunBase;
    private volatile int underrunNow;
    private volatile boolean underrunWarned;

    /** 只给相关线程用（SpectrumAnalyzer 的暂存数组不是线程安全的），两侧各一份因为速率可能不同。 */
    private SpectrumAnalyzer playSpectrum;
    private SpectrumAnalyzer recordSpectrum;
    private final short[] metricBuf = new short[METRIC_FRAMES];
    private volatile long lastMetricNano;
    /** 整轮里输入端见过的最高 RMS 电平。finish 时打印，用来区分「没听到」与「没在算」。 */
    private volatile double maxInDbfs = Double.NEGATIVE_INFINITY;

    public LatencyEngine(AudioManager audioManager) {
        this.audioManager = audioManager;
    }

    public void setListener(Listener listener) {
        this.listener = listener == null ? NOOP : listener;
    }

    public boolean isRunning() {
        return running;
    }

    /** 本轮真正生效的参数（间隔、时长、频率都会被下限抬起来，界面要显示这几个值）。 */
    public BeepSequence getSequence() {
        return seq;
    }

    /** 输出设备枚举。NoiseMeter 只有输入那半边，这里是镜像过来的同名实现。 */
    public static List<AudioDeviceInfo> listOutputDevices(AudioManager am) {
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        Arrays.sort(devices, (a, b) -> a.getType() - b.getType());
        return Arrays.asList(devices);
    }

    public AudioDeviceInfo getRoutedOutput() {
        AudioTrack t = track;
        return t == null ? null : t.getRoutedDevice();
    }

    public AudioDeviceInfo getRoutedInput() {
        AudioRecord r = record;
        return r == null ? null : r.getRoutedDevice();
    }

    public int getActiveSource() {
        return activeSource;
    }

    /**
     * 两侧时钟是否都拿到了会动的观测对。只要有一侧没有，绝对值就只是按缓冲深度猜的，
     * 但散布（抖动）依然可信——常量偏差在做差时抵消掉了。界面必须把这个档位显示出来。
     */
    public boolean isExact() {
        return playClock.hasExact() && recordClock.hasExact();
    }

    public int getUnderruns() {
        return Math.max(0, underrunNow - underrunBase);
    }

    /** 起播时硬件已经吃掉的缓冲深度（ms）。走兜底锚点时它就是绝对延时的主要误差来源。 */
    public double getInitialOutputBufferMs() {
        return outBufferFrames * 1000.0 / REQUEST_RATE;
    }

    /** 采集侧时间戳是否退化到 BOOTTIME 域（靠常量差折算回 MONOTONIC）。 */
    public boolean isUsingBootTimeRef() {
        return useBootTimeRef;
    }

    /**
     * 只放一声，用来把「这台设备根本不响」和「响了但没检出来」分开——两者在统计里长得一样。
     * 在调用线程阻塞到放完，适合丢进线程池。
     *
     * 不接音量参数：播多响由系统媒体音量决定（界面上那条滑杆就是它），本类不再叠一层每轨倍率，
     * 否则滑杆显示的值和真实播出的值就不是一回事。
     */
    public boolean preview(AudioDeviceInfo out, int freqHz, int burstMs) {
        // 与 start 走同一组上限：这个 burst 来自同一个输入框，不夹住的话填大了照样会
        // 撑爆 msToFrames 的换算（见 BeepSequence.msToFrames 的注释）
        BeepSequence s = new BeepSequence(REQUEST_RATE, BeepSequence.MIN_INTERVAL_MS,
                clampMs(burstMs, BeepSequence.MIN_BURST_MS, BeepSequence.MAX_BURST_MS),
                freqHz, 1);
        AudioTrack t = buildTrack(s.rate,
                AudioTrack.getMinBufferSize(s.rate, CHANNEL_OUT, ENCODING));
        if (t == null) {
            return false;
        }
        try {
            if (out != null) {
                t.setPreferredDevice(out);
            }
            t.play();
            t.write(s.stream, 0, s.stream.length, AudioTrack.WRITE_BLOCKING);
            // WRITE_BLOCKING 只保证样本进了轨道缓冲，不保证放完了。紧接着 stop() 会把缓冲里
            // 还没播的那些直接丢掉——缓冲比这串样本短时（试听串带 300 ms 前导，通常比
            // getMinBufferSize 长得多）听到的是半截甚至一片安静，那这个按钮就白按了：
            // 它本来就是要分清「机器根本没出声」和「出了声但没检测到」。
            // 所以等到播放头走过末尾再停，留 500 ms 余量兜住取整误差。
            int totalFrames = s.stream.length;
            int startHead = t.getPlaybackHeadPosition();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                    s.durationMs() + 500L);
            while (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                    && System.nanoTime() < deadline) {
                int head = t.getPlaybackHeadPosition();
                if (head - startHead >= totalFrames) {
                    break;
                }
                Thread.sleep(10);
            }
            return true;
        } catch (Exception e) {
            log("试听失败: " + e);
            return false;
        } finally {
            try {
                t.stop();
            } catch (IllegalStateException ignored) {
            }
            t.release();
        }
    }

    /**
     * 开始一轮测量。结果靠 Listener 回调，跑完 beepCount 滴自行结束。
     *
     * @param out 输出设备，null 表示系统默认
     * @param in  输入设备，null 表示系统默认
     */
    public boolean start(AudioDeviceInfo out, AudioDeviceInfo in,
                         int intervalMs, int burstMs, int freqHz, int beepCount) {
        stop();

        BeepSequence s = new BeepSequence(REQUEST_RATE, intervalMs, burstMs, freqHz,
                Math.min(MAX_BEEPS, Math.max(1, beepCount)));
        seq = s;
        resolved = 0;
        resolvedVisible = 0;
        lastLatencyNs = Double.NaN;
        correlationQueued = false;
        useBootTimeRef = false;
        recordRefFailures = 0;
        underrunWarned = false;
        windowDiagDone = false;
        estimateAuthorized = false;
        lastEmitWallNs = 0;
        maxInDbfs = Double.NEGATIVE_INFINITY;
        bootToMonoOffsetNs = SystemClock.elapsedRealtimeNanos() - System.nanoTime();
        playClock.reset(s.rate);

        int minOut = AudioTrack.getMinBufferSize(s.rate, CHANNEL_OUT, ENCODING);
        if (minOut <= 0) {
            log("AudioTrack.getMinBufferSize 返回 " + minOut + "，本机不支持该格式");
            return false;
        }
        outBufferFrames = minOut / 2;
        // 分块写。一次性写完整个序列会把线程挂在 write 里直到放完，一个观测对都拿不到。
        chunkFrames = Math.max(240, Math.min(READ_FRAMES, minOut / 4));

        AudioTrack t = buildTrack(s.rate, Math.max(minOut, chunkFrames * 2));
        if (t == null) {
            return false;
        }
        if (out != null && !t.setPreferredDevice(out)) {
            log("输出 setPreferredDevice 被拒绝，仍按系统默认路由");
        }

        int minIn = AudioRecord.getMinBufferSize(REQUEST_RATE, CHANNEL_IN, ENCODING);
        if (minIn <= 0) {
            minIn = READ_FRAMES * 2;
        }
        AudioRecord r = createRecord(Math.max(minIn, READ_FRAMES * 2));
        if (r == null) {
            t.release();
            log("三个音源（UNPROCESSED / VOICE_RECOGNITION / MIC）都没起来");
            return false;
        }
        if (in != null && !r.setPreferredDevice(in)) {
            log("输入 setPreferredDevice 被拒绝，仍按系统默认路由");
        }
        long recordStarted = System.nanoTime();
        try {
            r.startRecording();
        } catch (IllegalStateException e) {
            r.release();
            t.release();
            log("startRecording 失败: " + e);
            return false;
        }
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            r.release();
            t.release();
            log("startRecording 之后状态不是 RECORDING");
            return false;
        }
        // 用实际生效的速率换算帧号与时间，不能拿请求值当常量
        recordRate = r.getSampleRate() > 0 ? r.getSampleRate() : REQUEST_RATE;
        playSpectrum = new SpectrumAnalyzer(METRIC_FRAMES, s.rate);
        recordSpectrum = new SpectrumAnalyzer(METRIC_FRAMES, recordRate);
        lastMetricNano = 0;
        recordClock.reset(recordRate);
        // 兜底锚点：假设第 0 帧就在 startRecording 这一刻。真实情况还要等 HAL 灌满首块，
        // 这一段没算进来，所以走估算档时绝对值会偏小，日志里写明。
        recordClock.setFallbackAnchor(0, recordStarted);
        ring = new short[msToFrames(PROBE_WINDOW_MS, recordRate) + 4 * READ_FRAMES];
        framesReady = 0;

        track = t;
        record = r;
        running = true;
        requestAudioFocus();
        correlator = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                return new Thread(runnable, "LatencyCorrelate");
            }
        });

        recordThread = new Thread(this::recordLoop, "LatencyCap");
        recordThread.start();
        // 先开录再放声，否则第一滴可能已经在路上而录音还没落盘
        t.play();
        playThread = new Thread(() -> playLoop(s, System.nanoTime()), "LatencyPlay");
        playThread.start();

        log("序列: " + s.beepCount + " 滴 × 间隔 " + framesToMs(s.intervalFrames, s.rate)
                + " ms，突发 " + framesToMs(s.burstFrames, s.rate) + " ms @"
                + Math.round(s.frequencyHz) + " Hz，前导静音 "
                + framesToMs(s.leadFrames, s.rate) + " ms，总长 " + s.durationMs() + " ms");
        log("缓冲: 输出 " + outBufferFrames + " 帧（" + Math.round(getInitialOutputBufferMs())
                + " ms），每块写 " + chunkFrames + " 帧；采集 " + recordRate + " Hz，读块 "
                + READ_FRAMES + " 帧；音源 " + NoiseMeter.sourceName(activeSource));
        log("系统混音器: " + audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                + " Hz / " + audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
                + " 帧");
        return true;
    }

    public void stop() {
        running = false;
        abandonAudioFocus();
        joinQuietly(playThread, "LatencyPlay");
        joinQuietly(recordThread, "LatencyCap");
        playThread = null;
        recordThread = null;
        ExecutorService exec = correlator;
        correlator = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                if (t.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                    t.stop();
                }
            } catch (IllegalStateException ignored) {
            }
            t.release();
        }
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try {
                if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    r.stop();
                }
            } catch (IllegalStateException ignored) {
            }
            r.release();
        }
        ring = null;
        framesReady = 0;
    }

    /**
     * 写线程：分块写 + 每块后收一对观测。循环内不分配任何东西，优先级抬到 URGENT_AUDIO，
     * 否则界面抖动会让时间戳变稀、密度不足以插值。
     */
    private void playLoop(BeepSequence s, long playStartedNano) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioTrack t = track;
        short[] stream = s.stream;
        AudioTimestamp ts = new AudioTimestamp();
        // 兜底锚点：第 0 帧大约在 play() 之后一个缓冲深度才离开硬件。拿到真观测对就会被覆盖。
        playClock.setFallbackAnchor(0,
                playStartedNano + (long) (outBufferFrames * 1_000_000_000.0 / s.rate));
        underrunBase = safeUnderrun(t);
        underrunNow = underrunBase;

        int off = 0;
        while (running && off < stream.length) {
            int len = Math.min(chunkFrames, stream.length - off);
            int n;
            try {
                n = t.write(stream, off, len, AudioTrack.WRITE_BLOCKING);
            } catch (Exception e) {
                fail("write 异常: " + e);
                return;
            }
            if (n <= 0) {
                fail("write 返回 " + n);
                return;
            }
            off += n;
            if (t.getTimestamp(ts)) {
                playClock.add(ts.framePosition, ts.nanoTime, System.nanoTime());
            }
            underrunNow = safeUnderrun(t);
            if (underrunNow > underrunBase && !underrunWarned) {
                underrunWarned = true;
                log("输出欠载：混合器往流里插了静音，绝对值不再可信（散布仍有效）");
            }
        }

        // 写完不等于放完。继续采时间戳，同时等最后几滴判完；head 到位之后不再等硬件，
        // 只留传播时间的余量，免得在静音设备上白等十几秒。
        long deadline = System.nanoTime()
                + (long) (msToFrames(PROBE_WINDOW_MS, s.rate) * 1_000_000_000.0 / s.rate);
        while (running && resolvedVisible < s.beepCount && System.nanoTime() < deadline) {
            if (t.getTimestamp(ts)) {
                playClock.add(ts.framePosition, ts.nanoTime, System.nanoTime());
            }
            underrunNow = safeUnderrun(t);
            sleepQuietly(10);
        }
        if (!running) {
            return;
        }
        if (playClock.frozen()) {
            log("输出时间戳的帧位置从不推进：这台 HAL 不给真时钟，改按缓冲深度估算");
        } else {
            log("输出时钟: " + playClock.observedPairs() + " 对观测，反推速率 "
                    + Math.round(playClock.impliedRate()) + " Hz");
        }
        if (resolvedVisible < s.beepCount) {
            log("等到时限仍只判定 " + resolvedVisible + "/" + s.beepCount + " 滴");
        }
        finish();
    }

    /** 采集线程：只做读和入环，绝不在这里做相关——掉一块会让帧号与时刻的对应整体错位。 */
    private void recordLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord r = record;
        short[] circle = ring;
        if (r == null || circle == null) {
            return;
        }
        int ringLen = circle.length;
        short[] buf = new short[READ_FRAMES];
        AudioTimestamp ts = new AudioTimestamp();
        long frames = 0;
        while (running) {
            int n = r.read(buf, 0, buf.length);
            if (n <= 0) {
                if (running) {
                    fail("read 返回 " + n);
                }
                break;
            }
            collectRecordTimestamp(r, ts);
            for (int i = 0; i < n; i++) {
                circle[(int) ((frames + i) % ringLen)] = buf[i];
            }
            frames += n;
            framesReady = frames;
            scheduleCorrelation();
        }
    }

    /**
     * 优先按 MONOTONIC 域取采集时间戳；本机不支持就退到 BOOTTIME 并减去两者常量差，
     * 两头至少保住一个。一个都不给就只能标估算，不做数字游戏。
     */
    private void collectRecordTimestamp(AudioRecord r, AudioTimestamp ts) {
        int want = useBootTimeRef ? RECORD_REF_BOOTTIME : RECORD_REF_MONOTONIC;
        int rc = r.getTimestamp(ts, want);
        if (rc == AudioRecord.SUCCESS) {
            long nano = useBootTimeRef ? ts.nanoTime - bootToMonoOffsetNs : ts.nanoTime;
            recordClock.add(ts.framePosition, nano, System.nanoTime());
            return;
        }
        if (!useBootTimeRef && ++recordRefFailures >= RECORD_REF_SWITCH_AFTER) {
            useBootTimeRef = true;
            log("采集侧不接受 MONOTONIC 参考（rc=" + rc + "），改用 BOOTTIME 并折算时钟域");
        }
    }

    private void scheduleCorrelation() {
        if (correlationQueued) {
            return;
        }
        ExecutorService exec = correlator;
        if (exec == null || exec.isShutdown()) {
            return;
        }
        correlationQueued = true;
        try {
            exec.execute(() -> {
                correlationQueued = false;
                correlatePass();
            });
        } catch (RejectedExecutionException ignored) {
            correlationQueued = false;
        }
    }

    /** 严格按滴序判定。预测来自帧号时钟而非上一次检测结果，所以漏一滴不会带歪下一滴。 */
    private void correlatePass() {
        BeepSequence s = seq;
        if (s == null) {
            return;
        }
        measureLevels(s);
        while (running && resolved < s.beepCount) {
            Boolean outcome = resolveBeep(s, resolved);
            if (outcome == null) {
                return;
            }
            final int done = ++resolved;
            final int total = s.beepCount;
            resolvedVisible = done;
            main.post(() -> listener.onProgress(done, total));
        }
    }

    /**
     * 每读块算一次两侧的电平与主音频率，供波形页读数。
     *
     * 放在相关线程而不是采集线程：采集线程掉一块就会让帧号与时刻的对应整体错位，
     * 绝不能再往里塞 FFT。一份 scratch 数组顺序复用两次，两个分析器实例只因两侧速率可能不同。
     */
    private void measureLevels(BeepSequence s) {
        long now = System.nanoTime();
        if (now - lastMetricNano < 60_000_000L) {
            return;
        }
        lastMetricNano = now;

        double outDbfs = Double.NEGATIVE_INFINITY;
        double outHz = Double.NaN;
        double inDbfs = Double.NEGATIVE_INFINITY;
        double inHz = Double.NaN;

        // 输出侧取「此刻正在播出的那一段」：stream 里 playhead 之前的 METRIC_FRAMES 帧
        // 用 wall↔HAL 桥换算当前播出帧号；直接拿 System.nanoTime() 喂 frameAt 会换回荒谬的下标。
        // 必须先夹 head 而不是只夹长度：读区间是 [head-outLen, head-1]，head 越过序列末尾时
        // 只夹 outLen 仍会越界
        long head = Math.min(playClock.frameAtWall(now), s.stream.length);
        int outLen = (int) Math.max(0, Math.min(METRIC_FRAMES, head));
        if (outLen >= 32) {
            double sum = 0;
            long from = head - outLen;
            for (int i = 0; i < outLen; i++) {
                short v = s.stream[(int) (from + i)];
                metricBuf[i] = v;
                sum += (double) v * v;
            }
            outDbfs = rmsDbfs(sum, outLen);
            outHz = playSpectrum.dominantHz(metricBuf, outLen);
        }

        short[] circle = ring;
        long avail = framesReady;
        if (circle != null && avail >= 32) {
            int inLen = (int) Math.min(METRIC_FRAMES, avail);
            long from = avail - inLen;
            double sum = 0;
            int ringLen = circle.length;
            for (int i = 0; i < inLen; i++) {
                short v = circle[(int) ((from + i) % ringLen)];
                metricBuf[i] = v;
                sum += (double) v * v;
            }
            inDbfs = rmsDbfs(sum, inLen);
            inHz = recordSpectrum.dominantHz(metricBuf, inLen);
            if (inDbfs > maxInDbfs) {
                maxInDbfs = inDbfs;
            }
        }

        final double oDbfs = outDbfs, oHz = outHz, iDbfs = inDbfs, iHz = inHz;
        main.post(() -> listener.onLevels(oDbfs, oHz, iDbfs, iHz));
    }

    private static double rmsDbfs(double sumSquares, int count) {
        double rms = Math.sqrt(sumSquares / Math.max(1, count));
        return rms > 0 ? 20 * Math.log10(rms / 32768.0) : Double.NEGATIVE_INFINITY;
    }

    @Override
    public boolean isScopeLive() {
        return running;
    }

    @Override
    public boolean isScopeTriggered() {
        return lastEmitWallNs != 0;
    }

    /**
     * 按**共同时间轴**给两条泳道取点，于是输出与输入之间的水平错位就是正在测的延时。
     *
     * 帧号↔时刻在各自时钟内是线性的，所以端点各换算一次、中间线性插值即可，
     * 不必每个像素查一次观测对表。UI 线程每帧调一次，这里不做任何分配。
     *
     * 检出过滴声之后窗口不再跟着「现在」跑，而是把最近一次发射钉在
     * {@link ScopeView#TRIGGER_FRACTION} 处：间隔远大于窗口时，跟着现在走八成时间画面是平的。
     */
    @Override
    public void fillScope(short[] outLane, short[] inLane, int len, long endNano, long spanNs) {
        BeepSequence s = seq;
        short[] circle = ring;
        boolean live = running && s != null;
        long emit = lastEmitWallNs;
        long startNano = live && emit != 0
                ? emit - (long) (spanNs * ScopeView.TRIGGER_FRACTION)
                : endNano - spanNs;
        long stopNano = startNano + spanNs;
        long outF0 = 0;
        long outF1 = -1;
        long inF0 = 0;
        long inF1 = -1;
        long avail = framesReady;
        if (live) {
            outF0 = playClock.frameAtWall(startNano);
            outF1 = playClock.frameAtWall(stopNano);
            inF0 = recordClock.frameAtWall(startNano);
            inF1 = recordClock.frameAtWall(stopNano);
        }
        int ringLen = circle == null ? 0 : circle.length;
        long oldest = avail - ringLen;
        int last = Math.max(1, len - 1);
        for (int i = 0; i < len; i++) {
            if (!live) {
                outLane[i] = 0;
                inLane[i] = 0;
                continue;
            }
            double u = (double) i / last;
            long of = outF0 + Math.round((outF1 - outF0) * u);
            long inf = inF0 + Math.round((inF1 - inF0) * u);
            outLane[i] = of >= 0 && of < s.stream.length ? s.stream[(int) of] : 0;
            // 已被环形覆盖的那段没有原件了，画成静音而不是拿旧数据冒充
            inLane[i] = inf >= oldest && inf >= 0 && inf < avail
                    ? circle[(int) (inf % ringLen)] : 0;
        }
    }

    /** true=检出，false=漏检，null=数据还没录到、下一块再试。 */
    private Boolean resolveBeep(BeepSequence s, int k) {
        short[] circle = ring;
        if (circle == null) {
            return Boolean.FALSE;
        }
        int rate = recordRate;
        int m = s.burstFrames;
        long avail = framesReady;
        long hiLimit = avail - m;
        if (hiLimit < 0) {
            // 连一整窗都还没录到，这时候判「没听到」是错的
            return null;
        }
        long oldest = Math.max(0, avail - circle.length + 1);

        // 先定时钟域，再算任何时刻。只要有一侧还靠 System.nanoTime() 锚点，就绝不能让它跟
        // 另一侧的 HAL 观测对相减——真机上这两个域实测差五个小时，相减得到的是荒谬的数。
        // 要么两边都用 HAL 对，要么两边都用锚点（自洽，但绝对值只能当参考）。
        boolean hal = playClock.pairsUsable() && recordClock.pairsUsable();
        if (!hal) {
            if (avail < (long) READ_FRAMES * 8) {
                // 刚起播，观测对还没攒够，这时候判出来的漏检是假的
                return null;
            }
            if (!estimateAuthorized) {
                estimateAuthorized = true;
                log("两侧 HAL 时间戳凑不齐一个自洽的域，整轮改按 wall 锚点跑：绝对值仅供参考");
            }
        }
        playClock.setAnchorOnly(!hal);
        recordClock.setAnchorOnly(!hal);

        double tEmit = playClock.timeOfWall(s.emitFrame(k));
        if (Double.isNaN(tEmit)) {
            // 播放侧连兜底锚点都还没建立，判了也没有意义
            return null;
        }
        boolean probing = Double.isNaN(lastLatencyNs);
        // 探测窗不能长过一滴到下一滴的间隔：判定按滴序串行，窗口比间隔宽就会让整轮空等。
        // 窗口又只往预测时刻之后找，所以取到间隔为止不会够到下一滴。
        long intervalMs = Math.max(100L, s.intervalFrames * 1000L / Math.max(1, rate));
        int radiusMs = probing ? (int) Math.min(PROBE_WINDOW_MS, intervalMs)
                : (hal ? TRACK_WINDOW_MS : TRACK_WINDOW_UNSURE_MS);
        long radius = msToFrames(radiusMs, rate);
        // 预测在 wall 时刻域做，再经采集时钟的桥换算成帧号：tEmit 已经是 wall 域，
        // 这里必须走 frameAtWall，直接喂 frameAt 就又把两个域混回去了
        long center = recordClock.frameAtWall(probing ? (long) tEmit
                : (long) (tEmit + lastLatencyNs));
        if (center > hiLimit) {
            // 预测的到达时刻还没录进来。这跟「没听到」是两码事，等下一块——
            // 之前在这里兜底改成搜整段，会把峰挤到窗口末端撞上 nearEdge，全轮误判成漏检
            return null;
        }
        long lo;
        long hi;
        if (center < oldest) {
            // 预测位置已经滑出环形缓冲：相关线程落后到丢数据了。只能在剩下的里面搜，并留一行
            // 解释，否则界面上会出现「已判定 N、统计 0」而没有任何原因
            if (!windowDiagDone) {
                windowDiagDone = true;
                log("预测帧 " + center + " 已滑出缓冲 [" + oldest + "," + hiLimit
                        + "]，改在剩余整段里搜（相关线程落后于采集）");
            }
            hi = hiLimit;
            lo = Math.max(oldest, hiLimit - msToFrames(PROBE_WINDOW_MS, rate));
        } else {
            // 滴不可能早于发射到达，所以探测窗只往预测时刻之后找
            lo = probing ? center : center - radius;
            hi = center + radius;
        }
        if (hi > hiLimit) {
            // 窗口末端还没录到。只要起点仍安全地留在环形缓冲里就等下一块；
            // 已经快被覆盖了就当场判，不能为了等完整窗口把数据放过去。
            if (lo >= oldest) {
                return null;
            }
        }
        lo = Math.max(lo, oldest);
        hi = Math.min(hi, hiLimit);
        if (hi < lo) {
            if (!windowDiagDone) {
                windowDiagDone = true;
                log("窗口落空 #" + (k + 1) + "：lo=" + lo + " hi=" + hi
                        + " oldest=" + oldest + " avail=" + avail
                        + " 预测帧=" + center + " 发射=" + Math.round(tEmit)
                        + " 播放时钟=" + (playClock.pairsUsable() ? "真" : "估算")
                        + " 采集时钟=" + (recordClock.pairsUsable() ? "真" : "估算"));
            }
            final int missed = k + 1;
            main.post(() -> listener.onMiss(missed, 0.0));
            return Boolean.FALSE;
        }

        Hit hit = search(circle, lo, hi, s, rate);
        if (hit == null) {
            // 窗口全零（静音对照就是这样）或幅值退化为 0 时 match 返回 null。这条同样要报
            // 漏检：静音实验里 20 滴全走这里，界面就得能看出「确实没听到」而不是「没在算」
            if (!windowDiagDone) {
                windowDiagDone = true;
                log("相关退化 #" + (k + 1) + "：窗口 [" + lo + "," + hi + "] 幅值全为 0"
                        + "，avail=" + avail + " ringLen=" + circle.length);
            }
            final int missed = k + 1;
            main.post(() -> listener.onMiss(missed, 0.0));
            return Boolean.FALSE;
        }
        double latencyMs = (hit.arriveNs - tEmit) / 1_000_000.0;
        boolean exact = isExact();
        boolean accepted = hit.nccf >= MIN_NCCF
                && hit.floorRatio >= MIN_FLOOR_RATIO
                && !hit.nearEdge
                && latencyMs > -5.0;

        final int index = k + 1;
        final double confidence = hit.nccf;
        if (!accepted) {
            main.post(() -> listener.onMiss(index, confidence));
            return Boolean.FALSE;
        }
        lastLatencyNs = latencyMs * 1_000_000.0;
        lastEmitWallNs = (long) tEmit;
        if (k > 0) {
            final double value = latencyMs;
            final boolean flag = exact;
            main.post(() -> listener.onBeep(index, value, confidence, flag));
        } else {
            // 探测滴只用来定后面的窗口，不参与统计：路径这时候还没热，值普遍偏大
            main.post(() -> listener.onLog("探测滴 " + fmtMs(latencyMs) + " ms，nccf "
                    + fmt2(confidence) + "（只定窗，不计入统计）"));
        }
        return Boolean.TRUE;
    }

    /** 一次搜索的结果。lag = peakLag + subFrame 是参考第 0 个样本落在窗口里的位置。 */
    static final class Hit {
        int peakLag;
        double subFrame;
        double nccf;
        double floorRatio;
        boolean nearEdge;
        /** 只有走环形缓冲的那条路会填；纯 match 不做时钟换算。 */
        double arriveNs;

        double lagFrames() {
            return peakLag + subFrame;
        }
    }

    /** 把环形缓冲里 [lo, hi+m) 抄成 double 窗口再算，抄一次省掉内层循环里每次取模。 */
    private Hit search(short[] circle, long lo, long hi, BeepSequence s, int rate) {
        int m = s.burstFrames;
        int lags = (int) (hi - lo + 1);
        int winLen = lags + m;
        int ringLen = circle.length;
        double[] v = new double[winLen];
        for (int i = 0; i < winLen; i++) {
            v[i] = circle[(int) ((lo + i) % ringLen)];
        }
        Hit h = match(v, lags, m, s.ref, s.refQuad, s.refNorm);
        if (h != null) {
            // timeOf 只吃整数帧，亚样本部分按速率单独加，避免把 20.8 µs 的余量丢在取整里
            h = copyAt(h, recordClock.timeOfWall(lo + h.peakLag)
                    + h.subFrame * 1_000_000_000.0 / rate);
        }
        return h;
    }

    private static Hit copyAt(Hit src, double arriveNs) {
        Hit h = new Hit();
        h.peakLag = src.peakLag;
        h.subFrame = src.subFrame;
        h.nccf = src.nccf;
        h.floorRatio = src.floorRatio;
        h.nearEdge = src.nearEdge;
        h.arriveNs = arriveNs;
        return h;
    }

    /**
     * 归一化互相关。写成静态纯函数是为了让自检能拿假数据直接调它——「参考跟自己相关必须
     * 落在 burstStart 上」这条守的就是两端锚点一致，谁以后只给一侧加了淡入，这里会立刻红。
     *
     * 时域直接算：跟踪窗只有 2W+1 个滞后（±16 ms ⇒ 约 1537 个），每滴约 1.5 M 次乘加；
     * 探测窗最大 72000 个滞后、只在第 0 滴跑一次（约 69 M 次乘加、30–80 ms），
     * 加起来占不到一个核的 2%，比手写双精度 FFT 加 overlap-save 更清楚也够快。
     *
     * @param win 长度至少 lags + m 的采样窗口
     */
    static Hit match(double[] win, int lags, int m,
                     double[] refI, double[] refQ, double refNorm) {
        if (lags <= 0 || win.length < lags + m) {
            return null;
        }
        double[] prefix = new double[win.length + 1];
        for (int i = 0; i < win.length; i++) {
            prefix[i + 1] = prefix[i] + win[i] * win[i];
        }
        double[] mag = new double[lags];
        double best = -1;
        int bestLag = -1;
        for (int o = 0; o < lags; o++) {
            double accI = 0;
            double accQ = 0;
            for (int j = 0; j < m; j++) {
                double x = win[o + j];
                accI += x * refI[j];
                accQ += x * refQ[j];
            }
            double mm = Math.sqrt(accI * accI + accQ * accQ);
            mag[o] = mm;
            if (mm > best) {
                best = mm;
                bestLag = o;
            }
        }
        if (bestLag < 0 || best <= 0) {
            return null;
        }
        // 直达声总是先到，而混响房间里最强峰未必是直达，所以取「80% 以内最早的局部极大值」。
        // 必须限定是局部极大：Hann 窗突发的相关峰左右本来就有宽达半个突发长的缓坡，
        // 只按 80% 门槛往回走会顺着自己这座峰的肩坡滑到窗口起点，把延时系统性低估。
        int pick = bestLag;
        double earlyFloor = best * EARLY_PEAK_RATIO;
        for (int o = 1; o < bestLag; o++) {
            if (mag[o] >= earlyFloor && mag[o] >= mag[o - 1] && mag[o] > mag[o + 1]) {
                pick = o;
                break;
            }
        }
        double delta = 0;
        if (pick > 0 && pick < lags - 1) {
            double den = mag[pick - 1] - 2 * mag[pick] + mag[pick + 1];
            if (den != 0) {
                delta = 0.5 * (mag[pick - 1] - mag[pick + 1]) / den;
                if (delta < -0.5 || delta > 0.5) {
                    delta = 0;   // 峰形不干净就退回整数滞后，不硬凑
                }
            }
        }
        double energy = prefix[pick + m] - prefix[pick];
        double denom = refNorm * Math.sqrt(energy);
        Hit h = new Hit();
        h.peakLag = pick;
        h.subFrame = delta;
        h.nccf = denom > 0 ? mag[pick] / denom : 0;
        h.nearEdge = pick > (int) (lags * EDGE_REJECT_FROM);
        h.floorRatio = ratioAboveFloor(mag, pick, m);
        return h;
    }

    /**
     * 峰值高过窗口噪声底多少倍。窗口必须明显宽于突发才有意义：跟踪窗排掉峰邻域之后
     * 什么都不剩，这时返回正无穷表示「这项不判」，只看 nccf。
     */
    private static double ratioAboveFloor(double[] mag, int peak, int burst) {
        int guard = burst * 2;
        double[] floor = new double[mag.length];
        int c = 0;
        for (int i = 0; i < mag.length; i++) {
            if (Math.abs(i - peak) > guard) {
                floor[c++] = mag[i];
            }
        }
        if (c < 16) {
            return Double.POSITIVE_INFINITY;
        }
        Arrays.sort(floor, 0, c);
        double median = floor[c / 2];
        return median > 0 ? mag[peak] / median : Double.POSITIVE_INFINITY;
    }

    private AudioTrack buildTrack(int rate, int bufferBytes) {
        AudioAttributes attrs = new AudioAttributes.Builder()
                // 刻意不用 USAGE_VOICE_COMMUNICATION：那会把测试音放进通话会话，
                // 回声消除正好把它减干净，一轮跑下来全是漏检。
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(ENCODING)
                .setSampleRate(rate)
                .setChannelMask(CHANNEL_OUT)
                .build();
        int min = Math.max(bufferBytes, 1024);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(min)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
            }
            // setPerformanceMode 是 API 26，24–25 只能用不带性能模式的构造
            return new AudioTrack(attrs, format, min,
                    AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
        } catch (Exception e) {
            log("AudioTrack 创建失败: " + e);
            return null;
        }
    }

    /** 音源按 UNPROCESSED → VOICE_RECOGNITION → MIC 逐级探测，命中的那个记进日志。 */
    private AudioRecord createRecord(int bufSize) {
        for (int source : RECORD_SOURCES) {
            try {
                AudioRecord r = new AudioRecord(source, REQUEST_RATE, CHANNEL_IN,
                        ENCODING, bufSize);
                if (r.getState() == AudioRecord.STATE_INITIALIZED) {
                    activeSource = source;
                    return r;
                }
                r.release();
            } catch (SecurityException denied) {
                // 麦克风权限在运行期被撤回，换音源也没用
                log("无录音权限: " + denied.getMessage());
                return null;
            } catch (Exception ignored) {
                // 这个音源本机不可用，试下一个
            }
        }
        return null;
    }

    private int safeUnderrun(AudioTrack t) {
        try {
            return t.getUnderrunCount();
        } catch (Exception e) {
            return underrunNow;
        }
    }

    private static int msToFrames(int ms, int rate) {
        // 先夹到 long 再取整，理由同 BeepSequence.msToFrames：ms 离谱时 ms*rate 会溢出
        long frames = Math.round(ms * (double) rate / 1000.0);
        return (int) Math.max(1, Math.min(frames, Integer.MAX_VALUE));
    }

    private static int clampMs(int ms, int lo, int hi) {
        return Math.max(lo, Math.min(hi, ms));
    }

    /**
     * 要一份音频焦点。测的是「滴声离开输出到被采到」的耗时，别的 App 正在放的东西会混进
     * 录音里，相关峰就不再是这一滴的——那种情况下数字是错的，而且看不出来。
     *
     * 用 GAIN_TRANSIENT 而不是 _MAY_DUCK：压低不是静音，残留仍会进相关窗。
     * 拿不到焦点不拦着这一轮（用户可能就是要测这个状态），但在日志里写明白。
     */
    private void requestAudioFocus() {
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            result = audioManager.requestAudioFocus(focusRequest);
        } else {
            //noinspection deprecation
            result = audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
        }
        audioFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!audioFocusHeld) {
            log("没拿到音频焦点（result=" + result + "）：别的 App 正在放音时会混进录音，"
                    + "这一轮的数值可能不可信");
        }
    }

    private void abandonAudioFocus() {
        if (!audioFocusHeld) {
            return;
        }
        audioFocusHeld = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            //noinspection deprecation
            audioManager.abandonAudioFocus(null);
        }
    }

    private static long framesToMs(long frames, int rate) {
        return Math.round(frames * 1000.0 / Math.max(1, rate));
    }

    private static String fmt2(double v) {
        return String.format(java.util.Locale.US, "%.2f", v);
    }

    private static String fmtMs(double v) {
        return String.format(java.util.Locale.US, "%.1f", v);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** finish() 会从播放线程里调到 stop()，不能自己 join 自己。 */
    private static void joinQuietly(Thread t, String name) {
        if (t == null || t == Thread.currentThread()) {
            return;
        }
        try {
            t.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void log(String line) {
        main.post(() -> listener.onLog(line));
    }

    private void fail(String message) {
        running = false;
        log(message);
        main.post(() -> listener.onFailed(message));
    }

    private void finish() {
        if (!running) {
            return;
        }
        log("时钟档位: " + (isExact() ? "两侧都有真时间戳" : "估算（绝对值仅参考，散布有效）")
                + "，判定 " + resolvedVisible + "/" + (seq == null ? 0 : seq.beepCount)
                + "，输入最高电平 "
                + (Double.isInfinite(maxInDbfs) || Double.isNaN(maxInDbfs)
                        ? "--" : String.format(java.util.Locale.US, "%.1f", maxInDbfs))
                + " dBFS"
                + (resolvedVisible == 0 && maxInDbfs > -55
                        ? "（收得到声音却没检出，是判定问题不是设备问题）" : ""));
        if (playClock.pairsUsable() && recordClock.pairsUsable()) {
            // 两侧桥接偏移不一致就是「HAL 各用各的时钟」的直接证据，相减时必须走 wall 域
            long spread = Math.abs(playClock.wallOffset() - recordClock.wallOffset());
            log("跨侧时钟域差 " + Math.round(spread / 1_000_000L) + " ms"
                    + (spread > 1_000_000_000L ? "（两侧 HAL 不同域，已按各自桥接吸收）" : ""));
        }
        main.post(() -> {
            Listener l = listener;
            if (l != null) {
                l.onFinished();
            }
        });
    }
}
