package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.ImageView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Predicate;

import static ai.hermesh.android.HerModelKeyInstrumentation.action;
import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.click;
import static ai.hermesh.android.HerModelKeyInstrumentation.require;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the actual remote browser dialog with a synthetic frame and scoped host responses. */
final class HerLiveBrowserInstrumentation {
    private static final String SESSION = "fixture-her-session", TAB = "1";
    private static final String OTHER_SESSION = "fixture-other-session", OTHER_TAB = "2";
    private static final String START = "browser/live_start", INPUT = "browser/live_input", STOP = "browser/live_stop";
    private static final String TITLE = "Fixture login", SITE = "https://login.example.test/";
    private static final int WIDTH = 32, HEIGHT = 24;

    private record Call(String method, JSONObject params, HerLiveBrowser.Result complete) {
        void reply(JSONObject result) { complete.complete(result, null); }
    }

    private static final class Fixture {
        final HerLiveBrowser browser;
        final HerLiveBrowser.Target exact;
        final List<Call> calls = new ArrayList<>();
        Object approval = new Object();
        final Object original = approval;
        final List<Object> reviewed = new ArrayList<>();
        int closed;

        Fixture(Activity activity, HermeshUi ui, String requestedTab) {
            browser = new HerLiveBrowser(activity, ui);
            exact = new HerLiveBrowser.Target(SESSION, requestedTab, TITLE);
        }

        void open() {
            require(browser.show(exact, new HerLiveBrowser.Transport() {
                        @Override public void call(String method, JSONObject params, HerLiveBrowser.Result done) {
                            calls.add(new Call(method, params, done));
                        }
                        @Override public void close() { closed++; }
                    },
                    () -> approval == original, () -> reviewed.add(original)), "Opening the exact request failed");
            only(START);
        }

        List<Call> calls(String method) {
            List<Call> matching = new ArrayList<>();
            for (Call call : calls) if (method.equals(call.method)) matching.add(call);
            return matching;
        }

        Call only(String method) {
            List<Call> matching = calls(method);
            require(matching.size() == 1, "Expected one " + method + ", got " + matching.size());
            assertTarget(matching.get(0));
            return matching.get(0);
        }

        void assertInput(int index, String type, String field, String expected) {
            Call call = calls(INPUT).get(index);
            assertTarget(call);
            JSONObject event = call.params.optJSONObject("event");
            require(event != null && type.equals(event.optString("type")) && expected.equals(event.optString(field)),
                    "Unexpected browser input " + index + ": " + call.params);
            if ("mouse_down".equals(type) || "mouse_up".equals(type) || "wheel".equals(type)) {
                require(Math.abs(event.optDouble("x") - WIDTH / 2.0) < 2 && event.optDouble("y") >= 0
                        && event.optDouble("y") <= HEIGHT, "Touch must map to the displayed remote page");
            }
            call.reply(fields());
        }

        void assertScope() {
            for (Call call : calls) {
                require(START.equals(call.method) || INPUT.equals(call.method) || STOP.equals(call.method),
                        "Live View may only start, send user input, or stop");
                assertTarget(call);
            }
        }

        void assertTarget(Call call) {
            boolean correctTab = START.equals(call.method) && exact.tab().isEmpty()
                    ? !call.params.has("tab") : TAB.equals(call.params.optString("tab"));
            require(SESSION.equals(call.params.optString("session_id")) && correctTab,
                    call.method + " has an unexpected session or tab: " + call.params);
        }
    }

    static void run(Instrumentation test, Activity activity) {
        verifyApprovalSelection();
        HermeshUi ui = new HermeshUi(activity);
        verifyActions(test, activity, ui);
        verifyCancel(test, activity, ui);
        verifyChangedStart(test, activity, ui);
        verifyStaleApproval(test, activity, ui);
    }

    private static void verifyApprovalSelection() {
        JSONObject args = fields("user", "Finish signing in", "tab", TAB);
        require(TAB.equals(approval("browser_wait", args, false).browserTab()),
                "Direct approval opens its exact built-in tab");
        JSONObject wrapped = fields("name", "browser_wait", "arguments", args);
        HerApproval child = approval("call_tool", wrapped, true);
        require(TAB.equals(child.browserTab()) && "fixture-agent".equals(child.agent())
                        && "fixture-call".equals(child.call()) && "fixture-task".equals(child.task()),
                "A wrapped browser request keeps the exact sub-agent, task, call and tab");
        require(approval("browser_wait", fields("user", "Sign in"), false).browserTab().isEmpty()
                        && approval("browser_wait", fields("user", "Sign in", "tab", JSONObject.NULL), false)
                        .browserTab().isEmpty(),
                "An absent tab requests the tab bound on the server when the approval was emitted");
        for (Object tab : List.of("", " 1", "../1", "y1", 1)) {
            require(approval("browser_wait", fields("user", "Sign in", "tab", tab), false).browserTab() == null,
                    "Malformed or personal tab cannot open Live View: " + tab);
        }
        for (Object user : List.of("", JSONObject.NULL, true)) {
            require(approval("browser_wait", fields("user", user, "tab", TAB), false).browserTab() == null,
                    "Live View is only available for a browser wait that explicitly asks the user");
        }
        require(approval("browser_wait", fields("tab", TAB), false).browserTab() == null,
                "Missing user instruction cannot open Live View");
        require(approval("browser_act", args, false).browserTab() == null,
                "An unrelated browser tool cannot open Live View");
        JSONObject ownBrowser = fields("call_id", "fixture-call", "name", "browser_wait",
                "args", fields("user", "Review this site"), "own_browser", true);
        JSONObject snapshot = fields("active_task", fields("task_id", "fixture-task", "approvals",
                new JSONArray().put(ownBrowser)));
        require(HerApproval.pending(snapshot).browserTab() == null,
                "A personal browser wait with no explicit tab still cannot open Live View");
    }

    private static HerApproval approval(String tool, JSONObject args, boolean subagent) {
        JSONObject task = fields("task_id", "fixture-task", "approvals", new JSONArray().put(
                fields("call_id", "fixture-call", "name", tool, "args", args)));
        JSONObject snapshot = subagent ? fields("agents", new JSONArray().put(
                fields("agent_id", "fixture-agent", "status", "running", "active_task", task)))
                : fields("active_task", task);
        HerApproval approval = HerApproval.pending(snapshot);
        require(approval != null, "The fixture must contain an exact pending approval");
        if ("browser_wait".equals(approval.tool())) require(!approval.canAllow(), "Browser waits require Live View");
        return approval;
    }

    private static void verifyActions(Instrumentation test, Activity activity, HermeshUi ui) {
        Fixture fixture = open(test, activity, ui);
        try {
            onMain(test, () -> {
                require(!button(ui, android.R.id.button1).isEnabled(), "Done must wait for the exact stream");
                require(sheet(ui).getLayoutParams() instanceof WindowManager.LayoutParams lp
                        && (lp.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0,
                        "The remote login dialog must be protected from screen capture");
                fixture.only(START).reply(activated(TAB));
                fixture.browser.frame(fixture.exact, frame(OTHER_SESSION, TAB));
                fixture.browser.frame(fixture.exact, frame(SESSION, OTHER_TAB));
                fixture.browser.frame(new HerLiveBrowser.Target(SESSION, TAB, TITLE), frame(SESSION, TAB));
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(preview(ui).getDrawable() == null && !button(ui, android.R.id.button1).isEnabled(),
                        "A frame from a stale target, another session or another tab is ignored");
                require(fixture.calls(INPUT).isEmpty() && fixture.reviewed.isEmpty(),
                        "Opening and receiving frames must not act on a site or approval");
                fixture.browser.frame(fixture.exact, frame(SESSION, TAB));
            });
            ImageView image = activeFrame(test, ui);
            onMain(test, () -> {
                EditText field = find(sheet(ui), view -> view instanceof EditText);
                require(field != null && !field.isSaveEnabled(), "Browser input must stay out of the saved view state");
                field.setText("manual-fixture-text");
                require(fixture.calls(INPUT).isEmpty(), "Typing locally must not send before explicit action");
                click(action(sheet(ui), ui.t("Send Text", "发送文字")), "Send typed text");
            });
            assertInput(test, fixture, 0, "insert_text", "text", "manual-fixture-text");
            onMain(test, () -> click(action(sheet(ui), ui.t("Backspace", "退格")), "Send Backspace"));
            assertInput(test, fixture, 1, "key_down", "key", "Backspace");
            assertInput(test, fixture, 2, "key_up", "key", "Backspace");
            onMain(test, () -> click(action(sheet(ui), ui.t("Enter", "回车")), "Send Enter"));
            assertInput(test, fixture, 3, "key_down", "key", "Enter");
            assertInput(test, fixture, 4, "key_up", "key", "Enter");
            onMain(test, () -> gesture(image, false));
            assertInput(test, fixture, 5, "mouse_down", "button", "left");
            assertInput(test, fixture, 6, "mouse_up", "button", "left");
            onMain(test, () -> gesture(image, true));
            await(test, () -> fixture.calls(INPUT).size() > 7, "a user scroll");
            onMain(test, () -> {
                List<Call> events = fixture.calls(INPUT);
                JSONObject wheel = events.get(7).params.optJSONObject("event");
                require(events.size() == 8 && "wheel".equals(wheel.optString("type")) && wheel.optDouble("delta_y") > 0,
                        "An upward swipe should scroll down without clicking");
                events.get(7).reply(fields());
                click(button(ui, android.R.id.button1), "Finish browser interaction");
            });
            await(test, () -> fixture.calls(STOP).size() == 1, "Done stopping the capture");
            onMain(test, () -> {
                require(fixture.reviewed.isEmpty(), "Done must wait for the stop response");
                fixture.only(STOP).reply(fields());
            });
            await(test, () -> sheet(ui) == null && fixture.reviewed.size() == 1, "the original review after capture stops");
            onMain(test, () -> {
                require(fixture.closed == 1 && fixture.reviewed.get(0) == fixture.original,
                        "Done closes the stream and returns to the exact approval");
                fixture.assertScope();
            });
        } finally {
            onMain(test, fixture.browser::dismiss);
        }
    }

    private static void verifyCancel(Instrumentation test, Activity activity, HermeshUi ui) {
        Fixture fixture = open(test, activity, ui);
        try {
            establish(test, fixture, ui);
            onMain(test, () -> click(button(ui, android.R.id.button2), "Cancel browser interaction"));
            await(test, () -> sheet(ui) == null && fixture.closed == 1, "Cancel closing the scoped capture");
            onMain(test, () -> {
                require(fixture.reviewed.isEmpty() && fixture.calls(INPUT).isEmpty(), "Cancel leaves the approval untouched");
                fixture.assertScope();
            });
        } finally {
            onMain(test, fixture.browser::dismiss);
        }
    }

    private static void verifyChangedStart(Instrumentation test, Activity activity, HermeshUi ui) {
        Fixture fixture = open(test, activity, ui);
        try {
            onMain(test, () -> {
                fixture.only(START).reply(activated(OTHER_TAB));
                fixture.browser.frame(fixture.exact, frame(SESSION, TAB));
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(sheet(ui) == null || !button(ui, android.R.id.button1).isEnabled(),
                        "The host cannot substitute another tab in the start reply");
                require(fixture.reviewed.isEmpty() && fixture.calls(INPUT).isEmpty(), "Unexpected starts cannot send input or review");
                fixture.assertScope();
            });
        } finally {
            onMain(test, fixture.browser::dismiss);
        }
        await(test, () -> sheet(ui) == null, "closing the rejected start");
    }

    private static void verifyStaleApproval(Instrumentation test, Activity activity, HermeshUi ui) {
        Fixture fixture = open(test, activity, ui, "");
        try {
            establish(test, fixture, ui);
            onMain(test, () -> click(button(ui, android.R.id.button1), "Finish while the approval is current"));
            await(test, () -> fixture.calls(STOP).size() == 1, "stop pending before approval change");
            onMain(test, () -> {
                fixture.approval = new Object();
                fixture.browser.update();
                fixture.only(STOP).reply(fields());
                fixture.browser.frame(fixture.exact, frame(SESSION, TAB));
            });
            await(test, () -> sheet(ui) == null && fixture.closed == 1, "the stale browser closing");
            onMain(test, () -> {
                require(fixture.reviewed.isEmpty() && fixture.calls(INPUT).isEmpty(),
                        "A late stop or frame cannot review a replaced approval");
                fixture.assertScope();
            });
        } finally {
            onMain(test, fixture.browser::dismiss);
        }
    }

    private static Fixture open(Instrumentation test, Activity activity, HermeshUi ui) {
        return open(test, activity, ui, TAB);
    }

    private static Fixture open(Instrumentation test, Activity activity, HermeshUi ui, String requestedTab) {
        Fixture[] holder = new Fixture[1];
        onMain(test, () -> {
            holder[0] = new Fixture(activity, ui, requestedTab);
            holder[0].open();
        });
        await(test, () -> button(ui, android.R.id.button1) != null && preview(ui) != null, "the browser dialog");
        return holder[0];
    }

    private static void establish(Instrumentation test, Fixture fixture, HermeshUi ui) {
        onMain(test, () -> {
            fixture.only(START).reply(activated(TAB));
            fixture.browser.frame(fixture.exact, frame(SESSION, TAB));
        });
        activeFrame(test, ui);
    }

    private static ImageView activeFrame(Instrumentation test, HermeshUi ui) {
        return await(test, () -> {
            ImageView image = preview(ui);
            View done = button(ui, android.R.id.button1);
            return image != null && image.getDrawable() != null && image.getWidth() > 0
                    && image.getHeight() > 0 && done != null && done.isEnabled() ? image : null;
        }, "the exact browser frame and enabled controls");
    }

    private static void assertInput(Instrumentation test, Fixture fixture, int index, String type, String field, String expected) {
        await(test, () -> fixture.calls(INPUT).size() > index, type + " from the user");
        onMain(test, () -> fixture.assertInput(index, type, field, expected));
    }

    private static JSONObject activated(String tab) { return fields("tab", tab, "url", SITE, "title", TITLE); }

    private static JSONObject frame(String session, String tab) {
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bitmap.eraseColor(Color.BLUE);
        require(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, bytes), "Unable to generate the fixture frame");
        bitmap.recycle();
        return fields("session_id", session, "tab", tab, "width", WIDTH, "height", HEIGHT, "url", SITE,
                "title", TITLE, "data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
    }

    private static View sheet(HermeshUi ui) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.isAttachedToWindow() && root.isShown() && preview(root, ui) != null) return root;
        }
        return null;
    }

    private static View button(HermeshUi ui, int id) {
        View root = sheet(ui);
        return root == null ? null : root.findViewById(id);
    }

    private static ImageView preview(HermeshUi ui) { return preview(sheet(ui), ui); }

    private static ImageView preview(View root, HermeshUi ui) {
        String label = ui.t("Remote browser preview", "远程浏览器预览");
        return find(root, view -> view instanceof ImageView && label.equals(view.getContentDescription()));
    }

    @SuppressWarnings("unchecked")
    private static <T extends View> T find(View root, Predicate<View> match) {
        if (root == null) return null;
        if (match.test(root)) return (T) root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            T result = find(group.getChildAt(i), match);
            if (result != null) return result;
        }
        return null;
    }

    private static void gesture(ImageView image, boolean scroll) {
        float x = image.getWidth() / 2f, y = image.getHeight() / 2f;
        float delta = Math.min(image.getHeight(), image.getWidth() * HEIGHT / (float) WIDTH) / 5f;
        long start = SystemClock.uptimeMillis();
        dispatch(image, start, start, MotionEvent.ACTION_DOWN, x, y);
        if (scroll) {
            y -= delta;
            dispatch(image, start, start + 40, MotionEvent.ACTION_MOVE, x, y);
        }
        dispatch(image, start, start + 70, MotionEvent.ACTION_UP, x, y);
    }

    private static void dispatch(View view, long start, long timestamp, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(start, timestamp, action, x, y, 0);
        try {
            require(view.dispatchTouchEvent(event), "The preview did not handle the user gesture");
        } finally {
            event.recycle();
        }
    }
}
