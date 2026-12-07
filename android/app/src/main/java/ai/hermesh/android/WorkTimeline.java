package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.LongFunction;

/** QueryWork's daily turn totals, laid out Sunday first like the iPhone heatmap. */
final class WorkTimeline {
    static final int WEEKS = 18;
    private static final int[] COLORS = {LIGHT, 0xffced6fa, 0xffa4b3fb, 0xff7588f4, BLUE};

    record Window(ZoneId zone, LocalDate today, WorkFilters.Filter filter) {
        LocalDate first() { return today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)).minusWeeks(WEEKS - 1); }
        int days() { return (int) ChronoUnit.DAYS.between(first(), today) + 1; }

        JSONObject parameters() throws JSONException {
            return filter.addTo(new JSONObject().put("timeZone", zone.getId()).put("firstDay", first().toString())
                    .put("days", days()).put("bucket", "WORK_BUCKET_DAY").put("turnsOnly", true));
        }
    }

    record Day(LocalDate date, int level, long tokens, long turns, long busySeconds) {}
    record Timeline(List<Day> days, int active, int streak) {}

    static Timeline read(Window window, JSONObject answer) {
        int days = window.days();
        long[] tokens = new long[days], turns = new long[days], busy = new long[days];
        JSONArray rows = answer.optJSONArray("turns");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            int bucket = row.optInt("bucket");
            if (bucket < 0 || bucket >= days) continue;
            tokens[bucket] += row.optLong("inputTokens") + row.optLong("outputTokens");
            turns[bucket] += row.optLong("turns");
            busy[bucket] += row.optLong("busySeconds");
        }
        long[] used = Arrays.stream(tokens).filter(n -> n > 0).sorted().toArray();
        int streak = 0;
        for (int i = days - (tokens[days - 1] > 0 ? 1 : 2); i >= 0 && tokens[i] > 0; i--) streak++;
        LocalDate date = window.first();
        List<Day> result = new ArrayList<>(days);
        for (int i = 0; i < days; i++) {
            long n = tokens[i];
            int level = n == 0 ? 0 : 1;
            for (int quarter = 1; n > 0 && quarter <= 3; quarter++) {
                if (n >= used[Math.min(used.length - 1, used.length * quarter / 4)]) level++;
            }
            result.add(new Day(date.plusDays(i), level, n, turns[i], busy[i]));
        }
        return new Timeline(result, used.length, streak);
    }

    static View view(Activity activity, HermeshUi ui, Timeline data, Function<LocalDate, String> date, LongFunction<String> number,
                     LongFunction<String> duration) {
        LinearLayout panel = ui.card(SURFACE, FAINT, 14);
        String title = ui.t("Last 18 weeks", "最近 18 周");
        ui.add(panel, ui.title(title, 19), MATCH, WRAP);
        ui.space(panel, 7);
        ui.add(panel, ui.text(number.apply(data.active()) + ui.t(" active days", " 个活跃日") + "  ·  "
                + number.apply(data.streak()) + ui.t("-day streak", " 天连续活跃"), 13, MUTED, false), MATCH, WRAP);
        ui.space(panel, 9);
        ui.add(panel, new View(activity) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            { setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); }

            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                setMeasuredDimension(width, Math.round(width * 7f / WEEKS));
            }

            @Override protected void onDraw(Canvas canvas) {
                float w = getWidth() / (float) WEEKS, h = getHeight() / 7f;
                float gap = Math.min(ui.dp(2), w / 4);
                for (int i = 0; i < data.days().size(); i++) {
                    float left = (i / 7) * w, top = (i % 7) * h;
                    paint.setColor(ui.color(COLORS[data.days().get(i).level()]));
                    canvas.drawRoundRect(left, top, left + w - gap, top + h - gap, gap, gap, paint);
                }
            }
        }, MATCH, WRAP);
        ui.space(panel, 8);
        ui.add(panel, ui.action(ui.t("Show daily counts", "查看每日用量"), false, () -> {
            List<String> labels = new ArrayList<>();
            for (int i = data.days().size() - 1; i >= 0; i--) {
                Day day = data.days().get(i);
                labels.add(date.apply(day.date()) + "  ·  " + number.apply(day.tokens()) + ui.t(" tokens", " 个标记"));
            }
            new AlertDialog.Builder(activity).setTitle(title).setItems(labels.toArray(new String[0]), (dialog, index) -> {
                Day day = data.days().get(data.days().size() - 1 - index);
                new AlertDialog.Builder(activity).setTitle(date.apply(day.date()))
                        .setMessage(number.apply(day.tokens()) + ui.t(" tokens", " 个标记") + "\n"
                                + number.apply(day.turns()) + ui.t(" completed turns", " 个已结束轮次") + "\n"
                                + ui.t("Agent work time: ", "智能体工作时长：") + duration.apply(day.busySeconds()))
                        .setPositiveButton(android.R.string.ok, null).show();
            }).setPositiveButton(android.R.string.ok, null).show();
        }), MATCH, WRAP);
        return panel;
    }
}
