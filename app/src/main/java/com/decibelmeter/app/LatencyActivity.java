package com.decibelmeter.app;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.widget.NestedScrollView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 声音回路延时测量页。
 *
 * 算术都在 {@link LatencyEngine} 里，这一页只做四件事：选设备、收参数、把逐滴结果攒成统计、
 * 把引擎日志原样铺到控制台上。
 *
 * 数字参数只在一轮开始时读：发射帧号 F_k = 前导 + k×间隔 已经算死在序列里，中途改间隔会让
 * 排队的滴对不上号，所以运行中把它们禁掉。**音量例外**——它现在是系统媒体音量，不属于本轮
 * 参数，运行中照样能调；检不出的时候立刻调大比停下来重跑有用得多。
 */
public class LatencyActivity extends BaseActivity implements LatencyEngine.Listener {

    private static final String PREFS = "latency";
    private static final String KEY_OUT = "out_device";
    private static final String KEY_IN = "in_device";
    private static final String KEY_INTERVAL = "interval_ms";
    private static final String KEY_BURST = "burst_ms";
    private static final String KEY_FREQ = "freq_hz";
    private static final String KEY_BEEPS = "beeps";
    /** 语言菜单占着 Menu.FIRST（见 BaseActivity），本页菜单项从 +1 起。 */
    private static final int MENU_SELFTEST = Menu.FIRST + 1;
    private static final int REQ_MIC = 100;
    private static final int DEFAULT_INTERVAL = 500;
    private static final int DEFAULT_BURST = 20;
    private static final int DEFAULT_FREQ = 1000;
    private static final int DEFAULT_BEEPS = 20;
    /** 频率留个宽松的检查范围：低于此整间房间都是波长几米的驻波，高于此很多麦克风已滚降。 */
    private static final int MIN_FREQ = 100;
    private static final int MAX_FREQ = 12000;
    /** 控制台保留的行数上限，跑满 240 滴也放下。 */
    private static final int LOG_LINES = 400;
    /**
     * 日志批量落地的间隔。逐行 setText 会让整棵子树每行重布局一次，正在拖动 NestedScrollView
     * 的手势会被打断——真机上表现就是「测试时页面滑不动」。
     */
    private static final long LOG_FLUSH_MS = 250L;

    private final List<AudioDeviceInfo> outputs = new ArrayList<>();
    private final List<AudioDeviceInfo> inputs = new ArrayList<>();
    private final List<String> lines = new ArrayList<>();
    /** 等待落地的日志行，攒到 {@link #LOG_FLUSH_MS} 再一次性刷进界面 */
    private final List<String> pendingLines = new ArrayList<>();
    private final double[] samples = new double[LatencyEngine.MAX_BEEPS];
    /** 与 samples 同下标的真实滴号：中间漏检的滴不占 samples，漂移的时间轴必须按滴号算。 */
    private final int[] sampleIndex = new int[LatencyEngine.MAX_BEEPS];
    private final SimpleDateFormat stamp = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final Handler main = new Handler(Looper.getMainLooper());

    private LatencyEngine engine;
    private SharedPreferences prefs;
    private ExecutorService worker;
    private AudioManager audioManager;
    private VolumeObserver volumeObserver;

    private Spinner spOutput;
    private Spinner spInput;
    private EditText etInterval;
    private EditText etBurst;
    private EditText etFreq;
    private EditText etBeeps;
    private SeekBar sbVolume;
    private Button btnToggle;
    private Button btnRefreshOut;
    private Button btnRefreshIn;
    private Button btnPreview;
    private TextView tvLatency;
    private TextView tvGrade;
    private TextView tvRoute;
    private TextView tvNotice;
    private TextView tvVolume;
    private TextView tvProgress;
    private TextView tvHits;
    private TextView tvMin;
    private TextView tvMean;
    private TextView tvMax;
    private TextView tvJitter;
    private TextView tvLog;
    /** 注意是 NestedScrollView 而不是 ScrollView：它继承 FrameLayout，不是 ScrollView 的子类。 */
    private NestedScrollView svLog;
    private ProgressBar pbProgress;
    private ScopeView scope;
    private TextView tvOutLevel;
    private TextView tvOutFreq;
    private TextView tvInLevel;
    private TextView tvInFreq;

    private int sampleCount;
    private double sampleSum;
    private double sampleSumSq;
    private double sampleMin;
    private double sampleMax;
    /** 首个计入统计的滴号，漂移要用「第几滴 × 间隔」当时间轴。 */
    private int firstSampleIndex;
    private int effectiveIntervalMs = DEFAULT_INTERVAL;
    private boolean teardownDone = true;
    /** 系统音量回调里回写滑杆时压掉一次 onProgressChanged，免得自己又去 setStreamVolume。 */
    private boolean volumeFeedback;
    private boolean logFlushScheduled;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_latency);
        // 标题显式取应用语言：清单里的 android:label 由系统按默认语言解析，
        // 会出现「正文中文、标题英文」的混排。
        setTitle(R.string.title_latency);
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        worker = Executors.newSingleThreadExecutor();

        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        engine = new LatencyEngine(audioManager);
        engine.setListener(this);

        spOutput = findViewById(R.id.sp_output);
        spInput = findViewById(R.id.sp_input);
        etInterval = findViewById(R.id.et_interval);
        etBurst = findViewById(R.id.et_burst);
        etFreq = findViewById(R.id.et_freq);
        etBeeps = findViewById(R.id.et_beeps);
        sbVolume = findViewById(R.id.sb_volume);
        tvVolume = findViewById(R.id.tv_volume);
        btnToggle = findViewById(R.id.btn_toggle);
        btnRefreshOut = findViewById(R.id.btn_refresh_out);
        btnRefreshIn = findViewById(R.id.btn_refresh_in);
        btnPreview = findViewById(R.id.btn_preview);
        tvLatency = findViewById(R.id.tv_latency);
        tvGrade = findViewById(R.id.tv_grade);
        tvRoute = findViewById(R.id.tv_route);
        tvNotice = findViewById(R.id.tv_notice);
        tvProgress = findViewById(R.id.tv_progress);
        tvHits = findViewById(R.id.tv_hits);
        tvMin = findViewById(R.id.tv_min);
        tvMean = findViewById(R.id.tv_mean);
        tvMax = findViewById(R.id.tv_max);
        tvJitter = findViewById(R.id.tv_jitter);
        tvLog = findViewById(R.id.tv_log);
        svLog = findViewById(R.id.sv_log);
        pbProgress = findViewById(R.id.pb_progress);
        scope = findViewById(R.id.scope);
        tvOutLevel = findViewById(R.id.tv_out_level);
        tvOutFreq = findViewById(R.id.tv_out_freq);
        tvInLevel = findViewById(R.id.tv_in_level);
        tvInFreq = findViewById(R.id.tv_in_freq);
        // 波形直接读引擎的环形缓冲与已播出内容，不经回调传递，这样它能按刷新率平滑滚动
        scope.setSource(engine);
        scope.setLabels(getString(R.string.lat_scope_out), getString(R.string.lat_scope_in));
        watchLogPinning();

        etInterval.setText(String.valueOf(prefs.getInt(KEY_INTERVAL, DEFAULT_INTERVAL)));
        etBurst.setText(String.valueOf(prefs.getInt(KEY_BURST, DEFAULT_BURST)));
        etFreq.setText(String.valueOf(prefs.getInt(KEY_FREQ, DEFAULT_FREQ)));
        etBeeps.setText(String.valueOf(prefs.getInt(KEY_BEEPS, DEFAULT_BEEPS)));
        bindVolumeSlider();

        rebuildOutputs();
        rebuildInputs();

        spOutput.setOnItemSelectedListener(new PositionListener() {
            @Override
            void onPosition(int position) {
                persistDevice(KEY_OUT, position, outputs);
                updateRouteLine();
            }
        });
        spInput.setOnItemSelectedListener(new PositionListener() {
            @Override
            void onPosition(int position) {
                persistDevice(KEY_IN, position, inputs);
                updateRouteLine();
            }
        });

        btnRefreshOut.setOnClickListener(v -> {
            rebuildOutputs();
            toast(getString(R.string.devices_found_out, outputs.size()));
        });
        btnRefreshIn.setOnClickListener(v -> {
            rebuildInputs();
            toast(getString(R.string.devices_found, inputs.size()));
        });

        btnToggle.setOnClickListener(v -> {
            if (engine.isRunning()) {
                stopMeasurement();
                return;
            }
            if (!hasMicPermission()) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                return;
            }
            startMeasurement();
        });

        btnPreview.setOnClickListener(v -> playPreview());
        findViewById(R.id.btn_clear_log).setOnClickListener(v -> {
            lines.clear();
            pendingLines.clear();
            tvLog.setText("");
        });
        findViewById(R.id.btn_copy_log).setOnClickListener(v -> copyLog());

        resetStats();
        updateRouteLine();
        appendLog(getString(R.string.lat_welcome));
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, MENU_SELFTEST, 0, R.string.lat_selftest);
        return super.onCreateOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == MENU_SELFTEST) {
            runSelfTest();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ------------------------------------------------------------------ 系统音量

    /**
     * 滑杆就是系统媒体音量：读它、写它、并按系统设置的变化回读。
     *
     * 不再用 AudioTrack.setVolume 做每轨倍率——那样滑杆显示 70% 而真实播出量还要再乘上系统
     * 音量，用户看到的和测的不是一个东西。用 STREAM_MUSIC 而不是 API 34 的 VolumeManager，
     * 因为 minSdk 24 要一路管到旧设备，而这三个调用在新系统上照旧有效。
     */
    private void bindVolumeSlider() {
        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        sbVolume.setMax(max);
        sbVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tvVolume.setText(volumeLabel(progress));
                if (fromUser && !volumeFeedback) {
                    // 拖动会逐格回调，不去掉提示音就一路咔哒响。FLAG_NO_NOTICES 是 hidden 的，
                    // 公开可用的只有这个
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, progress,
                            AudioManager.FLAG_REMOVE_SOUND_AND_VIBRATE);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        syncVolumeFromSystem();
        volumeObserver = new VolumeObserver(main, this);
        getContentResolver().registerContentObserver(
                Settings.System.CONTENT_URI, true, volumeObserver);
    }

    private String volumeLabel(int index) {
        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return Math.round(index * 100f / max) + "%";
    }

    /** 硬件音量键、其他应用改音量都走这里，滑杆跟着系统而不是各写各的。 */
    void syncVolumeFromSystem() {
        int now = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (now != sbVolume.getProgress()) {
            volumeFeedback = true;
            sbVolume.setProgress(now);
            volumeFeedback = false;
        }
        tvVolume.setText(volumeLabel(now));
    }

    private static final class VolumeObserver extends ContentObserver {
        private final LatencyActivity owner;

        VolumeObserver(Handler handler, LatencyActivity owner) {
            super(handler);
            this.owner = owner;
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            owner.syncVolumeFromSystem();
        }
    }

    // ------------------------------------------------------------------ 设备列表

    private void rebuildOutputs() {
        outputs.clear();
        outputs.addAll(LatencyEngine.listOutputDevices(audioManager));
        applyAdapter(spOutput, outputs, getString(R.string.lat_default_out), KEY_OUT);
    }

    private void rebuildInputs() {
        inputs.clear();
        inputs.addAll(NoiseMeter.listInputDevices(audioManager));
        applyAdapter(spInput, inputs, getString(R.string.device_default), KEY_IN);
    }

    private void applyAdapter(Spinner spinner, List<AudioDeviceInfo> devices,
                              String defaultName, String key) {
        List<String> labels = new ArrayList<>();
        labels.add(defaultName);
        for (AudioDeviceInfo d : devices) {
            labels.add(DeviceLabels.of(this, d));
        }
        ArrayAdapter<String> adapter =
                new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        int pos = positionOf(devices, prefs.getString(key, null));
        if (pos > 0) {
            spinner.setSelection(pos);
        }
    }

    /**
     * 按「类型 + 产品名」而不是 Spinner 下标恢复选择：getDevices() 只按类型排序，
     * 插上或拔掉一台 USB 设备之后，同一个下标很可能已经是另一台机器了。
     */
    private static String descriptor(AudioDeviceInfo d) {
        return d.getType() + "|" + d.getProductName();
    }

    private static int positionOf(List<AudioDeviceInfo> devices, String saved) {
        if (saved == null) {
            return 0;
        }
        for (int i = 0; i < devices.size(); i++) {
            if (descriptor(devices.get(i)).equals(saved)) {
                return i + 1;
            }
        }
        return 0;
    }

    private void persistDevice(String key, int position, List<AudioDeviceInfo> devices) {
        SharedPreferences.Editor editor = prefs.edit();
        if (position <= 0 || position > devices.size()) {
            editor.remove(key);
        } else {
            editor.putString(key, descriptor(devices.get(position - 1)));
        }
        editor.apply();
    }

    private AudioDeviceInfo selected(List<AudioDeviceInfo> devices, Spinner spinner) {
        int pos = spinner.getSelectedItemPosition();
        return pos <= 0 || pos > devices.size() ? null : devices.get(pos - 1);
    }

    // ------------------------------------------------------------------ 测量

    private void startMeasurement() {
        int freq = readInt(etFreq, DEFAULT_FREQ);
        if (freq < MIN_FREQ || freq > MAX_FREQ) {
            toast(getString(R.string.lat_freq_out_of_range, MIN_FREQ, MAX_FREQ));
            return;
        }
        // 间隔与单滴也必须夹住：BeepSequence 里 msToFrames 要把毫秒换算成帧数，填得离谱时
        // 那个 long→int 会绕掉，紧接着的 new short[...] 就是 UI 线程上一个没接住的
        // OutOfMemoryError。频率有范围检查而这两个没有，是漏的。
        int interval = readInt(etInterval, DEFAULT_INTERVAL);
        int burst = readInt(etBurst, DEFAULT_BURST);
        if (interval < BeepSequence.MIN_INTERVAL_MS || interval > BeepSequence.MAX_INTERVAL_MS
                || burst < BeepSequence.MIN_BURST_MS || burst > BeepSequence.MAX_BURST_MS) {
            toast(getString(R.string.lat_ms_out_of_range,
                    BeepSequence.MIN_INTERVAL_MS, BeepSequence.MAX_INTERVAL_MS,
                    BeepSequence.MIN_BURST_MS, BeepSequence.MAX_BURST_MS));
            return;
        }
        int requestedBeeps = clamp(readInt(etBeeps, DEFAULT_BEEPS),
                1, LatencyEngine.MAX_BEEPS);
        // 滴数还要受流长度上限约束。构造器放不下时会自己一路减半，用户要 20 滴却只拿到 1 滴
        // 且毫无提示；这里先夹到可行范围并说明，减半就不发生在没人看着的地方。
        int feasible = BeepSequence.maxFeasibleBeeps(LatencyEngine.REQUEST_RATE, interval, burst);
        if (requestedBeeps > feasible) {
            toast(getString(R.string.lat_beeps_reduced, feasible));
            requestedBeeps = feasible;
        }

        resetStats();
        teardownDone = false;
        if (!engine.start(selected(outputs, spOutput), selected(inputs, spInput),
                interval, burst, freq, requestedBeeps)) {
            teardownDone = true;
            toast(R.string.lat_start_failed);
            return;
        }

        BeepSequence eff = engine.getSequence();
        if (eff != null) {
            // 间隔与时长都会被下限抬起来，回写真正生效的值，否则用户以为在测 60 ms 其实跑了 80
            effectiveIntervalMs = (int) Math.round(eff.intervalFrames * 1000.0 / eff.rate);
            etInterval.setText(String.valueOf(effectiveIntervalMs));
            etBurst.setText(String.valueOf(Math.round(eff.burstFrames * 1000.0 / eff.rate)));
            etFreq.setText(String.valueOf(Math.round(eff.frequencyHz)));
            etBeeps.setText(String.valueOf(eff.beepCount));
            pbProgress.setMax(eff.beepCount);
        } else {
            effectiveIntervalMs = readInt(etInterval, DEFAULT_INTERVAL);
            pbProgress.setMax(requestedBeeps);
        }
        prefs.edit()
                .putInt(KEY_INTERVAL, effectiveIntervalMs)
                .putInt(KEY_BURST, readInt(etBurst, DEFAULT_BURST))
                .putInt(KEY_FREQ, readInt(etFreq, DEFAULT_FREQ))
                .putInt(KEY_BEEPS, pbProgress.getMax())
                .apply();

        setControlsEnabled(false);
        btnToggle.setText(R.string.stop);
        pbProgress.setProgress(0);
        tvProgress.setText(getString(R.string.lat_progress_format, 0, pbProgress.getMax()));
        tvHits.setText("");
        tvGrade.setText("");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateRouteLine();
        appendLog(getString(R.string.lat_run_start, pbProgress.getMax(),
                volumeLabel(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))));
        if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            appendLog(getString(R.string.lat_volume_zero));
        }
    }

    private void stopMeasurement() {
        engine.stop();
        // 引擎已不再 live，ScopeView 会自己停下刷新；这里只清掉延时标注与量程记忆
        scope.clear();
        setControlsEnabled(true);
        btnToggle.setText(R.string.start);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateRouteLine();
    }

    /** 只放一声，用来把「这台设备根本不响」和「响了但没检出来」分开——两者统计里长得一样。 */
    private void playPreview() {
        final AudioDeviceInfo out = selected(outputs, spOutput);
        final int freq = readInt(etFreq, DEFAULT_FREQ);
        final int burst = readInt(etBurst, DEFAULT_BURST);
        appendLog(getString(R.string.lat_preview_log, DeviceLabels.of(this, out)));
        worker.execute(() -> {
            final boolean ok = engine.preview(out, freq, burst);
            main.post(() -> {
                if (!ok) {
                    toast(R.string.lat_start_failed);
                }
            });
        });
    }

    private void runSelfTest() {
        appendLog(getString(R.string.lat_selftest_running));
        worker.execute(() -> {
            final List<String> report = LatencySelfTest.run();
            main.post(() -> {
                for (String line : report) {
                    appendLog(line);
                }
            });
        });
    }

    // ------------------------------------------------------------------ 统计

    private void resetStats() {
        sampleCount = 0;
        sampleSum = 0;
        sampleSumSq = 0;
        sampleMin = Double.POSITIVE_INFINITY;
        sampleMax = Double.NEGATIVE_INFINITY;
        firstSampleIndex = -1;
        tvLatency.setText(R.string.stat_placeholder);
        tvMin.setText(R.string.stat_placeholder);
        tvMean.setText(R.string.stat_placeholder);
        tvMax.setText(R.string.stat_placeholder);
        tvJitter.setText(R.string.stat_placeholder);
        tvOutLevel.setText(R.string.stat_placeholder);
        tvOutFreq.setText(R.string.stat_placeholder);
        tvInLevel.setText(R.string.stat_placeholder);
        tvInFreq.setText(R.string.stat_placeholder);
        scope.clear();
        // 新一轮开始就把日志重新贴底，否则上一轮翻到中间看过的状态会带过来
        logPinned = true;
    }

    private void addSample(int index, double ms) {
        if (sampleCount == 0) {
            firstSampleIndex = index;
        }
        if (sampleCount >= samples.length) {
            return;
        }
        samples[sampleCount] = ms;
        sampleIndex[sampleCount] = index;
        sampleCount++;
        sampleSum += ms;
        sampleSumSq += ms * ms;
        sampleMin = Math.min(sampleMin, ms);
        sampleMax = Math.max(sampleMax, ms);

        double mean = sampleSum / sampleCount;
        tvLatency.setText(fmtMs(mean));
        tvMean.setText(fmtMs(mean));
        tvMin.setText(fmtMs(sampleMin));
        tvMax.setText(fmtMs(sampleMax));
        if (sampleCount > 1) {
            double var = (sampleSumSq - sampleSum * sampleSum / sampleCount) / (sampleCount - 1);
            tvJitter.setText("±" + fmtMs(Math.sqrt(Math.max(0, var))));
        }
    }

    /**
     * 时钟漂移斜率（µs/s）。它不是噪声：DAC 与 ADC 若在同一颗 codec 上就应当接近 0，
     * 明显非零说明两侧是两个独立晶振，这时绝对值会一路漂下去，抖动再小也不能当准。
     */
    private double driftMicrosPerSecond() {
        if (sampleCount < 4 || effectiveIntervalMs <= 0) {
            return 0;
        }
        double n = sampleCount;
        double sx = 0;
        double sy = 0;
        double sxx = 0;
        double sxy = 0;
        for (int i = 0; i < sampleCount; i++) {
            double x = (sampleIndex[i] - firstSampleIndex) * effectiveIntervalMs / 1000.0;
            double y = samples[i];
            sx += x;
            sy += y;
            sxx += x * x;
            sxy += x * y;
        }
        double den = n * sxx - sx * sx;
        if (Math.abs(den) < 1e-9) {
            return 0;
        }
        return (n * sxy - sx * sy) / den * 1000.0;
    }

    // ------------------------------------------------------------------ 引擎回调

    @Override
    public void onLog(String line) {
        appendLog(line);
    }

    @Override
    public void onBeep(int index, double latencyMs, double confidence, boolean exact) {
        addSample(index, latencyMs);
        appendLog(getString(R.string.lat_line_beep, index, fmtMs(latencyMs),
                String.format(Locale.US, "%.2f", confidence)));
        tvGrade.setText(exact ? R.string.lat_grade_exact : R.string.lat_grade_estimate);
        // 窗口跟着结果放缩：内置回路 120 ms 看得清，长回路不放宽就会把两道的错位挤出画面
        scope.setLastDelayMs(latencyMs);
        scope.setSpanMs((int) Math.max(120, Math.min(2000, latencyMs * 3)));
    }

    @Override
    public void onMiss(int index, double confidence) {
        appendLog(getString(R.string.lat_line_miss, index,
                String.format(Locale.US, "%.2f", confidence)));
    }

    @Override
    public void onLevels(double outDbfs, double outHz, double inDbfs, double inHz) {
        tvOutLevel.setText(getString(R.string.lat_dbfs_format, fmtDb(outDbfs)));
        tvInLevel.setText(getString(R.string.lat_dbfs_format, fmtDb(inDbfs)));
        tvOutFreq.setText(Double.isNaN(outHz) ? "--"
                : getString(R.string.lat_hz_format, Math.round(outHz)));
        tvInFreq.setText(Double.isNaN(inHz) ? "--"
                : getString(R.string.lat_hz_format, Math.round(inHz)));
    }

    @Override
    public void onProgress(int resolved, int total) {
        pbProgress.setProgress(resolved);
        tvProgress.setText(getString(R.string.lat_progress_format, resolved, total));
        tvHits.setText(getString(R.string.lat_hits_format, sampleCount, resolved));
    }

    @Override
    public void onFinished() {
        if (teardownDone) {
            return;
        }
        teardownDone = true;
        if (sampleCount == 0) {
            appendLog(getString(R.string.lat_none_detected));
            // 探测窗只往发射之后找一整滴间隔，回路比间隔还长时在结构上就无解
            if (effectiveIntervalMs < 1000) {
                appendLog(getString(R.string.lat_all_miss_hint, effectiveIntervalMs));
            }
        } else {
            double drift = driftMicrosPerSecond();
            appendLog(getString(R.string.lat_drift_line, fmtSigned(drift)));
            if (Math.abs(drift) > 30) {
                appendLog(getString(R.string.lat_drift_hint));
            }
        }
        stopMeasurement();
    }

    @Override
    public void onFailed(String message) {
        if (teardownDone) {
            return;
        }
        teardownDone = true;
        appendLog(getString(R.string.lat_failed));
        stopMeasurement();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC && grantResults.length > 0
                && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startMeasurement();
        } else {
            toast(R.string.lat_need_permission);
        }
    }

    // ------------------------------------------------------------------ 辅助

    private void updateRouteLine() {
        boolean running = engine.isRunning();
        String out = running
                ? DeviceLabels.of(this, engine.getRoutedOutput())
                : labelOr(spOutput, getString(R.string.lat_default_out));
        String in = running
                ? DeviceLabels.of(this, engine.getRoutedInput())
                : labelOr(spInput, getString(R.string.device_default));
        String source = engine.getActiveSource() < 0
                ? getString(R.string.not_running)
                : NoiseMeter.sourceName(engine.getActiveSource());
        tvRoute.setText(getString(R.string.lat_route_format, out, in, source));

        AudioDeviceInfo shown = running ? engine.getRoutedOutput() : selected(outputs, spOutput);
        if (DeviceLabels.isBluetooth(shown)) {
            tvNotice.setText(R.string.lat_bt_notice);
            tvNotice.setVisibility(View.VISIBLE);
        } else if (!running) {
            tvNotice.setText(R.string.lat_how_to_notice);
            tvNotice.setVisibility(View.VISIBLE);
        } else {
            tvNotice.setVisibility(View.GONE);
        }
    }

    private static String labelOr(Spinner spinner, String fallback) {
        Object item = spinner.getSelectedItem();
        return item == null ? fallback : item.toString();
    }

    private void setControlsEnabled(boolean enabled) {
        spOutput.setEnabled(enabled);
        spInput.setEnabled(enabled);
        etInterval.setEnabled(enabled);
        etBurst.setEnabled(enabled);
        etFreq.setEnabled(enabled);
        etBeeps.setEnabled(enabled);
        btnRefreshOut.setEnabled(enabled);
        btnRefreshIn.setEnabled(enabled);
        btnPreview.setEnabled(enabled);
        // 音量滑杆故意不禁：它就是系统媒体音量，不属于本轮参数，
        // 而且「检不出」的时候当场调大比停下来重跑有用得多
        sbVolume.setEnabled(true);
    }

    private void appendLog(String line) {
        // 同步写一份 logcat：这一页的结论全在日志里（逐滴值、时间戳是否冻结、漂移、档位），
        // 接上 adb 就能离线判读，静音对照这类验证尤其依赖它。
        android.util.Log.i("Latency", line);
        pendingLines.add(stamp.format(new Date()) + " " + line);
        if (!logFlushScheduled) {
            logFlushScheduled = true;
            main.postDelayed(this::flushLog, LOG_FLUSH_MS);
        }
    }

    private void flushLog() {
        logFlushScheduled = false;
        if (pendingLines.isEmpty()) {
            return;
        }
        lines.addAll(pendingLines);
        pendingLines.clear();
        while (lines.size() > LOG_LINES) {
            lines.remove(0);
        }
        StringBuilder sb = new StringBuilder(lines.size() * 48);
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        tvLog.setText(sb.toString());
        // 贴底才跟随：每批无条件 scrollTo 底部会在 250 ms 内把用户的手势拽回去，
        // 表现就是「跑着的时候日志翻不上去」。用户自己滑回底部，跟随自动恢复。
        if (logPinned) {
            // scrollTo 而不是 fullScroll(FOCUS_DOWN)：后者靠移动焦点实现，会把焦点抢进日志区
            svLog.scrollTo(0, tvLog.getHeight());
        }
    }

    /** 日志是否还贴着底部——只有贴着才自动跟随新行。 */
    private boolean logPinned = true;

    private void watchLogPinning() {
        svLog.setOnScrollChangeListener(
                (androidx.core.widget.NestedScrollView.OnScrollChangeListener)
                        (view, x, y, oldX, oldY) -> {
                            int child = view.getChildAt(0).getHeight();
                            logPinned = y + view.getHeight() >= child - view.getHeight() / 4;
                        });
    }

    private void copyLog() {
        flushLog();
        if (lines.isEmpty()) {
            toast(R.string.lat_log_empty);
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        cm.setPrimaryClip(ClipData.newPlainText("latency", sb.toString()));
        toast(R.string.lat_copied);
    }

    private static int readInt(EditText edit, int fallback) {
        try {
            return Integer.parseInt(edit.getText().toString().trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String fmtMs(double ms) {
        return String.format(Locale.US, "%.1f", ms);
    }

    /** 静音时 RMS 是 -inf，显示成占位符而不是一串 -Infinity。 */
    private static String fmtDb(double dbfs) {
        return Double.isNaN(dbfs) || Double.isInfinite(dbfs) ? "--"
                : String.format(Locale.US, "%.1f", dbfs);
    }

    private static String fmtSigned(double v) {
        return String.format(Locale.US, "%+.1f", v);
    }

    private void toast(int res) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** Spinner 只关心位置，把三参监听器桥接成一个方法。 */
    private abstract static class PositionListener implements AdapterView.OnItemSelectedListener {
        @Override
        public final void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            onPosition(position);
        }

        @Override
        public void onNothingSelected(AdapterView<?> parent) {
        }

        abstract void onPosition(int position);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (engine.isRunning()) {
            // 退到后台还继续放滴既没意义又吵，还可能被当成抢音频焦点；直接收尾
            teardownDone = true;
            appendLog(getString(R.string.lat_stopped_by_pause));
            stopMeasurement();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (volumeObserver != null) {
            getContentResolver().unregisterContentObserver(volumeObserver);
        }
        main.removeCallbacksAndMessages(null);
        scope.setSource(null);
        engine.setListener(null);
        engine.stop();
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}
