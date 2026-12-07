package ai.hermesh.android;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** The ongoing-work bubble at the end of a Her conversation. It only navigates to existing records. */
final class HerWorkingLine {
    static final long NAME_INTERVAL_MS = 2_500;
    record Agent(String id, String name, String role) {}
    private record Candidate(Agent agent, long since) {}
    private record Offer(HerReplyDraft.Target target, List<Agent> agents) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final LinearLayout line;
    private final TextView name, count;
    private final View chevron;
    private Offer offer;
    private BooleanSupplier current;
    private Consumer<String> openAgent;
    private Runnable openProgress;
    private AlertDialog chooser;
    private int nameIndex;
    private boolean cycleScheduled;
    private final Runnable cycle = this::nextName;

    HerWorkingLine(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
        line = new LinearLayout(activity) {
            @Override public void onVisibilityAggregated(boolean visible) {
                super.onVisibilityAggregated(visible);
                if (visible) scheduleCycle();
                else stopCycle();
            }
        };
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setVisibility(View.GONE);
        line.setMinimumHeight(ui.dp(48));
        ui.pad(line, 14, 4, 12, 4);
        dots(line);
        name = ui.text("", 14, INK, false);
        ui.pad(name, 8, 0, 0, 0);
        ui.limit(name, 1);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        line.addView(name, new LinearLayout.LayoutParams(WRAP, WRAP, 1));
        count = ui.text("", 13, MUTED, false);
        ui.pad(count, 8, 0, 0, 0);
        count.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(line, count, WRAP, WRAP);
        chevron = ui.icon("next", null, MUTED, SURFACE, null);
        ui.add(line, chevron, 22, 24);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        line.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(host.isClickable() ? Button.class.getName() : TextView.class.getName());
            }
        });
        line.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { scheduleCycle(); }
            @Override public void onViewDetachedFromWindow(View view) {
                stopCycle();
                dismissChooser();
            }
        });
    }

    View view() { return line; }

    void update(HerReplyDraft.Target target, boolean typing, List<Agent> agents, BooleanSupplier current,
                Consumer<String> openAgent, Runnable openProgress) {
        if (target == null || !target.valid() || (!typing && agents.isEmpty()) || !current.getAsBoolean()) {
            clear();
            return;
        }
        Offer next = new Offer(target, List.copyOf(agents));
        this.current = current;
        this.openAgent = openAgent;
        this.openProgress = openProgress;
        if (next.equals(offer)) {
            scheduleCycle();
            return;
        }
        stopCycle();
        dismissChooser();
        offer = next;
        nameIndex = 0;
        int size = agents.size();
        line.setVisibility(View.VISIBLE);
        line.setBackground(size == 0 ? ui.shape(SURFACE, 24, FAINT)
                : ui.ripple(SURFACE, 24, FAINT, 0x153d5bff));
        name.setVisibility(size == 0 ? View.GONE : View.VISIBLE);
        name.setText(size == 0 ? "" : agents.get(0).name());
        count.setVisibility(size > 1 ? View.VISIBLE : View.GONE);
        count.setText(Integer.toString(size));
        chevron.setVisibility(size == 0 ? View.GONE : View.VISIBLE);
        chevron.setRotation(size > 1 ? -90 : 0);
        if (size == 0) line.setContentDescription(ui.t("Typing…", "正在输入…"));
        else if (size == 1) line.setContentDescription(ui.t("Sub-agent · " + agents.get(0).name() + ", at work",
                "子智能体 · " + agents.get(0).name() + " 正在工作"));
        else {
            List<String> names = agents.stream().map(Agent::name).collect(java.util.stream.Collectors.toList());
            line.setContentDescription(heading(size) + ui.t(": ", "：") + String.join(ui.t(", ", "、"), names));
        }
        line.setOnClickListener(size == 0 ? null : ignored -> {
            if (!live(next)) return;
            if (size == 1) this.openAgent.accept(next.agents().get(0).id());
            else showChooser(next);
        });
        line.setClickable(size > 0);
        line.setFocusable(size > 0);
        scheduleCycle();
    }

    void clear() {
        offer = null;
        current = null;
        openAgent = null;
        openProgress = null;
        stopCycle();
        dismissChooser();
        line.setVisibility(View.GONE);
        line.setOnClickListener(null);
        line.setClickable(false);
        line.setFocusable(false);
    }

    private boolean live(Offer expected) {
        return expected.equals(offer) && line.isAttachedToWindow() && line.isShown() && current.getAsBoolean();
    }

    private String heading(int size) {
        return ui.t(size + " sub-agents at work", size + " 个子智能体正在工作");
    }

    private boolean canCycle() {
        return offer != null && offer.agents().size() > 1 && chooser == null
                && line.getWindowVisibility() == View.VISIBLE && live(offer) && ValueAnimator.areAnimatorsEnabled();
    }

    private void scheduleCycle() {
        if (!cycleScheduled && canCycle()) cycleScheduled = line.postDelayed(cycle, NAME_INTERVAL_MS);
    }

    private void nextName() {
        cycleScheduled = false;
        if (!canCycle()) return;
        List<Agent> agents = offer.agents();
        nameIndex = (nameIndex + 1) % agents.size();
        name.setText(agents.get(nameIndex).name());
        scheduleCycle();
    }

    private void stopCycle() {
        line.removeCallbacks(cycle);
        cycleScheduled = false;
    }

    private void dots(LinearLayout parent) {
        for (int i = 0; i < 3; i++) {
            if (i != 0) ui.space(parent, 3);
            View dot = new View(activity);
            dot.setBackground(ui.shape(MUTED, 5, 0));
            dot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            ui.add(parent, dot, 5, 5);
        }
    }

    private void showChooser(Offer expected) {
        if ((chooser != null && chooser.isShowing()) || activity.isFinishing() || activity.isDestroyed()) return;
        stopCycle();
        LinearLayout rows = ui.column();
        ui.pad(rows, 16, 8, 16, 8);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(heading(expected.agents().size()))
                .setView(ui.scroll(rows)).setNegativeButton(ui.t("Cancel", "取消"), null).create();
        for (Agent agent : expected.agents()) {
            String label = agent.role().isEmpty() ? agent.name() : agent.name() + "\n" + agent.role();
            ui.add(rows, ui.action(label, INK, SURFACE, FAINT, () -> choose(dialog, expected, agent.id())), MATCH, WRAP);
            ui.space(rows, 6);
        }
        ui.add(rows, ui.action(ui.t("See All in Progress", "查看全部进度"), false,
                () -> choose(dialog, expected, null)), MATCH, WRAP);
        dialog.setOnDismissListener(ignored -> {
            if (chooser == dialog) {
                chooser = null;
                scheduleCycle();
            }
        });
        chooser = dialog;
        dialog.show();
    }

    private void choose(AlertDialog dialog, Offer expected, String agent) {
        if (chooser != dialog || !dialog.isShowing()) return;
        dismissChooser();
        if (!live(expected)) return;
        if (agent == null) openProgress.run();
        else openAgent.accept(agent);
        scheduleCycle();
    }

    private void dismissChooser() {
        AlertDialog before = chooser;
        chooser = null;
        if (before != null) before.dismiss();
    }

    static List<Agent> agents(JSONObject snapshot) {
        JSONObject session = snapshot == null ? null : snapshot.optJSONObject("session");
        Object ownerId = session == null ? null : session.opt("session_id");
        JSONArray rows = snapshot == null ? null : snapshot.optJSONArray("agents");
        if (!(ownerId instanceof String root) || root.isEmpty() || rows == null || rows.length() > 64) return List.of();
        List<Candidate> running = new ArrayList<>();
        Set<String> seen = new HashSet<>(), duplicates = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !(row.opt("agent_id") instanceof String id) || !HerAgentRecords.validAgent(id)
                    || id.equals(root)) continue;
            if (!seen.add(id)) duplicates.add(id);
            if (!"running".equals(row.opt("status")) || Boolean.TRUE.equals(row.opt("waiting"))) continue;
            String name = label(row.opt("description")), handle = label(row.opt("name"));
            if (name.isEmpty()) name = handle;
            if (name.isEmpty()) name = id;
            Agent agent = new Agent(id, name, handle.equals(name) ? "" : handle);
            running.add(new Candidate(agent, row.optLong("since_ms", 0)));
        }
        running.removeIf(candidate -> duplicates.contains(candidate.agent().id()));
        running.sort(Comparator.comparingLong(Candidate::since).reversed());
        List<Agent> result = new ArrayList<>(running.size());
        for (Candidate candidate : running) result.add(candidate.agent());
        return List.copyOf(result);
    }

    private static String label(Object value) {
        if (!(value instanceof String raw)) return "";
        StringBuilder result = new StringBuilder();
        raw.codePoints().limit(120).forEach(point -> {
            if (Character.isISOControl(point)) result.append(' ');
            else if (Character.getType(point) != Character.FORMAT) result.appendCodePoint(point);
        });
        return result.toString().trim();
    }
}
