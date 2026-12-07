package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** Reviews the exact family before archiving; the native receipt determines what can be undone. */
final class HerFamilyArchive {
    enum Action {
        PREVIEW("AndroidPreviewHerFamilyArchive"), COMMIT("AndroidCommitHerFamilyArchive"), UNDO("AndroidUndoHerFamilyArchive");

        final String wire;
        Action(String wire) { this.wire = wire; }
    }

    interface Transport {
        void call(HerConversationActions.Scope scope, Action action, JSONObject request, HerService.SettingsResult completion);
    }

    private static final int MAX_MEMBERS = 512;
    private static final long UNDO_WINDOW_MS = 5_000;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern MACHINE = Pattern.compile("m_[a-z2-7]{24}");
    private static final Pattern SESSION = Pattern.compile("s_(?:[a-z2-7]{8}_)?[0-7][0-9a-hjkmnp-tv-z]{25}");
    private record Flow(HerConversationActions.Scope scope, String title, BooleanSupplier current) {}
    private record Key(String machine, String session) {}
    private record Member(Key key, String title) {}
    private record Blocker(Member member, String reason) {}
    private record Review(String token, Member parent, List<Member> children, List<Blocker> blockers, boolean allowed) {
        List<Member> all() {
            List<Member> members = new ArrayList<>();
            members.add(parent);
            members.addAll(children);
            return members;
        }
    }
    private record Result(String receipt, List<Member> changed, List<Member> unconfirmed, boolean partial) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final Transport transport;
    private final Consumer<JSONObject> onResult;
    private AlertDialog dialog;
    private Flow flow;
    private boolean dispatched, busy;

    HerFamilyArchive(Activity activity, HermeshUi ui, Transport transport, Consumer<JSONObject> onResult) {
        this.activity = activity;
        this.ui = ui;
        this.transport = transport;
        this.onResult = onResult;
    }

    boolean review(HerConversationActions.Scope scope, String title, BooleanSupplier exactScreen) {
        if (busy || scope == null || !scope.valid() || !exactScreen.getAsBoolean() || activity.isFinishing()
                || activity.isDestroyed() || !MACHINE.matcher(scope.machine()).matches() || !SESSION.matcher(scope.session()).matches()) {
            return false;
        }
        invalidate();
        Flow next = new Flow(scope, title == null ? "" : title, exactScreen);
        flow = next;
        AlertDialog loading = open(new AlertDialog.Builder(activity).setTitle(t("Archive conversation", "归档对话"))
                .setMessage(t("Checking the conversation and its delegated tasks…", "正在检查对话及其委派任务…"))
                .setNegativeButton(android.R.string.cancel, null));
        transport.call(scope, Action.PREVIEW, request(scope, Action.PREVIEW, ""), (response, error) -> {
            if (!active(next, loading, true)) return;
            Review review = error == null ? parseReview(response, scope) : null;
            if (review == null) {
                unavailable(t("Could not check the conversation and its tasks", "无法检查对话及其任务"),
                        t("Check that the computers are online and support family archiving, then try again.",
                                "请确认相关电脑已连接且支持批量归档，再重试。"));
                return;
            }
            showReview(next, review);
        });
        return true;
    }

    void invalidate() {
        flow = null;
        dispatched = busy = false;
        AlertDialog old = dialog;
        dialog = null;
        if (old != null) old.dismiss();
    }

    void dismissReview() {
        if (!dispatched) invalidate();
    }

    boolean busy() { return busy; }

    private void showReview(Flow current, Review review) {
        LinearLayout body = body();
        ui.add(body, ui.text(display(review.parent(), current.title()), 17, INK, true), MATCH, WRAP);
        ui.space(body, 8);
        int count = review.children().size();
        String scope = count == 0 ? t("Only this conversation will be archived.", "只会归档此对话。")
                : count == 1 ? t("This conversation and 1 delegated task will be archived.",
                                "将归档此对话和 1 个委派任务。")
                : t("This conversation and " + count + " delegated tasks will be archived.",
                                "将归档此对话和 " + count + " 个委派任务。");
        if (!review.allowed()) scope = t("Archiving is unavailable until the conversation and all its tasks are ready.",
                "对话及其任务全部就绪后才能归档。");
        ui.add(body, ui.text(scope, 14, MUTED, false), MATCH, WRAP);
        for (Member member : review.children()) addLine(body, display(member, ""));
        if (!review.blockers().isEmpty()) {
            ui.space(body, 8);
            ui.add(body, ui.text(t("What needs to be resolved", "需要先处理"), 14, RED, true), MATCH, WRAP);
            for (Blocker blocker : review.blockers()) {
                addLine(body, display(blocker.member(), current.title()) + " · " + reason(blocker.reason()));
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(review.allowed() ? t("Archive conversation and its work?", "归档对话及其任务？")
                        : t("Cannot archive this conversation yet", "暂时无法归档此对话"))
                .setView(ui.scroll(body));
        if (!review.allowed()) {
            open(builder.setPositiveButton(t("Done", "完成"), null));
            return;
        }
        AlertDialog shown = open(builder.setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Archive", "归档"), null));
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (active(current, shown, true)) change(current, Action.COMMIT, review.token(), review.all());
        });
    }

    private void change(Flow current, Action action, String token, List<Member> expected) {
        boolean undo = action == Action.UNDO;
        dispatched = busy = true;
        AlertDialog loading = open(new AlertDialog.Builder(activity)
                .setTitle(undo ? t("Undoing archive…", "正在撤销归档…") : t("Archiving…", "正在归档…"))
                .setMessage(t("Waiting for confirmation from the computers.", "正在等待电脑确认。"))
                .setCancelable(false));
        transport.call(current.scope(), action, request(current.scope(), action, token), (response, error) -> {
            if (!active(current, loading, false)) return;
            busy = false;
            Result result = error == null ? parseResult(response, expected, undo) : null;
            if (result == null) {
                unavailable(t("Could not confirm the archive change", "无法确认归档更改"),
                        t("Refresh the conversation list to check the current status before trying again.",
                                "请刷新会话列表确认当前状态，再重试。"));
                return;
            }
            if (onResult != null) onResult.accept(response);
            if (active(current, loading, false)) showResult(current, result, undo);
        });
    }

    private void showResult(Flow current, Result result, boolean undo) {
        String title = undo
                ? result.partial() ? t("Undo partly completed", "撤销部分完成") : t("Archive undone", "已撤销归档")
                : result.partial() ? t("Archive partly completed", "归档部分完成") : t("Archive completed", "归档完成");
        LinearLayout body = body();
        if (!result.changed().isEmpty()) {
            ui.add(body, ui.text(undo ? t("Restored by this request", "此次已恢复")
                    : t("Archived by this request", "此次已归档"), 14, INK, true), MATCH, WRAP);
            for (Member member : result.changed()) addLine(body, display(member, ""));
        }
        if (!result.unconfirmed().isEmpty()) {
            if (!result.changed().isEmpty()) ui.space(body, 10);
            ui.add(body, ui.text(t("Not confirmed", "未确认"), 14, RED, true), MATCH, WRAP);
            for (Member member : result.unconfirmed()) addLine(body, display(member, ""));
            ui.space(body, 8);
            ui.add(body, ui.text(t("Refresh the conversation list to check these items.", "请刷新会话列表核对这些项目。"),
                    14, MUTED, false), MATCH, WRAP);
        }
        boolean canUndo = !undo && !result.receipt().isEmpty() && !result.changed().isEmpty();
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(title).setView(ui.scroll(body));
        if (!canUndo) {
            open(builder.setPositiveButton(t("Done", "完成"), null));
            return;
        }
        AlertDialog shown = open(builder.setNegativeButton(t("Done", "完成"), null).setPositiveButton(t("Undo", "撤销"), null));
        Button button = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        long expires = SystemClock.elapsedRealtime() + UNDO_WINDOW_MS;
        button.postDelayed(() -> {
            if (dialog == shown) button.setVisibility(View.GONE);
        }, UNDO_WINDOW_MS);
        button.setOnClickListener(v -> {
            if (SystemClock.elapsedRealtime() < expires && active(current, shown, false)) {
                change(current, Action.UNDO, result.receipt(), result.changed());
            }
        });
    }

    private AlertDialog open(AlertDialog.Builder builder) {
        AlertDialog previous = dialog;
        AlertDialog next = builder.create();
        dialog = next;
        next.setOnDismissListener(ignored -> {
            if (dialog == next) {
                dialog = null;
                flow = null;
                dispatched = busy = false;
            }
        });
        if (previous != null) previous.dismiss();
        next.show();
        return next;
    }

    private boolean active(Flow current, AlertDialog window, boolean exactScreen) {
        return flow == current && dialog == window && window.isShowing() && !activity.isDestroyed()
                && !activity.isFinishing() && (!exactScreen || current.current().getAsBoolean());
    }

    private void unavailable(String title, String message) {
        open(new AlertDialog.Builder(activity).setTitle(title).setMessage(message).setPositiveButton(t("Done", "完成"), null));
    }

    private LinearLayout body() {
        LinearLayout body = ui.column();
        ui.pad(body, 24, 6, 24, 12);
        return body;
    }

    private void addLine(LinearLayout body, String title) {
        ui.space(body, 5);
        ui.add(body, ui.text("• " + title, 14, INK, false), MATCH, WRAP);
    }

    private String display(Member member, String fallback) {
        return !member.title().isEmpty() ? member.title() : fallback.trim().isEmpty()
                ? t("Untitled conversation or task", "未命名的对话或任务") : fallback;
    }

    private String reason(String reason) {
        return switch (reason) {
            case "active" -> t("Still running", "仍在运行");
            case "waiting" -> t("Needs your attention", "等待你处理");
            case "offline" -> t("Computer offline", "电脑离线");
            case "unsupported" -> t("Computer needs an update", "需要更新电脑端");
            default -> t("Current state could not be verified", "无法核实当前状态");
        };
    }

    private static JSONObject request(HerConversationActions.Scope scope, Action action, String token) {
        return action == Action.PREVIEW
                ? HerService.fields("owner", scope.owner(), "device", scope.device(),
                        "machine", scope.machine(), "session", scope.session())
                : HerService.fields("owner", scope.owner(), "device", scope.device(),
                        "machine", scope.machine(), "session", scope.session(),
                        action == Action.COMMIT ? "review" : "receipt", token);
    }

    private static Review parseReview(JSONObject response, HerConversationActions.Scope scope) {
        if (response == null || !(response.opt("archivable") instanceof Boolean archivable)) return null;
        Member parent = member(response.optJSONObject("parent"));
        if (parent == null || !parent.key().equals(new Key(scope.machine(), scope.session()))) return null;
        List<Member> children = members(response.optJSONArray("children"));
        String review = token(response.opt("review"));
        if (children == null || children.size() >= MAX_MEMBERS || archivable && review.isEmpty()) return null;
        Map<Key, Member> exact = new LinkedHashMap<>();
        exact.put(parent.key(), parent);
        for (Member child : children) if (exact.putIfAbsent(child.key(), child) != null) return null;
        JSONArray rows = response.optJSONArray("blockers");
        if (rows != null && rows.length() > MAX_MEMBERS) return null;
        List<Blocker> blockers = new ArrayList<>();
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            Member member = member(row);
            if (member == null || !exact.containsKey(member.key()) || !(row.opt("reason") instanceof String reason)) return null;
            blockers.add(new Blocker(exact.get(member.key()), reason));
        }
        if (archivable && !blockers.isEmpty()) return null;
        return new Review(review, parent, children, List.copyOf(blockers), archivable);
    }

    private static Result parseResult(JSONObject response, List<Member> expected, boolean undo) {
        if (response == null || !(response.opt("outcome") instanceof String outcome)) return null;
        boolean partial = "partial".equals(outcome);
        if (!partial && !(undo ? "restored" : "archived").equals(outcome)) return null;
        List<Member> changed = members(response.optJSONArray("sessions"));
        List<Member> failed = members(response.optJSONArray("failed"));
        if (changed == null || failed == null || partial != !failed.isEmpty()
                || changed.size() + failed.size() != expected.size()) return null;
        Map<Key, Member> remaining = new LinkedHashMap<>();
        for (Member member : expected) remaining.put(member.key(), member);
        changed = reviewedNames(changed, remaining);
        failed = reviewedNames(failed, remaining);
        if (changed == null || failed == null || !remaining.isEmpty()) return null;
        String receipt = undo || changed.isEmpty() ? "" : token(response.opt("receipt"));
        return new Result(receipt, changed, failed, partial);
    }

    private static List<Member> reviewedNames(List<Member> actual, Map<Key, Member> pending) {
        List<Member> allowed = new ArrayList<>();
        for (Member member : actual) {
            Member previous = pending.remove(member.key());
            if (previous == null) return null;
            allowed.add(previous);
        }
        return allowed;
    }

    private static List<Member> members(JSONArray rows) {
        if (rows == null || rows.length() > MAX_MEMBERS) return null;
        List<Member> result = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            Member row = member(rows.optJSONObject(i));
            if (row == null) return null;
            result.add(row);
        }
        return result;
    }

    private static String token(Object value) {
        return value instanceof String text && TOKEN.matcher(text).matches() ? text : "";
    }

    private static Member member(JSONObject row) {
        if (row == null || !(row.opt("machineId") instanceof String machine) || !MACHINE.matcher(machine).matches()
                || !(row.opt("sessionId") instanceof String session) || !SESSION.matcher(session).matches()) return null;
        String title = row.opt("title") instanceof String name ? name : "";
        if (title.length() > 512 || title.codePoints().anyMatch(Character::isISOControl)) title = "";
        return new Member(new Key(machine, session), title);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
