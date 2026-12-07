package ai.hermesh.android;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerWorkingLineInstrumentation {
    private HerWorkingLineInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HerReplyDraft.Target original = new HerReplyDraft.Target("owner-a", "device-a", "machine-a", "", "bot-a", "", "root");
        HerReplyDraft.Target other = new HerReplyDraft.Target("owner-b", "device-b", "machine-b", "", "bot-b", "", "root");
        JSONObject snapshot = fields("session", fields("session_id", "root"), "agents", new JSONArray(List.of(
                fields("agent_id", "beta-id", "name", "Writer", "description", "Beta", "status", "running", "since_ms", 12),
                fields("agent_id", "root", "name", "Main", "status", "running", "since_ms", 32),
                fields("agent_id", "done-id", "name", "Finished", "status", "completed"),
                fields("agent_id", "needs-input", "name", "Waiting", "status", "running", "since_ms", 31, "waiting", true),
                fields("agent_id", "alpha-id", "name", "Alpha", "status", "running", "since_ms", 18),
                fields("agent_id", "ambiguous", "name", "Duplicate", "status", "running", "since_ms", 29),
                fields("agent_id", "ambiguous", "name", "An older duplicate", "status", "completed"))));
        List<HerWorkingLine.Agent> active = HerWorkingLine.agents(snapshot);
        require(active.equals(List.of(new HerWorkingLine.Agent("alpha-id", "Alpha", ""),
                new HerWorkingLine.Agent("beta-id", "Beta", "Writer"))),
                "Keep only unambiguously running, non-waiting children in newest-first order.");

        HermeshUi ui = new HermeshUi(activity);
        HerWorkingLine[] working = {null};
        Dialog[] host = {null};
        LinearLayout[] container = {null};
        boolean[] valid = {true};
        List<String> visits = new ArrayList<>();
        String title = ui.t("2 sub-agents at work", "2 个子智能体正在工作");
        String description = title + ui.t(": Alpha, Beta", "：Alpha、Beta");
        String all = ui.t("See All in Progress", "查看全部进度");
        try {
            onMain(test, () -> {
                working[0] = new HerWorkingLine(activity, ui);
                LinearLayout body = ui.column();
                ui.pad(body, 12, 12, 12, 12);
                ui.add(body, ui.title("Her working line fixture", 18), MATCH, WRAP);
                body.setMinimumHeight(ui.dp(200));
                container[0] = ui.column();
                ui.add(container[0], working[0].view(), WRAP, WRAP);
                ui.add(body, container[0], MATCH, WRAP);
                working[0].update(original, true, List.of(), () -> valid[0], visits::add, () -> visits.add("progress"));
                Dialog dialog = new Dialog(activity);
                host[0] = dialog;
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.setContentView(body);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            });
            awaitHost(test, host[0]);
            onMain(test, () -> {
                HerWorkingLine widget = working[0];
                View line = widget.view();
                require(line.isAttachedToWindow() && line.isShown() && !line.isClickable()
                                && hasDesc(line, ui.t("Typing…", "正在输入…")),
                        "Her typing alone must be an accessible status, without navigation.");
                widget.update(original, false, active.subList(0, 1), () -> valid[0], visits::add, () -> visits.add("progress"));
                require(line.isShown() && hasDesc(line, ui.t("Sub-agent · Alpha, at work", "子智能体 · Alpha 正在工作"))
                                && line.performClick() && visits.equals(List.of("alpha-id")),
                        "One working agent must open its exact record.");
                widget.update(original, false, active, () -> valid[0], visits::add, () -> visits.add("progress"));
                require(hasDesc(line, description) && find(line, text("Alpha")) != null,
                        "Several working agents must expose the count and their stable accessible names.");
                container[0].setVisibility(View.INVISIBLE);
                require(line.isAttachedToWindow() && !line.isShown(), "Hide the mounted line without detaching it.");
            });
            // Let any pre-hide tick go past its due time, then reveal the same offer without calling update.
            SystemClock.sleep(HerWorkingLine.NAME_INTERVAL_MS + 200);
            onMain(test, () -> container[0].setVisibility(View.VISIBLE));
            awaitShownAfterHide(test, host[0], working[0].view());
            awaitRotatingLabel(test, working[0], description);
            onMain(test, () -> {
                require(working[0].view().performClick(),
                        "Several working agents must expose the count, names, and chooser.");
            });
            View beta = await(test, title, all, "Beta\nWriter");
            onMain(test, () -> require(beta.performClick() && visits.equals(List.of("alpha-id", "beta-id")),
                    "Choose a visible row by name, then open by exact agent ID."));

            onMain(test, () -> require(working[0].view().performClick(), "Could not reopen the working list."));
            View progress = await(test, title, all, all);
            onMain(test, () -> require(progress.performClick() && visits.equals(List.of("alpha-id", "beta-id", "progress")),
                    "See All must open the conversation's progress list."));

            onMain(test, () -> require(working[0].view().performClick(), "Could not open a fresh list."));
            View stale = await(test, title, all, "Alpha");
            onMain(test, () -> {
                valid[0] = false;
                stale.performClick();
                require(visits.size() == 3, "A late click must recheck the caller's current scope.");
                valid[0] = true;
                require(working[0].view().performClick(), "Could not reopen the still-current list.");
            });
            View switched = await(test, title, all, "Alpha");
            onMain(test, () -> {
                working[0].update(other, false, active, () -> true, visits::add, () -> visits.add("unexpected"));
                switched.performClick();
                require(visits.size() == 3,
                        "A workspace change must dismiss and invalidate the previous list even with identical agent names.");
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(findWindow(title, all) == null, "The previous workspace's chooser is still mounted.");
                require(hasDesc(working[0].view(), description), "The new workspace retains its current working status.");
            });
            onMain(test, () -> {
                working[0].clear();
                require(working[0].view().getVisibility() == View.GONE, "Disconnect or approval must hide the working line.");
            });
        } finally {
            onMain(test, () -> {
                if (working[0] != null) working[0].clear();
                if (host[0] != null) host[0].dismiss();
            });
        }
    }

    private static boolean hasDesc(View view, String label) {
        return view.getContentDescription() != null && label.contentEquals(view.getContentDescription());
    }

    private static void awaitHost(Instrumentation test, Dialog host) {
        long deadline = SystemClock.uptimeMillis() + 4500;
        boolean[] ready = {false};
        View[] decor = {null};
        do {
            onMain(test, () -> {
                decor[0] = host.getWindow() == null ? null : host.getWindow().getDecorView();
                ready[0] = decor[0] != null && decor[0].hasWindowFocus()
                        && find(decor[0], text("Her working line fixture")) != null;
            });
            if (ready[0]) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The initial working-line host did not mount: " + diagnostics(test, decor[0]));
    }

    private static void awaitShownAfterHide(Instrumentation test, Dialog host, View line) {
        long deadline = SystemClock.uptimeMillis() + 4500;
        boolean[] ready = {false};
        do {
            onMain(test, () -> ready[0] = host.getWindow() != null && host.getWindow().getDecorView().hasWindowFocus()
                    && line.isAttachedToWindow() && line.getWindowVisibility() == View.VISIBLE
                    && line.isShown() && line.isLaidOut());
            if (ready[0]) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The working line did not become visible after revealing its parent: " + diagnostics(test, line));
    }

    private static void awaitRotatingLabel(Instrumentation test, HerWorkingLine widget, String description) {
        long deadline = SystemClock.uptimeMillis() + 4500;
        boolean[] found = {false};
        View line = widget.view();
        do {
            onMain(test, () -> {
                require(hasDesc(line, description), "The rotating name must keep a stable accessibility description.");
                found[0] = find(line, text(ValueAnimator.areAnimatorsEnabled() ? "Beta" : "Alpha")) != null;
            });
            if (found[0]) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The mounted working line did not resume its labels after becoming visible: "
                + diagnostics(test, line));
    }

    private static String diagnostics(Instrumentation test, View line) {
        if (line == null) return "no decor";
        String[] state = {""};
        onMain(test, () -> {
            View label = find(line, v -> v instanceof TextView text && !"2".contentEquals(text.getText()));
            state[0] = "attached=" + line.isAttachedToWindow() + ", shown=" + line.isShown()
                    + ", windowVisibility=" + line.getWindowVisibility() + ", focused=" + line.hasWindowFocus()
                    + ", laidOut=" + line.isLaidOut() + ", animations=" + ValueAnimator.areAnimatorsEnabled()
                    + ", label=" + (label instanceof TextView text ? text.getText() : "<hidden>");
        });
        return state[0];
    }

    private static View await(Instrumentation test, String title, String all, String label) {
        long deadline = SystemClock.uptimeMillis() + 4500;
        View[] result = {null};
        do {
            onMain(test, () -> {
                View scope = findWindow(title, all);
                result[0] = scope == null ? null : find(scope, view -> text(label).test(view)
                        && view.isEnabled() && view.isClickable() && view.isLaidOut());
            });
            if (result[0] != null) return result[0];
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not mount Her working-agent control: " + label);
    }

    private static View findWindow(String title, String all) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int index = windows.size() - 1; index >= 0; index--) {
            View window = windows.get(index);
            if (window.isAttachedToWindow() && find(window, text(title)) != null && find(window, text(all)) != null) return window;
        }
        return null;
    }

    private static Predicate<View> text(String label) {
        return view -> view instanceof TextView text && label.contentEquals(text.getText());
    }

    private static View find(View view, Predicate<View> match) {
        if (!view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
