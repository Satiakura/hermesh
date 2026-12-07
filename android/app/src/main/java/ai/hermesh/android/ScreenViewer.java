package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Foreground viewer for a single, explicitly selected trusted machine. */
final class ScreenViewer implements AutoCloseable {
    private static final int VIDEO_HEADER = 10;
    private static final int MAX_STATUS_BYTES = 4096;
    private static final int CLIPBOARD_BYTES = 60_000;
    private static final int MAX_CLIPBOARD_PACKET = CLIPBOARD_BYTES * 6 + 100;

    interface Transport {
        long open(String owner, String machine, boolean interactive) throws NativeCore.RpcException;
        byte[] next(long handle) throws NativeCore.RpcException;
        void close(long handle);
        void keyframe(long handle);
        default void inputActive(long handle, boolean active) { }
        boolean send(long handle, byte[] input);
    }

    private static final Transport NATIVE = new Transport() {
        @Override public long open(String owner, String machine, boolean interactive) throws NativeCore.RpcException {
            return NativeCore.openScreen(owner, machine, interactive);
        }
        @Override public byte[] next(long handle) throws NativeCore.RpcException { return NativeCore.nextScreenPacket(handle); }
        @Override public void close(long handle) { NativeCore.closeScreen(handle); }
        @Override public void keyframe(long handle) { NativeCore.requestScreenKeyframe(handle); }
        @Override public void inputActive(long handle, boolean active) { NativeCore.setScreenInputActive(handle, active); }
        @Override public boolean send(long handle, byte[] input) { return NativeCore.sendScreenInput(handle, input); }
    };

    private final Activity activity;
    private final DeviceSigner signer;
    private final String owner, machine, name;
    private final boolean interactive;
    private final Transport transport;
    private final SharedPreferences screenPreferences;
    private final Runnable idle;
    private final HermeshUi ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final LinearLayout body;
    private final FrameLayout canvas;
    private final SurfaceView picture;
    private final View cursorOverlay;
    private final TextView status;
    private final View retry, keyboardButton, clipboardButton;
    private final TextView directButton, trackpadButton, panButton, fitButton;
    private final ScreenViewport viewport;
    private final ScreenTouch touch;
    private final ScreenTrackpad trackpad;
    private final ScreenKeyboard keyboard;
    private AlertDialog clipboardDialog;
    private Attempt current;
    private Surface surface;
    private int width, height;
    private boolean closed, trackpadMode, panMode, localGesture;
    String owner() { return owner; }
    String machine() { return machine; }
    String name() { return name; }
    boolean interactive() { return interactive; }

    ScreenViewer(Activity activity, DeviceSigner signer, String owner, String machine, String name,
                 boolean interactive, Runnable idle) {
        this(activity, signer, owner, machine, name, interactive, idle, NATIVE);
    }

    ScreenViewer(Activity activity, DeviceSigner signer, String owner, String machine, String name,
                 boolean interactive, Runnable idle, Transport transport) {
        this.activity = activity;
        this.signer = signer;
        this.owner = owner;
        this.machine = machine;
        this.name = name;
        this.interactive = interactive;
        this.transport = transport;
        this.idle = idle;
        screenPreferences = transport == NATIVE
                ? activity.getSharedPreferences("remote_screen", Context.MODE_PRIVATE) : null;
        trackpadMode = interactive && screenPreferences != null && screenPreferences.getBoolean("trackpad", false);
        ui = new HermeshUi(activity);
        body = ui.column();
        canvas = new FrameLayout(activity);
        canvas.setBackgroundColor(Color.BLACK);
        canvas.setContentDescription(t("Remote screen", "远程画面"));
        picture = new SurfaceView(activity);
        touch = new ScreenTouch(picture, this::sendInput, false);
        keyboard = new ScreenKeyboard(activity, this::sendInput);
        canvas.addView(picture, new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER));
        cursorOverlay = new View(activity) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path arrow = new Path();
            @Override protected void onDraw(Canvas content) {
                if (!trackpadMode || !acceptsInput(current)) return;
                ScreenTrackpad.Cursor cursor = trackpad.cursor();
                PointF point = viewport.toFrame((float) cursor.x(), (float) cursor.y());
                if (point == null || point.x < 0 || point.y < 0 || point.x >= getWidth() || point.y >= getHeight()) return;
                float density = getResources().getDisplayMetrics().density;
                content.save();
                content.translate(point.x, point.y);
                content.scale(density, density);
                arrow.reset();
                arrow.moveTo(0, 0);
                arrow.lineTo(0, 17);
                arrow.lineTo(4.8f, 13.3f);
                arrow.lineTo(8, 19);
                arrow.lineTo(10.7f, 17.6f);
                arrow.lineTo(7.7f, 11.8f);
                arrow.lineTo(14, 11.8f);
                arrow.close();
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(2.2f);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(Color.BLACK);
                content.drawPath(arrow, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.WHITE);
                content.drawPath(arrow, paint);
                content.restore();
            }
        };
        cursorOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        canvas.addView(cursorOverlay, new FrameLayout.LayoutParams(MATCH, MATCH));
        trackpad = new ScreenTrackpad(activity, this::sendInput, this::cursorMoved);
        viewport = new ScreenViewport(canvas, picture, this::viewportChanged);
        viewport.setDirectMode(!trackpadMode);
        canvas.setOnTouchListener((frame, event) -> routeGesture(event));
        picture.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                surface = holder.getSurface();
                if (current != null) current.decoder.setSurface(current.visible ? surface : null);
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) { }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                surface = null;
                if (current != null) {
                    current.firstFrame = false;
                    current.decoder.setSurface(null);
                    updateInput(current);
                }
            }
        });
        ui.flex(body, canvas);
        LinearLayout footer = ui.column();
        ui.pad(footer, 16, 8, 16, 10);
        status = ui.text("", 14, INK, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(footer, status, MATCH, WRAP);
        retry = ui.action(t("Connect again", "重新连接"), false, this::start);
        ui.add(footer, retry, MATCH, WRAP);
        LinearLayout viewModes = ui.row();
        panButton = ui.action(t("Pan view", "平移画面"), false, this::togglePan);
        fitButton = ui.action(t("Fit screen", "适合屏幕"), false, () -> {
            cancelGestures();
            panMode = false;
            viewport.setPanMode(false);
            viewport.reset();
            refreshViewModes();
        });
        ui.flex(viewModes, panButton);
        ui.space(viewModes, 8);
        ui.flex(viewModes, fitButton);
        ui.add(footer, viewModes, MATCH, WRAP);
        LinearLayout touchModes = ui.row();
        directButton = ui.action(t("Direct touch", "直接触控"), false, () -> chooseTrackpad(false));
        trackpadButton = ui.action(t("Trackpad", "触控板"), false, () -> chooseTrackpad(true));
        ui.flex(touchModes, directButton);
        ui.space(touchModes, 8);
        ui.flex(touchModes, trackpadButton);
        LinearLayout controls = ui.row();
        keyboardButton = ui.action(t("Keyboard", "键盘"), false, () -> {
            if (!acceptsInput(current)) return;
            if (keyboard.isShowing()) keyboard.hide();
            else keyboard.show();
        });
        clipboardButton = ui.action(t("Clipboard", "剪贴板"), false, this::showClipboard);
        ui.flex(controls, keyboardButton);
        ui.space(controls, 8);
        ui.flex(controls, clipboardButton);
        if (interactive) {
            ui.add(footer, touchModes, MATCH, WRAP);
            ui.add(footer, controls, MATCH, WRAP);
            ui.add(footer, keyboard.view(), MATCH, WRAP);
        }
        keyboardButton.setEnabled(false);
        clipboardButton.setEnabled(false);
        ui.add(body, footer, MATCH, WRAP);
        refreshViewModes();
        render(t("Press Connect to view this machine’s screen.", "点击连接以查看这台机器的屏幕。"), true);
    }

    View view() { return body; }

    void start() {
        if (closed || current != null) return;
        Attempt attempt = new Attempt(signer.expectScreen(owner, machine, name, interactive));
        current = attempt;
        width = height = 0;
        panMode = false;
        touch.setVideoSize(0, 0);
        trackpad.setGeometry(0, 0, 0, 0);
        viewport.setVideoSize(0, 0);
        viewport.reset();
        attempt.decoder.setSurface(surface);
        render(interactive ? t("Authorize control of this computer on your phone.", "请在手机上授权控制这台电脑。")
                : t("Authorize viewing this screen on your phone.", "请在手机上授权查看这台机器的屏幕。"), false);
        reader.execute(() -> read(attempt));
    }

    void visible(boolean value) {
        Attempt attempt = current;
        if (attempt == null) return;
        attempt.visible = value;
        if (!value) attempt.firstFrame = false;
        updateInput(attempt);
        attempt.decoder.setSurface(value ? surface : null);
        if (!value && interactive && "connected".equals(attempt.phase)) {
            // This also drops any pending gestures at the host on channel closure.
            stop();
            return;
        }
        if (value) keyframe(attempt);
    }

    void stop() {
        if (current != null) end(current, t("Screen viewing paused. Connect again to resume.",
                "已暂停查看。重新连接可继续。"));
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (current != null) end(current, "");
        canvas.setOnTouchListener(null);
        touch.close();
        keyboard.setEnabled(false);
        reader.shutdownNow();
    }

    private void read(Attempt attempt) {
        try {
            long handle = transport.open(owner, machine, interactive);
            if (handle <= 0) return;
            if (!attempt.attach(handle)) {
                transport.close(handle);
                return;
            }
            while (!attempt.cancelled) {
                byte[] packet = transport.next(handle);
                if (packet == null) break;
                if (packet.length == 0) continue;
                if (packet[0] == 'v') {
                    if (attempt.visible && videoPacket(packet)) {
                        attempt.decoder.frame(packet[1] == 1, Arrays.copyOfRange(packet, VIDEO_HEADER, packet.length));
                    }
                } else if (packet.length <= MAX_STATUS_BYTES
                        || interactive && packet[0] == 'x' && packet.length <= MAX_CLIPBOARD_PACKET) {
                    main.post(() -> report(attempt, packet));
                }
            }
        } catch (NativeCore.RpcException | RuntimeException | LinkageError ignored) {
            // Status details from the remote host stay out of the viewer and log.
        } finally {
            main.post(() -> end(attempt, t("Screen connection ended. Connect again to retry.",
                    "屏幕连接已结束，可重新连接。")));
        }
    }

    static boolean videoPacket(byte[] packet) {
        return packet.length > VIDEO_HEADER && packet.length <= VIDEO_HEADER + ScreenDecoder.MAX_FRAME_BYTES
                && packet[0] == 'v' && (packet[1] == 0 || packet[1] == 1);
    }

    private void report(Attempt attempt, byte[] packet) {
        if (current != attempt || closed) return;
        try {
            JSONObject value = new JSONObject(new String(packet, 1, packet.length - 1, StandardCharsets.UTF_8));
            switch (packet[0]) {
                case 'f' -> resize(value.optInt("width"), value.optInt("height"));
                case 'e' -> {
                    String error = value.optString("error");
                    if ("ended".equals(error)) {
                        end(attempt, t("The machine ended screen sharing.", "机器已结束屏幕共享。"));
                    } else {
                        attempt.hostControl = error.isEmpty() && Boolean.TRUE.equals(value.opt("canControl"));
                        attempt.machineError = switch (error) {
                            case "" -> "";
                            case "screen_recording" -> t("Allow screen recording on the machine.",
                                    "请在机器上允许屏幕录制。");
                            case "locked" -> t("Unlock the machine to see its screen.", "请先解锁这台机器。");
                            case "consent" -> t("Approve screen sharing on the machine.", "请在机器上允许共享屏幕。");
                            default -> t("The machine cannot show a picture right now.", "这台机器暂时无法显示画面。");
                        };
                        showStatus(attempt);
                    }
                }
                case 'p' -> {
                    String phase = value.optString("phase");
                    if ("failed".equals(phase)) {
                        end(attempt, t("Could not connect to the screen. Check the machine and try again.",
                                "未能连接屏幕。请检查机器后重试。"));
                        return;
                    }
                    if (!phase.equals(attempt.phase) && ("reconnecting".equals(phase)
                            || "connected".equals(attempt.phase))) {
                        attempt.hostControl = false;
                        attempt.firstFrame = false;
                        attempt.decoder.reset();
                    }
                    attempt.phase = phase;
                    attempt.path = value.optString("path");
                    if ("connected".equals(phase)) {
                        signer.clearScreen(attempt.approval);
                        // Returning from the credential prompt is normally immediate. Do not
                        // keep the machine's viewer open if Android stays in the background.
                        if (!attempt.visible) main.postDelayed(() -> {
                            if (current == attempt && !attempt.visible) stop();
                        }, 1500);
                    }
                    showStatus(attempt);
                }
                case 'x' -> {
                    if (acceptsInput(attempt) && value.opt("text") instanceof String text && clipboardSize(text)) {
                        attempt.remoteClipboard = text;
                    }
                }
                default -> { }
            }
        } catch (JSONException ignored) { }
    }

    private void resize(int w, int h) {
        if (w <= 0 || h <= 0 || w > 16384 || h > 16384 || width == w && height == h) return;
        touch.setVideoSize(w, h);
        width = w;
        height = h;
        viewport.setVideoSize(w, h);
        if (current != null) updateInput(current);
    }

    private void viewportChanged() {
        if (viewport == null) return;
        RectF area = viewport.videoRect();
        trackpad.setGeometry(width, height, area.width(), area.height());
        cursorOverlay.invalidate();
        if (panButton != null) refreshViewModes();
    }

    private void cursorMoved(ScreenTrackpad.Cursor cursor) {
        if (trackpadMode && !panMode && acceptsInput(current)) viewport.follow((float) cursor.x(), (float) cursor.y());
        cursorOverlay.invalidate();
    }

    private void chooseTrackpad(boolean useTrackpad) {
        Attempt attempt = current;
        if (!acceptsInput(attempt) || trackpadMode == useTrackpad) return;
        cancelGestures();
        trackpadMode = useTrackpad;
        if (screenPreferences != null) screenPreferences.edit().putBoolean("trackpad", trackpadMode).apply();
        viewport.setDirectMode(!trackpadMode);
        panMode = false;
        viewport.setPanMode(false);
        if (trackpadMode) {
            PointF center = viewport.visibleCenter();
            if (center != null) trackpad.setCursor(center.x, center.y);
        }
        updateInput(attempt);
    }

    private void togglePan() {
        if (!hasPicture()) return;
        cancelGestures();
        panMode = !panMode;
        viewport.setPanMode(panMode);
        if (current != null) updateInput(current);
    }

    private boolean hasPicture() {
        return !closed && current != null && current.firstFrame && current.visible;
    }

    private void cancelGestures() {
        viewport.cancelGesture();
        touch.reset();
        trackpad.reset();
        localGesture = false;
    }

    private void refreshViewModes() {
        boolean rendered = hasPicture();
        boolean input = acceptsInput(current);
        directButton.setEnabled(input);
        trackpadButton.setEnabled(input);
        panButton.setEnabled(rendered);
        fitButton.setEnabled(rendered && (panMode || viewport.isTransformed()));
        setSelected(directButton, !trackpadMode);
        setSelected(trackpadButton, trackpadMode);
        setSelected(panButton, panMode);
    }

    private void setSelected(TextView button, boolean selected) {
        button.setSelected(selected);
        button.setStateDescription(selected ? t("Selected", "已选中") : null);
        button.setTextColor(ui.color(selected && button.isEnabled() ? BLUE_INK : INK));
    }

    private boolean routeGesture(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) localGesture = false;
        if (!hasPicture()) return false;
        boolean ready = acceptsInput(current);
        boolean claimed = viewport.onTouch(event, ready);
        if (claimed && !localGesture) {
            localGesture = true;
            touch.reset();
            trackpad.reset();
        }
        if (!localGesture && !panMode && ready) {
            if (trackpadMode) trackpad.onTouch(canvas, event);
            else routeDirect(event);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) localGesture = false;
        return true;
    }

    private void routeDirect(MotionEvent event) {
        RectF video = viewport.videoRect();
        if (video.isEmpty() || picture.getWidth() <= 0 || picture.getHeight() <= 0) return;
        Matrix map = new Matrix();
        map.setRectToRect(video, new RectF(0, 0, picture.getWidth(), picture.getHeight()), Matrix.ScaleToFit.FILL);
        MotionEvent local = MotionEvent.obtain(event);
        try {
            local.transform(map);
            touch.onTouch(picture, local, video.width() / picture.getWidth());
        } finally {
            local.recycle();
        }
    }

    private void showStatus(Attempt attempt) {
        updateInput(attempt);
        String message = !attempt.machineError.isEmpty() ? attempt.machineError : switch (attempt.phase) {
            case "connected" -> !attempt.firstFrame ? t("Waiting for the first picture…", "正在等待第一帧画面…")
                    : interactive ? attempt.hostControl ? t("Remote controls are available", "远程控制已就绪")
                    : t("The computer currently allows viewing only.", "这台电脑当前只允许查看。")
                    : "relay".equals(attempt.path) ? t("Viewing through the relay", "正在经中继查看")
                    : t("Viewing remote screen", "正在查看远程屏幕");
            case "reconnecting" -> t("Reconnecting to the machine…", "正在重新连接机器…");
            default -> t("Connecting to the machine…", "正在连接机器…");
        };
        render(message, false);
    }

    private void end(Attempt attempt, String message) {
        if (current != attempt) return;
        current = null;
        viewport.cancelGesture();
        updateInput(attempt);
        signer.clearScreen(attempt.approval);
        attempt.cancel();
        attempt.decoder.close();
        // Hiding the surface discards the last displayed desktop image.
        picture.setVisibility(View.INVISIBLE);
        if (!closed) render(message, true);
        idle.run();
    }

    private void render(String message, boolean canRetry) {
        status.setText(message);
        retry.setVisibility(canRetry ? View.VISIBLE : View.GONE);
        if (!canRetry) picture.setVisibility(View.VISIBLE);
    }

    private void keyframe(Attempt attempt) {
        long handle = attempt.handle;
        if (current == attempt && attempt.visible && handle > 0) transport.keyframe(handle);
    }

    private boolean acceptsInput(Attempt attempt) {
        return interactive && !closed && attempt != null && current == attempt && attempt.visible
                && attempt.handle > 0 && attempt.firstFrame && attempt.hostControl && width > 0 && height > 0
                && "connected".equals(attempt.phase) && attempt.machineError.isEmpty();
    }

    private void updateInput(Attempt attempt) {
        boolean active = acceptsInput(attempt);
        if (attempt.inputActive != active) {
            attempt.inputActive = active;
            if (attempt.handle > 0) transport.inputActive(attempt.handle, active);
        }
        touch.setEnabled(active && !trackpadMode && !panMode);
        trackpad.setEnabled(active && trackpadMode && !panMode);
        keyboard.setEnabled(active);
        keyboardButton.setEnabled(active);
        clipboardButton.setEnabled(active);
        if (!active) {
            if (!attempt.pointerVisible) attempt.pointerDirty = true;
            attempt.remoteClipboard = null;
            if (clipboardDialog != null) clipboardDialog.dismiss();
        } else if (attempt.pointerDirty || attempt.pointerVisible == trackpadMode) {
            try {
                JSONObject pointer = new JSONObject().put("shown", !trackpadMode);
                if (sendInput(attempt, new JSONObject().put("showPointer", pointer))) {
                    attempt.pointerVisible = !trackpadMode;
                    attempt.pointerDirty = false;
                }
            } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        refreshViewModes();
        cursorOverlay.invalidate();
    }

    private void sendInput(JSONObject input) {
        sendInput(current, input);
    }

    private boolean sendInput(Attempt attempt, JSONObject input) {
        return acceptsInput(attempt) && transport.send(attempt.handle, input.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void showClipboard() {
        Attempt attempt = current;
        if (!acceptsInput(attempt)) return;
        boolean remote = attempt.remoteClipboard != null;
        String paste = t("Paste phone clipboard on computer", "将手机剪贴板粘贴到电脑");
        String copy = t("Copy computer clipboard to phone", "将电脑剪贴板复制到手机");
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Remote desktop clipboard", "远程桌面剪贴板"))
                .setItems(remote ? new String[]{paste, copy} : new String[]{paste}, (window, which) -> {
                    if (acceptsInput(attempt)) useClipboard(attempt, which == 1);
                })
                .setNegativeButton(android.R.string.cancel, null).create();
        clipboardDialog = dialog;
        dialog.setOnDismissListener(window -> {
            if (clipboardDialog == dialog) clipboardDialog = null;
        });
        dialog.show();
    }

    private void useClipboard(Attempt attempt, boolean copy) {
        ClipboardManager manager = activity.getSystemService(ClipboardManager.class);
        if (manager == null || !acceptsInput(attempt)) return;
        try {
            if (copy && attempt.remoteClipboard != null) {
                ClipData data = ClipData.newPlainText(t("Computer clipboard", "电脑剪贴板"), attempt.remoteClipboard);
                PersistableBundle metadata = new PersistableBundle();
                metadata.putBoolean("android.content.extra.IS_SENSITIVE", true);
                data.getDescription().setExtras(metadata);
                manager.setPrimaryClip(data);
                toast(t("Copied to phone", "已复制到手机"));
            } else if (!copy) {
                ClipData data = manager.getPrimaryClip();
                CharSequence raw = data == null || data.getItemCount() == 0 ? null : data.getItemAt(0).getText();
                String text = raw == null ? "" : raw.toString();
                if (text.isEmpty() || !clipboardSize(text)) {
                    toast(t("The phone clipboard has no text or exceeds the size limit.",
                            "手机剪贴板没有文字，或超过大小限制。"));
                } else {
                    JSONObject clip = new JSONObject().put("text", text).put("paste", "PASTE_APP");
                    if (!sendInput(attempt, new JSONObject().put("clipboard", clip))) {
                        toast(t("The clipboard was not sent.", "剪贴板未发送。"));
                    }
                }
            }
        } catch (JSONException | RuntimeException unavailable) {
            toast(t("The clipboard is unavailable.", "剪贴板不可用。"));
        }
    }

    private static boolean clipboardSize(String text) {
        return text.length() <= CLIPBOARD_BYTES && text.getBytes(StandardCharsets.UTF_8).length <= CLIPBOARD_BYTES;
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private final class Attempt implements ScreenDecoder.Listener {
        final DeviceSigner.ScreenApproval approval;
        final ScreenDecoder decoder = new ScreenDecoder(this);
        volatile long handle;
        volatile boolean cancelled;
        volatile boolean visible = true;
        boolean firstFrame;
        boolean hostControl, inputActive;
        boolean pointerVisible = true, pointerDirty;
        String remoteClipboard;
        String machineError = "", phase = "", path = "";

        Attempt(DeviceSigner.ScreenApproval approval) { this.approval = approval; }

        synchronized boolean attach(long opened) {
            if (cancelled) return false;
            handle = opened;
            return true;
        }

        void cancel() {
            long opened;
            synchronized (this) {
                cancelled = true;
                opened = handle;
                handle = 0;
            }
            if (opened > 0) transport.close(opened);
        }

        @Override public void onFirstFrame() {
            if (current == this && visible) {
                firstFrame = true;
                showStatus(this);
            }
        }
        @Override public void onVideoSize(int w, int h) { if (current == this) resize(w, h); }
        @Override public void onNeedsKeyframe() { keyframe(this); }
        @Override public void onDecodeError(String message) {
            end(this, t("The phone could not play the remote picture.", "手机无法播放远程画面。"));
        }
    }
}
