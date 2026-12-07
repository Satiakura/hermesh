package ai.hermesh.android;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** A coding session in Her's transcript; this view does not resolve or open a session itself. */
final class HerCodingSessionCard {
    private static final Pattern LINE_BREAKS_AND_CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+");

    private HerCodingSessionCard() {}

    static View create(HermeshUi ui, Activity activity, String title, String agent, String machine,
                       String state, Runnable open) {
        String heading = label(title, 160);
        if (heading.isEmpty()) heading = ui.t("Coding session", "编码会话");
        String agentName = label(agent, 64);
        String agentId = agentName.toLowerCase(Locale.ROOT);
        agentName = switch (agentId) {
            case "codex" -> "Codex";
            case "claude", "claude code" -> "Claude Code";
            case "gemini" -> "Gemini";
            case "antigravity" -> "Antigravity";
            case "copilot" -> "Copilot";
            case "cursor" -> "Cursor";
            case "opencode" -> "OpenCode";
            default -> agentName.isEmpty() ? ui.t("Coding agent", "编码智能体") : agentName;
        };
        String machineName = label(machine, 100);
        String subtitle = machineName.isEmpty() ? agentName : agentName + " · " + machineName;
        String progress = state == null ? "" : state.startsWith("SESSION_STATUS_")
                ? state.substring("SESSION_STATUS_".length()) : state;
        String status = state == null ? ui.t("Session unavailable", "会话不可用") : stateLabel(ui, progress);
        boolean actionable = state != null && open != null;
        int stateColor = switch (progress) {
            case "WAITING_INPUT" -> AMBER;
            case "CRASHED" -> RED;
            default -> MUTED;
        };

        LinearLayout card = ui.row();
        card.setGravity(Gravity.TOP);
        ui.pad(card, 12, 12, 12, 12);
        card.setBackground(actionable ? ui.ripple(SURFACE, 14, FAINT, 0x183d5bff)
                : ui.shape(SURFACE, 14, FAINT));

        View badge;
        int logo = agentLogo(agentId);
        if (logo != 0) {
            ImageView image = new ImageView(activity);
            image.setImageResource(logo);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackground(ui.shape(LIGHT, 8, 0));
            image.setClipToOutline(true);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            badge = image;
        } else if (agentId.isEmpty()) {
            badge = ui.icon("computer", null, MUTED, LIGHT, null);
        } else {
            String initial = agentName.substring(0, agentName.offsetByCodePoints(0, 1)).toUpperCase(Locale.ROOT);
            TextView tile = ui.text(initial, 15, INK, true);
            tile.setGravity(Gravity.CENTER);
            ui.limit(tile, 1);
            tile.setBackground(ui.shape(LIGHT, 8, 0));
            tile.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            badge = tile;
        }
        ui.add(card, badge, 30, 30);
        ui.space(card, 10);

        LinearLayout copy = ui.column();
        line(ui, copy, heading, 15, INK, true);
        line(ui, copy, subtitle, 13, MUTED, false);
        if (status != null) line(ui, copy, status, 13, stateColor, false);
        if (state != null && !actionable) {
            line(ui, copy, ui.t("Cannot open on this device", "暂时无法在此设备打开"), 13, MUTED, false);
        }
        ui.flex(card, copy);

        int markColor = switch (progress) {
            case "WAITING_INPUT" -> AMBER;
            case "CRASHED" -> RED;
            case "IDLE" -> GREEN;
            default -> 0;
        };
        if (markColor != 0 || actionable) {
            ui.space(card, 8);
            View mark = markColor == 0 ? ui.icon("next", null, MUTED, SURFACE, null)
                    : new StateMark(activity, ui.color(markColor), ui.fill(SURFACE), markColor == GREEN);
            ui.add(card, mark, 20, 20);
        }

        if (actionable) {
            card.setOnClickListener(v -> open.run());
            card.setFocusable(true);
            card.setContentDescription(heading + ", " + subtitle + (status == null ? "" : ", " + status));
            copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Button.class.getName());
                }
            });
        } else {
            card.setScreenReaderFocusable(true);
        }
        return card;
    }

    // Exact PNGs from apps/ios/Hermesh/Assets.xcassets/Logos. Agents without a PNG keep their initial.
    private static int agentLogo(String agent) {
        return switch (agent) {
            case "antigravity" -> R.drawable.agent_logo_antigravity;
            case "claude", "claude code" -> R.drawable.agent_logo_claude;
            case "codebuddy" -> R.drawable.agent_logo_codebuddy;
            case "codex", "chatgpt" -> R.drawable.agent_logo_codex;
            case "cursor" -> R.drawable.agent_logo_cursor;
            case "deepseek" -> R.drawable.agent_logo_deepseek;
            case "gemini" -> R.drawable.agent_logo_gemini;
            case "grok" -> R.drawable.agent_logo_grok;
            case "grokbot", "grok bot" -> R.drawable.agent_logo_grokbot;
            case "kimi" -> R.drawable.agent_logo_kimi;
            case "kiro" -> R.drawable.agent_logo_kiro;
            case "muse" -> R.drawable.agent_logo_muse;
            case "openclaw" -> R.drawable.agent_logo_openclaw;
            case "opencode" -> R.drawable.agent_logo_opencode;
            case "qoder", "qoder-cn" -> R.drawable.agent_logo_qoder;
            default -> 0;
        };
    }

    private static void line(HermeshUi ui, LinearLayout layout, String value, int size, int color, boolean strong) {
        if (layout.getChildCount() != 0) ui.space(layout, 3);
        TextView text = ui.text(value, size, color, strong);
        ui.limit(text, 1);
        ui.add(layout, text, MATCH, WRAP);
    }

    private static String stateLabel(HermeshUi ui, String state) {
        return switch (state) {
            case "QUEUED" -> ui.t("Queued", "已排队");
            case "PREPARING" -> ui.t("Preparing", "准备中");
            case "RUNNING" -> ui.t("Running", "运行中");
            case "IDLE" -> ui.t("Done", "已完成");
            case "WAITING_INPUT" -> ui.t("Waiting for an answer", "等待回答");
            case "CRASHED" -> ui.t("Failed", "失败");
            case "ARCHIVED" -> ui.t("Archived", "已归档");
            default -> null;
        };
    }

    private static String label(String raw, int limit) {
        if (raw == null) return "";
        String value = LINE_BREAKS_AND_CONTROLS.matcher(raw).replaceAll(" ").trim();
        return value.substring(0, value.offsetByCodePoints(0, Math.min(value.codePointCount(0, value.length()), limit)));
    }

    private static final class StateMark extends View {
        private final int color, checkColor;
        private final boolean checked;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path check = new Path();

        StateMark(Context context, int color, int checkColor, boolean checked) {
            super(context);
            this.color = color;
            this.checkColor = checkColor;
            this.checked = checked;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            check.moveTo(6.6f, 10);
            check.lineTo(9, 12.4f);
            check.lineTo(13.6f, 7.6f);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.scale(getWidth() / 20f, getHeight() / 20f);
            paint.setColor(color);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(10, 10, checked ? 7.5f : 4.5f, paint);
            if (checked) {
                paint.setColor(checkColor);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.6f);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                canvas.drawPath(check, paint);
            }
            canvas.restore();
        }
    }
}
