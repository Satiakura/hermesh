package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.text.Selection;
import android.text.Spannable;
import android.view.ActionMode;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Uses the actual text sheet and Android selection menu without sending or touching the clipboard. */
final class HerOwnerTextInstrumentation {
    private HerOwnerTextInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        String joined = "👩‍💻", prefix = new String(new char[2_999]).replace('\0', 'x') + joined;
        String tail = "Exact old message tail", full = prefix + "\n\n" + tail;
        require(HerOwnerText.excerpt(prefix) == null && (prefix + "…").equals(HerOwnerText.excerpt(full)),
                "Show All should begin after exactly 3,000 complete grapheme clusters");
        HermeshUi ui = new HermeshUi(activity);
        HerOwnerText text = new HerOwnerText(activity, ui);
        String title = ui.t("Select Text", "选择文本");
        HerReplyDraft.Target source = new HerReplyDraft.Target("o_aaaaaaaaaaaaaaaaaaaaaaaa",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "m_cccccccccccccccccccccccc",
                "", "bot", "", "native-main");
        HerReplyDraft.Message message = HerReplyDraft.own("original-message", full);
        require(message != null, "Fixture message must be valid");
        AtomicBoolean current = new AtomicBoolean(true), online = new AtomicBoolean(false);
        AtomicReference<HerReplyDraft.Selection> quoted = new AtomicReference<>();
        AtomicReference<Dialog> container = new AtomicReference<>();
        AtomicReference<TextView> button = new AtomicReference<>();
        try {
            step(test, () -> {
                Dialog screen = new Dialog(activity);
                container.set(screen);
                LinearLayout content = ui.column();
                ui.add(content, ui.text(HerOwnerText.excerpt(full), 15, INK, false), MATCH, WRAP);
                TextView open = text.action(full, current::get, message, () -> online.get() ? source : null,
                        picked -> quoted.set(HerReplyDraft.selection(source, message, picked)),
                        mark -> { throw new AssertionError("Unexpected mark"); });
                button.set(open);
                ui.add(content, open, MATCH, WRAP);
                screen.setContentView(ui.scroll(content));
                screen.show();
                require(find(content, full) == null, "The full text must not be laid out in the timeline");
            });
            step(test, () -> require(button.get().performClick(), "Activate native Show All on the clipped message"));
            step(test, () -> {
                TextView original = find(full);
                require(find(title) != null && original != null && original.isTextSelectable(),
                        "Full original remains selectable offline without a reply connection");
                ActionMode menu = select(original, tail);
                require(menu != null && menu.getMenu().findItem(HerReplyDraft.REPLY) == null,
                        "Unavailable quote scope must not add a Reply action");
                menu.finish();
                text.dismiss();
                online.set(true);
                require(button.get().performClick(), "Open the same full text after quote scope is available");
            });
            step(test, () -> {
                ActionMode menu = select(find(full), tail);
                require(menu != null && menu.getMenu().findItem(HerReplyDraft.REPLY) != null
                                && menu.getMenu().performIdentifierAction(HerReplyDraft.REPLY, 0),
                        "Android's native selection menu should offer the production quote action");
                HerReplyDraft.Selection selected = quoted.get();
                require(selected != null && source.equals(selected.target()) && tail.equals(selected.excerpt())
                                && "original-message".equals(selected.quote().ref()),
                        "The exact tail should become a draft quote for the unchanged source, not the clipped text");
                require(button.get().performClick(), "Reopen before changing selection");
            });
            step(test, () -> {
                ActionMode stale = select(find(full), tail);
                require(stale != null, "A real old selection menu should be active");
                quoted.set(null);
                current.set(false);
                stale.getMenu().performIdentifierAction(HerReplyDraft.REPLY, 0);
                text.refresh();
                button.get().performClick();
                require(quoted.get() == null && find(title) == null && find(full) == null,
                        "An old sheet or old button cannot quote or expose the message after scope changes");
            });
        } finally {
            onMain(test, () -> {
                text.dismiss();
                if (container.get() != null) container.get().dismiss();
            });
        }
    }

    private static ActionMode select(TextView words, String excerpt) {
        require(words != null && words.getText() instanceof Spannable, "Selectable original text is missing");
        int start = words.getText().toString().indexOf(excerpt);
        require(start >= 0, "Expected excerpt must exist in full text");
        words.requestFocus();
        Selection.setSelection((Spannable) words.getText(), start, start + excerpt.length());
        ActionMode menu = words.startActionMode(words.getCustomSelectionActionModeCallback(), ActionMode.TYPE_FLOATING);
        if (menu != null) menu.invalidate();
        return menu;
    }

    private static void step(Instrumentation test, Runnable work) {
        onMain(test, work);
        test.waitForIdleSync();
    }

    private static TextView find(String value) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            TextView match = find(roots.get(i), value);
            if (match != null) return match;
        }
        return null;
    }

    private static TextView find(View root, String value) {
        if (!root.isShown()) return null;
        if (root instanceof TextView text && value.contentEquals(text.getText())) return text;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView match = find(group.getChildAt(i), value);
            if (match != null) return match;
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
