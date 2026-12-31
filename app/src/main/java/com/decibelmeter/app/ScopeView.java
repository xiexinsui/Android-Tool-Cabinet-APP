package com.decibelmeter.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/**
 * 输出 / 输入双泳道实时波形。
 *
 * 关键设计：两条道用**同一条时间轴**取点（右边缘都是「现在」），而不是各画各的缓冲。
 * 这样滴声在上道出现的位置与在下道出现的位置之间的水平距离，就是本页正在测的那个延时——
 * 数值和图像能互相对上，用户一眼看得出「测的到底是什么」。
 *
 * 纵轴两条道**共用一个量程**：输入必然比输出弱很多，各自自动量程的话这个差别会被抹平。
 *
 * 颜色全部按 uiMode 现算（同 CurveView），布局里不写死，深浅色都跟得住。
 */
public class ScopeView extends View {

    /** 数据来源，由 LatencyEngine 实现。 */
    public interface Source {
        /**
         * 按共同时间轴取 len 个点。
         *
         * @param endNano 右边缘对应的单调时刻
         * @param spanNs  窗口宽度
         */
        void fillScope(short[] outLane, short[] inLane, int len, long endNano, long spanNs);

        boolean isScopeLive();

        /** 是否已经检出过至少一滴，可以把它摆在 TRIGGER_FRACTION 处。 */
        boolean isScopeTriggered();
    }

    private static final int MAX_POINTS = 1024;
    /**
     * 触发后把最近一次滴声的发射时刻摆在画面这个位置。
     *
     * 不做触发是不行的：间隔 500 ms 而窗口才 128 ms，八成时间里两条道上根本没有滴声，
     * 画面看着就是两条死线。摆在 1/4 处则滴声与它 43 ms 后的回声同时入画，标注也画得开。
     */
    public static final float TRIGGER_FRACTION = 0.25f;
    /** 默认看 120 ms：内置回路的量级正好落在里面，蓝牙那种几百毫秒需要用户自己放宽。 */
    private static final long DEFAULT_SPAN_NS = 120_000_000L;
    /** 量程下限，约 -26 dBFS。低于这个就把信号放大显示，免得静音时是一条看不见的线。 */
    private static final float MIN_FULL_SCALE = 2000f;

    private final short[] outLane = new short[MAX_POINTS];
    private final short[] inLane = new short[MAX_POINTS];
    private final Path outPath = new Path();
    private final Path inPath = new Path();
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint inPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** markPaint 是描边样式，文字得用另一支填充画笔，否则变成空心字。 */
    private final Paint markTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Source source;
    private String outLabel = "";
    private String inLabel = "";
    private long spanNs = DEFAULT_SPAN_NS;
    /** 最近一次测到的回路延时（ms），NaN 表示还没有；用来在两条道之间画错位标注。 */
    private double lastDelayMs = Double.NaN;

    private final Runnable ticker = () -> invalidate();

    public ScopeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        outPaint.setStyle(Paint.Style.STROKE);
        outPaint.setStrokeWidth(2f);
        inPaint.setStyle(Paint.Style.STROKE);
        inPaint.setStrokeWidth(2f);
        markPaint.setStyle(Paint.Style.STROKE);
        markPaint.setStrokeWidth(2f);
        labelPaint.setTextSize(
                getResources().getDimensionPixelSize(R.dimen.meter_tick_text));
    }

    public void setSource(Source source) {
        this.source = source;
        restart();
    }

    public void setLabels(String out, String in) {
        outLabel = out == null ? "" : out;
        inLabel = in == null ? "" : in;
        invalidate();
    }

    /** 窗口宽度（ms）。要观察蓝牙那种长回路时由界面调大。 */
    public void setSpanMs(int ms) {
        spanNs = Math.max(10_000_000L, Math.min(2_000_000_000L, ms * 1_000_000L));
        invalidate();
    }

    public void setLastDelayMs(double ms) {
        lastDelayMs = ms;
        invalidate();
    }

    public void clear() {
        lastDelayMs = Double.NaN;
        restart();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        restart();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(ticker);
        super.onDetachedFromWindow();
    }

    private void restart() {
        removeCallbacks(ticker);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        gridPaint.setColor(night ? 0xFF4A4A4A : 0xFFD5D5D5);
        labelPaint.setColor(night ? 0xFFAAAAAA : 0xFF777777);
        outPaint.setColor(night ? 0xFF64B5F6 : 0xFF1976D2);
        inPaint.setColor(night ? 0xFFFFB74D : 0xFFE65100);
        markPaint.setColor(night ? 0xFF81C784 : 0xFF2E7D32);
        markTextPaint.setColor(markPaint.getColor());
        markTextPaint.setTextSize(labelPaint.getTextSize() * 1.1f);

        float w = getWidth();
        float h = getHeight();
        float labelW = Math.max(labelPaint.measureText(outLabel),
                labelPaint.measureText(inLabel)) + 10f;
        float plotW = w - labelW;
        if (plotW <= 4f || h <= 4f) {
            return;
        }
        float laneH = h / 2f;

        // 横向四等分 = 时间刻度，纵向一条中线
        for (int i = 0; i <= 4; i++) {
            float x = labelW + plotW * i / 4f;
            canvas.drawLine(x, 0, x, h, gridPaint);
        }
        canvas.drawLine(labelW, laneH / 2f, w, laneH / 2f, gridPaint);
        canvas.drawLine(labelW, laneH + laneH / 2f, w, laneH + laneH / 2f, gridPaint);
        canvas.drawLine(labelW, laneH, w, laneH, gridPaint);
        canvas.drawText("0", w - labelPaint.measureText("0") - 2, h - 3, labelPaint);
        canvas.drawText("−" + Math.round(spanNs / 1_000_000.0) + " ms",
                labelW + 2, h - 3, labelPaint);

        canvas.drawText(outLabel, 2, laneH / 2f + labelPaint.getTextSize() * 0.4f, labelPaint);
        canvas.drawText(inLabel, 2, laneH + laneH / 2f + labelPaint.getTextSize() * 0.4f,
                labelPaint);

        Source src = source;
        boolean live = src != null && src.isScopeLive();
        if (!live) {
            return;
        }
        boolean triggered = src.isScopeTriggered();
        int n = Math.max(16, Math.min(MAX_POINTS, (int) (plotW / 2f)));
        // 触发时窗口由引擎挪到最近一次滴声上，这里的 endNano 只是给未触发状态用的「现在」
        src.fillScope(outLane, inLane, n, System.nanoTime(), spanNs);

        // 共用量程：输入比输出弱这件事必须看得见
        float peak = MIN_FULL_SCALE;
        for (int i = 0; i < n; i++) {
            int a = Math.abs(outLane[i]);
            int b = Math.abs(inLane[i]);
            if (a > peak) peak = a;
            if (b > peak) peak = b;
        }
        float scale = (laneH / 2f) * 0.92f / peak;

        drawLane(canvas, outLane, n, outPath, outPaint, labelW, plotW, 0, laneH, scale);
        drawLane(canvas, inLane, n, inPath, inPaint, labelW, plotW, laneH, laneH, scale);

        if (!Double.isNaN(lastDelayMs) && lastDelayMs > 0) {
            float pxPerMs = plotW / (float) (spanNs / 1_000_000.0);
            float width = (float) (lastDelayMs * pxPerMs);
            float y = laneH;
            // 触发态下滴声摆在 TRIGGER_FRACTION 处、回声在它右边，括号往右画；
            // 未触发时右边缘就是「现在」也就是到达时刻，括号才往左画
            float x0 = triggered ? labelW + plotW * TRIGGER_FRACTION : w - 1 - width;
            float x1 = triggered ? x0 + width : w - 1;
            String text = Math.round(lastDelayMs) + " ms";
            if (width > 2f && x1 < w && x0 > labelW) {
                // 两道之间的这对竖线夹住的宽度，就是滴声晚到多久
                canvas.drawLine(x0, y - 6f, x0, y + 6f, markPaint);
                canvas.drawLine(x1, y - 6f, x1, y + 6f, markPaint);
                canvas.drawLine(x0, y, x1, y, markPaint);
                canvas.drawText(text, Math.max(labelW, x0 - 2), y - 8f, markTextPaint);
            }
        }
        // 让下一次重排自己续上：只在还 live 的时候续，停了自然停
        if (src.isScopeLive() && isAttachedToWindow()) {
            postOnAnimation(ticker);
        }
    }

    private static void drawLane(Canvas canvas, short[] lane, int n, Path path, Paint paint,
                                 float left, float width, float top, float height, float scale) {
        float mid = top + height / 2f;
        path.rewind();
        for (int i = 0; i < n; i++) {
            float x = left + width * i / (float) (n - 1);
            float y = mid - lane[i] * scale;
            if (y < top) y = top;
            if (y > top + height) y = top + height;
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        canvas.drawPath(path, paint);
    }
}
