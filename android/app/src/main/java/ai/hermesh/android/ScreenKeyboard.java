package ai.hermesh.android;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.TextAttribute;
import android.view.textclassifier.TextClassifier;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Input is accepted only by the focused field during the owner's explicit keyboard mode. */
final class ScreenKeyboard {
    private static final int MAX_TEXT_BYTES = 60_000;
    private static final int COMMAND = 1, OPTION = 2, CONTROL = 4, SHIFT = 8;

    private final HermeshUi ui;
    private final Consumer<JSONObject> send;
    private final InputMethodManager ime;
    private final LinearLayout view;
    private final RemoteEditor field;
    private final TextView message;
    private final TextView[] toggles = new TextView[4];
    private boolean enabled, showing;
    private int generation, armed, dead;
    private KeyEvent lastHandled;

    ScreenKeyboard(Activity activity, Consumer<JSONObject> send) {
        ui = new HermeshUi(activity);
        this.send = send;
        ime = activity.getSystemService(InputMethodManager.class);
        view = ui.column();
        view.setVisibility(View.GONE);
        field = new RemoteEditor(activity);
        field.setHint(ui.t("Type on the remote computer", "在远程电脑上输入"));
        field.setContentDescription(ui.t("Remote keyboard input", "远程键盘输入"));
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setSingleLine(false);
        field.setMaxLines(2);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_TEXT_BYTES)});
        field.setImeOptions(EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setTextClassifier(TextClassifier.NO_OP);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        field.setLongClickable(false);
        ui.add(view, field, MATCH, WRAP);

        LinearLayout keys = ui.row();
        addKey(keys, ui.t("Hide", "收起"), ui.t("Hide remote keyboard", "收起远程键盘"), this::hide);
        addKey(keys, "Esc", "Escape", () -> pressNamed("ESCAPE", 0));
        addKey(keys, "Tab", "Tab", () -> pressNamed("TAB", 0));
        addModifier(keys, 0, "Meta", ui.t("Command or Super", "Command 或 Super"));
        addModifier(keys, 1, "Alt", ui.t("Alt or Option", "Alt 或 Option"));
        addModifier(keys, 2, "Ctrl", ui.t("Control", "控制键"));
        addModifier(keys, 3, "Shift", ui.t("Shift", "Shift 键"));
        addKey(keys, "←", ui.t("Left arrow", "左方向键"), () -> pressNamed("LEFT", 0));
        addKey(keys, "↓", ui.t("Down arrow", "下方向键"), () -> pressNamed("DOWN", 0));
        addKey(keys, "↑", ui.t("Up arrow", "上方向键"), () -> pressNamed("UP", 0));
        addKey(keys, "→", ui.t("Right arrow", "右方向键"), () -> pressNamed("RIGHT", 0));
        HorizontalScrollView bar = new HorizontalScrollView(activity);
        bar.setHorizontalScrollBarEnabled(false);
        bar.addView(keys);
        ui.add(view, bar, MATCH, WRAP);
        message = ui.text("", 13, MUTED, false);
        message.setVisibility(View.GONE);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(view, message, MATCH, WRAP);
    }

    View view() { return view; }
    boolean isShowing() { return showing; }

    void setEnabled(boolean allowed) {
        enabled = allowed;
        if (!allowed) hide();
    }

    void show() {
        if (!enabled || showing || !view.isAttachedToWindow()) return;
        showing = true;
        resetInput();
        view.setVisibility(View.VISIBLE);
        field.requestFocus();
        int epoch = generation;
        field.post(() -> {
            if (ime != null && current(epoch)) ime.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    void hide() {
        if (!showing) return;
        showing = false; // Retire the connection before the IME finishes or closes its old composition.
        resetInput();
        if (ime != null && field.getWindowToken() != null) ime.hideSoftInputFromWindow(field.getWindowToken(), 0);
        field.clearFocus();
        view.setVisibility(View.GONE);
    }

    private boolean active() {
        return enabled && showing && field.isFocused() && field.hasWindowFocus() && field.isAttachedToWindow();
    }

    private boolean current(int epoch) { return epoch == generation && active(); }

    private void resetInput() {
        generation++;
        dead = 0;
        lastHandled = null;
        setArmed(0);
        clearText();
        showMessage("");
    }

    private void clearText() {
        Editable text = field.getText();
        BaseInputConnection.removeComposingSpans(text);
        if (text.length() != 0) text.clear();
    }

    private void showMessage(String text) {
        message.setText(text);
        message.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private TextView addKey(LinearLayout keys, String title, String label, Runnable action) {
        TextView button = ui.action(title, false, action);
        button.setFocusable(false); // Keep the IME connected to the field when a touch key is pressed.
        button.setContentDescription(label);
        ui.add(keys, button, WRAP, WRAP);
        ui.add(keys, new View(view.getContext()), ui.dp(4), 1);
        return button;
    }

    private void addModifier(LinearLayout keys, int index, String title, String label) {
        toggles[index] = addKey(keys, title, label, () -> {
            if (active()) setArmed(armed ^ (1 << index));
        });
    }

    private void setArmed(int next) {
        armed = next;
        for (int i = 0; i < toggles.length; i++) {
            boolean selected = (next & (1 << i)) != 0;
            toggles[i].setSelected(selected);
            toggles[i].setTextColor(ui.color(selected ? BLUE_INK : INK));
            toggles[i].setStateDescription(selected ? ui.t("Armed for the next key", "对下一个按键生效") : null);
            toggles[i].setAlpha(selected ? 1 : .68f);
        }
    }

    private boolean commit(CharSequence offered) {
        if (!active() || offered == null || offered.length() > MAX_TEXT_BYTES) return false;
        String text = offered.toString();
        clearText();
        dead = 0;
        showMessage("");
        if (text.isEmpty()) return true;
        if ("\n".equals(text) || "\r".equals(text) || "\r\n".equals(text)) return pressNamed("RETURN", 0);
        if ("\t".equals(text)) return pressNamed("TAB", 0);
        if (armed != 0) {
            if (" ".equals(text)) return pressNamed("SPACE", 0);
            String character = text.length() == 1 ? shortcutChar(text.charAt(0)) : "";
            if (character.isEmpty()) {
                showMessage(ui.t("A shortcut needs one supported key.", "快捷键需要一个受支持的按键。"));
                return false;
            }
            return pressKey("", character, 0);
        }
        JSONObject packet = textInput(text);
        if (packet == null) {
            showMessage(ui.t("This text is too long or includes unsupported control characters.",
                    "这段文字过长或包含不支持的控制字符。"));
            return false;
        }
        send.accept(packet);
        return true;
    }

    private boolean finish() {
        return active() && (field.length() == 0 || commit(field.getText()));
    }

    private boolean pressNamed(String key, int mods) {
        if (!active()) return false;
        if (field.length() != 0) {
            if ("ESCAPE".equals(key)) clearText();
            if ("RETURN".equals(key)) return finish();
            return true;
        }
        if (dead != 0 && ("BACKSPACE".equals(key) || "ESCAPE".equals(key))) {
            dead = 0;
            return true;
        }
        return pressKey(key, "", mods);
    }

    private boolean pressKey(String key, String character, int mods) {
        if (!active()) return false;
        int combined = armed | mods;
        setArmed(0);
        dead = 0;
        showMessage("");
        send.accept(keyInput(key, character, combined));
        return true;
    }

    private boolean hardware(KeyEvent event) {
        if (!active() || event.getAction() != KeyEvent.ACTION_DOWN) return false;
        int code = event.getKeyCode();
        if (KeyEvent.isModifierKey(code)) return true;
        // Framework shortcut dispatch and regular dispatch may carry the same down event.
        if (lastHandled != null && event.getKeyCode() == lastHandled.getKeyCode()
                && event.getDeviceId() == lastHandled.getDeviceId() && event.getDownTime() == lastHandled.getDownTime()
                && event.getEventTime() == lastHandled.getEventTime() && event.getRepeatCount() == lastHandled.getRepeatCount()) {
            return true;
        }
        boolean handled = hardwareDown(event, code);
        if (handled) lastHandled = event;
        return handled;
    }

    private boolean hardwareDown(KeyEvent event, int code) {
        int mods = (event.isMetaPressed() ? COMMAND : 0) | (event.isAltPressed() ? OPTION : 0)
                | (event.isCtrlPressed() ? CONTROL : 0) | (event.isShiftPressed() ? SHIFT : 0);
        String named = namedKey(code);
        if (!named.isEmpty()) return pressNamed(named, mods);
        if (field.length() != 0) return false; // Let the IME edit its active composition.
        int unicode = event.getUnicodeChar();
        int altCtrl = KeyEvent.META_ALT_MASK | KeyEvent.META_CTRL_MASK;
        boolean altGraph = (event.getMetaState() & KeyEvent.META_ALT_RIGHT_ON) != 0 && !event.isMetaPressed()
                && unicode >= ' ' && unicode != event.getUnicodeChar(event.getMetaState() & ~altCtrl);
        if (armed != 0 || (mods & (COMMAND | OPTION | CONTROL)) != 0 && !altGraph) {
            String shortcut = shortcutKey(code);
            return shortcut.isEmpty() ? false : pressKey("", shortcut, mods);
        }
        if ((unicode & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            dead = unicode & KeyCharacterMap.COMBINING_ACCENT_MASK;
            return true;
        }
        if (!Character.isValidCodePoint(unicode) || Character.isISOControl(unicode)) return false;
        String text = new String(Character.toChars(unicode));
        if (dead != 0) {
            int combined = KeyCharacterMap.getDeadChar(dead, unicode);
            text = combined != 0 ? new String(Character.toChars(combined)) : new String(Character.toChars(dead)) + text;
        }
        return commit(text);
    }

    static JSONObject textInput(String text) {
        if (text.isEmpty() || text.length() > MAX_TEXT_BYTES) return null;
        for (int i = 0; i < text.length();) {
            int code = text.codePointAt(i);
            if ((code >= Character.MIN_SURROGATE && code <= Character.MAX_SURROGATE)
                    || (Character.isISOControl(code) && code != '\n' && code != '\r' && code != '\t')) return null;
            i += Character.charCount(code);
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) return null;
        return body("text", fields("text", text, "paste", "PASTE_APP"));
    }

    static JSONObject keyInput(String key, String character, int modifiers) {
        JSONObject value = fields(key.isEmpty() ? "character" : "key", key.isEmpty() ? character : "NAMED_KEY_" + key);
        if ((modifiers & COMMAND) != 0) put(value, "command", true);
        if ((modifiers & OPTION) != 0) put(value, "option", true);
        if ((modifiers & CONTROL) != 0) put(value, "control", true);
        if ((modifiers & SHIFT) != 0) put(value, "shift", true);
        return body("key", value);
    }

    static String namedKey(int code) {
        return switch (code) {
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "RETURN";
            case KeyEvent.KEYCODE_TAB -> "TAB";
            case KeyEvent.KEYCODE_SPACE -> "SPACE";
            case KeyEvent.KEYCODE_DEL -> "BACKSPACE";
            case KeyEvent.KEYCODE_ESCAPE -> "ESCAPE";
            case KeyEvent.KEYCODE_DPAD_LEFT -> "LEFT";
            case KeyEvent.KEYCODE_DPAD_RIGHT -> "RIGHT";
            case KeyEvent.KEYCODE_DPAD_DOWN -> "DOWN";
            case KeyEvent.KEYCODE_DPAD_UP -> "UP";
            case KeyEvent.KEYCODE_FORWARD_DEL -> "DELETE";
            case KeyEvent.KEYCODE_MOVE_HOME -> "HOME";
            case KeyEvent.KEYCODE_MOVE_END -> "END";
            case KeyEvent.KEYCODE_PAGE_UP -> "PAGE_UP";
            case KeyEvent.KEYCODE_PAGE_DOWN -> "PAGE_DOWN";
            default -> "";
        };
    }

    private static String shortcutKey(int code) {
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) return String.valueOf((char) ('a' + code - KeyEvent.KEYCODE_A));
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) return String.valueOf((char) ('0' + code - KeyEvent.KEYCODE_0));
        return switch (code) {
            case KeyEvent.KEYCODE_COMMA -> ",";
            case KeyEvent.KEYCODE_PERIOD -> ".";
            case KeyEvent.KEYCODE_GRAVE -> "`";
            case KeyEvent.KEYCODE_MINUS -> "-";
            case KeyEvent.KEYCODE_EQUALS -> "=";
            case KeyEvent.KEYCODE_LEFT_BRACKET -> "[";
            case KeyEvent.KEYCODE_RIGHT_BRACKET -> "]";
            case KeyEvent.KEYCODE_BACKSLASH -> "\\";
            case KeyEvent.KEYCODE_SEMICOLON -> ";";
            case KeyEvent.KEYCODE_APOSTROPHE -> "'";
            case KeyEvent.KEYCODE_SLASH -> "/";
            default -> "";
        };
    }

    private static String shortcutChar(char input) {
        char c = Character.toLowerCase(input);
        return ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || ",.`-=[]\\;'/".indexOf(c) >= 0)
                ? String.valueOf(c) : "";
    }

    private final class RemoteEditor extends EditText {
        RemoteEditor(Context context) { super(context); }

        @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (!active()) return null;
            InputConnection target = super.onCreateInputConnection(outAttrs);
            if (target == null) return null;
            if (Build.VERSION.SDK_INT >= 34) return new Connection34(target);
            if (Build.VERSION.SDK_INT >= 33) return new Connection33(target);
            return new Connection(target);
        }

        @Override public boolean onKeyDown(int code, KeyEvent event) {
            if (active() && length() != 0 && (code == KeyEvent.KEYCODE_DEL || code == KeyEvent.KEYCODE_FORWARD_DEL)) {
                return super.onKeyDown(code, event); // Local composition edits never become remote Backspace.
            }
            return hardware(event) || super.onKeyDown(code, event);
        }

        @Override public boolean onKeyShortcut(int code, KeyEvent event) {
            return hardware(event) || super.onKeyShortcut(code, event);
        }

        @Override public boolean onKeyPreIme(int code, KeyEvent event) {
            if (code != KeyEvent.KEYCODE_BACK || !active()) return super.onKeyPreIme(code, event);
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) hide();
            return true;
        }

        @Override protected void onFocusChanged(boolean focused, int direction, android.graphics.Rect previous) {
            super.onFocusChanged(focused, direction, previous);
            if (!focused && showing) resetInput();
        }

        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (!showing) return;
            if (!focused) resetInput();
            else if (ime != null && isFocused()) ime.restartInput(this);
        }

        @Override protected void onDetachedFromWindow() {
            if (showing) hide();
            super.onDetachedFromWindow();
        }

        @Override public boolean onTextContextMenuItem(int id) { return false; }
    }

    private class Connection extends InputConnectionWrapper {
        private final int epoch = generation;

        Connection(InputConnection target) { super(target, false); }
        boolean valid() { return current(epoch); }

        @Override public boolean setComposingText(CharSequence text, int cursor) {
            return valid() && text != null && text.length() <= MAX_TEXT_BYTES && super.setComposingText(text.toString(), cursor);
        }
        @Override public boolean setComposingRegion(int start, int end) { return valid() && super.setComposingRegion(start, end); }
        @Override public boolean setSelection(int start, int end) { return valid() && super.setSelection(start, end); }
        @Override public boolean commitText(CharSequence text, int cursor) { return valid() && commit(text); }
        @Override public boolean finishComposingText() { return valid() && finish(); }
        @Override public boolean commitCompletion(CompletionInfo info) {
            return valid() && info != null && commit(info.getText());
        }
        @Override public boolean commitCorrection(CorrectionInfo info) { return false; }
        @Override public boolean commitContent(InputContentInfo info, int flags, Bundle options) { return false; }
        @Override public boolean performPrivateCommand(String action, Bundle data) { return false; }
        @Override public boolean performContextMenuAction(int id) { return false; }
        @Override public boolean performEditorAction(int action) {
            return valid() && (action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_DONE
                    || action == EditorInfo.IME_NULL) && pressNamed("RETURN", 0);
        }
        @Override public boolean sendKeyEvent(KeyEvent event) {
            if (!valid() || event == null) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) return true;
            return hardware(event);
        }
        @Override public boolean deleteSurroundingText(int before, int after) {
            return valid() && (field.length() > 0 ? super.deleteSurroundingText(before, after) : removeRemote(before, after));
        }
        @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
            return valid() && (field.length() > 0 ? super.deleteSurroundingTextInCodePoints(before, after) : removeRemote(before, after));
        }
        @Override public void closeConnection() {
            if (valid()) clearText();
            super.closeConnection();
        }

        private boolean removeRemote(int before, int after) {
            if (before < 0 || after < 0 || before > 8 || after > 8 || before + after > 8) return false;
            for (int i = 0; i < before; i++) pressNamed("BACKSPACE", 0);
            for (int i = 0; i < after; i++) pressNamed("DELETE", 0);
            return true;
        }
    }

    @TargetApi(33)
    private class Connection33 extends Connection {
        Connection33(InputConnection target) { super(target); }
        @Override public boolean setComposingText(CharSequence text, int cursor, TextAttribute attributes) {
            return setComposingText(text, cursor);
        }
        @Override public boolean setComposingRegion(int start, int end, TextAttribute attributes) {
            return setComposingRegion(start, end);
        }
        @Override public boolean commitText(CharSequence text, int cursor, TextAttribute attributes) {
            return commitText(text, cursor);
        }
    }

    @TargetApi(34)
    private final class Connection34 extends Connection33 {
        Connection34(InputConnection target) { super(target); }
        @Override public boolean replaceText(int start, int end, CharSequence text, int cursor, TextAttribute attributes) {
            // The IME may replace the local draft; it cannot revise the remote app's text buffer by index.
            return start == 0 && end == field.length() && commitText(text, cursor);
        }
    }

    private static JSONObject body(String kind, JSONObject value) { return fields(kind, value); }

    private static JSONObject fields(Object... values) {
        JSONObject out = new JSONObject();
        for (int i = 0; i < values.length; i += 2) put(out, (String) values[i], values[i + 1]);
        return out;
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException error) { throw new IllegalArgumentException(error); }
    }
}
