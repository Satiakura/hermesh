package ai.hermesh.android;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** One conversation's exact pending question and its ephemeral, unsent form. */
final class CodingQuestionPanel {
    private static final int MAX_ITEMS = 16, MAX_OPTIONS = 64, MAX_SELECTED = 16, MAX_LABEL = 512, MAX_CUSTOM = 4096;
    private static final int MAX_ANSWER_BYTES = 46 << 10; // Leave room for protobuf framing and scope.
    record Scope(String owner, String device, String machine, String session, String run, String request,
                 boolean resumeTurn) {
        Scope(String owner, String device, String machine, String session, String run, String request) {
            this(owner, device, machine, session, run, request, false);
        }
    }
    interface Submit { void send(Scope scope, JSONObject answers, boolean decline, Consumer<Boolean> complete); }
    private record Option(String label, String description) {}
    private record Item(String id, String header, String prompt, List<Option> options, boolean multiple,
                        boolean other, boolean optional) {}
    private record Form(Scope scope, Instant deadline, List<Item> items) {}
    private static final class Answer {
        final Set<String> choices = new HashSet<>();
        String text = "";
        boolean answered() { return !choices.isEmpty() || !HerReplyDraft.clean(text).isEmpty(); }
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<Instant> now;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::update;
    private final List<Answer> drafts = new ArrayList<>();
    private final List<CompoundButton> options = new ArrayList<>();
    private Form form;
    private LinearLayout card;
    private TextView previous, next, primary, decline, deadline, feedback;
    private EditText custom;
    private BooleanSupplier authority = () -> false;
    private Submit callback;
    private String agent = "", message = "";
    private int step, pageVersion, attempt;
    private boolean sending, sent;

    CodingQuestionPanel(Activity activity, HermeshUi ui) { this(activity, ui, Instant::now); }

    CodingQuestionPanel(Activity activity, HermeshUi ui, Supplier<Instant> now) {
        this.activity = activity;
        this.ui = ui;
        this.now = now;
    }

    View bind(Scope scope, String agentDisplayName, JSONObject request, BooleanSupplier current, Submit submit) {
        Form offered = parse(scope, request);
        if (offered == null || current == null || submit == null) {
            clear();
            return null;
        }
        if (!offered.equals(form)) {
            clear();
            form = offered;
            for (int i = 0; i < offered.items.size(); i++) drafts.add(new Answer());
            card = ui.card(SURFACE, FAINT, 19);
            card.setSaveEnabled(false);
            card.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { if (view == card) update(); }
                @Override public void onViewDetachedFromWindow(View view) { if (view == card) main.removeCallbacks(tick); }
            });
        }
        authority = current;
        callback = submit;
        String name = agentDisplayName == null ? "" : agentDisplayName;
        if (card.getChildCount() == 0 || !agent.equals(name)) {
            agent = name;
            render();
        } else update();
        return card;
    }

    boolean typing() { return custom != null && custom.hasFocus(); }

    void clear() {
        if (card != null) {
            hideKeyboard();
            card.setVisibility(View.GONE);
        }
        main.removeCallbacks(tick);
        pageVersion++;
        attempt++;
        form = null;
        card = null;
        custom = null;
        callback = null;
        authority = () -> false;
        drafts.clear();
        options.clear();
        step = 0;
        sending = sent = false;
        message = "";
    }

    private void render() {
        int page = ++pageVersion;
        Item item = form.items.get(step);
        Answer answer = drafts.get(step);
        card.removeAllViews();
        options.clear();
        custom = null;
        previous = next = null;

        String heading = agent.isBlank() ? t("Agent asks", "智能体提问")
                : t(agent + " asks", agent + " 提问");
        ui.add(card, ui.title(heading, 15), MATCH, WRAP);
        if (form.scope.resumeTurn) {
            ui.space(card, 4);
            ui.add(card, ui.text(t("Agent paused for your answer", "智能体已暂停，等待你的答案"), 13, AMBER, true), MATCH, WRAP);
            ui.add(card, ui.text(t("Submitting or declining resumes the agent in this session.",
                    "提交答案或选择不回答，都会让智能体在此会话中继续。"), 13, MUTED, false), MATCH, WRAP);
        }
        feedback = ui.text("", 13, MUTED, false);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(card, feedback, MATCH, WRAP);
        deadline = ui.text("", 13, AMBER, true);
        ui.add(card, deadline, MATCH, WRAP);
        if (form.items.size() > 1) {
            LinearLayout steps = ui.row();
            previous = ui.action(t("Previous", "上一题"), false, () -> go(page, step - 1));
            next = ui.action(t("Next", "下一题"), false, () -> go(page, step + 1));
            ui.flex(steps, previous);
            TextView progress = ui.text((step + 1) + "/" + form.items.size(), 13, MUTED, true);
            progress.setContentDescription(t("Question " + (step + 1) + " of " + form.items.size(),
                    "第 " + (step + 1) + " 题，共 " + form.items.size() + " 题"));
            ui.pad(progress, 8, 0, 8, 0);
            ui.add(steps, progress, WRAP, WRAP);
            ui.flex(steps, next);
            ui.space(card, 7);
            ui.add(card, steps, MATCH, WRAP);
        }
        if (!item.header.isBlank() && !item.header.equals(item.prompt)) {
            ui.space(card, 8);
            ui.add(card, ui.text(item.header, 13, MUTED, false), MATCH, WRAP);
        }
        ui.space(card, 6);
        ui.add(card, ui.title(item.prompt, 16), MATCH, WRAP);
        if (item.optional) ui.add(card, ui.text(t("Optional", "选答"), 12, MUTED, false), MATCH, WRAP);
        if (item.multiple) ui.add(card, ui.text(t("Select multiple", "可多选"), 12, MUTED, false), MATCH, WRAP);
        for (Option choice : item.options) {
            CompoundButton option = item.multiple ? new CheckBox(activity) : new RadioButton(activity);
            option.setText(choice.description.isBlank() ? choice.label : choice.label + "\n" + choice.description);
            option.setTextColor(ui.color(INK));
            option.setTextSize(14);
            option.setMinHeight(ui.dp(48));
            option.setOnClickListener(ignored -> choose(page, item, answer, choice.label));
            options.add(option);
            ui.add(card, option, MATCH, WRAP);
        }
        if (item.other || item.options.isEmpty()) {
            custom = ui.input(item.options.isEmpty() ? t("Write your answer…", "输入你的答案…")
                    : t("Or write your own answer…", "或输入自定义答案…"), true);
            custom.setSaveEnabled(false);
            custom.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(MAX_CUSTOM) });
            custom.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            custom.setText(answer.text);
            custom.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    if (!active(page)) return;
                    answer.text = s.toString();
                    if (!HerReplyDraft.clean(answer.text).isEmpty()) answer.choices.clear();
                    message = "";
                    update();
                }
                @Override public void afterTextChanged(Editable value) {}
            });
            ui.add(card, custom, MATCH, WRAP);
        }
        ui.space(card, 9);
        primary = ui.action("", true, () -> primary(page));
        decline = ui.action(form.scope.resumeTurn ? t("Decline and resume", "不回答并继续")
                : t("Don’t Answer", "不回答"), false, () -> send(page, true));
        ui.add(card, primary, MATCH, WRAP);
        ui.space(card, 4);
        ui.add(card, decline, MATCH, WRAP);
        update();
    }

    private boolean live() {
        return card != null && card.isAttachedToWindow() && card.isShown() && !activity.isFinishing()
                && !activity.isDestroyed() && authority.getAsBoolean() && !expired();
    }

    private boolean active(int page) { return page == pageVersion && !sending && !sent && live(); }
    private boolean expired() { return form != null && form.deadline != null && !now.get().isBefore(form.deadline); }
    private boolean ready() {
        boolean answered = false;
        for (int i = 0; i < drafts.size(); i++) {
            Answer answer = drafts.get(i);
            if (!validCustom(answer.text) || !form.items.get(i).optional && !answer.answered()) return false;
            answered |= answer.answered();
        }
        return answered && !oversize();
    }

    private boolean oversize() {
        int size = 0;
        for (int i = 0; i < drafts.size(); i++) {
            Answer answer = drafts.get(i);
            if (!answer.answered()) continue;
            size += utf8(form.items.get(i).id) + utf8(HerReplyDraft.clean(answer.text)) + 12;
            for (String choice : answer.choices) size += utf8(choice) + 4;
        }
        return size > MAX_ANSWER_BYTES;
    }

    private int nextRequired() {
        boolean required = form.items.stream().anyMatch(item -> !item.optional);
        for (int i = 1; i < drafts.size(); i++) {
            int index = (step + i) % drafts.size();
            if ((!required || !form.items.get(index).optional) && !drafts.get(index).answered()) return index;
        }
        return -1;
    }

    private int nextManual(Item item) {
        int following = nextRequired();
        return item.optional && form.items.stream().noneMatch(row -> !row.optional)
                ? step + 1 < drafts.size() ? step + 1 : -1 : following;
    }

    private void update() {
        if (card == null || primary == null) return;
        main.removeCallbacks(tick);
        boolean enabled = active(pageVersion);
        Item item = form.items.get(step);
        Answer answer = drafts.get(step);
        if (previous != null) previous.setEnabled(enabled && step > 0);
        if (next != null) next.setEnabled(enabled && step + 1 < drafts.size());
        for (int i = 0; i < options.size(); i++) {
            options.get(i).setChecked(answer.choices.contains(item.options.get(i).label));
            options.get(i).setEnabled(enabled);
        }
        if (custom != null) {
            custom.setEnabled(enabled);
            custom.setError(validCustom(answer.text) ? null : t("Use up to 4,096 bytes of plain text.", "请输入不超过 4,096 字节的纯文本。"));
        }
        boolean ready = ready();
        boolean advance = !ready && nextManual(item) >= 0 && (item.optional || answer.answered() && validCustom(answer.text));
        String answerLabel = form.scope.resumeTurn ? t("Answer and resume", "提交答案并继续") : t("Answer", "提交答案");
        primary.setText(advance ? answer.answered() ? t("Continue", "继续") : t("Skip", "跳过") : answerLabel);
        primary.setEnabled(enabled && (ready || advance));
        decline.setEnabled(enabled);
        String status = expired() ? t("This question expired.", "此问题已过期。")
                : sending ? t("Sending answer…", "正在提交…")
                : oversize() ? t("Your answers are too long to submit together.", "答案合计过长，无法提交。") : message;
        feedback.setText(status);
        feedback.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
        boolean timing = !sent && form.deadline != null && !expired();
        if (timing) {
            Duration remaining = Duration.between(now.get(), form.deadline);
            long minutes = remaining.toMinutes();
            deadline.setText(minutes <= 0 ? t("Less than a minute left", "剩余不到一分钟")
                    : t(minutes + " min left", "剩余 " + minutes + " 分钟"));
            if (card.isAttachedToWindow()) main.postDelayed(tick, minutes > 0 ? 30_000 : Math.max(1, remaining.toMillis()));
        }
        deadline.setVisibility(timing ? View.VISIBLE : View.GONE);
    }

    private void choose(int page, Item item, Answer answer, String label) {
        if (!active(page)) { update(); return; }
        if (item.multiple && answer.choices.size() >= MAX_SELECTED && !answer.choices.contains(label)) {
            message = t("Select up to 16 options.", "最多可选 16 项。");
            update();
            return;
        }
        answer.text = "";
        if (item.multiple) {
            if (!answer.choices.add(label)) answer.choices.remove(label);
        } else {
            answer.choices.clear();
            answer.choices.add(label);
        }
        if (custom != null && custom.length() != 0) custom.setText("");
        message = "";
        int following = item.multiple ? -1 : nextRequired();
        if (following >= 0) go(page, following);
        else update();
    }

    private void primary(int page) {
        if (!active(page)) return;
        if (ready()) send(page, false);
        else {
            Item item = form.items.get(step);
            Answer answer = drafts.get(step);
            if (item.optional || answer.answered() && validCustom(answer.text)) go(page, nextManual(item));
        }
    }

    private void go(int page, int target) {
        if (!active(page) || target < 0 || target >= drafts.size() || step == target) return;
        hideKeyboard();
        step = target;
        render();
    }

    private void hideKeyboard() {
        if (custom == null || !custom.hasFocus()) return;
        InputMethodManager keyboard = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(custom.getWindowToken(), 0);
        custom.clearFocus();
    }

    private void send(int page, boolean skip) {
        if (!active(page) || !skip && !ready()) return;
        JSONObject result = new JSONObject();
        if (!skip) {
            for (int i = 0; i < drafts.size(); i++) {
                Answer answer = drafts.get(i);
                if (!answer.answered()) continue;
                Item item = form.items.get(i);
                JSONObject value;
                String text = HerReplyDraft.clean(answer.text);
                if (!text.isEmpty()) value = HerService.fields("customText", text);
                else {
                    JSONArray selected = new JSONArray();
                    for (Option choice : item.options) if (answer.choices.contains(choice.label)) selected.put(choice.label);
                    value = HerService.fields("selectedOptions", selected);
                }
                try { result.put(item.id, value); }
                catch (JSONException invalid) { return; }
            }
        }
        hideKeyboard();
        sending = true;
        int ticket = ++attempt;
        Scope scope = form.scope;
        update();
        callback.send(scope, result, skip, confirmed -> {
            if (attempt != ticket || !sending) return;
            sending = false;
            sent = confirmed && live();
            if (sent && scope.resumeTurn) {
                message = skip ? t("Declined. The agent can continue.", "已拒绝回答，智能体现可继续。")
                        : t("Answer sent. The agent can continue.", "答案已提交，智能体现可继续。");
            } else {
                message = sent ? skip ? t("Declined.", "已拒绝回答。") : t("Answer sent.", "答案已提交。")
                        : t("Could not confirm the answer. Check this request before trying again.", "无法确认提交结果，请核对请求后再试。");
            }
            update();
        });
    }

    private static boolean validCustom(String s) {
        String clean = HerReplyDraft.clean(s);
        return utf8(clean) <= MAX_CUSTOM && clean.codePoints().noneMatch(c -> malformed(c)
                || Character.getType(c) == Character.FORMAT || Character.isISOControl(c) && c != '\t' && c != '\n');
    }

    private static boolean validLabel(String value, int limit) {
        return value != null && !HerReplyDraft.clean(value).isEmpty() && utf8(value) <= limit
                && value.codePoints().noneMatch(c -> malformed(c) || Character.isISOControl(c)
                || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.LINE_SEPARATOR
                || Character.getType(c) == Character.PARAGRAPH_SEPARATOR);
    }

    private static boolean malformed(int c) { return c >= 0xd800 && c <= 0xdfff; }
    private static int utf8(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    private static Form parse(Scope scope, JSONObject request) {
        if (scope == null || request == null || !id(scope.owner) || !id(scope.device) || !id(scope.machine)
                || !id(scope.session) || !id(scope.run) || !id(scope.request)
                || !scope.request.equals(request.opt("requestId")) || !scope.session.equals(request.opt("sessionId"))
                || !scope.run.equals(request.opt("runId")) || !"RUNTIME_REQUEST_KIND_USER_INPUT".equals(request.opt("kind"))
                || !"RUNTIME_REQUEST_STATUS_PENDING".equals(request.opt("status"))) return null;
        String mode = scope.resumeTurn ? "RESPONSE_MODE_RESUME_TURN" : "RESPONSE_MODE_LIVE_RPC";
        if (!mode.equals(request.opt("responseMode"))) return null;
        Instant deadline = null;
        if (request.has("expiresAt")) {
            if (!(request.opt("expiresAt") instanceof String stamp)) return null;
            try { deadline = Instant.parse(stamp); } catch (DateTimeParseException invalid) { return null; }
        }
        JSONObject payload = request.optJSONObject("userInput");
        JSONArray questions = payload == null ? null : payload.optJSONArray("questions");
        if (questions == null || questions.length() == 0 || questions.length() > MAX_ITEMS) return null;
        List<Item> items = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int q = 0; q < questions.length(); q++) {
            JSONObject item = questions.optJSONObject(q);
            if (item == null || !(item.opt("id") instanceof String itemId) || !validLabel(itemId, 128)
                    || !ids.add(itemId) || item.has("secret") && !Boolean.FALSE.equals(item.opt("secret"))) return null;
            String header = item.optString("header"), prompt = item.optString("text");
            if (prompt.isBlank() && header.isBlank() || header.length() > 4096 || prompt.length() > 16_384) return null;
            List<Option> options = new ArrayList<>();
            Set<String> labels = new HashSet<>();
            JSONArray choices = item.optJSONArray("options");
            if (item.has("options") && choices == null || choices != null && choices.length() > MAX_OPTIONS) return null;
            for (int i = 0; choices != null && i < choices.length(); i++) {
                JSONObject choice = choices.optJSONObject(i);
                if (choice == null) return null;
                String label = choice.optString("label");
                if (HerReplyDraft.clean(label).isEmpty()) label = choice.optString("id");
                if (!validLabel(label, MAX_LABEL) || !labels.add(label)) return null;
                String description = choice.optString("description");
                if (description.length() > 4096) return null;
                options.add(new Option(label, description));
            }
            items.add(new Item(itemId, header, prompt.isBlank() ? header : prompt, List.copyOf(options),
                    item.optBoolean("multiSelect"), item.optBoolean("allowOther"), item.optBoolean("optional")));
        }
        return new Form(scope, deadline, List.copyOf(items));
    }

    private static boolean id(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
