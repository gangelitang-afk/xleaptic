package io.github.xleaptic;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.xleaptic.protocol.Sample;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class Dashboard {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    static final String[] FIELDS = {Sample.HEART_RATE, Sample.HRV, Sample.SLEEP, Sample.STEPS,
            Sample.SPO2, Sample.PRESSURE, Sample.TEMPERATURE};
    static final String[] LABELS = {"心率", "心率变异性", "睡眠", "步数", "血氧", "压力", "温度"};
    static final String[] UNITS = {"bpm", "ms", "", "步", "%", "", "°C"};
    final Ui ui;
    Dashboard(Ui ui) { this.ui = ui; }

    void show(LinearLayout p, DayLog day, Runnable previous, Runnable next, Runnable pick,
              Runnable device, Runnable health, Runnable intervals, Runnable feishu) {
        LinearLayout dates = ui.row();
        Button back = ui.button("‹", false, previous), forward = ui.button("›", false, next);
        back.setContentDescription("前一天"); forward.setContentDescription("后一天");
        dates.addView(back, ui.dp(48), ui.dp(48)); ui.gap(dates, 8);
        Button date = ui.button(day.date.format(DateTimeFormatter.ofPattern("M月d日  EEEE", Locale.CHINA)), false, pick);
        date.setContentDescription("选择日期，" + date.getText());
        ui.flex(dates, date); ui.gap(dates, 8); dates.addView(forward, ui.dp(48), ui.dp(48));
        ui.enable(forward, day.date.isBefore(java.time.LocalDate.now())); p.addView(dates); ui.gap(p, 16);

        LinearLayout card = ui.col(); card.setBackground(ui.shape(Ui.FOREST, 20)); ui.pad(card, 20, 18);
        card.addView(ui.text("当日心率", 15, Ui.MINT, true));
        List<Sample> hr = day.get(Sample.HEART_RATE);
        if (hr.isEmpty()) {
            ui.gap(card, 8);
            card.addView(ui.text("暂无心率记录", 26, Ui.WHITE, true));
            card.addView(ui.text(day.empty() ? "连接戒指后，可在设备页同步记录。" : "当天的其他指标见下方。", 14, 0xffd0ded2, false));
        } else {
            double min = Double.MAX_VALUE, max = 0;
            for (Sample s : hr) { min = Math.min(min,s.value); max = Math.max(max,s.value); }
            card.addView(ui.text(number(min) + " – " + number(max) + " bpm", 29, Ui.WHITE, true));
            HeartPlot plot = new HeartPlot(ui.ctx, hr, min, max);
            card.addView(plot, -1, ui.dp(62));
            LinearLayout times = ui.row(); ui.flex(times, ui.text("00:00", 12, Ui.MINT, false));
            times.addView(ui.text("24:00", 12, Ui.MINT, false)); card.addView(times);
            ui.click(card, () -> detail(day, 0), Ui.FOREST, 20);
        }
        p.addView(card);
        if (day.empty()) {
            ui.gap(p, 12); p.addView(ui.button("前往设备", true, device));
            return;
        }
        ui.section(p, "健康指标");
        for (int i = 1; i < FIELDS.length; i += 2) {
            LinearLayout pair = ui.row(); p.addView(pair);
            ui.flex(pair, tile(day, i)); ui.gap(pair, 10); ui.flex(pair, tile(day, i + 1)); ui.gap(p, 10);
        }
        ui.section(p, "导出当天记录");
        p.addView(ui.button("写入 Health Connect", false, health));
        ui.gap(p, 8); p.addView(ui.button("上传至 Intervals.icu", false, intervals));
        ui.gap(p, 8); p.addView(ui.button("同步并推送到飞书", false, feishu));
    }

    private View tile(DayLog day, int i) {
        LinearLayout c = ui.col(); ui.pad(c, 14, 14);
        String value = "—";
        if (i == 2 && day.sleepingSeconds() != null) {
            long m = day.sleepingSeconds() / 60;
            value = m / 60 + " 小时 " + m % 60 + " 分";
        } else if (i == 3 && day.steps() != null) value = String.valueOf(day.steps());
        else if (day.mean(FIELDS[i]) != null) value = number(day.mean(FIELDS[i]));
        String label = LABELS[i] + (i == 1 || i >= 4 ? "均值" : "");
        c.addView(ui.text(label, 14, Ui.MUTED, false)); ui.gap(c, 5);
        c.addView(ui.text(value + ("—".equals(value) || UNITS[i].isEmpty() ? "" : " " + UNITS[i]), 19, Ui.INK, true));
        if ("—".equals(value)) c.setBackground(ui.shape(Ui.WHITE, 14));
        else ui.click(c, () -> detail(day, i), Ui.WHITE, 14);
        return c;
    }

    static String number(double d) {
        return d == Math.rint(d) ? String.valueOf(Math.round(d)) : String.format(Locale.ROOT, "%.1f", d);
    }
    private static String time(long ms) { return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(TIME); }
    static String stage(double v) {
        switch ((int) v) { case 2: return "浅睡"; case 3: return "深睡"; case 4: return "REM";
            case 5: return "清醒"; default: return "未分期"; }
    }
    private void detail(DayLog day, int i) {
        List<Sample> values = day.get(FIELDS[i]);
        boolean dailyTotal = i == 3 && values.isEmpty();
        if (dailyTotal) values = day.get(Sample.STEPS_TOTAL);
        List<String> rows = new ArrayList<>();
        for (Sample s : values) {
            String span = dailyTotal ? "当日总数" : time(s.startMillis)
                    + (s.endMillis > s.startMillis ? " – " + time(s.endMillis) : "");
            rows.add(span + "     " + (i == 2 ? stage(s.value) : number(s.value) + " " + UNITS[i]));
        }
        new AlertDialog.Builder(ui.ctx).setTitle(LABELS[i] + " · " + day.date)
                .setItems(rows.toArray(new String[0]), null).setPositiveButton("关闭", null).show();
    }

    private static final class HeartPlot extends View {
        final List<Sample> data;
        final double min, max;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        HeartPlot(Context c, List<Sample> data, double min, double max) {
            super(c); this.data = data; this.min = min; this.max = max;
            setContentDescription("心率散点图，共 " + data.size() + " 个样本");
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float inset = 5 * getResources().getDisplayMetrics().density;
            float h = getHeight() - 2 * inset, w = getWidth() - 2 * inset;
            paint.setColor(0xff466b59); canvas.drawLine(inset, inset+h, w+inset, inset+h, paint);
            paint.setColor(Ui.MINT);
            for (Sample s : data) {
                int minute = Instant.ofEpochMilli(s.startMillis).atZone(ZoneId.systemDefault()).toLocalTime().toSecondOfDay()/60;
                float y = max==min ? .5f : (float)((s.value-min)/(max-min));
                canvas.drawCircle(inset + w*minute/1440f, inset + h*(1f-y), inset*.6f, paint);
            }
        }
    }
}
