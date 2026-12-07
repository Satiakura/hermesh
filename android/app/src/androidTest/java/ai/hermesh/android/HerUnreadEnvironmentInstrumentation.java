package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.CheckedTextView;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Open a real Her page and native environment chooser, without a live Her connection. */
final class HerUnreadEnvironmentInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER_OWNER = "o_eeeeeeeeeeeeeeeeeeeeeeee";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String CURRENT = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OFFLINE = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String ONLINE = "m_cccccccccccccccccccccccc";
    private static final String DISABLED = "m_dddddddddddddddddddddddd";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay";

    private HerUnreadEnvironmentInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> auth = new AtomicReference<>();
        AtomicReference<Dialog> window = new AtomicReference<>();
        List<Selection> opened = new ArrayList<>();
        JSONObject first = world(OWNER, true), removed = world(OWNER, false), switched = world(OTHER_OWNER, true);
        String currentName = "Alpha Fixture", offlineName = "Beta Fixture", onlineName = "Charlie Fixture";
        String lead = ui.t("9 unread on " + offlineName, offlineName + " 上有 9 条未读");
        String next = ui.t("4 unread on " + onlineName, onlineName + " 上有 4 条未读");
        String alphaRow = currentName + ui.t(" · Online · 12 unread", " · 在线 · 12 条未读");
        String betaRow = offlineName + ui.t(" · Offline · 9 unread", " · 离线 · 9 条未读");
        String charlieRow = onlineName + ui.t(" · Online · 4 unread", " · 在线 · 4 条未读");
        try {
            onMain(test, () -> {
                HerChatGptAuth chatAuth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, args, timeout) -> { throw new AssertionError("Unexpected authorization"); },
                        url -> { throw new AssertionError("Unexpected browser"); }, notice -> {});
                auth.set(chatAuth);
                HerPage her = new HerPage(activity, () -> { throw new AssertionError("Unexpected settings"); },
                        null, chatAuth, intent -> { throw new AssertionError("Unexpected picker"); },
                        intent -> { throw new AssertionError("Unexpected attachment"); },
                        (owner, device, session, machine) -> { throw new AssertionError("Unexpected coding session"); },
                        (machine, session) -> opened.add(new Selection(machine, session)));
                page.set(her);
                Dialog container = new Dialog(activity);
                window.set(container);
                container.requestWindowFeature(Window.FEATURE_NO_TITLE);
                container.setContentView(her.view());
                container.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                container.show();
                container.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                her.showSession(first, CURRENT, "");
            });
            HerPage her = page.get();
            onMain(test, () -> {
                View shortcut = text(her.view(), lead);
                require(shortcut != null && text(her.view(), next) == null,
                        "only the highest unread count from another enabled environment should be offered, even offline");
                composer(her).setText("Keep on Alpha");
                click(shortcut, "Go directly to Beta's main conversation");
                require(opened.equals(List.of(new Selection(CURRENT, ""), new Selection(OFFLINE, "")))
                                && composer(her).length() == 0,
                        "choose exact Beta only, with a different unsent draft");
                click(text(her.view(), offlineName), "Open the environment chooser on Beta");
            });
            onMain(test, () -> {
                CheckedTextView alpha = choice(alphaRow), beta = choice(betaRow), charlie = choice(charlieRow);
                require(!alpha.isChecked() && beta.isChecked() && !charlie.isChecked(),
                        "show counts and availability and check only the selected environment");
                require(findWindow(v -> v instanceof CheckedTextView row && row.getText().toString().contains("Disabled Fixture")) == null,
                        "exclude disabled Her environments regardless of count");
                ListView list = listOf(alpha);
                int position = list.getPositionForView(alpha);
                require(position >= 0 && list.performItemClick(alpha, position, list.getItemIdAtPosition(position)),
                        "choose Alpha in the real list");
                require(new Selection(CURRENT, "").equals(opened.get(opened.size() - 1))
                                && "Keep on Alpha".contentEquals(composer(her).getText()),
                        "returning to Alpha restores its exact draft");
            });
            onMain(test, () -> {
                View stale = text(her.view(), lead);
                require(stale != null, "Beta first when it has the highest count");
                her.updateWorld(removed);
                int before = opened.size();
                stale.performClick();
                require(opened.size() == before && text(her.view(), next) != null,
                        "a removed target's old shortcut cannot open a machine; update the highest unread target");
                her.showSession(first, CURRENT, NAMED);
                require(text(her.view(), lead) == null && text(her.view(), next) == null,
                        "named Her conversations do not show main conversation's unread shortcut");
                her.onHerState(fields("machineId", CURRENT, "sessionId", NAMED, "taskRecord",
                        fields("sessionId", NAMED, "status", "SESSION_STATUS_ARCHIVED")));
                require(text(her.view(), lead) == null && text(her.view(), next) == null
                                && find(her.view(), v -> v instanceof EditText) == null,
                        "archived Her conversations remain read-only without the unread shortcut");
                her.showSession(first, CURRENT, "");
                click(text(her.view(), currentName), "Open chooser before changing workspaces");
            });
            onMain(test, () -> {
                CheckedTextView beta = choice(betaRow);
                ListView list = listOf(beta);
                int position = list.getPositionForView(beta);
                View stale = text(her.view(), lead);
                require(position >= 0 && stale != null, "the old workspace must actually have both entry points");
                her.updateWorld(switched);
                int before = opened.size();
                stale.performClick();
                list.performItemClick(beta, position, position);
                require(opened.size() == before && CURRENT.equals(her.selectedMachineId()) && composer(her).length() == 0,
                        "old controls must not access the same machine ID or draft in a different workspace");
            });
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (auth.get() != null) auth.get().close();
                if (window.get() != null) window.get().dismiss();
            });
        }
    }

    private record Selection(String machine, String session) {}

    private static JSONObject world(String owner, boolean beta) {
        JSONArray machines = new JSONArray().put(machine(CURRENT, "Alpha Fixture", true, true, 12));
        if (beta) machines.put(machine(OFFLINE, "Beta Fixture", false, true, 9));
        machines.put(machine(ONLINE, "Charlie Fixture", true, true, 4))
                .put(machine(DISABLED, "Disabled Fixture", true, false, 99));
        return fields("status", fields("ownerId", owner, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true),
                "machines", machines, "sessions", new JSONArray());
    }

    private static JSONObject machine(String id, String name, boolean online, boolean enabled, int unread) {
        return fields("machineId", id, "machineName", name, "online", online,
                "her", fields("enabled", enabled, "unread", unread, "running", online, "modelReady", online));
    }

    private static EditText composer(HerPage page) {
        View view = find(page.view(), v -> v instanceof EditText);
        require(view instanceof EditText, "Her composer not found");
        return (EditText) view;
    }

    private static CheckedTextView choice(String label) {
        View view = findWindow(v -> v instanceof CheckedTextView row && label.contentEquals(row.getText()));
        require(view != null, "Missing environment row: " + label);
        return (CheckedTextView) view;
    }

    private static ListView listOf(CheckedTextView choice) {
        View node = choice;
        while (!(node instanceof ListView) && node.getParent() instanceof View parent) node = parent;
        require(node instanceof ListView, "Missing native environment list");
        return (ListView) node;
    }

    private static View text(View root, String label) {
        return find(root, v -> v instanceof TextView row && label.contentEquals(row.getText()));
    }

    private static View findWindow(Predicate<View> predicate) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View found = find(windows.get(i), predicate);
            if (found != null) return found;
        }
        return null;
    }

    private static View find(View view, Predicate<View> predicate) {
        if (!view.isShown()) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) for (int child = 0; child < group.getChildCount(); child++) {
            View found = find(group.getChildAt(child), predicate);
            if (found != null) return found;
        }
        return null;
    }

    private static void click(View view, String action) {
        require(view != null && view.isEnabled() && view.performClick(), action);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
