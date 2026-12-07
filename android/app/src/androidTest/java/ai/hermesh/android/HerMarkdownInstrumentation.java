package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.Selection;
import android.text.Spannable;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.StyleSpan;
import android.view.ActionMode;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.HorizontalScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Mounts actual Her transcript rows and quotes through Android's original-text selection menu. */
final class HerMarkdownInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc", BOT = "fixture-her-markdown";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay";
    private static final String MAIN_NATIVE = "markdown-main", NAMED_NATIVE = "markdown-named";
    private static final String HEADING = "Fixture report", SECOND_HEADING = "Another fixture", FRAGMENT = "**原样 fixture**";
    private static final String CODE = "  echo 'literal <report>'  \n";
    private static final String FIRST = "# " + HEADING + "\n\n" + FRAGMENT + " and [fixture link](https://example.invalid/report).\n\n"
            + "| Fixture column | Outcome |\n| --- | --- |\n| Item | Ready |\n\n```sh\n" + CODE + "```";
    private static final String SECOND = "# " + SECOND_HEADING + "\n\n*A different reply.*";
    private static final String OWNER_TEXT = "# Owner words remain literal", PLAIN = "A regular Her message.";
    private static final String UNVERIFIED = "# Unverified Her prose";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String selectOriginal = ui.t("Select original text", "选择原文");
        String quote = ui.t("Reply to Her", "回复 Her");
        String modal = ui.t("Select Text", "选择文本");
        JSONObject world = fields("status", fields("initialized", true, "relayConnected", true,
                        "ownerId", OWNER, "deviceKeyId", DEVICE),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "online", true,
                        "her", fields("enabled", true, "modelReady", true, "running", true))),
                "sessions", new JSONArray().put(fields("sessionId", NAMED, "machineId", MACHINE, "agent", "her",
                        "title", "Separate Markdown conversation", "status", "SESSION_STATUS_IDLE")));
        AtomicReference<HerReplyDraft.Target> scope = new AtomicReference<>(
                new HerReplyDraft.Target(OWNER, DEVICE, MACHINE, "", BOT, "", MAIN_NATIVE));
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> window = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> authorization = new AtomicReference<>();
        try {
            onMain(test, () -> {
                HerChatGptAuth auth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected native authorization"); },
                        url -> { throw new AssertionError("Unexpected browser"); }, notice -> {});
                authorization.set(auth);
                HerPage shown = new HerPage(activity, () -> { throw new AssertionError("Unexpected settings"); },
                        null, auth, intent -> { throw new AssertionError("Unexpected picker"); },
                        intent -> { throw new AssertionError("Unexpected attachment picker"); },
                        (owner, device, session, machine) -> { throw new AssertionError("Unexpected session link"); },
                        (machine, task) -> {});
                shown.setQuoteScope(() -> new HerService.QuoteScope(scope.get(), "fixture-live-connection", null, 1, 1));
                page.set(shown);
                Dialog host = new Dialog(activity);
                window.set(host);
                host.requestWindowFeature(Window.FEATURE_NO_TITLE);
                host.setContentView(shown.view());
                host.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                host.show();
                host.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                shown.showSession(world, MACHINE, "");
                shown.onHerState(chat("", MAIN_NATIVE, own(), call("markdown-first", FIRST), result("markdown-first", "markdown-first"),
                        call("plain", PLAIN), result("plain", "plain"),
                        call("unverified", UNVERIFIED), result("unverified", "wrong-result"),
                        call("markdown-second", SECOND), result("markdown-second", "markdown-second")));
            });
            View transcript = page.get().view();
            TextView firstAction = await(test, "First reply didn't mount its original-text button",
                    () -> originalFor(transcript, HEADING, selectOriginal));
            onMain(test, () -> {
                TextView heading = text(transcript, HEADING);
                TextView prose = text(transcript, "原样 fixture and fixture link.");
                TextView table = text(transcript, "Fixture column"), code = text(transcript, CODE);
                require(heading.isAccessibilityHeading() && text(transcript, FIRST) == null
                                && prose != null && bold(prose, "原样 fixture") && noLinks(prose),
                        "Delivered Her Markdown should render native headings/emphasis and leave links passive");
                require(table != null && table.isAccessibilityHeading() && horizontal(table)
                                && code != null && horizontal(code),
                        "Her Markdown should preserve the native table and exact fenced code");
                require(literal(transcript, OWNER_TEXT) && literal(transcript, PLAIN) && literal(transcript, UNVERIFIED)
                                && count(transcript, selectOriginal) == 2,
                        "Only verified formatted Her replies should get original-text actions");
            });
            press(test, firstAction);
            TextView firstWords = await(test, "Exact selectable first source didn't mount", () -> original(modal, FIRST));
            onMain(test, () -> {
                ActionMode actions = select(firstWords, FRAGMENT);
                require(actions.getMenu().performIdentifierAction(HerReplyDraft.REPLY, 0),
                        "Reply should quote the exact selected Markdown source, including its markers");
            });
            await(test, "Selected original fragment didn't reach the composer", () -> text(transcript, FRAGMENT));
            TextView secondAction = await(test, "Second reply didn't mount its independent original-text action",
                    () -> originalFor(transcript, SECOND_HEADING, selectOriginal));
            press(test, secondAction);
            TextView secondWords = await(test, "Second reply showed the wrong original source", () -> original(modal, SECOND));
            onMain(test, () -> {
                require(original(modal, FIRST) == null && select(secondWords, "different").getMenu()
                                .performIdentifierAction(HerReplyDraft.WHOLE, 0),
                        "Whole-message reply should use the second raw source, not a fragment or the prior message");
            });
            await(test, "Whole original Markdown didn't reach the composer", () -> text(transcript, SECOND));
            onMain(test, () -> require(count(transcript, quote) == 2 && text(transcript, FRAGMENT) != null
                    && text(transcript, FIRST) == null, "The composer must hold the two exact, independent quote drafts"));

            press(test, firstAction);
            TextView oldWords = await(test, "First source didn't reopen before the conversation changed",
                    () -> original(modal, FIRST));
            onMain(test, () -> {
                ActionMode oldMenu = select(oldWords, FRAGMENT);
                scope.set(new HerReplyDraft.Target(OWNER, DEVICE, MACHINE, NAMED, BOT, NAMED_NATIVE, NAMED_NATIVE));
                page.get().showSession(world, MACHINE, NAMED);
                page.get().onHerState(chat(NAMED, NAMED_NATIVE, call("named", SECOND), result("named", "named")));
                oldMenu.getMenu().performIdentifierAction(HerReplyDraft.WHOLE, 0);
                firstAction.performClick();
            });
            await(test, "Named conversation's Markdown didn't mount",
                    () -> originalFor(transcript, SECOND_HEADING, selectOriginal));
            onMain(test, () -> require(original(modal, FIRST) == null && count(transcript, quote) == 0,
                    "A stale row or selection menu must not expose old source or add a quote to another conversation"));
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (authorization.get() != null) authorization.get().close();
                if (window.get() != null) window.get().dismiss();
            });
        }
    }

    private static JSONObject chat(String task, String nativeId, JSONObject... items) {
        return fields("machineId", MACHINE, "sessionId", task, "conversation", task.isEmpty() ? "" : nativeId,
                "online", true, "bot", fields("id", BOT, "default", true),
                "taskRecord", task.isEmpty() ? null : fields("sessionId", task, "machineId", MACHINE,
                        "agent", "her", "status", "SESSION_STATUS_IDLE"),
                "snapshot", fields("session", fields("session_id", nativeId),
                        "transcript", fields("items", new JSONArray(List.of(items)))));
    }

    private static JSONObject own() {
        return fields("type", "message", "message_id", "fixture-owner-markdown", "message",
                fields("role", "user", "content", new JSONArray().put(fields("type", "text", "text", OWNER_TEXT))));
    }

    private static JSONObject call(String id, String text) {
        return fields("type", "message", "message_id", "assistant-" + id, "message",
                fields("role", "assistant", "content", new JSONArray().put(fields("type", "tool_call", "id", id,
                        "name", "send_to_user", "arguments", fields("type", "text", "text", text)))));
    }

    private static JSONObject result(String call, String inner) {
        return fields("type", "tool_result", "call_id", call,
                "result", fields("call_id", inner, "tool_name", "send_to_user", "is_error", false));
    }

    private static ActionMode select(TextView source, String excerpt) {
        require(source.isTextSelectable() && source.getText() instanceof Spannable,
                "Original source is not native selectable text");
        int offset = source.getText().toString().indexOf(excerpt);
        require(offset >= 0, "Source does not contain the exact selected characters");
        source.requestFocus();
        Selection.setSelection((Spannable) source.getText(), offset, offset + excerpt.length());
        ActionMode mode = source.startActionMode(source.getCustomSelectionActionModeCallback(), ActionMode.TYPE_FLOATING);
        require(mode != null, "Native selection toolbar didn't open");
        mode.invalidate();
        return mode;
    }

    private static TextView original(String title, String source) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            TextView words = root.isAttachedToWindow() && text(root, title) != null ? text(root, source) : null;
            if (words != null && words.isLaidOut()) return words;
        }
        return null;
    }

    private static TextView originalFor(View root, String title, String action) {
        TextView heading = text(root, title);
        if (heading == null || !heading.isAccessibilityHeading()) return null;
        for (View view = heading; view != null && view != root; view = parent(view)) {
            TextView button = find(view, words -> words.isClickable() && action.contentEquals(words.getText()));
            if (button != null) return button;
            if (view instanceof HerSwipeReply) break;
        }
        return null;
    }

    private static boolean bold(TextView view, String words) {
        if (!(view.getText() instanceof Spanned spans)) return false;
        for (StyleSpan style : spans.getSpans(0, spans.length(), StyleSpan.class)) {
            if (style.getStyle() == Typeface.BOLD && words.contentEquals(
                    spans.subSequence(spans.getSpanStart(style), spans.getSpanEnd(style)))) return true;
        }
        return false;
    }

    private static boolean noLinks(TextView view) {
        return !(view.getText() instanceof Spanned spans) || spans.getSpans(0, spans.length(), ClickableSpan.class).length == 0;
    }

    private static boolean horizontal(View view) {
        for (View ancestor = parent(view); ancestor != null; ancestor = parent(ancestor)) {
            if (ancestor instanceof HorizontalScrollView) return true;
        }
        return false;
    }

    private static boolean literal(View root, String label) {
        TextView exact = text(root, label);
        return exact != null && exact.isTextSelectable() && !exact.isAccessibilityHeading();
    }

    private static View parent(View view) { return view.getParent() instanceof View parent ? parent : null; }

    private static TextView text(View root, String value) {
        return find(root, words -> value.contentEquals(words.getText()));
    }

    private static TextView find(View view, Predicate<TextView> predicate) {
        if (!view.isShown()) return null;
        if (view instanceof TextView text && predicate.test(text)) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = find(group.getChildAt(i), predicate);
            if (found != null) return found;
        }
        return null;
    }

    private static int count(View view, String label) {
        if (!view.isShown()) return 0;
        int total = view instanceof TextView text && label.contentEquals(text.getText()) ? 1 : 0;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) total += count(group.getChildAt(i), label);
        return total;
    }

    private static void press(Instrumentation test, TextView action) {
        await(test, "Original-text action wasn't visible", () -> {
            Rect requested = new Rect();
            action.getDrawingRect(requested);
            if (requested.isEmpty() || !action.isAttachedToWindow()) return null;
            action.requestRectangleOnScreen(requested, true);
            return action.getGlobalVisibleRect(new Rect()) && action.performClick() ? action : null;
        });
    }

    private static TextView await(Instrumentation test, String failure, Supplier<TextView> check) {
        long end = SystemClock.uptimeMillis() + 4000;
        AtomicReference<TextView> found = new AtomicReference<>();
        do {
            onMain(test, () -> found.set(check.get()));
            if (found.get() != null) return found.get();
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Her Markdown: " + failure);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Her Markdown: " + message);
    }
}
