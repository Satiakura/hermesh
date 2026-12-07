package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

final class HerConversationActionsTests {
    static void run(Instrumentation instrumentation, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        HerConversationActions.Scope scope = new HerConversationActions.Scope("owner", "device", "machine", "side");
        AtomicReference<HerConversationActions.Scope> current = new AtomicReference<>(scope);
        JSONObject active = new JSONObject("""
                {"agent":"her","machineId":"machine","sessionId":"side","status":"SESSION_STATUS_IDLE","title":"Weekly summary"}
                """);
        JSONObject archived = new JSONObject("""
                {"agent":"her","machineId":"machine","sessionId":"side","status":"SESSION_STATUS_ARCHIVED","title":"Weekly summary"}
                """);
        JSONObject mismatch = new JSONObject("""
                {"agent":"her","machineId":"other","sessionId":"outside","status":"SESSION_STATUS_ARCHIVED","title":"Other machine"}
                """);
        List<JSONObject> requests = new ArrayList<>();
        AtomicReference<JSONObject> opened = new AtomicReference<>();
        HerConversationActions actions = new HerConversationActions(activity, ui, current::get, (target, action, title, before, result) -> {
            requests.add(HerConversationActions.request(target, action, title, before));
            JSONObject response = switch (action) {
                case ARCHIVED -> new JSONObject(Map.of("sessions", new JSONArray(List.of(archived, mismatch))));
                case ARCHIVE -> new JSONObject(Map.of("session", archived));
                case RESTORE, RENAME -> new JSONObject(Map.of("session", active));
                default -> throw new AssertionError("unexpected request");
            };
            result.complete(response, null);
        });

        try {
            main(instrumentation, () -> {
                current.set(scope.environment());
                actions.manage(active, true);
                require(actions.window() == null, "The main Her conversation may not be changed.");
                current.set(scope);
                actions.manage(active, true);
                choose(actions.window(), 1);
            });
            main(instrumentation, () -> {
                require(requests.isEmpty(), "Choosing Archive must first ask for confirmation.");
                AlertDialog dialog = actions.window();
                require(find(dialog.getWindow().getDecorView(), "Weekly summary", true) != null, "Review must identify the conversation.");
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            });
            main(instrumentation, () -> {
                require(requests.isEmpty(), "Cancelling must not archive.");
                actions.manage(active, true);
                choose(actions.window(), 1);
            });
            main(instrumentation, () -> {
                current.set(new HerConversationActions.Scope("another", "device", "machine", "side"));
                actions.window().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            });
            main(instrumentation, () -> {
                require(requests.isEmpty(), "A review from another workspace must not archive.");
                current.set(scope);
                actions.manage(active, true);
                choose(actions.window(), 1);
            });
            main(instrumentation, () -> actions.window().getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            main(instrumentation, () -> {
                require(requests.size() == 1 && fields(requests.get(0), "archive", "side"), "Archive should use the exact reviewed scope once.");
                actions.archivedList(opened::set);
                View root = actions.window().getWindow().getDecorView();
                require(find(root, "Other machine", false) == null, "Archived listing leaked another machine.");
                View listed = find(root, "Weekly summary", false);
                require(listed != null && listed.performClick() && opened.get() == archived,
                        "The archived task must be selectable from its list.");
                require(requests.size() == 2 && fields(requests.get(1), "archived", ""),
                        "Browsing/selecting an archived conversation should only list metadata.");
                actions.manage(archived, true);
                choose(actions.window(), 1);
            });
            main(instrumentation, () -> {
                require(requests.size() == 2 && !HerConversationActions.writable(opened.get())
                        && HerConversationActions.writable(active), "Selected archive must stay read-only until Restore.");
                actions.window().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            });
            main(instrumentation, () -> {
                require(requests.size() == 3 && fields(requests.get(2), "restore", "side"), "Restore should use the exact reviewed scope once.");
                actions.manage(active, true);
                choose(actions.window(), 0);
            });
            main(instrumentation, () -> {
                View input = find(actions.window().getWindow().getDecorView(), "Weekly summary", false);
                require(input instanceof EditText && requests.size() == 3, "Rename should begin with the current name for review.");
                ((EditText) input).setText("  Friday summary  ");
                actions.window().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                require(requests.size() == 4 && fields(requests.get(3), "rename", "side")
                        && "Friday summary".equals(requests.get(3).optString("title")), "Rename should send only the approved name and scope.");
            });
        } finally {
            main(instrumentation, actions::dismiss);
        }
    }

    private static void choose(AlertDialog dialog, int position) {
        ListView list = dialog.getListView();
        require(list.performItemClick(list.getChildAt(position), position, position), "Expected the conversation action to be clickable.");
    }

    private static boolean fields(JSONObject request, String action, String session) {
        return "owner".equals(request.optString("owner")) && "device".equals(request.optString("device"))
                && "machine".equals(request.optString("machine")) && session.equals(request.optString("session"))
                && action.equals(request.optString("action"));
    }

    private static View find(View root, String text, boolean prefix) {
        if (root instanceof TextView label) {
            String value = label.getText().toString();
            if (prefix ? value.startsWith(text) : value.equals(text)) return label;
        }
        if (root instanceof ViewGroup parent) {
            for (int i = 0; i < parent.getChildCount(); i++) {
                View found = find(parent.getChildAt(i), text, prefix);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void main(Instrumentation instrumentation, Runnable action) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { action.run(); } catch (Throwable error) { failure.set(error); }
        });
        instrumentation.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Her conversation actions", failure.get());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
