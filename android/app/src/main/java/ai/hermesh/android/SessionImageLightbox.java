package ai.hermesh.android;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** One scoped picture at a time. Its caller owns verification, files, and sharing. */
final class SessionImageLightbox {
    static final int MAX_IMAGES = 24;
    private static final int CHROME = 0xff252529, SECONDARY = 0xffccccd1;
    private static final int MAX_SIDE = 4096, MAX_BITMAP_BYTES = 24 * 1024 * 1024;
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+");

    enum Failure { OFFLINE, TOO_LARGE, UNAVAILABLE }
    record Result(Bitmap bitmap, Failure failure, boolean currentProjectFile) {
        Result(Bitmap bitmap, Failure failure) { this(bitmap, failure, false); }
    }
    interface Loader {
        /** Complete once, on any thread, transferring an exclusive bitmap if successful. */
        void load(int index, BooleanSupplier current, Consumer<Result> complete);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private Gallery active;

    SessionImageLightbox(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
    }

    void show(List<String> captions, int selected, Loader loader, IntConsumer save, IntConsumer share) {
        show(captions, selected, loader, save, share, null);
    }

    void show(List<String> captions, int selected, Loader loader, IntConsumer save, IntConsumer share,
              Runnable onDismiss) {
        if (captions == null || captions.isEmpty() || captions.size() > MAX_IMAGES || selected < 0
                || selected >= captions.size() || loader == null || activity.isFinishing() || activity.isDestroyed()) return;
        dismiss();
        List<String> labels = new ArrayList<>(captions.size());
        for (String value : captions) labels.add(caption(value));
        Gallery gallery = new Gallery(labels, loader, save, share, onDismiss);
        active = gallery;
        gallery.show(selected);
    }

    void dismiss() {
        Gallery gallery = active;
        if (gallery != null) gallery.close();
    }

    private final class Gallery {
        private final List<String> captions;
        private final Loader loader;
        private final IntConsumer save, share;
        private final Runnable onDismiss;
        private final Dialog dialog;
        private final TextView title, counter, version, status, retry, previous, next, zoomIn, reset;
        private final LinearLayout message;
        private final ProgressBar loading;
        private final ZoomImage photo;
        private final View more;
        private Ticket ticket;
        private int index;
        private boolean ready, closed;

        Gallery(List<String> captions, Loader loader, IntConsumer save, IntConsumer share, Runnable onDismiss) {
            this.captions = captions;
            this.loader = loader;
            this.save = save;
            this.share = share;
            this.onDismiss = onDismiss;
            dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen);
            LinearLayout body = ui.column();
            body.setBackgroundColor(Color.BLACK);
            body.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safe = Insets.max(insets.getInsets(WindowInsets.Type.systemBars()),
                        insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()));
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
            LinearLayout top = ui.row(), heading = ui.column();
            ui.pad(top, 12, 4, 12, 4);
            ui.add(top, ui.icon("close", t("Close", "关闭"), Color.WHITE, CHROME, this::close), 48, 48);
            title = ui.title("", 16);
            title.setTextColor(Color.WHITE);
            title.setGravity(Gravity.CENTER);
            ui.pad(title, 8, 0, 8, 0);
            ui.limit(title, 1);
            title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            ui.add(heading, title, MATCH, WRAP);
            counter = ui.text("", 13, SECONDARY, false);
            counter.setGravity(Gravity.CENTER);
            counter.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.add(heading, counter, MATCH, WRAP);
            version = ui.text(t("Current project file", "当前项目文件"), 12, SECONDARY, false);
            version.setGravity(Gravity.CENTER);
            version.setVisibility(View.GONE);
            ui.add(heading, version, MATCH, WRAP);
            ui.flex(top, heading);
            more = ui.icon("more", t("Image actions", "图片操作"), Color.WHITE, CHROME, this::menu);
            ui.add(top, more, 48, 48);
            ui.add(body, top, MATCH, WRAP);

            FrameLayout stage = new FrameLayout(activity);
            photo = new ZoomImage(this::step, this::updateControls);
            stage.addView(photo, new FrameLayout.LayoutParams(MATCH, MATCH));
            message = ui.column();
            message.setGravity(Gravity.CENTER);
            ui.pad(message, 16, 12, 16, 12);
            loading = new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall);
            loading.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
            loading.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            ui.add(message, loading, 24, 24);
            status = ui.text("", 15, SECONDARY, false);
            status.setGravity(Gravity.CENTER);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.pad(status, 0, 8, 0, 8);
            ui.add(message, status, MATCH, WRAP);
            retry = action(t("Retry", "重试"), this::load);
            ui.add(message, retry, WRAP, WRAP);
            stage.addView(message, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER));
            ui.flex(body, stage);

            LinearLayout tools = ui.row();
            ui.pad(tools, 12, 4, 12, 10);
            previous = action(t("Previous image", "上一张图片"), () -> step(-1));
            next = action(t("Next image", "下一张图片"), () -> step(1));
            zoomIn = action(t("Zoom in", "放大"), () -> photo.zoomIn());
            reset = action(t("Reset zoom", "重置缩放"), photo::reset);
            if (captions.size() > 1) {
                LinearLayout pages = ui.row();
                ui.pad(pages, 12, 4, 12, 4);
                ui.flex(pages, previous);
                ui.space(pages, 8);
                ui.flex(pages, next);
                ui.add(body, pages, MATCH, WRAP);
            }
            ui.flex(tools, zoomIn);
            ui.space(tools, 8);
            ui.flex(tools, reset);
            ui.add(body, tools, MATCH, WRAP);
            dialog.setContentView(body);
            dialog.setOnDismissListener(ignored -> close());
        }

        void show(int selected) {
            index = selected;
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.setLayout(MATCH, MATCH);
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController insets = window.getInsetsController();
                if (insets != null) {
                    insets.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    insets.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    insets.hide(WindowInsets.Type.systemBars());
                }
            }
            load();
        }

        private void step(int offset) {
            if (!showing() || index + offset < 0 || index + offset >= captions.size()) return;
            index += offset;
            load();
        }

        private void load() {
            if (!showing()) return;
            if (ticket != null) ticket.valid = false;
            Ticket request = new Ticket();
            ticket = request;
            ready = false;
            photo.picture(null, "");
            photo.setVisibility(View.INVISIBLE);
            title.setText(captions.get(index));
            counter.setText((index + 1) + " / " + captions.size());
            version.setVisibility(View.GONE);
            message.setVisibility(View.VISIBLE);
            loading.setVisibility(View.VISIBLE);
            retry.setVisibility(View.GONE);
            status.setText(t("Loading image…", "正在加载图片…"));
            updateControls();
            try {
                loader.load(index, () -> request.valid, result -> activity.runOnUiThread(() -> present(request, result)));
            } catch (RuntimeException unavailable) {
                present(request, new Result(null, Failure.UNAVAILABLE));
            }
        }

        private void present(Ticket request, Result result) {
            Bitmap bitmap = result == null ? null : result.bitmap();
            if (!showing() || ticket != request || !request.valid || request.complete) {
                if (bitmap != null && bitmap != photo.current && !bitmap.isRecycled()) bitmap.recycle();
                return;
            }
            request.complete = true;
            Failure failure = result == null ? Failure.UNAVAILABLE : result.failure();
            loading.setVisibility(View.GONE);
            if (bitmap != null && failure == null && validBitmap(bitmap)) {
                ready = true;
                photo.picture(bitmap, captions.get(index));
                photo.setVisibility(View.VISIBLE);
                version.setVisibility(result.currentProjectFile() ? View.VISIBLE : View.GONE);
                message.setVisibility(View.GONE);
            } else {
                if (bitmap != null && !bitmap.isRecycled()) {
                    if (failure == null) failure = Failure.TOO_LARGE;
                    bitmap.recycle();
                }
                if (failure == null) failure = Failure.UNAVAILABLE;
                status.setText(switch (failure) {
                    case OFFLINE -> t("The execution computer is offline.", "执行电脑已离线。");
                    case TOO_LARGE -> t("This image is too large to preview.", "图片过大，无法预览。");
                    case UNAVAILABLE -> t("The image is unavailable or could not be verified.", "图片当前不可用，或未通过校验。");
                });
                retry.setVisibility(failure == Failure.TOO_LARGE ? View.GONE : View.VISIBLE);
            }
            updateControls();
        }

        private void updateControls() {
            previous.setEnabled(index > 0);
            next.setEnabled(index + 1 < captions.size());
            zoomIn.setEnabled(ready && photo.zoom < ZoomImage.MAX_ZOOM);
            reset.setEnabled(ready && photo.zoom > 1f);
            more.setVisibility(ready && (save != null || share != null) ? View.VISIBLE : View.INVISIBLE);
        }

        private void menu() {
            if (!showing() || !ready) return;
            Ticket source = ticket;
            int selected = index;
            PopupMenu menu = new PopupMenu(activity, more);
            if (save != null) menu.getMenu().add(0, 1, 0, t("Save a copy", "保存副本"));
            if (share != null) menu.getMenu().add(0, 2, 1, t("Share…", "分享…"));
            menu.setOnMenuItemClickListener(item -> {
                if (!showing() || !ready || ticket != source || selected != index) return false;
                IntConsumer action = item.getItemId() == 1 ? save : share;
                if (action == null) return false;
                action.accept(selected);
                return true;
            });
            menu.show();
        }

        private boolean showing() {
            return active == this && !closed && dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed();
        }

        void close() {
            if (closed) return;
            closed = true;
            if (active == this) active = null;
            if (ticket != null) ticket.valid = false;
            photo.picture(null, "");
            if (dialog.isShowing()) dialog.dismiss();
            if (onDismiss != null) onDismiss.run();
        }
    }

    private static final class Ticket {
        volatile boolean valid = true;
        boolean complete;
    }

    private final class ZoomImage extends ImageView {
        private static final float MAX_ZOOM = 5f;
        private final Matrix transform = new Matrix();
        private final ScaleGestureDetector pinching;
        private final GestureDetector taps;
        private final IntConsumer step;
        private final Runnable changed;
        private Bitmap current;
        private float base = 1, zoom = 1, x, y, downX, downY, lastX, lastY;
        private boolean multi;

        ZoomImage(IntConsumer step, Runnable changed) {
            super(activity);
            this.step = step;
            this.changed = changed;
            setScaleType(ScaleType.MATRIX);
            pinching = new ScaleGestureDetector(activity, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector gesture) {
                    zoomTo(zoom * gesture.getScaleFactor(), gesture.getFocusX(), gesture.getFocusY());
                    return true;
                }
            });
            pinching.setQuickScaleEnabled(false);
            taps = new GestureDetector(activity, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent event) { return true; }
                @Override public boolean onDoubleTap(MotionEvent event) {
                    if (zoom > 1) reset();
                    else zoomTo(2.5f, event.getX(), event.getY());
                    return true;
                }
            });
        }

        void picture(Bitmap bitmap, String caption) {
            current = bitmap;
            setImageBitmap(bitmap);
            setContentDescription(bitmap == null ? null : caption);
            fit();
        }

        @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
            super.onSizeChanged(w, h, oldWidth, oldHeight);
            fit();
        }

        private void fit() {
            if (getDrawable() == null || getWidth() == 0 || getHeight() == 0) return;
            base = Math.min((float) getWidth() / getDrawable().getIntrinsicWidth(),
                    (float) getHeight() / getDrawable().getIntrinsicHeight());
            reset();
        }

        void zoomIn() { zoomTo(zoom * 1.65f, getWidth() * .5f, getHeight() * .5f); }

        void reset() { zoomTo(1f, getWidth() * .5f, getHeight() * .5f); }

        private void zoomTo(float requested, float px, float py) {
            if (getDrawable() == null || !Float.isFinite(requested)) return;
            float next = Math.max(1f, Math.min(MAX_ZOOM, requested));
            float factor = next / zoom;
            x = px + (x - px) * factor;
            y = py + (y - py) * factor;
            zoom = next;
            place();
            changed.run();
        }

        private void place() {
            float scale = base * zoom;
            x = clamp(x, getWidth(), getDrawable().getIntrinsicWidth() * scale);
            y = clamp(y, getHeight(), getDrawable().getIntrinsicHeight() * scale);
            transform.setScale(scale, scale);
            transform.postTranslate(x, y);
            setImageMatrix(transform);
        }

        private float clamp(float offset, float window, float image) {
            return image <= window ? (window - image) * .5f : Math.max(window - image, Math.min(0, offset));
        }

        // Each touch operation also has an ordinary accessible control; a single tap has no action.
        @SuppressLint("ClickableViewAccessibility")
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (getDrawable() == null) return false;
            int action = event.getActionMasked();
            float sx = event.getX(), sy = event.getY();
            if (action == MotionEvent.ACTION_DOWN) {
                lastX = downX = sx;
                lastY = downY = sy;
                multi = false;
            } else if (event.getPointerCount() > 1) multi = true;
            pinching.onTouchEvent(event);
            taps.onTouchEvent(event);
            if (!multi && action == MotionEvent.ACTION_MOVE && zoom > 1f) {
                x += sx - lastX;
                y += sy - lastY;
                place();
            } else if (!multi && action == MotionEvent.ACTION_UP && zoom == 1f) {
                float dx = sx - downX;
                if (Math.abs(dx) >= ui.dp(48) && Math.abs(dx) > 1.25f * Math.abs(sy - downY)) step.accept(dx < 0 ? 1 : -1);
            }
            lastX = sx;
            lastY = sy;
            return true;
        }
    }

    private static boolean validBitmap(Bitmap bitmap) {
        return !bitmap.isRecycled() && bitmap.getWidth() > 0 && bitmap.getHeight() > 0 && bitmap.getWidth() <= MAX_SIDE
                && bitmap.getHeight() <= MAX_SIDE && bitmap.getAllocationByteCount() <= MAX_BITMAP_BYTES;
    }

    private TextView action(String label, Runnable pressed) { return ui.action(label, Color.WHITE, CHROME, 0, pressed); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    private String caption(String value) {
        if (value == null) return t("Image", "图片");
        String text = CONTROLS.matcher(value).replaceAll(" ").trim();
        int length = Math.min(text.codePointCount(0, text.length()), 180);
        return length == 0 ? t("Image", "图片") : text.substring(0, text.offsetByCodePoints(0, length));
    }
}
