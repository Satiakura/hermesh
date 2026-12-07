package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** Provider recipes and login instructions for one paired execution machine. */
final class ProviderMaintenancePage {
    interface Submit {
        void submit(String machineId, String machineName, JSONObject operation, EnvironmentSettings.Result result);
    }

    interface HerHandoff {
        boolean ready(String machineId);
        HerProviderHandoff.Link linked(String machineId, String provider);
        void start(HerProviderHandoff.Target target, BooleanSupplier current, EnvironmentSettings.Result result);
        void open(String machineId, String provider, HerProviderHandoff.Link link, Runnable beforeOpen);
        default Runnable watch(Runnable changed) { return () -> {}; }
    }

    private record Provider(String id, String name, String packageName, String login) {}

    private static final List<Provider> PROVIDERS = List.of(
            new Provider("claude", "Claude Code", "@anthropic-ai/claude-code", "claude"),
            new Provider("codex", "Codex", "@openai/codex", "codex login"),
            new Provider("copilot", "GitHub Copilot", "@github/copilot", "copilot"),
            new Provider("opencode", "OpenCode", "@opencode/cli", "opencode auth login"),
            new Provider("qwen", "Qwen Code", "@qwen-code/qwen-code", "qwen"),
            new Provider("auggie", "Auggie", "@augmentcode/auggie", "auggie login"),
            new Provider("kimi", "Kimi Code", "@moonshot-ai/kimi-code", "kimi"),
            new Provider("qoder", "Qoder", "@qoder-ai/qodercli", "qodercli"),
            new Provider("qoder-cn", "Qoder CN", "@qodercn-ai/qoderclicn", "qoderclicn"),
            new Provider("codebuddy", "CodeBuddy", "@tencent-ai/codebuddy-code", "codebuddy"),
            new Provider("grok", "Grok Build", "@xai-official/grok", "grok"),
            new Provider("antigravity", "Antigravity", "", "hermesh agent login antigravity"),
            new Provider("cursor", "Cursor", "", ""),
            new Provider("goose", "Goose", "", ""),
            new Provider("kiro", "Kiro", "", ""),
            new Provider("deepseek", "DeepSeek Harness", "", ""));
    private static final Pattern MACHINE_ID = Pattern.compile("m_[a-z2-7]{24}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{8,80}");
    private static final Pattern STABLE_VERSION = Pattern.compile(
            "(0|[1-9][0-9]*)(?:\\.(0|[1-9][0-9]*)(?:\\.(0|[1-9][0-9]*)(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?)?)?");

    record Plan(String machineId, String machineName, String provider, String packageName, String account,
                String action, String expectedVersion, String targetVersion, String priorRequestId) {
        JSONObject operation(String newRequestId) {
            return fields("requestId", "cancel".equals(action) ? priorRequestId : newRequestId, "provider", provider,
                    "action", action, "expectedVersion", expectedVersion, "targetVersion", targetVersion);
        }
    }

    private record Row(Provider provider, JSONObject agent, JSONObject capability, JSONObject receipt) {
        String phase() { return receipt.optString("phase"); }
        boolean managed() {
            return !provider.packageName.isEmpty() && provider.packageName.equals(capability.optString("package"));
        }
        boolean canSignIn() {
            return agent.optBoolean("available") && !agent.optBoolean("disabled") && !agent.optBoolean("loggedIn");
        }
        boolean hasAutoPolicy() {
            return managed() && !capability.optString("managedVersion").isEmpty();
        }
    }

    private record TestResult(String provider, JSONObject response, String failure) {}
    private record HerReview(HerProviderHandoff.Target target, String machineName, String phase,
                             String operation, String problem, String version, String managedVersion, String targetVersion) {}
    private record HerLinkState(String session, HerProviderHandoff.Phase phase) {}
    private record HerState(boolean ready, List<HerLinkState> links) {}

    static boolean isRemote(JSONObject machine) {
        return machine != null && !machine.optBoolean("local") && MACHINE_ID.matcher(machine.optString("machineId")).matches();
    }

    static void show(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc, Submit submit) {
        show(activity, machine, rpc, submit, null);
    }

    static void show(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc, Submit submit, HerHandoff her) {
        show(activity, machine, rpc, submit, her, () -> {});
    }

    static void show(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc, Submit submit, HerHandoff her,
                     Runnable closeParent) {
        if (isRemote(machine)) new ProviderMaintenancePage(activity, machine, rpc, submit, her, closeParent).show();
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final EnvironmentSettings.Rpc rpc;
    private final Submit submit;
    private final HerHandoff her;
    private final Runnable closeParent;
    private final String machineId;
    private final LinearLayout content;
    private JSONObject machine;
    private AlertDialog dialog, confirmation;
    private boolean fresh, busy, accepted;
    private Plan retry;
    private String retryId;
    private TestResult testResult;
    private HerState herState;
    private AtomicBoolean herLease;
    private Runnable unwatchHer;
    private String notice = "";

    private ProviderMaintenancePage(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc, Submit submit,
                                    HerHandoff her, Runnable closeParent) {
        this.activity = activity;
        this.machine = machine;
        this.rpc = rpc;
        this.submit = submit;
        this.her = her;
        this.closeParent = closeParent;
        this.machineId = machine.optString("machineId");
        ui = new HermeshUi(activity);
        content = ui.column();
        content.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(18));
    }

    private void show() {
        dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Install or sign in to coding agents", "安装或登录编码智能体"))
                .setView(ui.scroll(content)).setPositiveButton(android.R.string.ok, null).show();
        dialog.setOnDismissListener(ignored -> {
            if (confirmation != null) confirmation.dismiss();
            if (herLease != null) herLease.set(false);
            if (unwatchHer != null) unwatchHer.run();
        });
        if (her != null) unwatchHer = her.watch(() -> {
            if (showing() && !busy && !herState().equals(herState)) render(notice);
        });
        refresh("");
    }

    private boolean showing() {
        return !activity.isFinishing() && !activity.isDestroyed() && dialog.isShowing();
    }

    private void read(EnvironmentSettings.Result result) {
        rpc.call("ListMachines", new JSONObject(), (response, error) -> {
            if (!showing()) return;
            JSONObject next = findMachine(response, machineId);
            if (next == null && error == null) error = t("This machine is no longer listed.", "这台机器已不在列表中。");
            if (next != null) {
                machine = next;
                observeReceipt(next);
            }
            fresh = next != null && error == null;
            result.complete(next, error);
        });
    }

    private void refresh(String notice) {
        busy = true;
        render(notice);
        read((next, error) -> {
            busy = false;
            render(error == null ? notice : (notice.isEmpty() ? error : notice + "\n" + error));
        });
    }

    private void render(String notice) {
        this.notice = notice;
        herState = her == null ? null : herState();
        content.removeAllViews();
        line(machineName(machine), INK);
        line(machineId, MUTED);
        if (busy) line(t("Working…", "正在处理…"), MUTED);
        if (!notice.isBlank()) line(notice, AMBER);
        boolean live = fresh && isOnline(machine);
        if (!live && !busy) line(t("Connect this machine and refresh its status before making changes.",
                "请先连接这台机器并刷新状态，再进行更改。"), MUTED);
        if (!busy) action(t("Refresh provider status", "刷新代理状态"), () -> refresh(""));
        List<Row> rows = rows(machine);
        if (rows.isEmpty() && !busy) line(t("This machine has not reported any supported coding agents.",
                "这台机器尚未报告受支持的编码智能体。"), MUTED);
        for (Row row : rows) {
            ui.space(content, 14);
            ui.add(content, ui.title(row.provider.name, 17), MATCH, WRAP);
            line(status(row), row.agent.optBoolean("available") ? GREEN : MUTED);
            String installed = row.agent.optString("version");
            if (!installed.isBlank()) line(t("Installed version: ", "已安装版本：") + installed, MUTED);
            if (row.managed()) {
                line("npm · " + row.provider.packageName, MUTED);
            } else if (row.agent.optBoolean("available")) {
                line(t("Installed outside Hermesh", "由 Hermesh 以外的工具安装"), MUTED);
            } else {
                line(t("Managed installation is not offered by this machine.", "这台机器不提供托管安装。"), MUTED);
            }
            if (!row.phase().isEmpty()) line(phaseLabel(row.phase()), MUTED);
            if (row.hasAutoPolicy()) {
                line(row.capability.optBoolean("autoUpdate") ? t("Automatic updates: On", "自动更新：开启")
                        : t("Automatic updates: Off", "自动更新：关闭"), MUTED);
            }
            if (testResult != null && testResult.provider.equals(row.provider.id)) showTestResult(testResult);
            boolean linkedActive = renderHer(row, live);
            if (busy || !live) continue;
            boolean awaitingReceipt = accepted && retry != null && row.provider.id.equals(retry.provider);
            Plan selected = plan(machine, row);
            if (selected != null && submit != null && !awaitingReceipt && (!linkedActive || "cancel".equals(selected.action))) {
                String label = verb(selected.action);
                if ("update".equals(selected.action) && machine.optJSONObject("status").optInt("runningSessions") > 0) {
                    label = t("Update when idle", "空闲时更新");
                }
                action(label + " · " + row.provider.name, () -> confirm(selected, row.provider.name));
            }
            Plan auto = autoPlan(machine, row);
            if (auto != null && submit != null && !awaitingReceipt && !linkedActive) {
                action(verb(auto.action) + " · " + row.provider.name, () -> confirm(auto, row.provider.name));
            }
            if (row.canSignIn() && !active(row.phase()) && !row.provider.login.isEmpty()) {
                action(t("Sign-in instructions", "登录说明") + " · " + row.provider.name, () -> showLogin(row.provider));
            }
            if (canTest(machine, row) && !awaitingReceipt && !linkedActive) {
                action(t("Test agent", "测试智能体") + " · " + row.provider.name, () -> confirmTest(row.provider));
            }
        }
        if (live && !busy && !rows.isEmpty()) {
            action(t("Check again", "重新检查"), this::recheck);
        }
    }

    private HerState herState() {
        List<HerLinkState> links = new ArrayList<>();
        for (Row row : rows(machine)) links.add(linkState(her.linked(machineId, row.provider.id)));
        return new HerState(her.ready(machineId), links);
    }

    private static HerLinkState linkState(HerProviderHandoff.Link link) {
        return link == null ? null : new HerLinkState(link.session(), link.phase());
    }

    private boolean renderHer(Row row, boolean live) {
        if (her == null || busy) return false;
        String provider = row.provider.id, name = row.provider.name;
        HerProviderHandoff.Link linked = her.linked(machineId, provider);
        boolean linkedActive = activeHer(linked);
        if (linked != null) {
            String title = switch (linked.phase()) {
                case ATTENTION -> t("Confirm in Chat", "在对话中确认");
                case RUNNING, FAILED, DONE -> t("View Chat", "查看对话");
            };
            if (linked.phase() == HerProviderHandoff.Phase.RUNNING) line(t("Her is working…", "Her 正在处理…"), MUTED);
            action(title + " · " + name, () -> {
                HerProviderHandoff.Link current = her.linked(machineId, provider);
                if (showing() && !busy && linkState(linked).equals(linkState(current))) {
                    her.open(machineId, provider, current, () -> {
                        dialog.dismiss();
                        closeParent.run();
                    });
                }
            });
        }
        if (live && herState.ready() && !linkedActive) {
            HerReview review = herReview(machine, row);
            if (review != null && !(accepted && retry != null && provider.equals(retry.provider))) {
                action(herAction(review.target().kind(), name), () -> confirmHer(review, name));
            }
        }
        return linkedActive;
    }

    private String herAction(HerProviderHandoff.Kind kind, String providerName) {
        return (kind == HerProviderHandoff.Kind.INSTALL ? t("Ask Her to Install", "请 Her 安装")
                : t("Ask Her to Fix", "请 Her 修复")) + " · " + providerName;
    }

    private void confirmHer(HerReview reviewed, String providerName) {
        if (busy || !showing() || confirmation != null && confirmation.isShowing()
                || !her.ready(machineId) || activeHer(her.linked(machineId, reviewed.target().provider()))) return;
        String message = t("Machine: ", "机器：") + reviewed.machineName() + "\n" + machineId + "\n\n"
                + t("Open a Her chat for " + providerName + " on this machine. The request asks Her to explain the plan "
                        + "and check with you before changes. Tools use this machine’s current approval settings.",
                    "在这台机器上为 " + providerName + " 新建 Her 对话。请求会请 Her 先说明计划，确认后再更改。"
                            + "工具权限沿用这台机器上 Her 的当前设置。");
        AlertDialog review = new AlertDialog.Builder(activity).setTitle(herAction(reviewed.target().kind(), providerName))
                .setMessage(message).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Start Her Chat", "开始 Her 对话"), (d, which) -> {
                    if (confirmation == d && confirmation.isShowing()) startHer(reviewed);
                }).create();
        confirmation = review;
        review.setOnDismissListener(ignored -> { if (confirmation == review) confirmation = null; });
        review.show();
    }

    private void startHer(HerReview reviewed) {
        if (busy || !showing()) return;
        busy = true;
        render("");
        read((next, error) -> {
            String provider = reviewed.target().provider();
            HerReview current = null;
            if (next != null && error == null && her.ready(machineId)
                    && !activeHer(her.linked(machineId, provider))) {
                for (Row row : rows(next)) {
                    if (provider.equals(row.provider.id)) current = herReview(next, row);
                }
            }
            if (!reviewed.equals(current)) {
                busy = false;
                render(t("The machine or provider status changed. Review it before trying again.",
                        "机器或代理状态已改变。请重新检查后再试。"));
                return;
            }
            AtomicBoolean pending = new AtomicBoolean(true);
            herLease = pending;
            her.start(reviewed.target(), pending::get, (reply, failure) -> {
                if (!pending.getAndSet(false) || !showing()) return;
                herLease = null;
                busy = false;
                if (failure != null) {
                    render(failure);
                } else if (her.linked(machineId, provider) == null) {
                    render(t("Could not verify Her’s chat. Refresh the provider status before trying again.",
                            "未能核实 Her 的对话。请刷新代理状态后再试。"));
                } else {
                    render("");
                }
            });
        });
    }

    private static boolean activeHer(HerProviderHandoff.Link link) {
        return link != null && (link.phase() == HerProviderHandoff.Phase.RUNNING
                || link.phase() == HerProviderHandoff.Phase.ATTENTION);
    }

    private static HerReview herReview(JSONObject machine, Row row) {
        if (!HerProviderHandoff.readyMachine(machine) || active(row.phase())
                || row.agent.optBoolean("disabled") || row.agent.optBoolean("checking")) return null;
        JSONObject status = machine.optJSONObject("status");
        String provider = row.provider.id;
        if (!unique(status, "agents", "name", provider) || !unique(status, "providerMaintenance", "provider", provider))
            return null;
        String problem = row.agent.optString("problem");
        boolean unavailable = !row.agent.optBoolean("available");
        HerProviderHandoff.Kind kind;
        JSONObject operation = row.receipt.optJSONObject("request");
        String operationId = operation == null ? "" : operation.optString("requestId");
        if (row.managed() && ("failed".equals(row.phase()) || "interrupted".equals(row.phase()))
                && REQUEST_ID.matcher(operationId).matches() && operation != null
                && ("install".equals(operation.opt("action")) || "update".equals(operation.opt("action")))) {
            kind = HerProviderHandoff.Kind.FIX_MANAGED;
        } else if (unavailable && switch (problem) {
            case "AGENT_PROBLEM_APP_WITHOUT_CLI" -> plan(machine, row) == null;
            case "AGENT_PROBLEM_FAILED", "AGENT_PROBLEM_MISSING_RUNTIME", "AGENT_PROBLEM_TIMED_OUT",
                    "AGENT_PROBLEM_NO_PROCESSES" -> true;
            default -> false;
        }) {
            kind = HerProviderHandoff.Kind.FIX_BROKEN;
        } else if (unavailable && row.capability.optString("package").isEmpty() && notFound(row.agent)
                && row.agent.optString("binary").isEmpty()) {
            // Hosts may omit missing agents from status but still report their discoverer capability.
            kind = HerProviderHandoff.Kind.INSTALL;
        } else {
            return null;
        }
        if (!HerProviderHandoff.supports(provider, kind)) return null;
        return new HerReview(new HerProviderHandoff.Target(machine.optString("machineId"), provider, kind),
                machineName(machine), row.phase(), operationId, problem, row.agent.optString("version"),
                row.capability.optString("managedVersion"), row.capability.optString("targetVersion"));
    }

    private static boolean unique(JSONObject status, String array, String key, String value) {
        return objects(status, array).stream().filter(row -> value.equals(row.opt(key))).limit(2).count() <= 1;
    }

    private String status(Row row) {
        if (row.agent.optBoolean("disabled")) return t("Disabled on this machine", "已在这台机器上停用");
        if (row.agent.optBoolean("checking")) return t("Checking…", "正在检查…");
        if (!row.agent.optBoolean("available")) return notFound(row.agent)
                ? t("Command-line tool not installed", "未安装命令行工具") : t("Command-line tool unavailable", "命令行工具不可用");
        return row.agent.optBoolean("loggedIn") ? t("Signed in", "已登录") : t("Not signed in", "未登录");
    }

    private String phaseLabel(String phase) {
        return switch (phase) {
            case "preflight" -> t("Checking requirements", "正在检查安装条件");
            case "waiting" -> t("Waiting for active sessions to finish", "正在等待运行中的会话结束");
            case "installing" -> t("Installing package", "正在安装软件包");
            case "verifying" -> t("Verifying command-line tool", "正在验证命令行工具");
            case "succeeded" -> t("Last request completed", "上次请求已完成");
            case "failed" -> t("Last request failed", "上次请求失败");
            case "cancelled" -> t("Last request cancelled", "上次请求已取消");
            case "interrupted" -> t("Last request interrupted", "上次请求已中断");
            default -> t("Unrecognized maintenance state", "无法识别维护状态");
        };
    }

    private String verb(String action) {
        return switch (action) {
            case "install" -> t("Install", "安装");
            case "update" -> t("Update", "更新");
            case "verify" -> t("Verify command-line tool", "验证命令行工具");
            case "enable_auto" -> t("Enable automatic updates", "开启自动更新");
            case "disable_auto" -> t("Disable automatic updates", "关闭自动更新");
            default -> t("Cancel maintenance", "取消维护");
        };
    }

    private void confirm(Plan selected, String providerName) {
        if (busy || !showing()) return;
        String message = t("Machine: ", "机器：") + selected.machineName + "\n" + selected.machineId;
        if (!selected.account.isBlank()) message += "\n" + t("Machine account: ", "机器账户：") + selected.account;
        message += switch (selected.action) {
            case "install" -> "\n\n" + t("Install this provider’s approved npm package on the machine.",
                    "在这台机器上安装此代理已批准的 npm 软件包。") + "\n" + selected.packageName + " @ " + selected.targetVersion;
            case "update" -> "\n\n" + t("Update this approved npm package after active sessions finish.",
                    "等待运行中的会话结束后，更新此已批准的 npm 软件包。") + "\n" + selected.packageName + " · "
                    + selected.expectedVersion + " → " + selected.targetVersion;
            case "verify" -> "\n\n" + t("Check the existing command-line tool on this machine after an interrupted request.",
                    "上次请求中断，检查这台机器上已有的命令行工具。");
            case "enable_auto" -> "\n\n" + t("Allow this machine to install approved updates for this provider when no coding sessions are running.",
                    "允许这台机器在没有运行中的编码会话时，为此代理安装已批准的更新。");
            case "disable_auto" -> "\n\n" + t("Stop new automatic updates for this provider. You can still update it manually.",
                    "停止为此代理安排新的自动更新。你仍可手动更新。");
            default -> "\n\n" + t("Cancel the pending request if the host has not begun installing.",
                    "如果主机尚未开始安装，则取消待处理请求。");
        };
        message += "\n\n" + t("Your Android device will ask you to verify your identity.", "Android 设备会要求你验证身份。");
        confirmation = new AlertDialog.Builder(activity).setTitle(verb(selected.action) + " · " + providerName)
                .setMessage(message).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Continue", "继续"), (d, which) -> send(selected)).show();
    }

    private void send(Plan selected) {
        if (busy || !showing()) return;
        busy = true;
        render("");
        read((next, error) -> {
            Plan current = error != null ? null : ("enable_auto".equals(selected.action) || "disable_auto".equals(selected.action)
                    ? autoPlan(next, selected.provider) : plan(next, selected.provider));
            if (!selected.equals(current)) {
                busy = false;
                render(error != null ? error : t("The machine or provider status changed. Review it before trying again.",
                        "机器或代理状态已改变。请重新检查后再试。"));
                return;
            }
            if (!selected.equals(retry)) {
                retry = selected;
                retryId = UUID.randomUUID().toString();
                accepted = false;
            }
            submit.submit(machineId, current.machineName, current.operation(retryId), (response, failure) -> {
                if (!showing()) return;
                accepted = failure == null;
                refresh(failure != null ? failure : t("Request accepted. Refresh provider status to see its progress.",
                        "请求已受理。刷新代理状态可查看进度。"));
            });
        });
    }

    private void confirmTest(Provider provider) {
        if (busy || !showing()) return;
        String name = machineName(machine);
        confirmation = new AlertDialog.Builder(activity).setTitle(t("Test agent", "测试智能体") + " · " + provider.name)
                .setMessage(t("Machine: ", "机器：") + name + "\n" + machineId + "\n\n"
                        + t("Send one fixed prompt in a temporary folder. The agent is asked to reply “ready.” Tools are blocked, and no session is saved.",
                        "将在临时目录中发送一条固定提示词，只要求代理回复「ready」。测试禁止使用工具，也不会保存会话。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Run test", "运行测试"), (d, which) -> runTest(provider, name)).show();
    }

    private void runTest(Provider provider, String name) {
        if (busy || !showing()) return;
        busy = true;
        testResult = null;
        render(t("Testing ", "正在测试 ") + provider.name + "…");
        read((next, error) -> {
            if (error != null || !canTest(next, provider.id) || !name.equals(machineName(next))) {
                busy = false;
                render(error != null ? error : t("The machine or agent is no longer ready for this test.",
                        "这台机器或该代理暂时无法进行此测试。"));
                return;
            }
            rpc.call("TestMachineAgent", fields("machineId", machineId, "agent", provider.id), (response, failure) -> {
                if (!showing()) return;
                busy = false;
                testResult = new TestResult(provider.id, response, failure);
                render("");
            });
        });
    }

    private void showTestResult(TestResult result) {
        JSONObject response = result.response;
        boolean ok = result.failure == null && response != null && Boolean.TRUE.equals(response.opt("ok"));
        if (ok) {
            String seconds = String.format(Locale.getDefault(), "%.1f", Math.max(0, response.optLong("millis")) / 1000.0);
            line(t("Test passed in " + seconds + " s", "测试通过，用时 " + seconds + " 秒"), GREEN);
        } else {
            line(t("Test did not pass", "测试未通过"), RED);
        }
        String detail = result.failure != null ? result.failure : response == null ? "" : response.optString("reply");
        if (!detail.isBlank()) line(detail.length() > 512 ? detail.substring(0, 512) + "…" : detail, MUTED);
    }

    private void observeReceipt(JSONObject next) {
        if (retry == null) return;
        for (Row row : rows(next)) {
            JSONObject operation = row.receipt.optJSONObject("request");
            if (!row.provider.id.equals(retry.provider) || operation == null) continue;
            String observedId = operation.optString("requestId");
            boolean sawReceipt = "cancel".equals(retry.action)
                    ? retry.priorRequestId.equals(observedId) && !active(row.phase())
                    : retryId.equals(observedId);
            if (sawReceipt) {
                retry = null;
                retryId = null;
                accepted = false;
            }
        }
    }

    private void showLogin(Provider provider) {
        if (busy || !showing()) return;
        LinearLayout instructions = ui.column();
        instructions.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(12));
        ui.add(instructions, ui.text(t("On " + machineName(machine) + ", open a terminal as its usual coding user and run:",
                "在 " + machineName(machine) + " 上，使用平时运行编码工具的账户打开终端并执行："), 15, INK, false), MATCH, WRAP);
        TextView command = ui.text(provider.login, 16, INK, true);
        command.setTextIsSelectable(true);
        ui.add(instructions, command, MATCH, WRAP);
        ui.add(instructions, ui.text(t("Complete sign-in there, then return here and tap Check again. Enter credentials only in the provider’s own login flow.",
                "请在那台机器上完成登录，然后返回这里点「重新检查」。只在代理自己的登录流程中输入凭据。"), 15, MUTED, false), MATCH, WRAP);
        confirmation = new AlertDialog.Builder(activity)
                .setTitle(t("Sign-in instructions", "登录说明") + " · " + provider.name)
                .setView(instructions).setPositiveButton(android.R.string.ok, null).show();
    }

    private void recheck() {
        if (busy || !showing()) return;
        busy = true;
        render("");
        read((next, error) -> {
            if (error != null || !isOnline(next)) {
                busy = false;
                render(error != null ? error : t("This machine can’t check its coding agents right now.",
                        "这台机器暂时无法检查编码智能体。"));
                return;
            }
            rpc.call("CheckAgents", fields("machineId", machineId, "limits", false), (response, failure) -> {
                if (showing()) refresh(failure == null ? "" : failure);
            });
        });
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
    private void line(String value, int color) { ui.add(content, ui.text(value, 14, color, false), MATCH, WRAP); }
    private void action(String value, Runnable onClick) {
        ui.space(content, 6);
        ui.add(content, ui.action(value, false, onClick), MATCH, WRAP);
    }

    private static boolean isOnline(JSONObject m) {
        return isRemote(m) && m.optBoolean("online") && m.optJSONObject("status") != null;
    }

    private static String machineName(JSONObject m) {
        String name = m.optString("machineName");
        return name.isBlank() ? m.optString("machineId") : name;
    }

    static JSONObject findMachine(JSONObject response, String id) {
        JSONObject found = null;
        for (JSONObject row : objects(response, "machines")) {
            if (!id.equals(row.opt("machineId"))) continue;
            if (found != null) return null;
            found = row;
        }
        return found;
    }

    private static List<JSONObject> objects(JSONObject root, String key) {
        List<JSONObject> result = new ArrayList<>();
        JSONArray array = root == null ? null : root.optJSONArray(key);
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject row = array.optJSONObject(i);
            if (row != null) result.add(row);
        }
        return result;
    }

    private static List<Row> rows(JSONObject machine) {
        JSONObject status = machine.optJSONObject("status");
        List<JSONObject> agents = objects(status, "agents"), caps = objects(status, "providerMaintenance"),
                receipts = objects(status, "providerOperations");
        List<Row> result = new ArrayList<>();
        for (Provider provider : PROVIDERS) {
            JSONObject agent = null, cap = null, latest = new JSONObject();
            for (JSONObject row : agents) if (provider.id.equals(row.optString("name"))) agent = row;
            for (JSONObject row : caps) if (provider.id.equals(row.optString("provider"))) cap = row;
            for (JSONObject receipt : receipts) {
                JSONObject op = receipt.optJSONObject("request");
                if (op != null && provider.id.equals(op.optString("provider"))) latest = receipt;
            }
            if (agent != null || cap != null) {
                result.add(new Row(provider, agent == null ? new JSONObject() : agent,
                        cap == null ? new JSONObject() : cap, latest));
            }
        }
        return result;
    }

    static Plan plan(JSONObject machine, String provider) {
        if (!isOnline(machine)) return null;
        for (Row row : rows(machine)) if (provider.equals(row.provider.id)) return plan(machine, row);
        return null;
    }

    static Plan autoPlan(JSONObject machine, String provider) {
        if (!isOnline(machine)) return null;
        for (Row row : rows(machine)) if (provider.equals(row.provider.id)) return autoPlan(machine, row);
        return null;
    }

    private static Plan autoPlan(JSONObject machine, Row row) {
        if (!row.hasAutoPolicy() || active(row.phase()) || row.agent.optBoolean("disabled")
                || row.agent.optBoolean("checking") || !row.agent.optBoolean("available")) return null;
        String existing = row.capability.optString("managedVersion"), target = row.capability.optString("targetVersion");
        if (existing.length() > 128 || !stable(target)) return null;
        String action = row.capability.optBoolean("autoUpdate") ? "disable_auto" : "enable_auto";
        return new Plan(machine.optString("machineId"), machineName(machine), row.provider.id, row.provider.packageName,
                row.capability.optString("account"), action, existing, target, "");
    }

    static boolean canTest(JSONObject machine, String provider) {
        if (!isOnline(machine)) return false;
        for (Row row : rows(machine)) if (provider.equals(row.provider.id)) return canTest(machine, row);
        return false;
    }

    private static boolean canTest(JSONObject machine, Row row) {
        return EnvironmentSettings.supports(machine.optJSONObject("status"), "TestAgent") && !active(row.phase())
                && row.agent.optBoolean("available") && row.agent.optBoolean("loggedIn")
                && !row.agent.optBoolean("disabled") && !row.agent.optBoolean("checking");
    }

    private static Plan plan(JSONObject machine, Row row) {
        if (row.provider.packageName.isEmpty()) return null;
        String existing = row.capability.optString("managedVersion"), target = row.capability.optString("targetVersion");
        String phase = row.phase(), prior = "", action;
        if (active(phase)) {
            JSONObject request = row.receipt.optJSONObject("request");
            prior = request == null ? "" : request.optString("requestId");
            if ((!phase.equals("waiting") && !phase.equals("preflight")) || !REQUEST_ID.matcher(prior).matches()) return null;
            existing = request.optString("expectedVersion");
            target = request.optString("targetVersion");
            action = "cancel";
        } else if (row.agent.optBoolean("checking") || row.agent.optBoolean("disabled")) {
            return null;
        } else if (phase.equals("interrupted") && row.agent.optBoolean("available")) {
            action = "verify";
        } else if (!row.managed() || !stable(target)) {
            return null;
        } else if (existing.isEmpty() && !row.agent.optBoolean("available")
                && row.agent.optString("binary").isEmpty() && notFound(row.agent)) {
            action = "install";
        } else if (row.agent.optBoolean("available") && hasUpgrade(existing, target)) {
            action = "update";
        } else {
            return null;
        }
        if (existing.length() > 128 || target.length() > 128) return null;
        return new Plan(machine.optString("machineId"), machineName(machine), row.provider.id, row.provider.packageName,
                row.capability.optString("account"), action, existing, target, prior);
    }

    private static boolean notFound(JSONObject agent) {
        return switch (agent.optString("problem")) {
            case "", "AGENT_PROBLEM_UNSPECIFIED", "AGENT_PROBLEM_NOT_FOUND", "AGENT_PROBLEM_APP_WITHOUT_CLI" -> true;
            default -> false;
        };
    }

    private static boolean active(String phase) {
        return switch (phase) {
            case "preflight", "waiting", "installing", "verifying" -> true;
            case "", "cancelled", "interrupted", "succeeded", "failed" -> false;
            default -> true;  // A newer host phase may still be active.
        };
    }

    private static boolean stable(String value) {
        return value.length() <= 128 && STABLE_VERSION.matcher(value).matches();
    }

    static boolean hasUpgrade(String current, String target) {
        if (!stable(current) || !stable(target)) return false;
        String[] oldParts = current.split("\\+", 2)[0].split("\\."), nextParts = target.split("\\+", 2)[0].split("\\.");
        if (!oldParts[0].equals(nextParts[0])) return false;
        for (int i = 1; i <= 2; i++) {
            String oldPart = i < oldParts.length ? oldParts[i] : "0", nextPart = i < nextParts.length ? nextParts[i] : "0";
            if (oldPart.length() != nextPart.length()) return nextPart.length() > oldPart.length();
            if (!oldPart.equals(nextPart)) return nextPart.compareTo(oldPart) > 0;
        }
        return false;
    }

    private static JSONObject fields(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
        return result;
    }
}
