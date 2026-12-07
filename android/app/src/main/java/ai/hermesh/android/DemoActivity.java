package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/** An in-memory sample workspace. It has no connection to the owner's service. */
public final class DemoActivity extends Activity {
    static final int RESULT_CONNECT = RESULT_FIRST_USER;

    private enum Page { SESSIONS, RELEASE, SAMPLE, HER, OVERVIEW, SETTINGS, ENVIRONMENT, ACCESS }
    private enum Release { NOT_STARTED, NEEDS_APPROVAL, APPROVED, DECLINED }

    private HermeshUi ui;
    private TranscriptViews transcript;
    private WorkspaceDrawer drawer;
    private LinearLayout root, content;
    private boolean search;
    private final ArrayList<String> herPrompts = new ArrayList<>();
    private Page page = Page.SESSIONS;
    private Release release = Release.NOT_STARTED;
    private boolean demoPaused;
    private boolean demoAgentAllowed = true;
    private Appearance.Mode demoAppearance = Appearance.Mode.SYSTEM;
    private AlertDialog approval;

    @Override protected void onCreate(Bundle state) {
        if (state != null) {
            demoAppearance = Appearance.read(state.getString("appearance", ""));
            page = Page.valueOf(state.getString("page", Page.SESSIONS.name()));
            release = Release.valueOf(state.getString("release", Release.NOT_STARTED.name()));
            demoPaused = state.getBoolean("paused");
            demoAgentAllowed = state.getBoolean("agentAllowed", true);
            ArrayList<String> prompts = state.getStringArrayList("herPrompts");
            if (prompts != null) herPrompts.addAll(prompts);
        }
        Appearance.apply(this, demoAppearance);
        super.onCreate(state);
        ui = new HermeshUi(this);
        drawer = new WorkspaceDrawer(this, ui);
        transcript = new TranscriptViews(ui);
        root = OnboardingPage.mount(this, ui, t("Demo workspace", "演示工作台"), this::showDrawer);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets area = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(area.left, area.top, area.right, area.bottom);
            return WindowInsets.CONSUMED;
        });
        root.requestApplyInsets();

        TextView notice = ui.text(t("Demo mode · No real tasks run", "演示模式 · 不会运行真实任务"), 14, AMBER, true);
        ui.pad(notice, 18, 11, 18, 11);
        notice.setBackgroundColor(ui.fill(AMBER_LIGHT));
        ui.add(root, notice, MATCH, WRAP);

        content = ui.column();
        ui.flex(root, content);

        LinearLayout routes = ui.row();
        ui.pad(routes, 14, 6, 14, 8);
        ui.flex(routes, ui.action(t("Exit demo", "退出演示"), false, this::finish));
        ui.space(routes, 8);
        ui.flex(routes, ui.action(t("Connect my computer", "连接我的电脑"), true, () -> {
            setResult(RESULT_CONNECT);
            finish();
        }));
        ui.add(root, routes, MATCH, WRAP);
        show(page);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("appearance", demoAppearance.name());
        state.putString("page", page.name());
        state.putString("release", release.name());
        state.putBoolean("paused", demoPaused);
        state.putBoolean("agentAllowed", demoAgentAllowed);
        state.putStringArrayList("herPrompts", new ArrayList<>(herPrompts));
    }

    @Override protected void onDestroy() {
        drawer.dismiss();
        if (approval != null) approval.dismiss();
        super.onDestroy();
    }

    private void showDrawer() {
        var selected = switch (page) {
            case SESSIONS, RELEASE, SAMPLE -> WorkspaceDrawer.Destination.SESSIONS;
            case HER -> WorkspaceDrawer.Destination.HER;
            case OVERVIEW -> WorkspaceDrawer.Destination.OVERVIEW;
            case ENVIRONMENT -> WorkspaceDrawer.Destination.MACHINES;
            case SETTINGS, ACCESS -> WorkspaceDrawer.Destination.SETTINGS;
        };
        List<WorkspaceDrawer.Shortcut> examples = new ArrayList<>(2);
        if (release != Release.NOT_STARTED) examples.add(new WorkspaceDrawer.Shortcut("demo", "release",
                releaseTitle(), releaseState(), page == Page.RELEASE));
        examples.add(new WorkspaceDrawer.Shortcut("demo", "sample", t("Accessibility review", "无障碍检查"),
                t("Completed", "已完成"), page == Page.SAMPLE));
        drawer.show(t("Demo workspace", "演示工作台"), t("Demo mode", "演示模式"), selected, examples, target -> {
            search = target == WorkspaceDrawer.Destination.SEARCH;
            switch (target) {
                case NEW_SESSION -> openDemoSession();
                case SESSIONS, SEARCH -> show(Page.SESSIONS);
                case HER -> { if (page != Page.HER) show(Page.HER); }
                case OVERVIEW -> show(Page.OVERVIEW);
                case MACHINES -> show(Page.ENVIRONMENT);
                case SETTINGS -> show(Page.SETTINGS);
            }
        }, example -> show(example.sessionId().equals("release") ? Page.RELEASE : Page.SAMPLE));
    }

    private void openDemoSession() {
        if (release != Release.NOT_STARTED) show(Page.RELEASE);
        else if (demoPaused) show(Page.ENVIRONMENT);
        else {
            release = Release.NEEDS_APPROVAL;
            show(Page.RELEASE);
        }
    }

    private void show(Page screen) {
        if (page == Page.HER && screen != Page.HER) {
            InputMethodManager keyboard = getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(root.getWindowToken(), 0);
        }
        page = screen;
        if (screen != Page.SESSIONS) search = false;
        content.removeAllViews();
        LinearLayout body = ui.column();
        ui.pad(body, 18, 5, 18, 12);
        ScrollView scroll = ui.scroll(body);
        ui.flex(content, scroll);
        switch (screen) {
            case SESSIONS: sessions(body); break;
            case RELEASE: release(body); break;
            case SAMPLE: sample(body); break;
            case HER: her(body, scroll); break;
            case OVERVIEW: overview(body); break;
            case SETTINGS: settings(body); break;
            case ENVIRONMENT: environment(body); break;
            case ACCESS: agentAccess(body); break;
        }
    }

    private void sessions(LinearLayout body) {
        heading(body, t("Sample sessions", "示例会话"),
                t("Try a coding session or open a finished example.", "试试编码会话，或打开一个已完成的示例。"));
        if (search) {
            EditText query = ui.input(t("Search sessions", "搜索会话"), false);
            query.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            ui.add(body, query, MATCH, WRAP);
            LinearLayout results = ui.column();
            ui.add(body, results, MATCH, WRAP);
            demoSessionRows(results, "");
            query.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    demoSessionRows(results, s.toString().trim().toLowerCase(Locale.ROOT));
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            query.post(() -> {
                if (page != Page.SESSIONS || !search || !query.requestFocus()) return;
                InputMethodManager keyboard = getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.showSoftInput(query, InputMethodManager.SHOW_IMPLICIT);
            });
        } else demoSessionRows(body, "");
    }

    private void demoSessionRows(LinearLayout body, String term) {
        body.removeAllViews();
        boolean matched = false;
        if (release == Release.NOT_STARTED) {
            if (term.isEmpty()) {
                ui.add(body, ui.action(demoPaused ? t("Demo tasks paused", "已暂停演示任务")
                        : t("Start a demo session", "开始演示会话"), !demoPaused, this::openDemoSession), MATCH, WRAP);
                matched = true;
            }
        } else if (releaseTitle().toLowerCase(Locale.ROOT).contains(term)) {
            sessionRow(body, releaseTitle(), releaseState(), () -> show(Page.RELEASE));
            matched = true;
        }
        String sample = t("Accessibility review", "无障碍检查");
        if (sample.toLowerCase(Locale.ROOT).contains(term)) {
            if (matched) ui.space(body, 12);
            sessionRow(body, sample, t("Completed", "已完成"), () -> show(Page.SAMPLE));
        } else if (!matched) ui.add(body, ui.text(t("No sessions to show", "没有可显示的会话"), 14, MUTED, false), MATCH, WRAP);
    }

    private void release(LinearLayout body) {
        heading(body, releaseTitle(), t("Sample project · Demo computer", "示例项目 · 演示电脑"));
        message(body, true, t("Draft a release checklist for the sample app.", "为示例应用起草一份发布检查清单。"));
        message(body, false, t("I drafted a short checklist. In this demo you can decide whether to accept the example change.",
                "我起草了一份简短的清单。在演示中，你可以决定是否接受这项示例变更。"));
        if (release == Release.NEEDS_APPROVAL) {
            LinearLayout request = ui.card(AMBER_LIGHT, 0, 14);
            ui.add(request, ui.title(t("Simulated approval request", "模拟授权请求"), 16), MATCH, WRAP);
            ui.space(request, 8);
            ui.add(request, ui.action(t("Review demo request", "查看演示请求"), true, this::review), MATCH, WRAP);
            ui.add(body, request, MATCH, WRAP);
        } else {
            message(body, false, release == Release.APPROVED
                    ? t("Demo result: The release checklist is ready.", "演示结果：发布检查清单已就绪。")
                    : t("Demo result: The change was skipped.", "演示结果：已跳过变更。"));
            if (release == Release.APPROVED) {
                message(body, false, t("- Verify the app starts on a clean install.\n- Confirm the main workflow.\n- Record known issues.",
                        "- 验证全新安装后应用能启动。\n- 确认主要流程可用。\n- 记录已知问题。"));
            }
        }
    }

    private void review() {
        if (release != Release.NEEDS_APPROVAL) return;
        approval = new AlertDialog.Builder(this)
                .setTitle(t("Simulated approval request", "模拟授权请求"))
                .setMessage(t("Add a release checklist to the example project. Your choice affects only this demo.",
                        "在示例项目中加入一份发布检查清单。你的选择只会影响本次演示。"))
                .setPositiveButton(t("Approve example change", "批准示例变更"), (dialog, which) -> resolve(true))
                .setNegativeButton(t("Decline example change", "拒绝示例变更"), (dialog, which) -> resolve(false))
                .show();
        approval.setOnDismissListener(dialog -> approval = null);
    }

    private void resolve(boolean approved) {
        release = approved ? Release.APPROVED : Release.DECLINED;
        show(Page.RELEASE);
    }

    private void sample(LinearLayout body) {
        heading(body, t("Accessibility review", "无障碍检查"), t("Completed · Demo computer", "已完成 · 演示电脑"));
        message(body, true, t("Review the sample settings screen for accessibility.", "检查示例设置页面的无障碍体验。"));
        message(body, false, t("All three controls have labels. I also checked that the keyboard focus follows the reading order.",
                "三个控件都已有标签。我还确认了键盘焦点会按阅读顺序移动。"));
    }

    private void her(LinearLayout body, ScrollView scroll) {
        heading(body, "Her", t("Try a conversation with the sample assistant.", "试着和示例助手对话。"));
        message(body, false, t("Hi, I’m demo Her. Ask me about the sample workspace.", "你好，我是演示版 Her。你可以问我有关示例工作台的问题。"));
        for (String prompt : herPrompts) addHerReply(body, prompt);

        LinearLayout composer = ui.row();
        ui.pad(composer, 14, 5, 14, 2);
        EditText draft = ui.input(t("Message demo Her", "给演示 Her 发消息"), false);
        draft.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        draft.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        draft.setFilters(new InputFilter[] {new InputFilter.LengthFilter(500)});
        Runnable send = () -> {
            String text = draft.getText().toString().trim();
            if (text.isEmpty()) return;
            herPrompts.add(text);
            addHerReply(body, text);
            draft.setText("");
            scroll.post(() -> scroll.scrollTo(0, body.getHeight()));
        };
        draft.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            send.run();
            return true;
        });
        ui.flex(composer, draft);
        ui.space(composer, 8);
        ui.add(composer, ui.action(t("Send in demo", "在演示中发送"), true, send), WRAP, WRAP);
        ui.add(content, composer, MATCH, WRAP);
        scroll.post(() -> scroll.scrollTo(0, body.getHeight()));
    }

    private void addHerReply(LinearLayout body, String prompt) {
        message(body, true, prompt);
        message(body, false, t("In this demo, I can help you review the release checklist and follow up on the sample sessions.",
                "在此演示中，我可以帮你检查发布清单，并跟进示例会话。"));
    }

    private void overview(LinearLayout body) {
        heading(body, t("Demo overview", "演示概览"),
                t("Sample activity for this workspace.", "此工作台的示例活动。"));
        int sessionCount = release == Release.NOT_STARTED ? 1 : 2;
        int completed = release == Release.APPROVED || release == Release.DECLINED ? 2 : 1;
        String status = sessionCount + t(" sessions", " 个会话") + "  ·  "
                + completed + t(" completed", " 个已完成");
        sessionRow(body, t("Session activity", "会话活动"), status, () -> show(Page.SESSIONS));
        ui.space(body, 12);
        LinearLayout machine = ui.card(SURFACE, FAINT, 14);
        ui.add(machine, ui.title(t("Demo computer", "演示电脑"), 17), MATCH, WRAP);
        ui.space(machine, 6);
        ui.add(machine, ui.text(t("A simulated workspace with one sample project.", "包含一个示例项目的模拟工作台。"),
                14, MUTED, false), MATCH, WRAP);
        ui.add(body, machine, MATCH, WRAP);
    }

    private void settings(LinearLayout body) {
        heading(body, t("Demo settings", "演示设置"),
                t("These changes apply only to this demo.", "此处的更改只在演示中生效。"));
        sessionRow(body, t("Appearance", "外观"), demoAppearance.title(ui),
                () -> Appearance.show(this, ui, demoAppearance, next -> {
                    demoAppearance = next;
                    recreate();
                }));
        ui.space(body, 9);
        sessionRow(body, t("Demo computer", "演示电脑"), t("Environment and projects", "运行环境与项目"),
                () -> show(Page.ENVIRONMENT));
        ui.space(body, 9);
        sessionRow(body, t("Demo agent access", "演示代理授权"), t("Sample grants", "示例授权"),
                () -> show(Page.ACCESS));
    }

    private void environment(LinearLayout body) {
        heading(body, t("Demo environment", "演示运行环境"),
                t("Demo computer · Sample project", "演示电脑 · 示例项目"));
        ui.add(body, ui.text(demoPaused ? t("Demo tasks paused", "已暂停演示任务")
                : t("Accepting demo tasks", "接收演示任务中"), 15, MUTED, true), MATCH, WRAP);
        ui.space(body, 10);
        ui.add(body, ui.action(demoPaused ? t("Resume demo tasks", "恢复演示任务") : t("Pause demo tasks", "暂停演示任务"),
                false, () -> {
                    demoPaused = !demoPaused;
                    show(Page.ENVIRONMENT);
                }), MATCH, WRAP);
    }

    private void agentAccess(LinearLayout body) {
        heading(body, t("Demo agent access", "演示代理授权"),
                t("Access to the sample project only.", "只可访问示例项目。"));
        ui.add(body, ui.text(demoAgentAllowed ? t("Demo helper · Active", "演示助手 · 有效")
                : t("Demo helper · Revoked", "演示助手 · 已撤销"), 15, MUTED, true), MATCH, WRAP);
        if (demoAgentAllowed) {
            ui.space(body, 10);
            ui.add(body, ui.action(t("Revoke demo grant", "撤销演示授权"), false, () -> {
                approval = new AlertDialog.Builder(this)
                        .setTitle(t("Revoke this demo grant?", "撤销这项演示授权？"))
                        .setMessage(t("The sample helper will lose access to the demo project.", "示例助手将无法访问演示项目。"))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(t("Revoke grant", "撤销授权"), (d, which) -> {
                            demoAgentAllowed = false;
                            show(Page.ACCESS);
                        }).show();
                approval.setOnDismissListener(d -> approval = null);
            }), MATCH, WRAP);
        }
    }

    private void heading(LinearLayout body, String title, String subtitle) {
        ui.add(body, ui.title(title, 27), MATCH, WRAP);
        ui.space(body, 6);
        ui.add(body, ui.text(subtitle, 15, MUTED, false), MATCH, WRAP);
        ui.space(body, 15);
    }

    private void sessionRow(LinearLayout body, String title, String detail, Runnable open) {
        LinearLayout row = ui.card(SURFACE, FAINT, 14);
        row.setBackground(ui.ripple(SURFACE, 20, FAINT, 0x15364fe7));
        ui.add(row, ui.title(title, 17), MATCH, WRAP);
        ui.space(row, 6);
        ui.add(row, ui.text(detail, 14, MUTED, false), MATCH, WRAP);
        row.setOnClickListener(view -> open.run());
        row.setFocusable(true);
        ui.add(body, row, MATCH, WRAP);
    }

    private void message(LinearLayout body, boolean user, String text) {
        View message = transcript.item(new JSONObject(Map.of(
                "kind", user ? "TURN_ITEM_KIND_USER_MESSAGE" : "TURN_ITEM_KIND_ASSISTANT_MESSAGE",
                "text", text)));
        if (message != null) {
            ui.add(body, message, MATCH, WRAP);
            ui.space(body, 9);
        }
    }

    private String releaseTitle() { return t("Release checklist", "发布检查清单"); }

    private String releaseState() {
        switch (release) {
            case NEEDS_APPROVAL: return t("Needs your approval", "等待授权");
            case APPROVED: return t("Completed", "已完成");
            case DECLINED: return t("Change skipped", "已跳过变更");
            default: return "";
        }
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
