package ai.hermesh.android;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.Build;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Exercise only the focused local editor; no screen access or remote connection is used. */
final class ScreenKeyboardTests {
    public static void main(String[] args) {
        String unicode = "你好🙂\n日本語\tx";
        checkText(ScreenKeyboard.textInput(unicode), unicode);
        require(ScreenKeyboard.textInput("ab\0cd") == null, "control characters are rejected");
        require(ScreenKeyboard.textInput("\uD800") == null, "unpaired surrogate is rejected");
        StringBuilder large = new StringBuilder(30_002);
        for (int i = 0; i < 15_000; i++) large.append("🙂");
        require(ScreenKeyboard.textInput(large.toString()) != null, "text at the UTF-8 bound is accepted");
        require(ScreenKeyboard.textInput(large.append("🙂").toString()) == null, "text above the UTF-8 bound is rejected");
        require(ScreenKeyboard.namedKey(KeyEvent.KEYCODE_BACK).isEmpty()
                        && ScreenKeyboard.namedKey(KeyEvent.KEYCODE_HOME).isEmpty(),
                "Android navigation keys are excluded");
        require("HOME".equals(ScreenKeyboard.namedKey(KeyEvent.KEYCODE_MOVE_HOME)),
                "physical Home uses its protocol name");
    }

    static void run(Instrumentation test, Activity activity) {
        main(new String[0]);
        AtomicReference<Fixture> holder = new AtomicReference<>();
        onMain(test, () -> {
            Fixture fixture = new Fixture(activity);
            holder.set(fixture);
            fixture.keyboard.show();
            require(fixture.keyboard.view().getVisibility() == View.GONE,
                    "opening the keyboard before authorization has no effect");
            fixture.keyboard.setEnabled(true);
            require(fixture.keyboard.view().getVisibility() == View.GONE, "authorization does not open the keyboard");
            fixture.dialog.show();
        });
        Fixture fixture = holder.get();
        try {
            awaitEditor(test, fixture);
            AtomicReference<InputConnection> retired = new AtomicReference<>();
            onMain(test, () -> {
                InputConnection connection = fixture.connection();
                require(connection.setComposingText("ni", 1), "IME can build local composition");
                require(connection.deleteSurroundingText(1, 0)
                        && fixture.packets.isEmpty(), "IME correction stays in the local composition");
                require(connection.commitText("你好🙂", 1), "IME can commit Unicode and emoji");
                checkText(fixture.take(), "你好🙂");
                require(fixture.editor.length() == 0, "the local editor clears committed text");

                require(connection.setComposingText("候选", 1) && connection.finishComposingText()
                        && connection.finishComposingText(), "explicit IME finish consumes a draft once");
                checkText(fixture.take(), "候选");
                require(fixture.packets.isEmpty(), "repeated IME finish never duplicates text");
                require(connection.deleteSurroundingText(1, 0), "empty local editor can send Backspace");
                checkNamed(fixture.take(), "BACKSPACE");
                require(connection.commitText("\n", 1), "IME Return is accepted");
                checkNamed(fixture.take(), "RETURN");

                long now = SystemClock.uptimeMillis();
                KeyEvent ctrlShiftC = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0,
                        KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
                require(fixture.editor.onKeyDown(KeyEvent.KEYCODE_C, ctrlShiftC)
                                && fixture.editor.onKeyShortcut(KeyEvent.KEYCODE_C, ctrlShiftC),
                        "focused editor accepts hardware shortcut dispatch");
                JSONObject c = fixture.take().optJSONObject("key");
                require(c != null && "c".equals(c.optString("character")) && c.optBoolean("control")
                                && c.optBoolean("shift") && !c.optBoolean("command") && !c.has("key"),
                        "physical Ctrl+Shift+C emits one lowercase ANSI key and two modifier flags");
                require(fixture.packets.isEmpty(), "normal and shortcut dispatch do not duplicate one event");

                TextView meta = find(fixture.keyboard.view(), TextView.class, "Meta");
                require(meta != null && meta.performClick() && connection.commitText("v", 1),
                        "soft Meta button applies to a deliberate key press");
                JSONObject v = fixture.take().optJSONObject("key");
                require(v != null && "v".equals(v.optString("character")) && v.optBoolean("command"),
                        "soft Meta sends command flag");
                require(connection.commitText("z", 1), "typing works after the one-shot modifier");
                checkText(fixture.take(), "z");
                if (Build.VERSION.SDK_INT >= 33) checkModern(connection, fixture);

                require(connection.setComposingText("discard on revocation", 1), "start a pending composition");
                fixture.keyboard.setEnabled(false);
                require(fixture.keyboard.view().getVisibility() == View.GONE && fixture.editor.length() == 0
                                && !connection.finishComposingText() && !connection.commitText("stale", 1)
                                && fixture.packets.isEmpty(),
                        "revocation hides, clears, and rejects callbacks from the retired IME connection");
                fixture.keyboard.setEnabled(true);
                require(fixture.keyboard.view().getVisibility() == View.GONE, "renewed grant keeps keyboard closed");
                retired.set(connection);
            });
            awaitEditor(test, fixture);
            onMain(test, () -> {
                require(!retired.get().commitText("old generation", 1), "reopening cannot revive the old connection");
                require(fixture.connection().commitText("fresh", 1), "fresh input can resume after explicit reopen");
                checkText(fixture.take(), "fresh");
                require(fixture.packets.isEmpty(), "only fresh input reached the synthetic transport");
            });
        } finally {
            onMain(test, () -> {
                fixture.keyboard.setEnabled(false);
                fixture.dialog.dismiss();
            });
        }
    }

    @TargetApi(33)
    private static void checkModern(InputConnection connection, Fixture fixture) {
        require(connection.setComposingText("少", 1, null) && fixture.packets.isEmpty()
                        && connection.commitText("少年", 1, null),
                "modern IME overloads use the same local composition boundary");
        checkText(fixture.take(), "少年");
    }

    private static void awaitEditor(Instrumentation test, Fixture fixture) {
        long end = SystemClock.uptimeMillis() + 4_000;
        while (SystemClock.uptimeMillis() < end) {
            AtomicReference<Boolean> ready = new AtomicReference<>(false);
            onMain(test, () -> {
                fixture.keyboard.show();
                ready.set(fixture.editor.isFocused() && fixture.editor.hasWindowFocus());
            });
            if (ready.get()) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError("fixture keyboard did not get window focus");
    }

    private static void onMain(Instrumentation test, Runnable body) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { body.run(); } catch (Throwable problem) { failure.set(problem); }
        });
        if (failure.get() != null) throw new AssertionError("screen keyboard fixture", failure.get());
    }

    private static <T extends View> T find(View root, Class<T> type, String text) {
        if (type.isInstance(root) && (text == null || text.contentEquals(((TextView) root).getText()))) {
            return type.cast(root);
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = find(group.getChildAt(i), type, text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void checkText(JSONObject packet, String expected) {
        JSONObject text = packet == null ? null : packet.optJSONObject("text");
        require(text != null && expected.equals(text.optString("text")) && "PASTE_APP".equals(text.optString("paste"))
                        && !packet.has("key"),
                "text packet contains the exact Unicode and the explicit paste mode");
    }

    private static void checkNamed(JSONObject packet, String name) {
        JSONObject key = packet.optJSONObject("key");
        require(key != null && ("NAMED_KEY_" + name).equals(key.optString("key")) && !key.has("character"),
                "named key has the expected protocol enum");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Fixture {
        final List<JSONObject> packets = new ArrayList<>();
        final ScreenKeyboard keyboard;
        final EditText editor;
        final Dialog dialog;

        Fixture(Activity activity) {
            keyboard = new ScreenKeyboard(activity, packets::add);
            editor = find(keyboard.view(), EditText.class, null);
            require(editor != null, "keyboard has a focusable editor");
            dialog = new Dialog(activity);
            dialog.setContentView(keyboard.view());
        }

        InputConnection connection() {
            InputConnection connection = editor.onCreateInputConnection(new EditorInfo());
            require(connection != null, "focused editor creates a connection");
            return connection;
        }

        JSONObject take() {
            require(!packets.isEmpty(), "expected one input packet");
            return packets.remove(0);
        }
    }
}
