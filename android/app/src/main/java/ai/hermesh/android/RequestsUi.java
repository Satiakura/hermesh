package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.AMBER;
import static ai.hermesh.android.HermeshUi.AMBER_LIGHT;
import static ai.hermesh.android.HermeshUi.FAINT;
import static ai.hermesh.android.HermeshUi.INK;
import static ai.hermesh.android.HermeshUi.LIGHT;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.SURFACE;
import static ai.hermesh.android.HermeshUi.WRAP;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RequestsUi {
    private static final String PENDING = "RUNTIME_REQUEST_STATUS_PENDING";
    private static final String TOOL = "RUNTIME_REQUEST_KIND_TOOL_APPROVAL";
    private static final String INPUT = "RUNTIME_REQUEST_KIND_USER_INPUT";
    private static final String PLAN = "RUNTIME_REQUEST_KIND_PLAN_REVIEW";
    private static final String SECRET = "RUNTIME_REQUEST_KIND_SECRET_INPUT";
    private static final int PREVIEW_LIMIT = 24_000;
    private static final int MAX_PLAN_FEEDBACK_BYTES = 4_096;

    private final Activity activity;
    private final HermeshUi ui;
    private final HermeshClient client;
    private final Function<JSONObject, Predicate<String>> planRevision;
    private AlertDialog activeDialog;
    private JSONObject activeRequest;

    RequestsUi(Activity activity, HermeshUi ui, HermeshClient client) {
        this(activity, ui, client, client::bindPlanRevision);
    }

    RequestsUi(Activity activity, HermeshUi ui, HermeshClient client,
               Function<JSONObject, Predicate<String>> planRevision) {
        this.activity = activity;
        this.ui = ui;
        this.client = client;
        this.planRevision = planRevision;
    }

    void sync(JSONArray requests, boolean canRespond) {
        if (activeRequest == null) return;
        if (canRespond && requests != null) {
            String requestId = id(activeRequest);
            for (int i = 0; i < requests.length(); i++) {
                JSONObject current = requests.optJSONObject(i);
                if (current != null && requestId.equals(id(current)) && isPending(current)
                        && activeRequest.toString().equals(current.toString())) return;
            }
        }
        dismiss();
    }

    void dismiss() {
        if (activeDialog != null) activeDialog.dismiss();
        activeDialog = null;
        activeRequest = null;
    }

    View card(JSONObject request, boolean canRespond) {
        return card(request, canRespond, false);
    }

    View card(JSONObject request, boolean canRespond, boolean requiresComputer) {
        if (request == null || !isPending(request)) return null;
        String kind = request.optString("kind");
        JSONObject payload;
        String title;
        String summary;
        switch (kind) {
            case TOOL:
                payload = child(request, "approval");
                title = ui.t("Tool approval", "工具授权");
                summary = first(payload.optString("toolName"), payload.optString("toolCategory"),
                        payload.optString("reason"));
                break;
            case INPUT:
                JSONArray questions = questions(request);
                payload = questions.optJSONObject(0);
                title = ui.t("The agent has a question", "代理正在等你回答");
                summary = payload == null ? "" : first(payload.optString("text"), payload.optString("header"));
                break;
            case PLAN:
                payload = child(request, "planReview");
                title = ui.t("Plan review", "计划审阅");
                summary = payload.optString("title");
                break;
            case SECRET:
                payload = child(request, "secretInput");
                title = ui.t("Sensitive input required", "需要输入敏感信息");
                summary = payload.optString("label");
                break;
            default:
                title = ui.t("Response needed", "需要回应");
                summary = "";
                break;
        }
        LinearLayout card = ui.card(SURFACE, FAINT, 16);
        ui.add(card, ui.eyebrow(ui.t("Waiting for you", "等你处理"), AMBER), MATCH, WRAP);
        ui.space(card, 6);
        ui.add(card, ui.title(title, 17), MATCH, WRAP);
        if (!blank(summary)) {
            ui.space(card, 6);
            TextView description = ui.text(summary, 14, MUTED, false);
            ui.limit(description, 3);
            ui.add(card, description, MATCH, WRAP);
        }
        ui.space(card, 12);
        if (SECRET.equals(kind) || (INPUT.equals(kind) && hasSecretQuestion(questions(request)))) {
            ui.add(card, ui.text(ui.t("Enter this on the computer running the agent.",
                    "请在运行代理的电脑上输入。"), 14, MUTED, false), MATCH, WRAP);
        } else if (requiresComputer) {
            ui.add(card, ui.text(ui.t("Review this request on the computer running the agent.",
                    "请在运行代理的电脑上查看此请求。"), 14, MUTED, false), MATCH, WRAP);
        } else if (!canRespond) {
            ui.add(card, ui.text(ui.t("Reconnect to respond.", "重新连接后可处理。"),
                    14, MUTED, false), MATCH, WRAP);
        } else if (TOOL.equals(kind)) {
            ui.add(card, ui.action(ui.t("Review request", "查看授权详情"), false,
                    () -> reviewTool(request)), MATCH, WRAP);
        } else if (INPUT.equals(kind) && questions(request).length() > 0) {
            ui.add(card, ui.action(ui.t("Answer", "回答"), false,
                    () -> answerQuestions(request)), MATCH, WRAP);
        } else if (PLAN.equals(kind)) {
            ui.add(card, ui.action(ui.t("Review plan", "查看计划"), false,
                    () -> reviewPlan(request)), MATCH, WRAP);
        } else {
            ui.add(card, ui.text(ui.t("Review this request on the computer running the agent.",
                    "请在运行代理的电脑上查看此请求。"), 14, MUTED, false), MATCH, WRAP);
        }
        return card;
    }

    private void reviewTool(JSONObject request) {
        JSONObject approval = child(request, "approval");
        LinearLayout panel = panel();
        String tool = first(approval.optString("toolName"), approval.optString("toolCategory"));
        if (approval.optBoolean("outsideWorkspace")) {
            ui.add(panel, ui.pill(ui.t("Outside the workspace", "涉及工作区以外"),
                    AMBER, AMBER_LIGHT), WRAP, WRAP);
            ui.space(panel, 12);
        }
        String command = approval.optString("command");
        String path = approval.optString("targetPath");
        String diff = approval.optString("diffPreview");
        String reason = approval.optString("reason");
        section(panel, ui.t("Tool", "工具"), tool, false);
        section(panel, ui.t("Reason", "原因"), reason, false);
        section(panel, ui.t("Command", "命令"), command, true);
        section(panel, ui.t("Target", "目标"), path, true);
        section(panel, ui.t("Proposed changes", "拟议变更"), diff, true);
        boolean reviewOnHost = blank(first(tool, command, path, diff, reason))
                || command.length() > PREVIEW_LIMIT || path.length() > PREVIEW_LIMIT
                || diff.length() > PREVIEW_LIMIT || reason.length() > PREVIEW_LIMIT;
        if (reviewOnHost) {
            ui.add(panel, ui.text(ui.t("Review the full request on the computer running the agent.",
                    "请在运行代理的电脑上查看完整授权请求。"), 14, MUTED, false), MATCH, WRAP);
        }
        AlertDialog.Builder builder = dialog(ui.t("Review tool request", "审阅工具请求"), panel)
                .setNeutralButton(ui.t("Decline", "拒绝"), (d, i) -> {
                    if (isPending(request)) client.answer(id(request), new JSONObject(), true);
                });
        if (!reviewOnHost) {
            builder.setPositiveButton(ui.t("Allow once", "仅允许这一次"), (d, i) -> {
                if (isPending(request)) client.answer(id(request), new JSONObject(), false);
            });
        }
        show(request, builder);
    }

    private void reviewPlan(JSONObject request) {
        JSONObject plan = child(request, "planReview");
        LinearLayout panel = panel();
        String markdown = plan.optString("markdown");
        String title = plan.optString("title");
        section(panel, title, markdown, false);
        boolean reviewOnHost = blank(markdown) || markdown.length() > PREVIEW_LIMIT;
        if (reviewOnHost) {
            ui.add(panel, ui.text(ui.t("Review the full plan on the computer running the agent.",
                    "请在运行代理的电脑上查看完整计划。"), 14, MUTED, false), MATCH, WRAP);
        }
        AlertDialog.Builder builder = dialog(ui.t("Review plan", "审阅计划"), panel)
                .setNeutralButton(ui.t("Request changes", "请求修改"), null);
        AlertDialog review = show(request, builder);
        if (review != null) review.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (activeDialog == review && isPendingPlan(request)) editPlanFeedback(request);
        });
    }

    private void editPlanFeedback(JSONObject request) {
        Predicate<String> submit = planRevision.apply(request);
        if (submit == null) {
            dismiss();
            return;
        }
        LinearLayout panel = panel();
        EditText feedback = ui.input(ui.t("Tell the agent what to change", "告诉智能体要修改什么"), true);
        feedback.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        ui.add(panel, feedback, MATCH, WRAP);
        TextView validation = ui.text(ui.t("Enter up to 4 KB of plain text.", "最多输入 4 KB 纯文本。"),
                13, MUTED, false);
        validation.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(panel, validation, MATCH, WRAP);
        AlertDialog editor = show(request, dialog(ui.t("Request plan changes", "请求修改计划"), panel)
                .setPositiveButton(ui.t("Send feedback", "发送反馈"), null));
        if (editor == null) return;
        View send = editor.getButton(DialogInterface.BUTTON_POSITIVE);
        send.setEnabled(false);
        feedback.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                send.setEnabled(activeDialog == editor && !planFeedback(s.toString()).isEmpty());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        send.setOnClickListener(v -> {
            if (!send.isEnabled()) return;
            String message = planFeedback(feedback.getText().toString());
            if (message.isEmpty()) return;
            if (activeDialog != editor || !isPendingPlan(request)) {
                editor.dismiss();
                return;
            }
            send.setEnabled(false);
            if (submit.test(message)) dismiss();
            else validation.setText(ui.t("This request changed or is already being sent. Reopen it to try again.",
                    "请求已变化或正在发送。请重新打开后重试。"));
        });
    }

    static String planFeedback(String raw) {
        String plain = raw.strip();
        if (plain.isEmpty() || plain.length() > MAX_PLAN_FEEDBACK_BYTES
                || plain.getBytes(StandardCharsets.UTF_8).length > MAX_PLAN_FEEDBACK_BYTES
                || plain.codePoints().allMatch(ch -> Character.isWhitespace(ch) || Character.isSpaceChar(ch))
                || plain.codePoints().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\t')) return "";
        return plain;
    }

    static boolean isPendingPlan(JSONObject request) {
        return request != null && PLAN.equals(request.optString("kind")) && isPending(request);
    }

    private void answerQuestions(JSONObject request) {
        JSONArray questions = questions(request);
        if (hasSecretQuestion(questions)) return;
        LinearLayout panel = panel();
        List<QuestionForm> forms = new ArrayList<>();
        if (!canShowQuestionForm(questions)) {
            ui.add(panel, ui.text(ui.t("Open this question on the computer running the agent.",
                    "请在运行代理的电脑上打开这个问题。"), 14, MUTED, false), MATCH, WRAP);
            show(request, dialog(ui.t("Question", "问题"), panel));
            return;
        }
        for (int i = 0; i < questions.length(); i++)
            forms.add(new QuestionForm(panel, questions.optJSONObject(i)));
        TextView validation = ui.text("", 14, HermeshUi.RED, true);
        validation.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        validation.setGravity(Gravity.START);
        validation.setVisibility(View.GONE);
        ui.add(panel, validation, MATCH, WRAP);
        AlertDialog shown = show(request, dialog(ui.t("Answer the agent", "回答代理"), panel)
                .setNeutralButton(ui.t("Decline", "不回答"), (d, i) -> {
                    if (isPending(request)) client.answer(id(request), new JSONObject(), true);
                })
                .setPositiveButton(ui.t("Send answer", "提交答案"), null));
        if (shown == null) return;
        shown.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!isPending(request)) {
                shown.dismiss();
                return;
            }
            JSONObject answers = new JSONObject();
            try {
                for (QuestionForm form : forms) {
                    JSONObject answer = form.answer();
                    if (answer != null) answers.put(form.id, answer);
                    else if (!form.optional) {
                        validation.setText(ui.t("Please answer every required question.", "请回答所有必答问题。"));
                        validation.setVisibility(View.VISIBLE);
                        validation.requestRectangleOnScreen(new android.graphics.Rect(
                                0, 0, validation.getWidth(), validation.getHeight()));
                        return;
                    }
                }
            } catch (JSONException failure) {
                validation.setText(ui.t("Could not prepare your answer.", "无法生成答案。"));
                validation.setVisibility(View.VISIBLE);
                return;
            }
            shown.dismiss();
            client.answer(id(request), answers, false);
        });
    }

    private final class QuestionForm {
        final String id;
        final boolean optional;
        final List<CompoundButton> buttons = new ArrayList<>();
        final List<String> optionValues = new ArrayList<>();
        final EditText text;

        QuestionForm(LinearLayout panel, JSONObject question) {
            id = question.optString("id");
            optional = question.optBoolean("optional");
            String header = question.optString("header");
            String prompt = question.optString("text");
            if (!blank(header))
                ui.add(panel, ui.title(header, 16), MATCH, WRAP);
            if (!blank(prompt)) {
                if (!blank(header)) ui.space(panel, 4);
                ui.add(panel, ui.text(prompt, 15, INK, false), MATCH, WRAP);
            }
            if (optional) {
                ui.space(panel, 4);
                ui.add(panel, ui.text(ui.t("Optional", "选答"), 12, MUTED, false), MATCH, WRAP);
            }
            ui.space(panel, 8);
            JSONArray options = question.optJSONArray("options");
            boolean multiple = question.optBoolean("multiSelect");
            RadioGroup group = new RadioGroup(activity);
            group.setOrientation(RadioGroup.VERTICAL);
            if (options != null) {
                for (int i = 0; i < options.length(); i++) {
                    JSONObject option = options.optJSONObject(i);
                    if (option == null) continue;
                    String name = first(option.optString("label"), option.optString("id"));
                    if (blank(name)) continue;
                    String description = option.optString("description");
                    CompoundButton button = multiple ? new CheckBox(activity) : new RadioButton(activity);
                    styleOption(button, blank(description) ? name : name + "\n" + description);
                    if (multiple) ui.add(panel, button, MATCH, WRAP);
                    else group.addView(button, new RadioGroup.LayoutParams(MATCH, WRAP));
                    buttons.add(button);
                    // The upstream adapters resolve selectedOptions by the option label.
                    optionValues.add(name);
                }
            }
            boolean other = question.optBoolean("allowOther");
            boolean hasOptions = !buttons.isEmpty();
            if (hasOptions && !multiple) {
                if (optional) group.addView(radio(ui.t("Skip this question", "跳过此题")),
                        new RadioGroup.LayoutParams(MATCH, WRAP));
                if (other) {
                    RadioButton otherButton = radio(ui.t("Write another answer", "输入其他答案"));
                    group.addView(otherButton, new RadioGroup.LayoutParams(MATCH, WRAP));
                    text = input();
                    text.setVisibility(View.GONE);
                    ui.add(panel, group, MATCH, WRAP);
                    ui.add(panel, text, MATCH, WRAP);
                    group.setOnCheckedChangeListener((g, choice) -> text.setVisibility(
                            choice == otherButton.getId() ? View.VISIBLE : View.GONE));
                } else {
                    ui.add(panel, group, MATCH, WRAP);
                    text = null;
                }
            } else if (!hasOptions || other) {
                text = input();
                ui.add(panel, text, MATCH, WRAP);
            } else {
                text = null;
            }
            ui.space(panel, 16);
        }

        JSONObject answer() throws JSONException {
            JSONArray selected = new JSONArray();
            for (int i = 0; i < buttons.size(); i++) {
                if (buttons.get(i).isChecked()) selected.put(optionValues.get(i));
            }
            String custom = text == null || text.getVisibility() != View.VISIBLE
                    ? "" : text.getText().toString().trim();
            if (selected.length() == 0 && blank(custom)) return null;
            return new JSONObject().put("selectedOptions", selected).put("customText", custom);
        }
    }

    private EditText input() {
        EditText field = ui.input(ui.t("Type your answer", "输入你的答案"), true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        return field;
    }

    private RadioButton radio(String label) {
        RadioButton button = new RadioButton(activity);
        styleOption(button, label);
        return button;
    }

    private void styleOption(CompoundButton button, String label) {
        button.setId(View.generateViewId());
        button.setText(label);
        button.setTextSize(14);
        button.setTextColor(ui.color(INK));
        button.setMinHeight(ui.dp(48));
    }

    private LinearLayout panel() {
        LinearLayout panel = ui.column();
        ui.pad(panel, 22, 12, 22, 6);
        panel.setFocusableInTouchMode(true);
        return panel;
    }

    private AlertDialog.Builder dialog(String title, LinearLayout panel) {
        ScrollView scroll = ui.scroll(panel);
        scroll.setFillViewport(false);
        return new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton(ui.t("Close", "关闭"), null);
    }

    private AlertDialog show(JSONObject request, AlertDialog.Builder builder) {
        if (!isPending(request) || activity.isFinishing() || activity.isDestroyed()) return null;
        dismiss();
        AlertDialog dialog = builder.create();
        activeDialog = dialog;
        activeRequest = request;
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                activeDialog = null;
                activeRequest = null;
            }
        });
        dialog.show();
        return dialog;
    }

    private void section(LinearLayout panel, String label, String value, boolean monospace) {
        if (blank(value)) return;
        if (!blank(label)) {
            TextView heading = ui.text(label, 13, INK, true);
            heading.setAccessibilityHeading(true);
            ui.add(panel, heading, MATCH, WRAP);
            ui.space(panel, 6);
        }
        String display = value.length() > PREVIEW_LIMIT
                ? value.substring(0, PREVIEW_LIMIT) + "\n…" : value;
        TextView body = ui.text(display, 14, INK, false);
        body.setTextIsSelectable(true);
        if (monospace) {
            body.setTypeface(Typeface.MONOSPACE);
            ui.pad(body, 10, 10, 10, 10);
            body.setBackground(ui.shape(LIGHT, 10, 0));
        }
        ui.add(panel, body, MATCH, WRAP);
        ui.space(panel, 12);
    }

    private static boolean isPending(JSONObject request) {
        if (blank(id(request)) || !PENDING.equals(request.optString("status"))) return false;
        String expires = request.optString("expiresAt");
        try {
            return blank(expires) || Instant.now().isBefore(Instant.parse(expires));
        } catch (DateTimeParseException failure) {
            return false;
        }
    }

    private static String id(JSONObject request) {
        return request.optString("requestId");
    }

    private static JSONObject child(JSONObject parent, String key) {
        JSONObject value = parent.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static JSONArray questions(JSONObject request) {
        JSONArray value = child(request, "userInput").optJSONArray("questions");
        return value == null ? new JSONArray() : value;
    }

    private static boolean hasSecretQuestion(JSONArray questions) {
        for (int i = 0; i < questions.length(); i++) {
            JSONObject question = questions.optJSONObject(i);
            if (question != null && question.optBoolean("secret")) return true;
        }
        return false;
    }

    private static boolean canShowQuestionForm(JSONArray questions) {
        if (questions.length() == 0) return false;
        for (int i = 0; i < questions.length(); i++) {
            JSONObject question = questions.optJSONObject(i);
            if (question == null || blank(question.optString("id"))) return false;
        }
        return true;
    }

    private static boolean blank(String value) {
        return value.trim().isEmpty();
    }

    private static String first(String... values) {
        for (String value : values) {
            if (!blank(value)) return value;
        }
        return "";
    }
}
