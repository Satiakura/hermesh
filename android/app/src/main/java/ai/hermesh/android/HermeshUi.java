package ai.hermesh.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.Locale;

final class HermeshUi {
    static final int BG = 0xfff9f9f9, SURFACE = Color.WHITE, INK = 0xff1c1c1e;
    static final int MUTED = 0xff5f6066, FAINT = 0xffdedee2, LIGHT = 0xfff2f2f4;
    // BLUE is the brand fill. BLUE_INK can be used for small labels on neutral surfaces.
    static final int BLUE = 0xff3d5bff, BLUE_INK = 0xff2b45c6, BLUE_LIGHT = 0xffecf0ff;
    static final int DARK = 0xff171c37, PALE = 0xffbfc9ee, GREEN = 0xff16734d;
    static final int GREEN_LIGHT = 0xffddf3e8, AMBER = 0xff8d4d0b, AMBER_LIGHT = 0xffffefd5;
    static final int RED = 0xffa9283d, RED_LIGHT = 0xffffe8ed;
    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Context context;
    private final boolean chinese;
    private final boolean dark;

    HermeshUi(Context context) {
        this.context = context;
        chinese = "zh".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
        dark = Appearance.dark(context);
    }

    String t(String en, String zh) { return chinese ? zh : en; }

    int color(int role) {
        if (!dark) return role;
        return switch (role) {
            case BG -> Color.BLACK;
            case INK -> 0xfff5f5f7;
            case MUTED -> 0xffa1a1a8;
            case FAINT -> 0xff38383a;
            case LIGHT -> 0xff2c2c2e;
            case BLUE -> 0xff4a66ff;
            case BLUE_INK -> 0xffafbcff;
            case BLUE_LIGHT -> 0xff242d55;
            case GREEN -> 0xff8de4b8;
            case GREEN_LIGHT -> 0xff15372e;
            case AMBER -> 0xffffd08a;
            case AMBER_LIGHT -> 0xff44331d;
            case RED -> 0xffffabb9;
            case RED_LIGHT -> 0xff4a1d2c;
            default -> role;
        };
    }

    int fill(int role) {
        return dark && role == SURFACE ? 0xff1c1c1e : color(role);
    }

    int dp(float value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    TextView text(CharSequence value, int sp, int color, boolean strong) {
        TextView result = new TextView(context);
        result.setTextColor(color(color));
        result.setTextSize(sp);
        result.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        result.setIncludeFontPadding(false);
        result.setLineSpacing(dp(3), 1);
        result.setText(value);
        return result;
    }

    TextView title(CharSequence value, int sp) {
        TextView text = text(value, sp, INK, true);
        text.setLetterSpacing(-0.025f);
        text.setAccessibilityHeading(true);
        return text;
    }

    TextView eyebrow(String label, int color) {
        TextView text = text(label.toUpperCase(Locale.ROOT), 11, color, true);
        text.setLetterSpacing(0.11f);
        return text;
    }

    TextView pill(String label, int color, int background) {
        TextView text = text(label, 11, color, true);
        text.setGravity(Gravity.CENTER);
        pad(text, 10, 6, 10, 6);
        text.setBackground(shape(background, 20, 0));
        return text;
    }

    TextView action(String label, boolean primary, Runnable onClick) {
        return action(label, primary ? Color.WHITE : BLUE_INK, primary ? BLUE : BLUE_LIGHT, 0, onClick);
    }

    TextView action(String label, int fg, int fill, int border, Runnable onClick) {
        TextView button = text(label, 14, fg, true);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        pad(button, 14, 8, 14, 8);
        // Darkening filled buttons on press preserves the contrast of their white labels.
        button.setBackground(ripple(fill, 14, border, fg == Color.WHITE ? 0x20000000 : 0x153d5bff));
        button.setFocusable(true);
        if (onClick != null) button.setOnClickListener(v -> onClick.run());
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return button;
    }

    View icon(String name, String description, int color, int background, Runnable click) {
        Glyph view = new Glyph(context, name, color(color), dp(22));
        if (description == null) {
            view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        } else {
            view.setContentDescription(description);
        }
        view.setBackground(click == null ? shape(background, 14, 0)
                : ripple(background, 14, 0, 0x183d5bff));
        if (click != null) {
            view.setFocusable(true);
            view.setOnClickListener(v -> click.run());
            view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host,
                        android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(android.widget.ImageButton.class.getName());
                }
            });
        }
        return view;
    }

    EditText input(String hint, boolean multiline) {
        EditText edit = new EditText(context);
        edit.setTextSize(15);
        edit.setTextColor(color(INK));
        edit.setHintTextColor(color(MUTED));
        edit.setHint(hint);
        edit.setMinimumHeight(dp(52));
        edit.setSingleLine(!multiline);
        if (multiline) {
            edit.setMaxLines(5);
            edit.setGravity(Gravity.TOP | Gravity.START);
        }
        pad(edit, 14, 12, 14, 12);
        edit.setBackground(shape(SURFACE, 13, FAINT));
        return edit;
    }

    void limit(TextView view, int lines) {
        view.setMaxLines(lines);
        view.setEllipsize(TextUtils.TruncateAt.END);
    }

    ScrollView scroll(View content) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        return scroll;
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    LinearLayout card(int color, int outline, int inset) {
        LinearLayout view = column();
        view.setBackground(shape(color, 20, outline));
        pad(view, inset, inset, inset, inset);
        return view;
    }

    void add(LinearLayout parent, View child, int width, int height) {
        parent.addView(child, new LinearLayout.LayoutParams(size(width), size(height)));
    }

    void flex(LinearLayout parent, View child) {
        boolean row = parent.getOrientation() == LinearLayout.HORIZONTAL;
        parent.addView(child, new LinearLayout.LayoutParams(row ? 0 : MATCH, row ? WRAP : 0, 1));
    }

    void space(LinearLayout parent, int dp) {
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) add(parent, new View(context), dp, 1);
        else add(parent, new View(context), 1, dp);
    }

    void pad(View view, int start, int top, int end, int bottom) {
        view.setPaddingRelative(dp(start), dp(top), dp(end), dp(bottom));
    }

    int size(int value) { return value < 0 ? value : dp(value); }

    GradientDrawable shape(int fill, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill(fill));
        drawable.setCornerRadius(dp(radius));
        if (border != 0) drawable.setStroke(dp(1), color(border));
        return drawable;
    }

    GradientDrawable gradient(int start, int end, int radius) {
        GradientDrawable drawable = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] {start, end});
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    RippleDrawable ripple(int fill, int radius, int border, int color) {
        return new RippleDrawable(ColorStateList.valueOf(color), shape(fill, radius, border),
                shape(Color.WHITE, radius, 0));
    }

    private static final class Glyph extends View {
        private final String name;
        private final int color, size;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Glyph(Context context, String name, int color, int size) {
            super(context);
            this.name = name;
            this.color = color;
            this.size = size;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
            canvas.scale(size / 24f, size / 24f);
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.7f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            switch (name) {
                case "back":
                    line(canvas, 14, 5, 7, 12, 14, 19);
                    break;
                case "close":
                    line(canvas, 6.5f, 6.5f, 17.5f, 17.5f);
                    line(canvas, 17.5f, 6.5f, 6.5f, 17.5f);
                    break;
                case "next":
                    line(canvas, 9, 6, 15, 12, 9, 18);
                    break;
                case "sidebar":
                    canvas.drawRoundRect(2.5f, 4.5f, 21.5f, 19.5f, 3, 3, p);
                    line(canvas, 9.5f, 5, 9.5f, 19);
                    line(canvas, 5.25f, 8.5f, 7, 8.5f);
                    line(canvas, 5.25f, 11.5f, 7, 11.5f);
                    break;
                case "computer":
                    canvas.drawRoundRect(3, 4, 21, 16, 2, 2, p);
                    line(canvas, 8, 20, 16, 20);
                    line(canvas, 12, 16, 12, 20);
                    break;
                case "chat":
                    line(canvas, 4, 5, 20, 5, 20, 16, 10, 16, 4, 20, 4, 5);
                    line(canvas, 8, 9, 16, 9);
                    line(canvas, 8, 12, 13, 12);
                    break;
                case "overview":
                    for (int x = 4; x <= 13; x += 9) {
                        for (int y = 4; y <= 13; y += 9) canvas.drawRoundRect(x, y, x + 7, y + 7, 1.5f, 1.5f, p);
                    }
                    break;
                case "her":
                    path.reset();
                    path.moveTo(4, 12);
                    path.lineTo(4, 4.5f);
                    path.lineTo(8.75f, 8);
                    path.quadTo(12, 7, 15.25f, 8);
                    path.lineTo(20, 4.5f);
                    path.lineTo(20, 12);
                    path.cubicTo(23, 22, 1, 22, 4, 12);
                    canvas.drawPath(path, p);
                    p.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(9, 13.2f, 0.95f, p);
                    canvas.drawCircle(15, 13.2f, 0.95f, p);
                    break;
                case "gear":
                    line(canvas, 10, 3, 14, 3, 15, 6, 18, 6, 20, 9, 18, 12,
                            20, 15, 18, 18, 15, 18, 14, 21, 10, 21, 9, 18,
                            6, 18, 4, 15, 6, 12, 4, 9, 6, 6, 9, 6, 10, 3);
                    canvas.drawCircle(12, 12, 3, p);
                    break;
                case "refresh":
                    canvas.drawArc(4, 4, 20, 20, -35, 296, false, p);
                    line(canvas, 20, 4, 20, 9, 15, 9);
                    break;
                case "add":
                    line(canvas, 5, 12, 19, 12);
                    line(canvas, 12, 5, 12, 19);
                    break;
                case "send":
                    line(canvas, 4, 12, 20, 12);
                    line(canvas, 13, 5, 20, 12, 13, 19);
                    break;
                case "stop":
                    canvas.drawRoundRect(6, 6, 18, 18, 2, 2, p);
                    break;
                case "search":
                    canvas.drawCircle(10.4f, 10.4f, 5.4f, p);
                    line(canvas, 14.5f, 14.5f, 19, 19);
                    break;
                case "shield":
                    line(canvas, 12, 3, 20, 6, 19, 13, 17, 17, 12, 21, 7, 17,
                            5, 13, 4, 6, 12, 3);
                    line(canvas, 8, 12, 11, 15, 16, 10);
                    break;
                case "more":
                    p.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(5, 12, 1.6f, p);
                    canvas.drawCircle(12, 12, 1.6f, p);
                    canvas.drawCircle(19, 12, 1.6f, p);
                    break;
            }
            canvas.restore();
        }

        private void line(Canvas canvas, float... points) {
            path.reset();
            path.moveTo(points[0], points[1]);
            for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
            canvas.drawPath(path, p);
        }
    }
}
