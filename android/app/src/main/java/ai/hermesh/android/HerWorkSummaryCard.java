package ai.hermesh.android;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** A compact Her receipt for work already recorded, with navigation to the live Overview. */
final class HerWorkSummaryCard {
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+");

    private HerWorkSummaryCard() {}

    static View create(HermeshUi ui, Activity activity, HerWorkSummary.Summary summary,
                       Function<String, String> senderName, Runnable openOverview) {
        Locale locale = activity.getResources().getConfiguration().getLocales().get(0);
        NumberFormat number = NumberFormat.getIntegerInstance(locale);
        String sessions = number.format(summary.sessions());
        String days = number.format(summary.days());
        boolean hourly = summary.days() == 1;
        String period = hourly ? ui.t("sessions today", "个会话 · 今天")
                : ui.t("sessions in " + days + " days", "个会话 · 近 " + days + " 天");
        String done = number.format(summary.done()), turns = number.format(summary.turns());
        String statistics = ui.t("Done " + done + " · " + turns + " turns", "已完成 " + done + " · " + turns + " 轮");
        String tokens = ui.t(" tokens", " 个标记");

        LinearLayout card = ui.column();
        ui.pad(card, 12, 12, 12, 12);
        card.setBackground(openOverview == null ? ui.shape(SURFACE, 14, FAINT)
                : ui.ripple(SURFACE, 14, FAINT, 0x183d5bff));
        LinearLayout header = ui.row();
        header.setGravity(Gravity.BOTTOM);
        boolean stack = activity.getResources().getConfiguration().fontScale >= 1.3f;
        LinearLayout heading = stack ? ui.column() : ui.row();
        ui.add(heading, ui.text(sessions, 34, INK, true), WRAP, WRAP);
        if (!stack) ui.space(heading, 6);
        if (!stack) heading.setGravity(Gravity.BOTTOM);
        TextView periodLabel = ui.text(period, 14, MUTED, false);
        if (!stack) ui.pad(periodLabel, 0, 0, 0, 4);
        ui.add(heading, periodLabel, stack ? MATCH : WRAP, WRAP);
        ui.flex(header, heading);
        if (openOverview != null) ui.add(header, ui.icon("next", null, MUTED, SURFACE, null), 20, 24);
        ui.add(card, header, MATCH, WRAP);
        ui.space(card, 7);
        ui.add(card, ui.text(statistics + " · " + compactTokens(summary.tokens(), locale, number) + tokens,
                13, MUTED, false), MATCH, WRAP);

        List<String> spoken = new ArrayList<>();
        spoken.add(hourly ? ui.t(sessions + " sessions today", "今天有 " + sessions + " 个会话")
                : ui.t(sessions + " sessions in " + days + " days", "近 " + days + " 天有 " + sessions + " 个会话"));
        spoken.add(statistics + " · " + number.format(summary.tokens()) + tokens);
        if (!summary.buckets().isEmpty()) {
            long peak = 0;
            int active = 0;
            for (long value : summary.buckets()) {
                if (value > 0) active++;
                peak = Math.max(peak, value);
            }
            ui.space(card, 10);
            ui.add(card, new ActivityBars(activity, ui, summary.buckets(), peak), MATCH, 32);
            String intervals = number.format(active) + "/" + number.format(summary.buckets().size());
            String maximum = number.format(peak);
            spoken.add(hourly ? ui.t("Activity in " + intervals + " hours, peak " + maximum + " sessions",
                            intervals + " 小时有活动，峰值为 " + maximum + " 个会话")
                    : ui.t("Activity in " + intervals + " days, peak " + maximum + " sessions",
                            intervals + " 天有活动，峰值为 " + maximum + " 个会话"));
        }
        addGroups(card, ui, activity, number, summary.agents(), true, senderName, stack, spoken);
        addGroups(card, ui, activity, number, summary.senders(), false, senderName, stack, spoken);
        if (openOverview != null) {
            card.setOnClickListener(v -> openOverview.run());
            card.setFocusable(true);
            spoken.add(ui.t("Open Overview", "打开概览"));
            card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Button.class.getName());
                }
            });
        } else {
            card.setScreenReaderFocusable(true);
        }
        card.setContentDescription(String.join(ui.t(". ", "。"), spoken));
        for (int i = 0; i < card.getChildCount(); i++) {
            card.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        return card;
    }

    private static void addGroups(LinearLayout card, HermeshUi ui, Activity activity, NumberFormat number,
                                  List<HerWorkSummary.Group> groups, boolean agents,
                                  Function<String, String> senderName, boolean stack, List<String> spoken) {
        if (groups.isEmpty()) return;
        ui.space(card, 9);
        LinearLayout group = stack ? ui.column() : ui.row();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < Math.min(3, groups.size()); i++) {
            HerWorkSummary.Group count = groups.get(i);
            Agent agent = agents ? agent(count.id()) : null;
            String name;
            if (agent != null) {
                name = clean(agent.name());
                if (name.isEmpty()) name = ui.t("Coding agent", "编码智能体");
            } else if ("owner".equals(count.id())) {
                name = ui.t("You", "你");
            } else {
                name = senderName == null ? "" : clean(senderName.apply(count.id()));
                if (name.isEmpty()) name = clean(count.name());
                if (name.isEmpty()) name = ui.t("Sender", "发起人");
            }
            String label = name + " " + number.format(count.sessions());
            names.add(label);
            LinearLayout item = ui.row();
            ui.add(item, picture(activity, ui, agent, name), 18, 18);
            ui.space(item, 5);
            TextView text = ui.text(label, 12, MUTED, false);
            ui.limit(text, 1);
            text.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            ui.flex(item, text);
            if (i != 0) ui.space(group, stack ? 5 : 8);
            if (stack) ui.add(group, item, MATCH, WRAP);
            else ui.flex(group, item);
        }
        spoken.add((agents ? ui.t("Coding agents: ", "编码智能体：") : ui.t("Senders: ", "发起人："))
                + String.join(ui.t(", ", "、"), names));
        ui.add(card, group, MATCH, WRAP);
    }

    private static View picture(Activity activity, HermeshUi ui, Agent agent, String name) {
        if (agent != null && agent.logo() != 0) {
            ImageView logo = new ImageView(activity);
            logo.setImageResource(agent.logo());
            logo.setScaleType(ImageView.ScaleType.CENTER_CROP);
            logo.setBackground(ui.shape(LIGHT, 5, 0));
            logo.setClipToOutline(true);
            return logo;
        }
        String initial = name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase(Locale.ROOT);
        TextView mark = ui.text(initial, 11, MUTED, true);
        mark.setGravity(Gravity.CENTER);
        ui.limit(mark, 1);
        mark.setBackground(ui.shape(LIGHT, agent == null ? 9 : 5, 0));
        return mark;
    }

    private record Agent(String name, int logo) {}

    private static Agent agent(String id) {
        return switch (id) {
            case "antigravity" -> new Agent("Antigravity", R.drawable.agent_logo_antigravity);
            case "claude" -> new Agent("Claude", R.drawable.agent_logo_claude);
            case "codebuddy" -> new Agent("CodeBuddy", R.drawable.agent_logo_codebuddy);
            case "codex" -> new Agent("Codex", R.drawable.agent_logo_codex);
            case "cursor" -> new Agent("Cursor", R.drawable.agent_logo_cursor);
            case "deepseek" -> new Agent("DeepSeek", R.drawable.agent_logo_deepseek);
            case "gemini" -> new Agent("Gemini", R.drawable.agent_logo_gemini);
            case "grok" -> new Agent("Grok", R.drawable.agent_logo_grok);
            case "grokbot" -> new Agent("Grok Bot", R.drawable.agent_logo_grokbot);
            case "kimi" -> new Agent("Kimi", R.drawable.agent_logo_kimi);
            case "kiro" -> new Agent("Kiro", R.drawable.agent_logo_kiro);
            case "muse" -> new Agent("Muse", R.drawable.agent_logo_muse);
            case "openclaw" -> new Agent("OpenClaw", R.drawable.agent_logo_openclaw);
            case "opencode" -> new Agent("OpenCode", R.drawable.agent_logo_opencode);
            case "qoder" -> new Agent("Qoder", R.drawable.agent_logo_qoder);
            case "qoder-cn" -> new Agent("Qoder CN", R.drawable.agent_logo_qoder);
            case "auggie" -> new Agent("Augment", 0);
            case "copilot" -> new Agent("Copilot", 0);
            case "goose" -> new Agent("Goose", 0);
            case "her" -> new Agent("Her", 0);
            case "qwen" -> new Agent("Qwen Code", 0);
            default -> new Agent(id, 0);
        };
    }

    private static String clean(String value) {
        if (value == null) return "";
        String text = CONTROLS.matcher(value).replaceAll(" ").trim();
        return text.substring(0, text.offsetByCodePoints(0, Math.min(64, text.codePointCount(0, text.length()))));
    }

    private static String compactTokens(long tokens, Locale locale, NumberFormat integer) {
        if (tokens < 1_000) return integer.format(tokens);
        boolean chinese = "zh".equals(locale.getLanguage());
        if (!chinese && tokens < 1_000_000) return (tokens / 1_000) + "K";
        long[] scales = chinese ? new long[] {1_000, 10_000, 100_000_000, 1_000_000_000_000L}
                : new long[] {1_000_000, 1_000_000_000, 1_000_000_000_000L};
        String[] units = chinese ? new String[] {"千", "万", "亿", "万亿"} : new String[] {"M", "B", "T"};
        int scale = 0;
        while (scale + 1 < scales.length && tokens >= scales[scale + 1] - scales[scale] / 20) scale++;
        NumberFormat decimal = NumberFormat.getNumberInstance(locale);
        decimal.setGroupingUsed(false);
        decimal.setMaximumFractionDigits(1);
        return decimal.format((double)tokens / scales[scale]) + units[scale];
    }

    private static final class ActivityBars extends View {
        private final List<Long> buckets;
        private final long top;
        private final int ink, gap, minimum;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ActivityBars(Context activity, HermeshUi ui, List<Long> buckets, long peak) {
            super(activity);
            this.buckets = buckets;
            top = Math.max(1, peak);
            ink = ui.color(INK);
            gap = ui.dp(2);
            minimum = ui.dp(3);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float step = (float)getWidth() / buckets.size(), inset = Math.min(gap, step / 2f) / 2f;
            for (int i = 0; i < buckets.size(); i++) {
                long value = buckets.get(i);
                float left = i * step + inset, right = (i + 1) * step - inset;
                float h = Math.max(minimum, (float)((double)value / top * getHeight()));
                paint.setColor(ink);
                paint.setAlpha(value > 0 ? 82 : 20);
                canvas.drawRoundRect(left, getHeight() - h, right, getHeight(), gap, gap, paint);
            }
        }
    }
}
