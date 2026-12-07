package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the mounted Her transcript with touch, verified cursor selection, and a real layout. */
final class HerHistoryNavigationInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String SESSION = "history-native-fixture";

    private record Read(HerReplyDraft.Target target, String before) {}

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> dialog = new AtomicReference<>();
        AtomicReference<SessionLatest> history = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> auth = new AtomicReference<>();
        List<Read> reads = new ArrayList<>();
        try {
            onMain(test, () -> {
                HerChatGptAuth signIn = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError(method); }, ignored -> {}, ignored -> {});
                auth.set(signIn);
                HerPage created = new HerPage(activity, () -> {}, null, signIn, ignored -> {}, ignored -> {},
                        (owner, device, session, machine) -> {}, (machine, task) -> {});
                page.set(created);
                created.setHistoryRead((target, before, done) -> { reads.add(new Read(target, before)); return true; });
                Dialog mounted = new Dialog(activity);
                dialog.set(mounted);
                mounted.requestWindowFeature(Window.FEATURE_NO_TITLE);
                mounted.setContentView(created.view());
                mounted.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                mounted.show();
                mounted.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                created.showSession(world(), MACHINE, "");
                created.onHerState(state(0, 48, "i60", true));
                history.set(findHistory(created.view()));
                require(history.get() != null, "Her mounts its transcript scroll and latest control");
            });
            await(test, () -> history.get().scroll().hasWindowFocus() && history.get().nearEnd(),
                    "Opening shows the latest Her messages");
            onMain(test, () -> {
                require(reads.isEmpty(), "The bottom of a long transcript does not request older pages");
                history.get().scroll().scrollTo(0, ui.dp(45));
            });
            swipeDown(test, history.get());
            await(test, () -> reads.size() == 1, "Moving toward the top requests one page");
            onMain(test, () -> {
                Read read = reads.get(0);
                require(new HerReplyDraft.Target(OWNER, DEVICE, MACHINE, "", "fixture-bot", "", SESSION).equals(read.target)
                        && "i60".equals(read.before), "Auto paging uses the current conversation and exact cursor");
            });
            swipeDown(test, history.get());
            onMain(test, () -> require(reads.size() == 1, "A repeated gesture cannot enqueue the same page"));

            AtomicReference<Integer> oldY = new AtomicReference<>();
            onMain(test, () -> {
                oldY.set(topOfMessage(page.get().view(), 1));
                page.get().onHerState(state(-6, 48, "i54", true));
            });
            await(test, () -> Math.abs(topOfMessage(page.get().view(), 1) - oldY.get()) <= ui.dp(3),
                    "Prepending earlier messages preserves the visible row position");
            String latest = ui.t("Back to latest messages", "返回最新消息");
            onMain(test, () -> {
                View button = findLabel(history.get(), latest);
                require(button != null && button.isShown() && button.performClick(), "The return arrow is visible while reading earlier messages");
            });
            await(test, history.get()::nearEnd, "The arrow returns to latest");
            onMain(test, () -> page.get().onHerState(state(-6, 49, "i54", true)));
            await(test, history.get()::nearEnd, "The latest position follows a newly delivered message");

            onMain(test, () -> {
                page.get().onHerState(state(-6, 49, "i54", false));
                history.get().scroll().scrollTo(0, ui.dp(45));
            });
            swipeDown(test, history.get());
            onMain(test, () -> require(reads.size() == 1, "An offline transcript cannot start a scoped read"));
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (auth.get() != null) auth.get().close();
                if (dialog.get() != null) dialog.get().dismiss();
            });
        }
    }

    private static JSONObject world() {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "machineName", "Fixture computer",
                        "online", true, "her", fields("enabled", true, "running", true, "modelReady", true))));
    }

    private static JSONObject state(int first, int end, String before, boolean online) {
        JSONArray history = new JSONArray();
        for (int i = first; i < end; i++) {
            history.put(fields("type", "message", "message_id", "hermsg-fixture-" + i,
                    "message", fields("role", "user", "content",
                            new JSONArray().put(fields("type", "text", "text", "Her history message " + i)))));
        }
        return fields("machineId", MACHINE, "sessionId", "", "conversation", "", "online", online, "hasEarlier", true,
                "bot", fields("id", "fixture-bot", "default", true),
                "snapshot", fields("session", fields("session_id", SESSION), "transcript", fields("before", before, "items", history)));
    }

    private static void swipeDown(Instrumentation test, SessionLatest history) throws Exception {
        int[] coordinates = new int[4];
        onMain(test, () -> {
            history.getLocationOnScreen(coordinates);
            coordinates[2] = history.getWidth();
            coordinates[3] = history.getHeight();
        });
        float x = coordinates[0] + coordinates[2] * 0.48f;
        float start = coordinates[1] + coordinates[3] * 0.28f;
        long time = SystemClock.uptimeMillis();
        for (int i = 0; i <= 8; i++) {
            int action = i == 0 ? MotionEvent.ACTION_DOWN : i == 8 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, start + coordinates[3] * 0.055f * i, 0);
            try { test.sendPointerSync(event); } finally { event.recycle(); }
            SystemClock.sleep(24);
        }
    }

    private static void await(Instrumentation test, java.util.function.BooleanSupplier ready, String message) throws Exception {
        for (int i = 0; i < 40; i++) {
            AtomicReference<Boolean> result = new AtomicReference<>();
            test.waitForIdleSync();
            onMain(test, () -> result.set(ready.getAsBoolean()));
            if (result.get()) return;
            SystemClock.sleep(40);
        }
        throw new AssertionError(message);
    }

    private static int topOfMessage(View root, int i) {
        View message = findLabel(root, "Her history message " + i);
        require(message != null, "Message must remain present");
        int[] bounds = new int[2];
        message.getLocationOnScreen(bounds);
        return bounds[1];
    }

    private static SessionLatest findHistory(View view) {
        if (view instanceof SessionLatest result) return result;
        if (view instanceof ViewGroup children) for (int i = 0; i < children.getChildCount(); i++) {
            SessionLatest result = findHistory(children.getChildAt(i));
            if (result != null) return result;
        }
        return null;
    }

    private static View findLabel(View view, String label) {
        if (label.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                || view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup children) for (int i = 0; i < children.getChildCount(); i++) {
            View result = findLabel(children.getChildAt(i), label);
            if (result != null) return result;
        }
        return null;
    }

    private static void require(boolean correct, String reason) {
        if (!correct) throw new AssertionError(reason);
    }
}
