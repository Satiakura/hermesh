package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Build;
import android.os.PersistableBundle;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Read-only summary of a session, with owner-scoped navigation delegated to the workspace. */
final class SessionInfoPage {
    private static final Pattern SESSION_ID = Pattern.compile(
            "s_(?:[a-z2-7]{8}_)?[0-7][0-9a-hjkmnp-tv-z]{25}");
    private static final Pattern MACHINE_ID = Pattern.compile("m_[a-z2-7]{24}");
    private final Activity activity;
    private final HermeshUi ui;
    private AlertDialog dialog;

    record Ref(String sessionId, String machineId) {
        static Ref parse(String address) {
            if (address == null || address.length() > 64) return null;
            int slash = address.indexOf('/');
            String machine = slash < 0 ? "" : address.substring(0, slash);
            String session = slash < 0 ? address : address.substring(slash + 1);
            if (!SESSION_ID.matcher(session).matches()
                    || slash >= 0 && !MACHINE_ID.matcher(machine).matches()) return null;
            return new Ref(session, machine);
        }

        String address() { return machineId.isEmpty() ? sessionId : machineId + "/" + sessionId; }
    }

    SessionInfoPage(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
    }

    void show(JSONObject session, String machineName, Consumer<Ref> open, Runnable viewChanges) {
        show(session, machineName, "", open, viewChanges);
    }

    void show(JSONObject session, String machineName, String startedBy, Consumer<Ref> open, Runnable viewChanges) {
        show(session, machineName, startedBy, open, viewChanges, null);
    }

    void show(JSONObject session, String machineName, String startedBy, Consumer<Ref> open, Runnable viewChanges,
              Consumer<SessionGitStatus.PullRequest> openPullRequest) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        dismiss();
        AlertDialog sheet = new AlertDialog.Builder(activity)
                .setTitle(t("Session info", "会话信息"))
                .setView(ui.scroll(content(session, machineName, startedBy, open, viewChanges, openPullRequest)))
                .setPositiveButton(t("Close", "关闭"), null).create();
        dialog = sheet;
        sheet.setOnDismissListener(ignored -> { if (dialog == sheet) dialog = null; });
        sheet.show();
    }

    void dismiss() {
        if (dialog == null) return;
        AlertDialog open = dialog;
        dialog = null;
        open.dismiss();
    }

    LinearLayout content(JSONObject session, String machineName, String startedBy, Consumer<Ref> open,
                         Runnable viewChanges) {
        return content(session, machineName, startedBy, open, viewChanges, null);
    }

    LinearLayout content(JSONObject session, String machineName, String startedBy, Consumer<Ref> open,
                         Runnable viewChanges, Consumer<SessionGitStatus.PullRequest> openPullRequest) {
        LinearLayout body = ui.column();
        ui.pad(body, 19, 10, 19, 19);
        TextView title = ui.title(first(field(session, "title"), t("Untitled session", "未命名会话")), 22);
        title.setTextIsSelectable(true);
        ui.add(body, title, MATCH, WRAP);
        ui.space(body, 14);

        JSONObject workspace = session.optJSONObject("workspaceStrategy");
        SessionGitStatus git = new SessionGitStatus(session);
        LinearLayout environment = section(body, t("Environment", "运行环境"));
        row(environment, t("Started by", "发起者"), actorName(session, startedBy));
        row(environment, t("Machine / project", "机器 / 项目"),
                join(first(machineName, field(session, "machineId")), field(session, "projectId"), " / "));
        row(environment, t("Coding agent", "编码智能体"), field(session, "agent"));
        String workspaceMode = field(workspace, "mode");
        if (workspaceMode.isEmpty() || workspaceMode.equals("WORKSPACE_UNSPECIFIED")) {
            workspaceMode = field(session, "workspace");
        }
        row(environment, t("Workspace", "工作区"), switch (workspaceMode) {
            case "WORKSPACE_WORKTREE" -> t("Dedicated Git worktree", "独立 Git 工作树");
            case "WORKSPACE_IN_PLACE" -> t("Shared project directory", "共享项目目录");
            default -> "";
        });
        row(environment, t("Branch", "分支"), git.branch);
        String baseRef = SessionGitStatus.plain(workspace, "baseRef", 160);
        boolean remoteBase = workspace != null && workspace.optBoolean("fromRemote");
        row(environment, remoteBase ? t("Remote base branch", "远程基准分支") : t("Base branch", "基准分支"),
                baseRef);
        if (workspace != null && "WORKSPACE_WORKTREE".equals(workspaceMode)) {
            if (workspace.optBoolean("archiveCleanupPending")) {
                row(environment, t("Archived worktree", "已归档工作树"), t("Cleanup pending", "等待清理"));
            } else if (workspace.optBoolean("worktreeKept")) {
                row(environment, t("Archived worktree", "已归档工作树"), t("Kept on the machine", "保留在机器上"));
            }
        }
        row(environment, t("Status", "状态"), state(field(session, "status")));
        row(environment, t("Started", "开始时间"), readableDate(field(session, "createdAt")));
        row(environment, t("Updated", "更新时间"), readableDate(field(session, "updatedAt")));

        SessionGitStatus.Label gitState = git.summary(ui, true);
        SessionGitStatus.Label review = git.review(ui);
        if (gitState != null || !git.target.isEmpty() || !git.commit.isEmpty()) {
            LinearLayout source = section(body, t("Git", "Git"));
            if (gitState != null) {
                TextView badge = ui.pill(gitState.text(), gitState.color(), gitState.background());
                ui.add(source, badge, WRAP, WRAP);
            }
            if (!git.target.equals(git.branch)) row(source, t("Target branch", "目标分支"), git.target);
            row(source, t("Latest commit", "最新提交"), git.commit);
            if (review != null) {
                String label = gitState != null && review.text().equals(gitState.text()) ? "" : review.text();
                row(source, t("Pull request", "拉取请求"), join(label, git.title, " · "));
            }
            if (git.pullRequest != null && openPullRequest != null) {
                action(source, t("Open pull request in browser", "在浏览器中打开拉取请求"), () -> {
                    dismiss();
                    openPullRequest.accept(git.pullRequest);
                });
            }
        }

        JSONObject selection = session.optJSONObject("modelSelection");
        JSONObject usage = session.optJSONObject("contextUsage");
        String model = first(field(selection, "model"), field(session, "model"));
        String effort = field(session, "effort");
        String mode = switch (field(session, "interactionMode")) {
            case "INTERACTION_MODE_CODE" -> t("Code", "编码");
            case "INTERACTION_MODE_PLAN" -> t("Plan", "计划");
            default -> "";
        };
        long tokensUsed = usage == null ? 0 : usage.optLong("contextUsedTokens");
        long tokenLimit = usage == null ? 0 : usage.optLong("contextLimitTokens");
        if (!model.isEmpty() || !effort.isEmpty() || !mode.isEmpty() || tokensUsed > 0 || tokenLimit > 0) {
            LinearLayout context = section(body, t("Context", "上下文"));
            row(context, t("Model", "模型"), model);
            row(context, t("Reasoning effort", "推理强度"), effort);
            row(context, t("Interaction mode", "交互模式"), mode);
            if (tokensUsed > 0 || tokenLimit > 0) {
                row(context, t("Context tokens", "上下文令牌"),
                        count(tokensUsed) + (tokenLimit > 0 ? " / " + count(tokenLimit) : ""));
            }
        }

        JSONObject importSource = session.optJSONObject("importedFrom");
        JSONObject lineage = session.optJSONObject("lineage");
        Ref parent = Ref.parse(field(lineage, "parentSessionId"));
        if (parent != null && parent.sessionId().equals(field(session, "sessionId"))) parent = null;
        String relationship = field(lineage, "relationship");
        if ("root".equals(relationship)) relationship = "";
        if (parent != null || !relationship.isEmpty() || importSource != null) {
            LinearLayout history = section(body, t("History", "会话来源"));
            if (importSource != null) {
                row(history, t("Imported from", "导入自"), field(importSource, "driver"));
                if (importSource.optBoolean("earlierOmitted")) {
                    row(history, t("Imported history", "导入的历史"), t("Only recent turns", "仅最近轮次"));
                }
            }
            if (!relationship.isEmpty()) {
                row(history, t("Relationship", "关系"), switch (relationship) {
                    case "fork", "forked" -> t("Fork", "分支会话");
                    case "child" -> t("Child session", "子会话");
                    case "subagent" -> t("Subagent session", "子智能体会话");
                    case "her" -> t("Started from Her", "由 Her 发起");
                    default -> "";
                });
            }
            if (parent != null) {
                row(history, t("Parent session", "上游会话"), parent.sessionId());
                int turn = lineage.optInt("forkedFromRunOrdinal");
                if (turn > 0) row(history, t("Forked from turn", "分支来源轮次"), count(turn));
                if (open != null) {
                    Ref source = parent;
                    action(history, t("Open parent session", "打开上游会话"), () -> {
                        dismiss();
                        open.accept(source);
                    });
                }
            }
        }

        LinearLayout inbox = section(body, t("Inbox", "站内消息"));
        String id = field(session, "sessionId"), machine = field(session, "machineId");
        row(inbox, t("Session ID", "会话 ID"), id);
        Ref ownInbox = machine.isEmpty() ? null : Ref.parse(machine + "/" + id);
        if (ownInbox != null) {
            row(inbox, t("Inbox address", "收件地址"), ownInbox.address());
            action(inbox, t("Copy inbox address", "复制收件地址"), () -> copyAddress(ownInbox.address()));
        }

        LinearLayout changes = section(body, t("Code changes", "代码变更"));
        JSONObject progress = session.optJSONObject("progress");
        JSONObject diff = progress == null ? null : progress.optJSONObject("diffStat");
        if (diff != null) {
            row(changes, t("Files changed", "文件变更数"), count(diff.optLong("filesChanged")));
            row(changes, t("Lines added / removed", "新增 / 删除行数"),
                    "+" + count(diff.optLong("insertions")) + " / −" + count(diff.optLong("deletions")));
        }
        if (viewChanges != null) {
            action(changes, t("View workspace changes", "查看工作区差异"), () -> {
                dismiss();
                viewChanges.run();
            });
        }
        return body;
    }

    private String actorName(JSONObject session, String label) {
        JSONObject actor = session.optJSONObject("actor");
        String creator = field(session, "createdBy");
        return switch (field(actor, "kind")) {
            case "ACTOR_KIND_OWNER" -> t("You", "你");
            case "ACTOR_KIND_HER" -> first(field(actor, "label"), "Her");
            case "ACTOR_KIND_SYSTEM" -> t("Hermesh", "Hermesh");
            default -> "owner".equals(creator) ? t("You", "你")
                    : first(label, field(actor, "label"), creator, field(actor, "id"));
        };
    }

    private String state(String value) {
        return switch (value) {
            case "SESSION_STATUS_IDLE" -> t("Ready", "就绪");
            case "SESSION_STATUS_RUNNING" -> t("Running", "运行中");
            case "SESSION_STATUS_PREPARING" -> t("Preparing", "准备中");
            case "SESSION_STATUS_WAITING_INPUT" -> t("Needs you", "待处理");
            case "SESSION_STATUS_QUEUED" -> t("Queued", "排队中");
            case "SESSION_STATUS_ARCHIVED" -> t("Archived", "已归档");
            case "SESSION_STATUS_CRASHED" -> t("Failed", "运行失败");
            default -> "";
        };
    }

    private LinearLayout section(LinearLayout body, String title) {
        TextView heading = ui.title(title, 16);
        ui.add(body, heading, MATCH, WRAP);
        ui.space(body, 7);
        LinearLayout card = ui.card(SURFACE, FAINT, 13);
        ui.add(body, card, MATCH, WRAP);
        ui.space(body, 14);
        return card;
    }

    private void row(LinearLayout section, String name, String value) {
        if (value == null || value.isEmpty()) return;
        if (section.getChildCount() != 0) ui.space(section, 11);
        ui.add(section, ui.text(name, 12, MUTED, true), MATCH, WRAP);
        ui.space(section, 3);
        TextView text = ui.text(value, 15, INK, false);
        text.setTextIsSelectable(true);
        ui.add(section, text, MATCH, WRAP);
    }

    private void action(LinearLayout section, String name, Runnable action) {
        if (section.getChildCount() != 0) ui.space(section, 10);
        ui.add(section, ui.action(name, false, action), MATCH, WRAP);
    }

    private void copyAddress(String address) {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        ClipData clip = ClipData.newPlainText(t("Inbox address", "收件地址"), address);
        PersistableBundle options = new PersistableBundle();
        options.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(options);
        try {
            clipboard.setPrimaryClip(clip);
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, t("Copied", "已复制"), Toast.LENGTH_SHORT).show();
        } catch (SecurityException denied) {
            Toast.makeText(activity, t("Could not copy the inbox address", "无法复制收件地址"), Toast.LENGTH_SHORT).show();
        }
    }

    private String readableDate(String value) {
        if (value.isEmpty()) return "";
        try {
            return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
                    .withLocale(activity.getResources().getConfiguration().getLocales().get(0))
                    .withZone(ZoneId.systemDefault()).format(Instant.parse(value));
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    private String count(long value) {
        return NumberFormat.getIntegerInstance(activity.getResources().getConfiguration().getLocales().get(0))
                .format(Math.max(0, value));
    }

    private static String join(String a, String b, String delimiter) {
        return a.isEmpty() ? b : b.isEmpty() ? a : a + delimiter + b;
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isEmpty()) return value;
        return "";
    }

    private static String field(JSONObject fields, String key) {
        return fields == null || fields.isNull(key) ? "" : fields.optString(key);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
