package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.Selection;
import android.text.Spannable;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerSwipeReplyInstrumentation {
    private HerSwipeReplyInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        Fixture[] mounted = {null};
        try {
            onMain(test, () -> mounted[0] = new Fixture(activity));
            long ready = SystemClock.uptimeMillis() + 2500;
            boolean[] measured = {false};
            do {
                onMain(test, () -> measured[0] = mounted[0].row.getWidth() > mounted[0].ui.dp(152)
                        && mounted[0].scroll.getHeight() > mounted[0].ui.dp(150));
                if (!measured[0]) SystemClock.sleep(20);
            } while (!measured[0] && SystemClock.uptimeMillis() < ready);
            require(measured[0], "Swipe reply transcript was not laid out.");
            onMain(test, mounted[0]::verify);
        } finally {
            onMain(test, () -> { if (mounted[0] != null) mounted[0].dialog.dismiss(); });
        }
    }

    private static final class Fixture {
        final HermeshUi ui;
        final AlertDialog dialog;
        final ScrollView scroll;
        final LinearLayout bubble, preview;
        final TextView words;
        final HerSwipeReply row;
        final HerReplyDraft.Target target =
                new HerReplyDraft.Target("owner", "phone", "machine", "", "bot", "", "conversation");
        final HerReplyDraft.Message message = HerReplyDraft.own("mes_42", "Bring the whole text into the reply.");
        HerReplyDraft.Target current = target;
        HerReplyDraft.Selection quoted;
        int replies;
        float x, y;
        long down;

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            preview = ui.column();
            bubble = ui.card(SURFACE, FAINT, 13);
            words = ui.text(message.words(), 15, INK, false);
            words.setTextIsSelectable(true);
            HerReplyDraft.installSelection(words, ui, message, () -> current,
                    picked -> quote(picked), ignored -> {});
            ui.add(bubble, words, MATCH, 55);
            row = new HerSwipeReply(ui, bubble, () -> words.hasSelection() ? null : current, () -> quote(""));
            LinearLayout transcript = ui.column();
            ui.space(transcript, 96);
            ui.add(transcript, row, MATCH, WRAP);
            ui.space(transcript, 650);
            scroll = new ScrollView(activity);
            scroll.addView(transcript);
            LinearLayout body = ui.column();
            ui.add(body, scroll, MATCH, 270);
            ui.add(body, preview, MATCH, WRAP);
            dialog = new AlertDialog.Builder(activity).setTitle("Swipe reply fixture").setView(body).show();
        }

        void quote(String excerpt) {
            replies++;
            quoted = HerReplyDraft.selection(current, message, excerpt);
            ui.add(preview, HerReplyDraft.panel(ui, quoted.quote()), MATCH, WRAP);
        }

        void verify() {
            begin();
            move(45, 0);
            release(45, 0);
            require(replies == 0, "A short swipe replied.");

            begin();
            move(95, 0);
            require(bubble.getTranslationX() < 0 && row.getChildAt(1).isShown() && replies == 0,
                    "The bubble did not move, or replied before release.");
            move(26, 0);
            release(26, 0);
            require(replies == 0 && !row.getChildAt(1).isShown(), "Backing off left a reply armed.");

            begin();
            move(95, 0);
            emit(MotionEvent.ACTION_CANCEL, 95, 0, 35);
            require(replies == 0, "A cancelled gesture replied.");

            begin();
            move(95, 0);
            current = new HerReplyDraft.Target("owner", "phone", "different-machine", "", "bot", "", "conversation");
            release(95, 0);
            require(replies == 0, "A changed signed scope received a reply.");
            current = target;

            begin();
            move(95, 0);
            extraPointer();
            release(95, 0);
            require(replies == 0, "A second finger replied.");

            require(words.isTextSelectable() && words.getText() instanceof Spannable,
                    "The normal selectable text was replaced.");
            Spannable text = (Spannable) words.getText();
            Selection.setSelection(text, 0, 4);
            begin();
            move(95, 0);
            release(95, 0);
            require(replies == 0, "A drag over an existing text selection replied.");
            Selection.removeSelection(text);
            begin(SystemClock.uptimeMillis() - ViewConfiguration.getLongPressTimeout() - 75);
            emit(MotionEvent.ACTION_MOVE, 95, 0, ViewConfiguration.getLongPressTimeout() + 25);
            emit(MotionEvent.ACTION_CANCEL, 95, 0, ViewConfiguration.getLongPressTimeout() + 30);
            require(replies == 0 && !row.getChildAt(1).isShown(), "A slow text hold was stolen by a swipe.");

            begin();
            move(0, -38);
            emit(MotionEvent.ACTION_MOVE, 0, -79, 34);
            emit(MotionEvent.ACTION_CANCEL, 0, -79, 40);
            require(replies == 0 && scroll.getScrollY() > 0, "A vertical gesture did not scroll the transcript.");

            scroll.scrollTo(0, 0);
            begin();
            move(-24, 0);
            emit(MotionEvent.ACTION_MOVE, 95, 0, 28);
            release(95, 0);
            require(replies == 0, "A gesture that started right turned into a reply.");

            begin();
            move(95, 0);
            release(95, 0);
            require(replies == 1 && preview.getChildCount() == 1 && quoted != null && quoted.target().equals(target)
                            && quoted.quote().ref().equals(message.ref()) && quoted.quote().text().equals(message.words())
                            && quoted.quote().own() && !quoted.quote().partial() && quoted.excerpt().isEmpty(),
                    "A completed swipe did not add exactly the whole source message to the current reply draft.");
        }

        void begin() { begin(SystemClock.uptimeMillis() - 60); }

        void begin(long time) {
            x = row.getWidth() * 0.72f;
            y = row.getTop() - scroll.getScrollY() + row.getHeight() / 2f;
            down = time;
            require(emit(MotionEvent.ACTION_DOWN, 0, 0, 0), "The message did not receive the touch.");
        }

        void move(int left, int along) { emit(MotionEvent.ACTION_MOVE, left, along, 20); }
        void release(int left, int along) { emit(MotionEvent.ACTION_UP, left, along, 40); }

        boolean emit(int action, int left, int along, int delay) {
            MotionEvent event = MotionEvent.obtain(down, down + delay, action, x - ui.dp(left), y + ui.dp(along), 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { return scroll.dispatchTouchEvent(event); }
            finally { event.recycle(); }
        }

        void extraPointer() {
            MotionEvent.PointerProperties[] properties = {new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties()};
            MotionEvent.PointerCoords[] coordinates = {new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords()};
            for (int i = 0; i < 2; i++) {
                properties[i].id = i;
                properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                coordinates[i].x = x - ui.dp(95 - i * 8);
                coordinates[i].y = y;
                coordinates[i].pressure = coordinates[i].size = 1;
            }
            for (int action : new int[]{MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP}) {
                MotionEvent event = MotionEvent.obtain(down, down + 29,
                        action | 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT, 2, properties, coordinates,
                        0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                try { scroll.dispatchTouchEvent(event); }
                finally { event.recycle(); }
            }
        }
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
