package ai.hermesh.android;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Binds a supervised Her maintenance conversation to one workspace, machine and coding agent. */
final class HerProviderHandoff {
    enum Kind { INSTALL, FIX_MANAGED, FIX_BROKEN }
    enum Phase { RUNNING, ATTENTION, FAILED, DONE }

    record Target(String machine, String provider, Kind kind) {}
    record Link(String session, Phase phase, JSONObject snapshot) {}
    private record Provider(String name, String docs, String login) {}
    private record Pending(String command, String locale) {}

    private static final String SUPERVISED = "RUNTIME_MODE_SUPERVISED";
    private static final Map<String, Provider> PROVIDERS = Map.ofEntries(
            Map.entry("claude", new Provider("Claude Code", "https://code.claude.com/docs/en/setup", "claude")),
            Map.entry("codex", new Provider("Codex", "https://github.com/openai/codex", "codex login")),
            Map.entry("antigravity", new Provider("Antigravity", "https://github.com/google-antigravity/antigravity-cli",
                    "hermesh agent login antigravity")),
            Map.entry("cursor", new Provider("Cursor", "https://cursor.com/docs/cli/installation", "")),
            Map.entry("goose", new Provider("Goose", "https://github.com/aaif-goose/goose", "")),
            Map.entry("kiro", new Provider("Kiro", "https://kiro.dev/docs/getting-started/installation/", "")),
            Map.entry("deepseek", new Provider("DeepSeek Harness", "https://github.com/deepseek-ai/deepseek-harness", "")),
            Map.entry("copilot", new Provider("GitHub Copilot", "", "copilot")),
            Map.entry("opencode", new Provider("OpenCode", "", "opencode auth login")),
            Map.entry("qwen", new Provider("Qwen Code", "", "qwen")),
            Map.entry("auggie", new Provider("Auggie", "", "auggie login")),
            Map.entry("kimi", new Provider("Kimi Code", "", "kimi")),
            Map.entry("qoder", new Provider("Qoder", "", "qodercli")),
            Map.entry("qoder-cn", new Provider("Qoder CN", "", "qoderclicn")),
            Map.entry("codebuddy", new Provider("CodeBuddy", "", "codebuddy")),
            Map.entry("grok", new Provider("Grok Build", "", "grok")));

    private final SharedPreferences store;
    // A receipt can arrive just before Watch. Keep it until Watch can provide the authoritative phase.
    private final Map<String, JSONObject> justStarted = new HashMap<>();

    HerProviderHandoff(SharedPreferences store) { this.store = store; }

    static boolean supports(String provider, Kind kind) {
        Provider entry = provider == null ? null : PROVIDERS.get(provider);
        return kind != null && entry != null && (kind != Kind.INSTALL || !entry.docs().isEmpty());
    }

    static boolean readyMachine(JSONObject machine) {
        if (machine == null || !(machine.opt("machineId") instanceof String id) || !validMachine(id)
                || !(Boolean.TRUE.equals(machine.opt("online")) || Boolean.TRUE.equals(machine.opt("local")))
                || !empty(machine, "unreachable") || !falseOrMissing(machine, "syncing")) return false;
        JSONObject status = machine.optJSONObject("status");
        if (status == null || !falseOrMissing(status, "paused")) return false;
        JSONObject her = status.has("her") ? status.optJSONObject("her") : machine.optJSONObject("her");
        return her != null && Boolean.TRUE.equals(her.opt("enabled")) && Boolean.TRUE.equals(her.opt("running"))
                && Boolean.TRUE.equals(her.opt("modelReady")) && empty(her, "error") && empty(her, "unsupported");
    }

    static JSONObject liveMachine(JSONObject world, String owner, String device, String machine) {
        JSONObject status = scope(world, owner, device);
        if (status == null || !Boolean.TRUE.equals(status.opt("relayConnected")) || !validMachine(machine)) return null;
        JSONObject row = exact(world.optJSONArray("machines"), "machineId", machine);
        return readyMachine(row) ? row : null;
    }

    static JSONObject request(Target target, String locale, String commandId) {
        if (!valid(target) || !validLocale(locale)) return null;
        return HerStartTargets.request(target.machine(), HerStartTargets.selection(null, ""),
                prompt(target, locale), locale, commandId);
    }

    JSONObject pendingRequest(String owner, String device, Target target, String locale) {
        Pending pending = pending(owner, device, target, locale);
        return pending == null ? null : request(target, pending.locale(), pending.command());
    }

    private Pending pending(String owner, String device, Target target, String locale) {
        if (!valid(target) || !validLocale(locale)) return null;
        String key = key(owner, device, target.machine(), target.provider());
        if (key == null) return null;
        String saved = store.getString(pendingKey(key, target.kind()), "");
        String[] fields = saved.split("\\|", -1);
        if (fields.length == 2 && fields[0].matches("[0-9a-f-]{36}") && validLocale(fields[1]))
            return new Pending(fields[0], fields[1]);
        String command = UUID.randomUUID().toString();
        // Persist before dispatch so an explicit retry after app restart uses the same command and prompt.
        if (!store.edit().putString(pendingKey(key, target.kind()), command + "|" + locale).commit()) return null;
        return new Pending(command, locale);
    }

    boolean remember(String owner, String device, Target target, String command, JSONObject reply) {
        if (!valid(target) || command == null || command.isEmpty()) return false;
        String key = key(owner, device, target.machine(), target.provider());
        if (key == null || !store.getString(pendingKey(key, target.kind()), "").startsWith(command + "|")) return false;
        if (!HerStartTargets.receipt(reply, target.machine()) || !falseOrMissing(reply, "queuedOffline")) return false;
        JSONObject session = reply.optJSONObject("session");
        if (!SUPERVISED.equals(session.opt("runtimeMode")) ||
                session.has("effectiveRuntimeMode") && !SUPERVISED.equals(session.opt("effectiveRuntimeMode")) ||
                phase(session) == null) return false;
        String id = session.optString("sessionId");
        if (!store.edit().putString(linkKey(key), id).remove(pendingKey(key, target.kind())).commit()) return false;
        justStarted.put(key, session);
        return true;
    }

    Link lookup(String owner, String device, String machine, String provider, JSONObject world) {
        String key = key(owner, device, machine, provider);
        if (key == null || scope(world, owner, device) == null
                || exact(world.optJSONArray("machines"), "machineId", machine) == null) return null;
        String id = store.getString(linkKey(key), "");
        if (id.isEmpty()) return null;
        JSONArray sessions = world.optJSONArray("sessions");
        JSONObject row = null;
        for (int i = 0; sessions != null && i < sessions.length(); i++) {
            JSONObject candidate = sessions.optJSONObject(i);
            if (candidate == null || !id.equals(candidate.opt("sessionId"))) continue;
            if (row != null || !machine.equals(candidate.opt("machineId"))) return null;
            row = candidate;
        }
        if (row == null) row = justStarted.get(key);
        else justStarted.remove(key);
        if (row == null || !id.equals(row.opt("sessionId")) || !machine.equals(row.opt("machineId"))
                || !"scratch".equals(row.opt("projectId")) || !HerStartTargets.her(row)
                || !falseOrMissing(row, "offlineQueued")) return null;
        Phase phase = phase(row);
        return phase == null ? null : new Link(id, phase, row);
    }

    private static Phase phase(JSONObject row) {
        return switch (row.optString("status")) {
            case "SESSION_STATUS_WAITING_INPUT" -> Phase.ATTENTION;
            case "SESSION_STATUS_QUEUED" -> row.optBoolean("queueHeld") ? Phase.ATTENTION : Phase.RUNNING;
            case "SESSION_STATUS_PREPARING", "SESSION_STATUS_RUNNING" -> Phase.RUNNING;
            case "SESSION_STATUS_CRASHED" -> Phase.FAILED;
            case "SESSION_STATUS_IDLE" -> {
                JSONObject progress = row.optJSONObject("progress");
                JSONObject failure = progress == null ? null : progress.optJSONObject("lastFailure");
                yield failure != null && !"FAILURE_KIND_INTERRUPTED".equals(failure.opt("kind")) ? Phase.FAILED
                        : row.optLong("activeBackgroundCount") > 0 ? Phase.RUNNING : Phase.DONE;
            }
            default -> null;
        };
    }

    private static String key(String owner, String device, String machine, String provider) {
        if (owner == null || !owner.matches("o_[a-z2-7]{24}") || device == null || !device.matches("[a-z2-7]{52}")
                || !validMachine(machine) || !supports(provider, Kind.FIX_BROKEN)) return null;
        return owner + ":" + device + ":" + machine + ":" + provider;
    }

    private static String linkKey(String key) { return "session:" + key; }
    private static String pendingKey(String key, Kind kind) { return "command:" + key + ":" + kind.name(); }

    private static JSONObject scope(JSONObject world, String owner, String device) {
        JSONObject status = world == null ? null : world.optJSONObject("status");
        if (status == null || owner == null || device == null || owner.isEmpty() || device.isEmpty()
                || !owner.equals(status.opt("ownerId")) || !device.equals(status.opt("deviceKeyId"))
                || !Boolean.TRUE.equals(status.opt("initialized"))
                || !falseOrMissing(status, "signedOut") || !falseOrMissing(status, "removed")) return null;
        return status;
    }

    private static JSONObject exact(JSONArray rows, String field, String value) {
        JSONObject match = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !value.equals(row.opt(field))) continue;
            if (match != null) return null;
            match = row;
        }
        return match;
    }

    private static boolean valid(Target target) {
        return target != null && validMachine(target.machine()) && supports(target.provider(), target.kind());
    }
    private static boolean validMachine(String machine) { return machine != null && machine.matches("m_[a-z2-7]{24}"); }
    private static boolean validLocale(String locale) { return locale != null && locale.matches("[A-Za-z0-9-]{1,64}"); }
    private static boolean falseOrMissing(JSONObject row, String key) {
        return !row.has(key) || Boolean.FALSE.equals(row.opt(key));
    }
    private static boolean empty(JSONObject row, String key) { return !row.has(key) || "".equals(row.opt(key)); }

    private static String prompt(Target target, String locale) {
        Provider provider = PROVIDERS.get(target.provider());
        return switch (Locale.forLanguageTag(locale).getLanguage()) {
            case "zh" -> (switch (target.kind()) {
                case INSTALL -> "请帮我在当前电脑上安装 " + provider.name() + " 命令行工具。";
                case FIX_MANAGED -> "当前电脑上自动安装 " + provider.name() + " 失败。请先排查缺少的依赖或环境问题。";
                case FIX_BROKEN -> "当前电脑上的 " + provider.name() + " 命令行工具无法正常运行。请先排查原因。";
            }) + (provider.docs().isEmpty() ? "" : "\n官方说明：" + provider.docs())
                    + "\n请先说明诊断和计划，并在聊天中单独征得我的确认后，才安装软件、编辑配置或运行安装脚本。"
                    + "确认并完成后，请检查默认 PATH 中的可执行文件和 --version 输出。不要索取、读取或显示登录凭据。"
                    + (provider.login().isEmpty() ? "" : "若需要登录，请提醒我自行运行 `" + provider.login() + "`。");
            case "ja" -> (switch (target.kind()) {
                case INSTALL -> "このコンピューターに " + provider.name() + " CLI をインストールするのを手伝ってください。";
                case FIX_MANAGED -> "このコンピューターで " + provider.name() + " の自動インストールに失敗しました。原因を調べてください。";
                case FIX_BROKEN -> "このコンピューターで " + provider.name() + " CLI が動作しません。原因を調べてください。";
            }) + (provider.docs().isEmpty() ? "" : "\n公式ドキュメント: " + provider.docs())
                    + "\nまず診断結果と計画を説明し、インストールや設定変更、スクリプト実行の前にチャットで承認を求めてください。"
                    + "作業後は既定の PATH と --version を確認してください。ログイン情報を要求、参照、表示しないでください。"
                    + (provider.login().isEmpty() ? "" : "ログインが必要な場合は、私が `" + provider.login() + "` を実行するよう案内してください。");
            case "ko" -> (switch (target.kind()) {
                case INSTALL -> "이 컴퓨터에 " + provider.name() + " CLI를 설치하도록 도와주세요.";
                case FIX_MANAGED -> "이 컴퓨터에서 " + provider.name() + " 자동 설치에 실패했습니다. 원인을 진단해 주세요.";
                case FIX_BROKEN -> "이 컴퓨터에서 " + provider.name() + " CLI가 작동하지 않습니다. 원인을 진단해 주세요.";
            }) + (provider.docs().isEmpty() ? "" : "\n공식 문서: " + provider.docs())
                    + "\n먼저 진단과 계획을 설명하고 설치, 구성 변경, 스크립트 실행 전 채팅에서 승인을 요청해 주세요."
                    + " 작업 후 기본 PATH 및 --version을 확인하고 로그인 정보를 요청하거나 읽거나 표시하지 마세요."
                    + (provider.login().isEmpty() ? "" : " 로그인이 필요하면 제가 `" + provider.login() + "`을 실행하도록 안내해 주세요.");
            default -> (switch (target.kind()) {
                case INSTALL -> "Please help me install the " + provider.name() + " CLI on this computer.";
                case FIX_MANAGED -> "Automatic installation of " + provider.name() + " failed on this computer. Please diagnose the missing prerequisites or environment issue.";
                case FIX_BROKEN -> "The " + provider.name() + " CLI cannot run on this computer. Please diagnose the problem first.";
            }) + (provider.docs().isEmpty() ? "" : "\nOfficial documentation: " + provider.docs())
                    + "\nExplain your diagnosis and plan first, then ask for separate approval in chat before installing software,"
                    + " changing settings, or running installation scripts. After approved work, check the default PATH and"
                    + " --version output. Do not request, read, or display sign-in credentials."
                    + (provider.login().isEmpty() ? "" : " If sign-in is needed, remind me to run `" + provider.login() + "` myself.");
        };
    }
}
