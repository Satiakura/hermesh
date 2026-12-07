package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Inline review of one exact pending plan, with unsent feedback kept only in this presenter. */
final class CodingPlanReviewPanel {
    private static final int MAX_DISPLAY = 24_000, MAX_FEEDBACK = 4096, PAGE = 4096;
    record Scope(String owner, String device, String machine, String session, String run, String request,
                 boolean resumeTurn, String planSha256) {}
    interface Submit { void send(Scope target, boolean approve, String feedback, Consumer<Boolean> done); }
    private record Plan(String id, String title, String markdown) {}
    private record Offer(Scope scope, Plan plan, Instant expires) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<Instant> now;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::update;
    private LinearLayout card;
    private TextView approve, changes, cancel, submitFeedback, notice;
    private EditText editor;
    private AlertDialog fullPlan;
    private Offer offer;
    private BooleanSupplier current, mayApprove;
    private Submit submit;
    private boolean planMode, revising, busy, settled, fullOpened;
    private String agent = "", draft = "", result = "";
    private int revision, sending;

    CodingPlanReviewPanel(Activity activity, HermeshUi ui) { this(activity, ui, Instant::now); }

    CodingPlanReviewPanel(Activity activity, HermeshUi ui, Supplier<Instant> now) {
        this.activity = activity;
        this.ui = ui;
        this.now = now;
    }

    View bind(Scope scope, String agentDisplayName, boolean planMode, JSONObject request, BooleanSupplier current,
              BooleanSupplier mayApprove, Submit submit) {
        Offer shown = parse(scope, request);
        if (shown == null || current == null || mayApprove == null || submit == null) {
            clear();
            return null;
        }
        if (!shown.equals(offer)) {
            clear();
            offer = shown;
            card = ui.card(SURFACE, FAINT, 20);
            card.setSaveEnabled(false);
            card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { if (view == card) update(); }
                @Override public void onViewDetachedFromWindow(View view) {
                    if (view == card) {
                        main.removeCallbacks(expiry);
                        dismissFullPlan();
                    }
                }
            });
        }
        this.current = current;
        this.mayApprove = mayApprove;
        this.submit = submit;
        String name = agentDisplayName == null ? "" : agentDisplayName;
        if (card.getChildCount() == 0 || this.planMode != planMode || !agent.equals(name)) {
            this.planMode = planMode;
            agent = name;
            render();
        } else update();
        return card;
    }

    boolean typing() { return editor != null && editor.hasFocus(); }

    void clear() {
        ++revision;
        ++sending;
        main.removeCallbacks(expiry);
        dismissFullPlan();
        if (card != null) {
            hideKeyboard();
            card.setVisibility(View.GONE);
        }
        card = null;
        offer = null;
        editor = null;
        current = mayApprove = null;
        submit = null;
        revising = busy = settled = fullOpened = false;
        draft = result = "";
    }

    private void render() {
        boolean focus = typing();
        int page = ++revision;
        card.removeAllViews();
        card.setFocusableInTouchMode(true);
        approve = changes = cancel = submitFeedback = null;
        editor = null;
        String title = offer.plan.title.trim();
        String heading = agent.trim().isEmpty() ? t("Plan ready", "计划已就绪")
                : agent + " · " + t("Plan ready", "计划已就绪");
        ui.add(card, ui.title(heading, 15), MATCH, WRAP);
        if (planMode) {
            ui.space(card, 4);
            ui.add(card, ui.pill(t("Plan → Code", "计划 → 编码"), BLUE_INK, BLUE_LIGHT), WRAP, WRAP);
        }
        ui.space(card, 8);
        ui.add(card, ui.title(title.isEmpty() ? t("Start on this plan?", "开始执行此计划？") : title, 17), MATCH, WRAP);
        String markdown = offer.plan.markdown;
        if (markdown.length() <= MAX_DISPLAY && !markdown.trim().isEmpty()) {
            ui.space(card, 8);
            if (!MarkdownMessage.passive(ui).renderFormatted(card, markdown)) {
                TextView words = ui.text(markdown, 14, INK, false);
                words.setTextIsSelectable(true);
                ui.add(card, words, MATCH, WRAP);
            }
        } else {
            ui.space(card, 8);
            TextView excerpt = ui.text(markdown.substring(0, nextPage(markdown, 0, 1200)) + "…", 14, MUTED, false);
            ui.add(card, excerpt, MATCH, WRAP);
            ui.space(card, 4);
            ui.add(card, ui.action(t("Read full plan", "阅读完整计划"), false, () -> showFullPlan(page)), MATCH, WRAP);
        }
        if (offer.scope.resumeTurn) {
            ui.space(card, 8);
            ui.add(card, ui.text(t("The agent is paused. Approving starts work in this session.",
                    "智能体已暂停。批准后会在此会话中开始工作。"), 13, AMBER, true), MATCH, WRAP);
        }
        notice = ui.text("", 13, MUTED, false);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(card, notice, MATCH, WRAP);
        ui.space(card, 9);
        if (revising) {
            editFeedback(page);
            if (focus && editor.isEnabled()) editor.requestFocus();
        } else {
            approve = ui.action(t("Approve & Start", "批准并开始"), true, () -> send(page, true));
            changes = ui.action(t("Request Changes", "请求修改"), false, () -> {
                if (!actionable(page)) return;
                revising = true;
                result = "";
                render();
                EditText field = editor;
                if (field != null && field.requestFocus()) {
                    field.post(() -> {
                        if (editor != field || !field.isAttachedToWindow() || !field.hasFocus()) return;
                        InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
                        if (keyboard != null) keyboard.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                    });
                }
            });
            ui.add(card, new ActionRow(changes, approve), MATCH, WRAP);
        }
        update();
    }

    private void editFeedback(int page) {
        editor = ui.input(agent.trim().isEmpty() ? t("Tell the agent what to adjust…", "告诉智能体要修改什么…")
                : t("Tell " + agent + " what to adjust…", "告诉 " + agent + " 要修改什么…"), true);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editor.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(MAX_FEEDBACK) });
        editor.setSaveEnabled(false);
        editor.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        editor.setText(draft);
        editor.setSelection(editor.length());
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!actionable(page)) return;
                draft = s.toString();
                result = "";
                update();
            }
            @Override public void afterTextChanged(Editable value) {}
        });
        ui.add(card, editor, MATCH, WRAP);
        ui.space(card, 6);
        submitFeedback = ui.action(t("Send Feedback", "发送反馈"), true, () -> send(page, false));
        cancel = ui.action(t("Cancel", "取消"), false, () -> {
            if (page != revision || busy || settled) return;
            hideKeyboard();
            revising = false;
            draft = result = "";
            render();
        });
        ui.add(card, new ActionRow(cancel, submitFeedback), MATCH, WRAP);
    }

    private boolean expired() { return offer != null && offer.expires != null && !now.get().isBefore(offer.expires); }

    private boolean readable() {
        return card != null && card.isAttachedToWindow() && card.isShown() && !activity.isFinishing()
                && !activity.isDestroyed() && !expired();
    }

    private boolean live() { return readable() && current.getAsBoolean(); }
    private boolean actionable(int page) { return page == revision && !busy && !settled && fullPlan == null && live(); }
    private boolean canApprove() {
        return fullPlan == null && (offer.plan.markdown.length() <= MAX_DISPLAY || fullOpened) && mayApprove.getAsBoolean();
    }

    void dismissFullPlan() {
        AlertDialog shown = fullPlan;
        fullPlan = null;
        if (shown != null) shown.dismiss();
    }

    private void showFullPlan(int page) {
        if (page != revision || !readable() || fullPlan != null) return;
        Offer expected = offer;
        String text = expected.plan.markdown;
        List<Integer> bounds = new ArrayList<>();
        bounds.add(0);
        for (int start = 0; start < text.length(); ) {
            start = nextPage(text, start, PAGE);
            bounds.add(start);
        }
        hideKeyboard();
        LinearLayout body = ui.column();
        ui.pad(body, 20, 8, 20, 12);
        if (!expected.plan.title.trim().isEmpty()) ui.add(body, ui.title(expected.plan.title, 15), MATCH, WRAP);
        TextView progress = ui.text("", 13, MUTED, true);
        progress.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(body, progress, MATCH, WRAP);
        TextView words = ui.text("", 15, INK, false);
        words.setTextIsSelectable(true);
        ui.pad(words, 0, 10, 0, 10);
        ScrollView scroll = ui.scroll(words);
        int available = activity.getResources().getConfiguration().screenHeightDp;
        ui.add(body, scroll, MATCH, Math.max(96, Math.min(320, available / 2)));
        int[] selected = {0};
        TextView previous = ui.action(t("Previous page", "上一页"), false, null);
        TextView next = ui.action(t("Next page", "下一页"), false, null);
        ui.add(body, new ActionRow(previous, next), MATCH, WRAP);
        AlertDialog viewer = new AlertDialog.Builder(activity).setTitle(t("Full plan", "完整计划"))
                .setView(body).setPositiveButton(t("Close", "关闭"), null).create();
        Runnable renderPage = () -> {
            int index = selected[0], total = bounds.size() - 1;
            progress.setText(t("Page " + (index + 1) + " of " + total, "第 " + (index + 1) + " 页，共 " + total + " 页"));
            words.setText(text.substring(bounds.get(index), bounds.get(index + 1)));
            scroll.scrollTo(0, 0);
            previous.setEnabled(index > 0);
            next.setEnabled(index + 1 < total);
        };
        previous.setOnClickListener(ignored -> {
            if (fullPlan == viewer && offer == expected && readable() && selected[0] > 0) {
                selected[0]--;
                renderPage.run();
            }
        });
        next.setOnClickListener(ignored -> {
            if (fullPlan == viewer && offer == expected && readable() && selected[0] + 2 < bounds.size()) {
                selected[0]++;
                renderPage.run();
            }
        });
        viewer.setOnDismissListener(ignored -> {
            if (fullPlan != viewer) return;
            fullPlan = null;
            if (offer == expected && readable()) fullOpened = true;
            update();
        });
        fullPlan = viewer;
        renderPage.run();
        viewer.show();
        update();
    }

    private static int nextPage(String text, int start, int limit) {
        int end = Math.min(text.length(), start + limit);
        if (end == text.length()) return end;
        for (int i = end - 1; i >= start + limit / 2; i--) {
            if (text.charAt(i) == '\n') return i + 1;
        }
        return Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end;
    }

    /** Swift's ViewThatFits: side-by-side if both labels fit; put the primary button first in a stack. */
    private final class ActionRow extends ViewGroup {
        private final TextView secondary, primary;
        private final int columnGap = ui.dp(8), rowGap = ui.dp(4);
        private boolean sideBySide;

        ActionRow(TextView secondary, TextView primary) {
            super(activity);
            this.secondary = secondary;
            this.primary = primary;
            addView(primary, new LayoutParams(MATCH, WRAP));
            addView(secondary, new LayoutParams(MATCH, WRAP));
        }

        @Override protected void onMeasure(int width, int height) {
            int free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            primary.measure(free, free);
            secondary.measure(free, free);
            int preferred = primary.getMeasuredWidth() + secondary.getMeasuredWidth() + columnGap;
            int w = MeasureSpec.getMode(width) == MeasureSpec.UNSPECIFIED ? preferred : MeasureSpec.getSize(width);
            sideBySide = getResources().getConfiguration().fontScale < 1.4f && preferred <= w;
            int extra = Math.max(0, w - preferred) / 2;
            int first = sideBySide ? secondary.getMeasuredWidth() + extra : w;
            secondary.measure(MeasureSpec.makeMeasureSpec(first, MeasureSpec.EXACTLY), free);
            primary.measure(MeasureSpec.makeMeasureSpec(sideBySide ? w - first - columnGap : w, MeasureSpec.EXACTLY), free);
            int h = sideBySide ? Math.max(primary.getMeasuredHeight(), secondary.getMeasuredHeight())
                    : primary.getMeasuredHeight() + rowGap + secondary.getMeasuredHeight();
            setMeasuredDimension(resolveSize(w, width), resolveSize(h, height));
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            if (!sideBySide) {
                position(primary, 0, 0);
                position(secondary, 0, primary.getMeasuredHeight() + rowGap);
                return;
            }
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            position(secondary, rtl ? primary.getMeasuredWidth() + columnGap : 0,
                    (getHeight() - secondary.getMeasuredHeight()) / 2);
            position(primary, rtl ? 0 : secondary.getMeasuredWidth() + columnGap,
                    (getHeight() - primary.getMeasuredHeight()) / 2);
        }

        private void position(View child, int x, int y) {
            child.layout(x, y, x + child.getMeasuredWidth(), y + child.getMeasuredHeight());
        }
    }

    private void update() {
        if (card == null || notice == null) return;
        main.removeCallbacks(expiry);
        if (expired()) dismissFullPlan();
        boolean actions = actionable(revision);
        if (approve != null) approve.setEnabled(actions && canApprove());
        if (changes != null) changes.setEnabled(actions);
        if (editor != null) {
            editor.setEnabled(actions);
            editor.setError(!draft.trim().isEmpty() && feedback(draft).isEmpty()
                    ? t("Enter up to 4 KB of plain text.", "最多输入 4 KB 纯文本。") : null);
            submitFeedback.setEnabled(actions && !feedback(draft).isEmpty());
            cancel.setEnabled(!busy && !settled);
        }
        String message = expired() ? t("This plan review expired.", "此计划审核已过期。")
                : busy ? t("Submitting plan review…", "正在提交计划审核…") : result;
        if (message.isEmpty() && approve != null && actions && !mayApprove.getAsBoolean())
            message = t("Approve this plan on the computer running the agent.", "请在运行智能体的电脑上批准此计划。");
        notice.setText(message);
        notice.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        if (offer.expires != null && !expired() && !settled && card.isAttachedToWindow()) {
            long soon = Instant.ofEpochMilli(now.get().toEpochMilli()).plusSeconds(30).isBefore(offer.expires) ? 30_000
                    : Math.max(1, offer.expires.toEpochMilli() - now.get().toEpochMilli());
            main.postDelayed(expiry, soon);
        }
    }

    private void send(int page, boolean approval) {
        if (!actionable(page) || approval && !canApprove()) return;
        String feedback = approval ? "" : feedback(draft);
        if (!approval && feedback.isEmpty()) return;
        hideKeyboard();
        busy = true;
        result = "";
        int ticket = ++sending;
        update();
        submit.send(offer.scope, approval, feedback, confirmed -> {
            if (ticket != sending || !busy) return;
            busy = false;
            settled = confirmed && live();
            result = settled ? approval ? t("Plan approved.", "计划已批准。") : t("Feedback sent.", "反馈已发送。")
                    : t("Could not confirm this review. Check the current plan before trying again.",
                    "无法确认审核结果，请核对当前计划后再试。");
            update();
        });
    }

    private void hideKeyboard() {
        if (editor == null || !editor.hasFocus()) return;
        InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(editor.getWindowToken(), 0);
        editor.clearFocus();
    }

    private static String feedback(String raw) {
        String clean = HerReplyDraft.clean(raw);
        return bytes(clean) <= MAX_FEEDBACK && clean.codePoints().noneMatch(c ->
                c >= 0xd800 && c <= 0xdfff || Character.getType(c) == Character.FORMAT
                        || Character.isISOControl(c) && c != '\n' && c != '\t') ? clean : "";
    }

    static String fingerprint(JSONObject request) {
        Plan plan = plan(request);
        return plan == null ? "" : digest(plan);
    }

    private static String digest(Plan plan) {
        return SessionAttachments.hash((plan.id + '\0' + plan.title + '\0' + plan.markdown).getBytes(StandardCharsets.UTF_8));
    }

    private static Plan plan(JSONObject request) {
        JSONObject value = request == null ? null : request.optJSONObject("planReview");
        if (value == null || !(value.opt("planId") instanceof String id) || id.trim().isEmpty()
                || !(value.opt("markdown") instanceof String markdown) || markdown.trim().isEmpty()) return null;
        Object rawTitle = value.opt("title");
        if (rawTitle != null && !(rawTitle instanceof String)) return null;
        String title = rawTitle == null ? "" : (String) rawTitle;
        if (!field(id, 512) || !field(title, 4096) || !field(markdown, 256 << 10)) return null;
        return new Plan(id, title, markdown);
    }

    private static boolean field(String s, int limit) {
        return s.length() <= limit && bytes(s) <= limit
                && s.codePoints().noneMatch(c -> c == 0 || c >= 0xd800 && c <= 0xdfff);
    }

    private static int bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    private static Offer parse(Scope scope, JSONObject request) {
        if (scope == null || request == null || !id(scope.owner) || !id(scope.device) || !id(scope.machine)
                || !id(scope.session) || !id(scope.run) || !id(scope.request) || scope.planSha256 == null
                || !scope.request.equals(request.opt("requestId")) || !scope.session.equals(request.opt("sessionId"))
                || !scope.run.equals(request.opt("runId")) || !"RUNTIME_REQUEST_KIND_PLAN_REVIEW".equals(request.opt("kind"))
                || !"RUNTIME_REQUEST_STATUS_PENDING".equals(request.opt("status"))
                || !(scope.resumeTurn ? "RESPONSE_MODE_RESUME_TURN" : "RESPONSE_MODE_LIVE_RPC").equals(request.opt("responseMode"))) {
            return null;
        }
        Plan plan = plan(request);
        if (plan == null || !scope.planSha256.equals(digest(plan))) return null;
        Instant deadline = null;
        if (request.has("expiresAt")) {
            if (!(request.opt("expiresAt") instanceof String stamp)) return null;
            try { deadline = Instant.parse(stamp); } catch (DateTimeParseException invalid) { return null; }
        }
        return new Offer(scope, plan, deadline);
    }

    private static boolean id(String s) { return s != null && s.matches("[A-Za-z0-9_-]{1,128}"); }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
