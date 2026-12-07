package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PointF;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

/** A foreground takeover of the one tab named by a pending Her browser approval. */
final class HerLiveBrowser {
    record Target(String session, String tab, String label) {
        boolean valid() {
            return validId(session) && tab != null && (tab.isEmpty() || validId(tab));
        }
    }

    interface Result { void complete(JSONObject reply, String error); }

    interface Transport {
        void call(String method, JSONObject params, Result complete);
        default void close() {}
    }

    private static final int FRAME_LIMIT = 2 * 1024 * 1024;
    private final Activity activity;
    private final HermeshUi ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Sheet sheet;

    HerLiveBrowser(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
    }

    boolean show(Target target, Transport transport, BooleanSupplier current, Runnable done) {
        if (target == null || !target.valid() || activity.isFinishing()
                || activity.isDestroyed() || !current.getAsBoolean()) return false;
        dismiss();
        Sheet next = new Sheet(target, transport, current, done);
        sheet = next;
        try {
            next.show();
        } catch (WindowManager.BadTokenException ignored) {
            next.close();
            return false;
        }
        return true;
    }

    void frame(Target target, JSONObject params) {
        onMain(() -> {
            Sheet active = sheet;
            if (active != null && active.target == target && active.checkScope()) active.frame(params);
        });
    }

    void ended(Target target) {
        onMain(() -> {
            Sheet active = sheet;
            if (active != null && active.target == target && !active.stopping && !active.transportClosed) {
                active.close();
            }
        });
    }

    void update() {
        onMain(() -> { if (sheet != null) sheet.checkScope(); });
    }

    void dismiss() {
        onMain(() -> { if (sheet != null) sheet.close(); });
    }

    private void onMain(Runnable task) {
        if (Looper.myLooper() == main.getLooper()) task.run();
        else main.post(task);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private record Frame(String data, int width, int height, String url) {}

    private final class Sheet {
        private final Target target;
        private final Transport transport;
        private final BooleanSupplier current;
        private final Runnable done;
        private final Dialog dialog = new Dialog(activity, Appearance.dark(activity)
                ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        private final ExecutorService decoder = Executors.newSingleThreadExecutor();
        private final ImageView image = new ImageView(activity);
        private final TextView origin = ui.text("", 12, HermeshUi.MUTED, false);
        private final TextView status = ui.text("", 14, Color.WHITE, false);
        private final EditText input = ui.input(t("Type into focused field…", "向当前文本框输入…"), false);
        private final TextView doneButton = ui.action(t("Done", "完成"), false, this::finish);
        private final TextView send = ui.action(t("Send Text", "发送文字"), true, this::sendText);
        private final TextView backspace = ui.action(t("Backspace", "退格"), false, () -> key("Backspace"));
        private final TextView enter = ui.action(t("Enter", "回车"), false, () -> key("Enter"));
        private final int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        private Frame pending;
        private String activeTab;
        private int pageWidth, pageHeight, imageWidth, imageHeight;
        private boolean started, decoding, stopping, failed, busy, transportClosed;
        private boolean tracking, dragging;
        private float startX, startY, lastX, lastY;
        private long lastWheelAt;

        Sheet(Target target, Transport transport, BooleanSupplier current, Runnable done) {
            this.target = target;
            this.transport = transport;
            this.current = current;
            this.done = done;
            this.activeTab = target.tab();
        }

        void show() {
            String titleText = t("Remote Browser", "远程浏览器");
            LinearLayout root = ui.column();
            root.setBackgroundColor(ui.fill(HermeshUi.SURFACE));
            root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
            root.setFilterTouchesWhenObscured(true);
            root.setFocusableInTouchMode(true);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return WindowInsets.CONSUMED;
            });

            LinearLayout bar = ui.row();
            ui.pad(bar, 8, 4, 8, 4);
            TextView cancel = ui.action(t("Cancel", "取消"), false, this::close);
            cancel.setId(android.R.id.button2);
            doneButton.setId(android.R.id.button1);
            TextView title = ui.title(titleText, 16);
            title.setGravity(Gravity.CENTER);
            ui.limit(title, 2);
            ui.add(bar, cancel, WRAP, WRAP);
            ui.flex(bar, title);
            ui.add(bar, doneButton, WRAP, WRAP);
            ui.add(root, bar, MATCH, WRAP);

            origin.setBackgroundColor(ui.fill(HermeshUi.LIGHT));
            ui.limit(origin, 1);
            ui.pad(origin, 16, 8, 16, 8);
            origin.setText(displayOrigin(""));
            ui.add(root, origin, MATCH, WRAP);

            FrameLayout viewport = new FrameLayout(activity);
            viewport.setBackgroundColor(Color.BLACK);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setContentDescription(t("Remote browser preview", "远程浏览器预览"));
            image.setOnTouchListener(this::touch);
            viewport.addView(image, new FrameLayout.LayoutParams(MATCH, MATCH));
            status.setGravity(Gravity.CENTER);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.pad(status, 12, 12, 12, 12);
            viewport.addView(status, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER));
            ui.flex(root, viewport);

            LinearLayout composer = ui.column();
            ui.pad(composer, 8, 8, 8, 8);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setTransformationMethod(PasswordTransformationMethod.getInstance());
            input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(512)});
            input.setSaveEnabled(false);
            input.setLongClickable(false);
            input.setOnEditorActionListener((view, actionId, event) -> {
                if (actionId != EditorInfo.IME_ACTION_SEND) return false;
                sendText();
                return true;
            });
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    enable(send, ready() && !busy && s.length() != 0);
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            ui.add(composer, input, MATCH, WRAP);
            ui.space(composer, 6);
            LinearLayout controls = ui.row();
            ui.flex(controls, backspace);
            ui.space(controls, 6);
            ui.flex(controls, enter);
            ui.space(controls, 6);
            ui.flex(controls, send);
            ui.add(composer, controls, MATCH, WRAP);
            ui.add(root, composer, MATCH, WRAP);

            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(root);
            dialog.setTitle(titleText);
            dialog.setCanceledOnTouchOutside(false);
            dialog.setOnDismissListener(unused -> close());
            Window window = dialog.getWindow();
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            window.setDecorFitsSystemWindows(false);
            window.setBackgroundDrawable(new ColorDrawable(ui.fill(HermeshUi.SURFACE)));
            if (Build.VERSION.SDK_INT < 35) {
                window.setStatusBarColor(Color.TRANSPARENT);
                window.setNavigationBarColor(Color.TRANSPARENT);
            }
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            root.requestFocus();
            renderControls();
            status.setText(t("Connecting to remote page…", "正在连接远程页面…"));
            dialog.show();
            window.setLayout(MATCH, MATCH);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(Appearance.dark(activity) ? 0 : lightBars, lightBars);
            }
            root.requestApplyInsets();
            call("browser/live_start", params("max_width", 960, "max_height", 1280, "quality", 70),
                    (reply, error) -> {
                        String tab = reply == null ? "" : text(reply, "tab");
                        if (error != null || !validId(tab) || (!activeTab.isEmpty() && !activeTab.equals(tab))) {
                            fail(t("Couldn’t connect to the remote page.", "无法连接远程页面。"));
                            return;
                        }
                        activeTab = tab;
                        started = true;
                        origin.setText(displayOrigin(text(reply, "url")));
                        status.setText(t("Waiting for frame…", "正在等待页面画面…"));
                        decodeNext();
                    });
        }

        boolean checkScope() {
            if (sheet != this) return false;
            if (!activity.isFinishing() && !activity.isDestroyed() && current.getAsBoolean()) return true;
            close();
            return false;
        }

        void frame(JSONObject params) {
            if (failed || stopping || params == null || activeTab.isEmpty()
                    || !target.session().equals(text(params, "session_id"))
                    || !activeTab.equals(text(params, "tab"))) return;
            int width = dimension(params.opt("width")), height = dimension(params.opt("height"));
            String data = text(params, "data");
            if (width == 0 || height == 0 || data.isEmpty() || data.length() > FRAME_LIMIT) return;
            pending = new Frame(data, width, height, text(params, "url"));
            decodeNext();
        }

        void decodeNext() {
            if (!started || failed || stopping || decoding || pending == null) return;
            Frame frame = pending;
            pending = null;
            decoding = true;
            decoder.execute(() -> {
                Bitmap bitmap = decodeJpeg(frame.data());
                main.post(() -> {
                    decoding = false;
                    if (!checkScope() || failed || stopping) {
                        if (bitmap != null) bitmap.recycle();
                        return;
                    }
                    if (bitmap != null) {
                        if (pageWidth != frame.width() || pageHeight != frame.height()
                                || imageWidth != bitmap.getWidth() || imageHeight != bitmap.getHeight()) tracking = false;
                        pageWidth = frame.width();
                        pageHeight = frame.height();
                        imageWidth = bitmap.getWidth();
                        imageHeight = bitmap.getHeight();
                        image.setImageBitmap(bitmap);
                        origin.setText(displayOrigin(frame.url()));
                        status.setVisibility(View.GONE);
                        renderControls();
                    }
                    decodeNext();
                });
            });
        }

        private boolean ready() { return started && !stopping && !failed && pageWidth > 0; }

        private void renderControls() {
            boolean active = ready();
            if (input.isEnabled() != active) input.setEnabled(active);
            enable(doneButton, active && !busy);
            enable(send, active && !busy && input.length() != 0);
            enable(backspace, active && !busy);
            enable(enter, active && !busy);
        }

        private void finish() {
            if (!checkScope() || !ready() || busy) return;
            stopping = true;
            pending = null;
            clearPreview();
            status.setText(t("Closing remote browser…", "正在关闭远程浏览器…"));
            renderControls();
            call("browser/live_stop", params(), (reply, error) -> {
                if (error != null || reply == null) {
                    fail(t("Couldn’t close the remote browser. Try again from the approval.",
                            "无法关闭远程浏览器，请返回审批重新尝试。"));
                    return;
                }
                close();
                if (current.getAsBoolean()) done.run();
            });
        }

        private boolean touch(View view, MotionEvent event) {
            if (!checkScope() || !ready()) return false;
            float x = event.getX(), y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    tracking = event.getPointerCount() == 1 && !busy && point(x, y) != null;
                    dragging = false;
                    startX = lastX = x;
                    startY = lastY = y;
                    lastWheelAt = 0;
                    return tracking;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    tracking = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!tracking) return false;
                    dragging |= Math.hypot(x - startX, y - startY) > touchSlop;
                    long now = SystemClock.uptimeMillis();
                    if (dragging && !busy && now - lastWheelAt >= 60) {
                        PointF point = point(x, y);
                        if (point != null) {
                            double dx = Math.max(-1000, Math.min(1000, (lastX - x) * 2));
                            double dy = Math.max(-1000, Math.min(1000, (lastY - y) * 2));
                            lastWheelAt = now;
                            lastX = x;
                            lastY = y;
                            if (dx != 0 || dy != 0) sendEvent(json("type", "wheel", "x", point.x,
                                    "y", point.y, "delta_x", dx, "delta_y", dy), null);
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!tracking) return false;
                    tracking = false;
                    PointF point = point(x, y);
                    if (!dragging && Math.hypot(x - startX, y - startY) <= touchSlop && point != null) {
                        view.performClick();
                        sendEvent(mouse("mouse_down", point), mouse("mouse_up", point));
                    }
                    return true;
                default:
                    return tracking;
            }
        }

        private PointF point(float x, float y) {
            float scale = Math.min((float) image.getWidth() / imageWidth, (float) image.getHeight() / imageHeight);
            if (scale <= 0) return null;
            float width = imageWidth * scale, height = imageHeight * scale;
            float left = (image.getWidth() - width) / 2, top = (image.getHeight() - height) / 2;
            if (!(x >= left && y >= top && x < left + width && y < top + height)) return null;
            return new PointF((x - left) / width * pageWidth, (y - top) / height * pageHeight);
        }

        private void sendText() {
            if (!checkScope() || !ready() || busy || input.length() == 0) return;
            String text = input.getText().toString();
            input.setText("");
            sendEvent(json("type", "insert_text", "text", text), null);
        }

        private void key(String key) {
            sendEvent(json("type", "key_down", "key", key, "modifiers", 0),
                    json("type", "key_up", "key", key, "modifiers", 0));
        }

        private JSONObject mouse(String type, PointF pt) {
            return json("type", type, "x", pt.x, "y", pt.y, "button", "left", "click_count", 1);
        }

        private void sendEvent(JSONObject event, JSONObject followup) {
            if (!checkScope() || !ready() || busy) return;
            busy = true;
            renderControls();
            call("browser/live_input", params("event", event), (reply, error) -> {
                if (error != null || reply == null) {
                    inputResult(reply, error);
                } else if (followup == null) {
                    inputResult(reply, null);
                } else {
                    call("browser/live_input", params("event", followup), this::inputResult);
                }
            });
        }

        private void inputResult(JSONObject reply, String error) {
            busy = false;
            if (error != null || reply == null) {
                fail(t("Remote input was interrupted. Reopen the browser to continue.",
                        "远程输入已中断，请重新打开浏览器。"));
            } else {
                renderControls();
            }
        }

        private JSONObject params(Object... entries) {
            JSONObject result = json(entries);
            try {
                result.put("session_id", target.session());
                if (!activeTab.isEmpty()) result.put("tab", activeTab);
            } catch (JSONException invalid) {
                throw new IllegalArgumentException(invalid);
            }
            return result;
        }

        private void call(String method, JSONObject params, Result callback) {
            transport.call(method, params, (reply, error) -> onMain(() -> {
                if (checkScope() && !failed) callback.complete(reply, error);
            }));
        }

        private void fail(String error) {
            failed = true;
            pending = null;
            decoder.shutdownNow();
            clearPreview();
            status.setText(error);
            renderControls();
            closeTransport();
        }

        private void clearPreview() {
            image.setImageDrawable(null);
            input.setText("");
            status.setVisibility(View.VISIBLE);
        }

        private void closeTransport() {
            if (transportClosed) return;
            transportClosed = true;
            transport.close();
        }

        private void close() {
            if (sheet != this) return;
            sheet = null;
            pending = null;
            decoder.shutdownNow();
            clearPreview();
            closeTransport();
            dialog.dismiss();
        }
    }

    private String displayOrigin(String url) {
        if (url.length() <= 4096) {
            try {
                URI uri = URI.create(url);
                String scheme = uri.getScheme(), host = uri.getHost();
                if (host != null && ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
                    return scheme + "://" + host + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
                }
            } catch (IllegalArgumentException ignored) {}
        }
        return t("Remote page", "远程页面");
    }

    private static Bitmap decodeJpeg(String encoded) {
        byte[] data;
        try {
            data = Base64.decode(encoded, Base64.DEFAULT);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (data.length < 4 || (data[0] & 0xff) != 0xff || (data[1] & 0xff) != 0xd8
                || (data[2] & 0xff) != 0xff) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (!"image/jpeg".equals(options.outMimeType) || options.outWidth < 1 || options.outWidth > 2560
                || options.outHeight < 1 || options.outHeight > 2560
                || (long) options.outWidth * options.outHeight > 4_000_000L) return null;
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    private static void enable(TextView view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : .5f);
    }

    private static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9_.:-]{1,128}");
    }

    private static String text(JSONObject value, String key) {
        return value.opt(key) instanceof String string ? string : "";
    }

    private static int dimension(Object value) {
        if (!(value instanceof Number number)) return 0;
        int size = number.intValue();
        return size >= 1 && size <= 16384 && size == number.doubleValue() ? size : 0;
    }

    private static JSONObject json(Object... entries) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        return result;
    }
}
