package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Mounts the real viewer with synthetic video, machine state and a recording transport. */
final class ScreenViewerInstrumentation {
    private static final String OWNER = "o_fixture_read_only", MACHINE = "m_fixture_android_screen";

    static void run(Instrumentation test, Activity activity) throws Exception {
        check(test, activity, false);
        check(test, activity, true);
    }

    private static void check(Instrumentation test, Activity activity, boolean interactive) throws Exception {
        var wire = new FixtureTransport();
        var opened = new AtomicReference<ScreenViewer>();
        var window = new AtomicReference<Dialog>();
        var identity = new AtomicReference<DeviceSigner>();
        try {
            onMain(test, () -> {
                DeviceSigner signer = new DeviceSigner(activity);
                identity.set(signer);
                ScreenViewer viewer = new ScreenViewer(activity, signer, OWNER, MACHINE, "Fixture display",
                        interactive, () -> {}, wire);
                opened.set(viewer);
                Dialog dialog = new Dialog(activity);
                window.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(viewer.view());
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            });
            ScreenViewer viewer = opened.get();
            AtomicReference<SurfaceView> target = new AtomicReference<>();
            expectUi(test, () -> {
                View screen = find(viewer.view(), view -> view instanceof SurfaceView);
                if (!(screen instanceof SurfaceView surface) || surface.getWidth() <= 0 || surface.getHeight() <= 0
                        || !surface.getHolder().getSurface().isValid()) return false;
                target.set(surface);
                return true;
            }, "the fixture surface");
            SurfaceView picture = target.get();
            var canvasRef = new AtomicReference<View>();
            onMain(test, () -> canvasRef.set((View) picture.getParent()));
            View canvas = canvasRef.get();
            onMain(test, viewer::start);
            expectUi(test, () -> wire.opened.get(), "the synthetic reader");
            require(OWNER.equals(wire.owner) && MACHINE.equals(wire.machine) && wire.interactive == interactive,
                    "The viewer did not open the exact chosen machine and role.");

            wire.status('p', "{\"phase\":\"connected\",\"path\":\"relay\"}");
            wire.status('f', "{\"width\":" + ScreenCodecTests.WIDTH + ",\"height\":" + ScreenCodecTests.HEIGHT + "}");
            wire.status('e', "{\"error\":\"\",\"canControl\":true}");
            // Even a control-ready host cannot receive input before the app renders a picture.
            expectUi(test, () -> wire.afterDispatch()
                            && text(viewer.view(), "Waiting for the first picture…", "正在等待第一帧画面…"),
                    "the waiting-for-picture state");
            tap(test, canvas);
            require(wire.inputs.isEmpty() && !wire.active.get(), "Input escaped before the first decoded frame.");

            if (interactive) wire.status('e', "{\"error\":\"\",\"canControl\":false}");
            wire.video();
            if (interactive) {
                expectUi(test, () -> text(viewer.view(), "The computer currently allows viewing only.", "这台电脑当前只允许查看。"),
                        "a decoded picture without host control");
                tap(test, canvas);
                require(wire.inputs.isEmpty() && !wire.active.get(), "A decoded picture alone enabled control.");
                wire.status('e', "{\"error\":\"\",\"canControl\":true}");
                expectUi(test, () -> wire.active.get() && control(viewer.view(), "Keyboard", "键盘")
                                && fitted(picture),
                        "control after a decoded frame and current permission");
                tap(test, canvas);
                expectUi(test, () -> wire.inputs.size() >= 2, "a touch routed to the explicitly interactive transport");
                JSONObject pressed = new JSONObject(new String(wire.inputs.get(0), StandardCharsets.UTF_8)).getJSONObject("button");
                JSONObject released = new JSONObject(new String(wire.inputs.get(1), StandardCharsets.UTF_8)).getJSONObject("button");
                require(wire.inputs.size() == 2 && "MOUSE_BUTTON_LEFT".equals(pressed.optString("button"))
                                && "MOUSE_BUTTON_LEFT".equals(released.optString("button"))
                                && pressed.optBoolean("down") && !released.optBoolean("down", true),
                        "A touch did not send one left button press and release.");

                checkTrackpadAndViewport(test, viewer.view(), canvas, picture, wire);
                int beforeClipboard = wire.inputs.size();
                wire.status('x', "{\"text\":\"Synthetic remote clipboard\"}");
                expectUi(test, wire::afterDispatch, "the synthetic clipboard event");
                onMain(test, () -> {
                    View clipboard = find(viewer.view(), view -> label(view, "Clipboard", "剪贴板"));
                    require(clipboard != null && clipboard.performClick(), "The clipboard action could not open.");
                });
                expectUi(test, () -> shownText("Copy computer clipboard to phone", "将电脑剪贴板复制到手机"),
                        "an explicit clipboard copy action");
                require(wire.inputs.size() == beforeClipboard, "The clipboard action sent input without choosing an operation.");

                wire.status('e', "{\"error\":\"\",\"canControl\":false}");
                expectUi(test, () -> !wire.active.get() && !control(viewer.view(), "Keyboard", "键盘")
                        && !control(viewer.view(), "Clipboard", "剪贴板")
                        && !shownText("Remote desktop clipboard", "远程桌面剪贴板"), "the host to revoke control");
                int before = wire.inputs.size();
                tap(test, canvas);
                require(wire.inputs.size() == before, "A gesture after permission loss reached the host.");
                wire.status('e', "{\"error\":\"\",\"canControl\":true}");
                expectUi(test, () -> wire.active.get(), "restored machine permission");
                onMain(test, () -> viewer.visible(false));
                expectUi(test, () -> !wire.active.get() && wire.closed.get(), "a backgrounded viewer to release control");
            } else {
                expectUi(test, () -> text(viewer.view(), "Viewing through the relay", "正在经中继查看"),
                        "the first view-only picture");
                tap(test, canvas);
                checkPan(test, viewer.view(), canvas, picture, wire);
                require(wire.inputs.isEmpty() && !wire.active.get()
                                && wire.gates.stream().noneMatch(Boolean::booleanValue),
                        "Host capability silently promoted a view-only session to control.");
                onMain(test, () -> require(!control(viewer.view(), "Keyboard", "键盘")
                                && !control(viewer.view(), "Clipboard", "剪贴板"),
                        "View-only mode has an enabled control."));
            }
        } finally {
            onMain(test, () -> {
                if (opened.get() != null) opened.get().close();
                if (window.get() != null) window.get().dismiss();
                if (identity.get() != null) identity.get().close();
            });
            wire.close(1);
        }
    }

    private static void checkTrackpadAndViewport(Instrumentation test, View root, View canvas, SurfaceView picture,
                                                  FixtureTransport wire) throws Exception {
        int direct = wire.inputs.size();
        click(test, root, "Trackpad", "触控板");
        expectUi(test, () -> wire.inputs.size() > direct, "the explicit trackpad pointer policy");
        require(wire.inputs.size() == direct + 1
                        && !wire.event(direct).getJSONObject("showPointer").optBoolean("shown", true),
                "Trackpad selection did not explicitly hide the host pointer.");

        int beforeMove = wire.inputs.size();
        swipe(test, canvas);
        expectUi(test, () -> wire.inputs.size() > beforeMove, "a relative trackpad movement");
        JSONObject move = wire.event(wire.inputs.size() - 1).getJSONObject("move");
        require(move.getDouble("x") > .5 && move.getDouble("x") <= 1 && Math.abs(move.getDouble("y") - .5) < .01,
                "Trackpad swiping did not move the cursor relative to its center.");
        int before = wire.inputs.size();
        tap(test, canvas);
        expectUi(test, () -> wire.inputs.size() >= before + 2, "a trackpad click at the current cursor");
        JSONObject down = wire.event(before).getJSONObject("button");
        JSONObject up = wire.event(before + 1).getJSONObject("button");
        require(wire.inputs.size() == before + 2 && down.getBoolean("down") && !up.getBoolean("down")
                        && Math.abs(down.getDouble("x") - move.getDouble("x")) < .001
                        && Math.abs(up.getDouble("x") - move.getDouble("x")) < .001,
                "Trackpad tapping did not click and release at the cursor rather than under the finger.");

        checkPan(test, root, canvas, picture, wire);
        click(test, root, "Direct touch", "直接触控");
        boolean restored = false;
        for (int i = before + 2; i < wire.inputs.size(); i++) {
            JSONObject state = wire.event(i).optJSONObject("showPointer");
            restored |= state != null && state.optBoolean("shown");
        }
        require(restored, "Returning to Direct touch did not restore the host pointer.");
    }

    private static void checkPan(Instrumentation test, View root, View canvas, SurfaceView picture, FixtureTransport wire) {
        click(test, root, "Pan view", "平移画面");
        int beforePan = wire.inputs.size();
        zoomIn(test, canvas);
        expectUi(test, () -> picture.getScaleX() > 1.1f && picture.getScaleY() > 1.1f,
                "the native picture to zoom from a pinch");
        var horizontal = new AtomicBoolean();
        var offset = new AtomicReference<Float>();
        onMain(test, () -> {
            horizontal.set(picture.getWidth() * picture.getScaleX() - canvas.getWidth() > 8);
            offset.set(horizontal.get() ? picture.getTranslationX() : picture.getTranslationY());
        });
        swipe(test, canvas, horizontal.get());
        expectUi(test, () -> (horizontal.get() ? picture.getTranslationX() : picture.getTranslationY()) > offset.get() + 2f,
                "the zoomed picture to pan independently of the remote mouse");
        require(wire.inputs.size() == beforePan, "A viewport gesture reached the remote input transport.");
        click(test, root, "Fit screen", "适合屏幕");
        expectUi(test, () -> Math.abs(picture.getScaleX() - 1) < .01 && Math.abs(picture.getScaleY() - 1) < .01
                        && Math.abs(picture.getTranslationX()) < 1 && Math.abs(picture.getTranslationY()) < 1,
                "Fit screen to restore the original framing");
        require(wire.inputs.size() == beforePan, "Resetting the viewport sent remote input.");
    }

    private static void click(Instrumentation test, View root, String en, String zh) {
        onMain(test, () -> {
            View action = find(root, view -> view.isShown() && view.isEnabled() && label(view, en, zh));
            require(action != null && action.performClick(), "Could not open the viewer action: " + en);
        });
    }

    private static boolean control(View root, String en, String zh) {
        return find(root, view -> view.isShown() && view.isEnabled() && label(view, en, zh)) != null;
    }

    private static boolean fitted(SurfaceView surface) {
        return Math.abs((long) surface.getWidth() * ScreenCodecTests.HEIGHT
                - (long) surface.getHeight() * ScreenCodecTests.WIDTH) <= Math.max(ScreenCodecTests.WIDTH, ScreenCodecTests.HEIGHT);
    }

    private static boolean text(View root, String en, String zh) {
        return find(root, view -> view.isShown() && label(view, en, zh)) != null;
    }

    private static boolean shownText(String en, String zh) {
        return WindowInspector.getGlobalWindowViews().stream().anyMatch(window -> text(window, en, zh));
    }

    private static boolean label(View view, String en, String zh) {
        return view instanceof TextView value && (en.contentEquals(value.getText()) || zh.contentEquals(value.getText()));
    }

    private static View find(View root, Predicate<View> test) {
        if (test.test(root)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), test);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void tap(Instrumentation test, View target) {
        onMain(test, () -> {
            long start = SystemClock.uptimeMillis() - 20;
            float x = target.getWidth() / 2f, y = target.getHeight() / 2f;
            gesture(target, start, 0, MotionEvent.ACTION_DOWN, x, y);
            gesture(target, start, 15, MotionEvent.ACTION_UP, x, y);
        });
    }

    private static void swipe(Instrumentation test, View target) {
        swipe(test, target, true);
    }

    private static void swipe(Instrumentation test, View target, boolean horizontal) {
        onMain(test, () -> {
            long start = SystemClock.uptimeMillis() - 100;
            float x = target.getWidth() / 2f, y = target.getHeight() / 2f;
            float dx = horizontal ? target.getWidth() * .15f : 0;
            float dy = horizontal ? 0 : target.getHeight() * .15f;
            gesture(target, start, 0, MotionEvent.ACTION_DOWN, x, y);
            gesture(target, start, 40, MotionEvent.ACTION_MOVE, x + dx, y + dy);
            gesture(target, start, 80, MotionEvent.ACTION_UP, x + dx, y + dy);
        });
    }

    private static void zoomIn(Instrumentation test, View target) {
        onMain(test, () -> {
            long start = SystemClock.uptimeMillis() - 120;
            float x = target.getWidth() / 2f, y = target.getHeight() / 2f;
            float spread = Math.min(target.getWidth(), target.getHeight()) * .10f;
            gesture(target, start, 0, MotionEvent.ACTION_DOWN, x - spread, y);
            gesture(target, start, 10, secondPointer(MotionEvent.ACTION_POINTER_DOWN), x - spread, y, x + spread, y);
            gesture(target, start, 35, MotionEvent.ACTION_MOVE, x - spread * 1.5f, y, x + spread * 1.5f, y);
            gesture(target, start, 60, MotionEvent.ACTION_MOVE, x - spread * 2.4f, y, x + spread * 2.4f, y);
            gesture(target, start, 80, secondPointer(MotionEvent.ACTION_POINTER_UP),
                    x - spread * 2.4f, y, x + spread * 2.4f, y);
            gesture(target, start, 100, MotionEvent.ACTION_UP, x - spread * 2.4f, y);
        });
    }

    private static int secondPointer(int action) {
        return action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    }

    private static void gesture(View target, long start, long elapsed, int action, float... xy) {
        int count = xy.length / 2;
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] position = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            position[i] = new MotionEvent.PointerCoords();
            position[i].x = xy[2 * i];
            position[i].y = xy[2 * i + 1];
            position[i].pressure = position[i].size = 1;
        }
        MotionEvent event = MotionEvent.obtain(start, start + elapsed, action, count, properties, position,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            target.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private static void expectUi(Instrumentation test, BooleanSupplier condition, String description) {
        long until = SystemClock.uptimeMillis() + 12000;
        AtomicBoolean reached = new AtomicBoolean();
        do {
            onMain(test, () -> reached.set(condition.getAsBoolean()));
            if (reached.get()) return;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < until);
        throw new AssertionError("Timed out waiting for " + description);
    }

    private static void onMain(Instrumentation test, Runnable work) {
        var failure = new AtomicReference<Throwable>();
        test.runOnMainSync(() -> {
            try { work.run(); }
            catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError(failure.get().getMessage(), failure.get());
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static final class FixtureTransport implements ScreenViewer.Transport {
        final BlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
        final CopyOnWriteArrayList<byte[]> inputs = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<Boolean> gates = new CopyOnWriteArrayList<>();
        final AtomicBoolean opened = new AtomicBoolean(), active = new AtomicBoolean(), closed = new AtomicBoolean();
        final AtomicInteger reads = new AtomicInteger(), queued = new AtomicInteger();
        boolean interactive;
        String owner, machine;

        @Override public long open(String owner, String machine, boolean interactive) {
            this.owner = owner;
            this.machine = machine;
            this.interactive = interactive;
            opened.set(true);
            return 1;
        }

        @Override public byte[] next(long handle) {
            reads.incrementAndGet();
            try {
                byte[] packet = frames.take();
                return packet.length == 0 ? null : packet;
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override public void close(long handle) {
            if (closed.compareAndSet(false, true)) frames.add(new byte[0]);
        }

        @Override public void keyframe(long handle) {}

        @Override public boolean send(long handle, byte[] input) {
            inputs.add(input.clone());
            return true;
        }

        @Override public void inputActive(long handle, boolean value) {
            active.set(value);
            gates.add(value);
        }

        boolean afterDispatch() { return reads.get() > queued.get(); }

        JSONObject event(int index) throws org.json.JSONException {
            return new JSONObject(new String(inputs.get(index), StandardCharsets.UTF_8));
        }

        void status(char type, String json) {
            byte[] payload = json.getBytes(StandardCharsets.UTF_8);
            byte[] frame = new byte[1 + payload.length];
            frame[0] = (byte) type;
            System.arraycopy(payload, 0, frame, 1, payload.length);
            queued.incrementAndGet();
            frames.add(frame);
        }

        void video() {
            byte[] payload = ScreenCodecTests.keyframe(ScreenCodecTests.WIDTH, ScreenCodecTests.HEIGHT);
            byte[] frame = new byte[10 + payload.length];
            frame[0] = 'v';
            frame[1] = 1;
            System.arraycopy(payload, 0, frame, 10, payload.length);
            queued.incrementAndGet();
            frames.add(frame);
        }
    }
}
