package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Runs the real plan review and feedback editor without a live session or any approvals. */
final class PlanRevisionTests {
    private static final String PLAN = "Fixture plan";

    static void check(Instrumentation test, Activity activity) throws Exception {
        JSONObject request = new JSONObject("""
                {"requestId":"req_fixture","sessionId":"s_fixture","kind":"RUNTIME_REQUEST_KIND_PLAN_REVIEW",
                 "status":"RUNTIME_REQUEST_STATUS_PENDING",
                 "planReview":{"title":"Fixture plan","markdown":"# Verify the proposed migration"}}
                """);
        HermeshUi ui = new HermeshUi(activity);
        String open = ui.t("Review plan", "查看计划");
        String revise = ui.t("Request changes", "请求修改");
        String close = ui.t("Close", "关闭");
        String send = ui.t("Send feedback", "发送反馈");
        String hint = ui.t("Tell the agent what to change", "告诉智能体要修改什么");
        List<String> sent = new ArrayList<>();
        AtomicBoolean sameTarget = new AtomicBoolean(true);
        RequestsUi requests = new RequestsUi(activity, ui, null, selected -> {
            require(selected == request, "editor binds the exact pending request");
            return feedback -> {
                if (!sameTarget.get()) return false;
                sent.add(feedback);
                return true;
            };
        });
        AlertDialog[] host = {null};
        try {
            onMain(test, () -> host[0] = new AlertDialog.Builder(activity)
                    .setTitle("Plan revision fixture").setView(requests.card(request, true)).show());
            View first = openEditor(test, host[0], ui, open, revise, hint);
            onMain(test, () -> {
                EditText input = editor(first, hint);
                View button = button(first, android.R.id.button1, send);
                require(!button.isEnabled(), "blank feedback cannot be sent");
                input.setText(" \n\t ");
                require(!button.isEnabled(), "whitespace-only feedback cannot be sent");
                input.setText(String.join("", Collections.nCopies(1_366, "中")));
                require(!button.isEnabled(), "the 4 KB bound counts UTF-8 bytes");
                input.setText("invalid\u0000control");
                require(!button.isEnabled(), "control characters cannot be sent");
                input.setText("Review the rollout.");
                require(button.isEnabled() && button(first, android.R.id.button2, close).performClick() && sent.isEmpty(),
                        "closing the editor sends nothing");
            });
            View second = openEditor(test, host[0], ui, open, revise, hint);
            onMain(test, () -> {
                editor(second, hint).setText(" \n 核对迁移回滚步骤。\nThen update the rollout plan.  ");
                View sendButton = button(second, android.R.id.button1, send);
                require(sendButton.isEnabled() && sendButton.performClick(), "send feedback explicitly");
                sendButton.performClick();
                require(sent.equals(List.of("核对迁移回滚步骤。\nThen update the rollout plan.")),
                        "send the user's plain trimmed feedback only once");
            });
            View third = openEditor(test, host[0], ui, open, revise, hint);
            onMain(test, () -> {
                editor(third, hint).setText("Stale feedback");
                View sendButton = button(third, android.R.id.button1, send);
                requests.sync(new JSONArray(), true);
                sendButton.performClick();
                require(sent.size() == 1, "a resolved or removed plan cannot receive an old editor's feedback");
            });
            View fourth = openEditor(test, host[0], ui, open, revise, hint);
            onMain(test, () -> {
                editor(fourth, hint).setText("From an older workspace");
                sameTarget.set(false);
                View sendButton = button(fourth, android.R.id.button1, send);
                require(sendButton.performClick() && sent.size() == 1 && !sendButton.isEnabled(),
                        "the bound target is rechecked at send, even before the next snapshot arrives");
            });
        } finally {
            onMain(test, () -> {
                requests.dismiss();
                if (host[0] != null) host[0].dismiss();
            });
        }
    }

    private static View openEditor(Instrumentation test, AlertDialog host, HermeshUi ui, String open, String revise, String hint) {
        View row = await(test, "the plan action inside the fixture host", () -> {
            View root = host.getWindow().getDecorView();
            return !host.isShowing() || !root.isAttachedToWindow() || find(root, text(PLAN)) == null
                    ? null : find(root, view -> view.isEnabled() && view.isClickable() && text(open).test(view));
        });
        AtomicReference<List<View>> oldWindows = new AtomicReference<>();
        onMain(test, () -> {
            oldWindows.set(List.copyOf(WindowInspector.getGlobalWindowViews()));
            require(row.performClick(), "open the plan from its request card");
        });
        String reviewTitle = ui.t("Review plan", "审阅计划");
        View review = await(test, reviewTitle, () -> window(oldWindows.get(), reviewTitle, text(PLAN)));
        onMain(test, () -> require(button(review, android.R.id.button3, revise).performClick(), "request changes"));
        String editorTitle = ui.t("Request plan changes", "请求修改计划");
        return await(test, editorTitle, () -> window(oldWindows.get(), editorTitle, inputHint(hint)));
    }

    private static EditText editor(View window, String hint) {
        View result = find(window, inputHint(hint));
        require(result != null, "plain feedback editor is visible");
        return (EditText) result;
    }

    private static Predicate<View> inputHint(String hint) {
        return view -> view instanceof EditText input && input.getHint() != null && hint.contentEquals(input.getHint());
    }

    private static View button(View window, int id, String label) {
        View view = window.findViewById(id);
        require(view != null && view.isShown() && text(label).test(view), "button is visible: " + label);
        return view;
    }

    private static Predicate<View> text(String label) {
        return view -> view instanceof TextView text && label.contentEquals(text.getText());
    }

    private static View window(List<View> previous, String title, Predicate<View> marker) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (!previous.contains(root) && root.isAttachedToWindow()
                    && find(root, text(title)) != null && find(root, marker) != null) return root;
        }
        return null;
    }

    private static View await(Instrumentation test, String description, Supplier<View> locate) {
        long end = SystemClock.uptimeMillis() + 4_000;
        AtomicReference<View> found = new AtomicReference<>();
        do {
            onMain(test, () -> found.set(locate.get()));
            if (found.get() != null) return found.get();
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Could not see " + description + " after the dialog transition");
    }

    private static View find(View view, Predicate<View> predicate) {
        if (!view.isShown()) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), predicate);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
