package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import org.json.JSONArray;
import org.json.JSONObject;

/** Drives the real Android rewind dialog with machine-shaped replies and a simulated caller. */
final class SessionMessageRewindTests {
    private static final String DRAFT = " 原始问题。\nPlease keep the spacing.  ";
    private static final String ITEM_SEQ = "9007199254740993";
    private static final String LAST_SEQ = "9007199254741001";
    private record Call(String method, JSONObject body, SessionMessageRewind.Result result) {}

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject session = new JSONObject("""
                {"machineId":"m_fixture","sessionId":"s_fixture","createdBy":"owner","status":"SESSION_STATUS_IDLE",
                 "runtimeMode":"RUNTIME_MODE_SUPERVISED","effectiveRuntimeMode":"RUNTIME_MODE_SUPERVISED",
                 "actor":{"kind":"ACTOR_KIND_OWNER"},"modelSelection":{"instanceId":"scripted"},
                 "progress":{"turnCount":1,"lastEventSeq":"9007199254741003"}}
                """);
        JSONObject item = new JSONObject(Map.of("sessionId", "s_fixture", "itemId", "i_fixture", "runId", "r_fixture",
                "seq", ITEM_SEQ, "kind", "TURN_ITEM_KIND_USER_MESSAGE", "status", "completed",
                "actor", new JSONObject(Map.of("kind", "ACTOR_KIND_OWNER")), "text", DRAFT));
        SessionMessageRewind.Scope trusted = new SessionMessageRewind.Scope("o_fixture", "d_fixture", "m_fixture", "s_fixture");
        SessionMessageRewind.Scope different = new SessionMessageRewind.Scope("o_fixture", "d_fixture", "m_fixture", "s_other");
        SessionMessageRewind.Scope replaced = new SessionMessageRewind.Scope("o_fixture", "d_replaced", "m_fixture", "s_fixture");
        AtomicReference<SessionMessageRewind.Scope> scope = new AtomicReference<>(trusted);
        List<Call> calls = new ArrayList<>();
        List<SessionMessageRewind.Applied> drafts = new ArrayList<>();
        SessionMessageRewind controller = new SessionMessageRewind(activity, ui, scope::get,
                (method, request, result) -> calls.add(new Call(method, request, result)), drafts::add);
        AtomicReference<AlertDialog> host = new AtomicReference<>();
        JSONObject exact = SessionMessageRewind.target(session, item).packet();
        JSONObject review = review(exact, "r_tail", 4, 2, DRAFT);
        JSONObject badDraft = review(exact, "r_tail", 4, 2, DRAFT.trim());
        // Zero later turns are omitted by the protobuf JSON encoder.
        JSONObject single = review(exact, "r_fixture", 2, 0, DRAFT);
        JSONObject receipt = new JSONObject(Map.of("session", session, "review", single));
        JSONObject wrongSession = new JSONObject(Map.of("sessionId", "s_other", "machineId", "m_fixture",
                "status", "SESSION_STATUS_IDLE", "progress", new JSONObject(Map.of("turnCount", 1))));
        JSONObject wrongReceipt = new JSONObject(Map.of("session", wrongSession, "review", single));
        JSONObject staleSession = new JSONObject(session.toString());
        staleSession.optJSONObject("progress").put("lastEventSeq", LAST_SEQ);
        JSONObject staleReceipt = new JSONObject(Map.of("session", staleSession, "review", single));
        require(SessionMessageRewind.eligible(session, item), "idle supervised text-only owner turn is eligible");
        session.remove("effectiveRuntimeMode");
        require(!SessionMessageRewind.eligible(session, item), "missing effective authority cannot be assumed supervised");
        session.put("effectiveRuntimeMode", "RUNTIME_MODE_SUPERVISED");
        item.put("quotes", new JSONArray().put(new JSONObject()));
        require(!SessionMessageRewind.eligible(session, item), "a quote would be lost and blocks rewind");
        item.remove("quotes");
        session.put("queueHeld", true);
        session.put("queuedRunCount", 1);
        require(!SessionMessageRewind.eligible(session, item), "queued work blocks rewind");
        session.remove("queueHeld");
        session.remove("queuedRunCount");
        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setRewindFromMessage(row -> SessionMessageRewind.eligible(session, row), row -> controller.show(session, row));
        try {
            test.runOnMainSync(() -> host.set(new AlertDialog.Builder(activity).setView(transcript.item(item)).show()));
            openMessageRewind(test, ui, true);
            test.runOnMainSync(() -> {
                require(calls.size() == 1, "actual transcript menu opens one read-only review");
                Call preview = calls.get(0);
                assertEnvelope(preview, trusted, SessionMessageRewind.PREVIEW);
                JSONObject request = preview.body().optJSONObject("request");
                assertTarget(request);
                require(!confirm(controller).isEnabled(), "cannot confirm before the machine responds");
                preview.result().complete(null, "This machine needs a newer Hermesh to rewind from a message.");
                require(!confirm(controller).isEnabled() && message(controller).equals(ui.t(
                        "Update Hermesh on the execution machine to rewind from a message.",
                        "请更新执行环境上的 Hermesh，再从消息回退对话。")), "old host has no unsafe fallback");
                controller.dismiss();
            });
            test.runOnMainSync(() -> {
                controller.show(session, item);
                last(calls).result().complete(badDraft, null);
                require(!confirm(controller).isEnabled(), "a preview for different text cannot enable apply");
                controller.dismiss();
                controller.show(session, item);
                last(calls).result().complete(review, null);
                String expected = String.format(Locale.getDefault(), ui.t("This will remove %d turns, including the selected turn.",
                        "此操作会移除 %d 轮对话（包括所选轮次）。"), 3);
                String info = message(controller);
                require(info.contains(expected) && info.contains(ui.t(
                        "Project files stay as they are. The selected message becomes an unsent draft.",
                        "项目文件保持原状。所选消息会恢复为未发送的草稿。")), "review shows three affected turns and conversation-only scope");
                require(confirm(controller).isEnabled(), "well-formed preview can be confirmed");
                controller.window().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(controller.window() == null && calls.size() == 3 && drafts.isEmpty(), "Cancel never applies anything");
                controller.show(session, item);
                last(calls).result().complete(review, null);
                scope.set(different);
                confirm(controller).performClick();
                require(controller.window() == null && calls.size() == 4, "a different conversation cannot use this review");
                scope.set(trusted);
            });
            test.runOnMainSync(() -> {
                controller.show(session, item);
                last(calls).result().complete(single, null);
                require(message(controller).contains(ui.t("This will remove the selected turn from the conversation.",
                        "此操作会移除所选对话轮次。")), "last-turn preview supports omitted count");
                Button apply = confirm(controller);
                require(apply.performClick() && !apply.isEnabled(), "explicit confirmation waits for receipt");
                apply.performClick();
                require(calls.size() == 6, "a double click cannot apply twice");
                Call submitted = last(calls);
                assertEnvelope(submitted, trusted, SessionMessageRewind.APPLY);
                JSONObject request = submitted.body().optJSONObject("request");
                require(request.length() == 6 && request.optString("commandId").matches("[A-Za-z0-9_-]{8,80}")
                        && LAST_SEQ.equals(request.optString("expectedLastEventSeq"))
                        && request.optLong("beforeRunOrdinal") == 2 && request.optLong("expectedTailOrdinal") == 2
                        && "r_fixture".equals(request.optString("expectedTailRunId")), "apply sends reviewed boundary only, without dispatching draft");
                assertTarget(request.optJSONObject("target"));
                submitted.result().complete(wrongReceipt, null);
                require(drafts.isEmpty() && !apply.isEnabled(), "wrong receipt cannot restore a draft or retry automatically");
                controller.dismiss();
            });
            test.runOnMainSync(() -> {
                controller.show(session, item);
                last(calls).result().complete(single, null);
                confirm(controller).performClick();
                Call submitted = last(calls);
                scope.set(replaced);
                submitted.result().complete(receipt, null);
                require(drafts.isEmpty() && controller.window() == null, "a prior device receipt cannot restore a draft");
                scope.set(trusted);
                controller.show(session, item);
                last(calls).result().complete(single, null);
                confirm(controller).performClick();
                last(calls).result().complete(staleReceipt, null);
                require(drafts.isEmpty() && !confirm(controller).isEnabled(), "receipt must advance the reviewed event sequence");
                controller.dismiss();
                controller.show(session, item);
                last(calls).result().complete(single, null);
                confirm(controller).performClick();
                Call applied = last(calls);
                applied.result().complete(receipt, null);
                applied.result().complete(receipt, null);
                require(drafts.size() == 1 && drafts.get(0).scope().equals(trusted)
                        && drafts.get(0).session() == session && DRAFT.equals(drafts.get(0).draftText()),
                        "only a matching current receipt restores the precise unsent draft, once");
                require(controller.window() == null && calls.size() == 12, "confirmed rewind closes the review and never sends the message");
            });
        } finally {
            test.runOnMainSync(() -> {
                controller.dismiss();
                if (host.get() != null) host.get().dismiss();
            });
        }
        runWorkspace(test, activity, ui, trusted, session, item, review);
    }

    private static void runWorkspace(Instrumentation test, Activity activity, HermeshUi ui, SessionMessageRewind.Scope trusted,
                                     JSONObject session, JSONObject item, JSONObject conversation) throws Exception {
        JSONObject worktree = new JSONObject(session.toString());
        worktree.put("workspaceStrategy", new JSONObject(Map.of("mode", "WORKSPACE_WORKTREE", "worktreePath", "/fixture/worktree")));
        worktree.optJSONObject("progress").put("turnCount", 4);
        JSONObject exact = SessionMessageRewind.target(worktree, item).packet(SessionMessageRewind.Mode.WORKSPACE);
        String token = "ed19fca7f5143dd9b67eb882ed4b6de04d6f4623f31841d83108bb82db4bc817";
        JSONObject workspace = review(exact, "r_tail", 4, 2, DRAFT);
        workspace.remove("draftText");
        workspace.put("mode", "workspace").put("checkpointId", "cp_fixture")
                .put("workspaceToken", token).put("workspaceChangedFiles", 3).put("workspaceTurnCount", 4);
        JSONObject noChanges = new JSONObject(workspace.toString());
        noChanges.remove("workspaceChangedFiles"); // An omitted zero count is not a restore option.
        JSONObject receipt = new JSONObject(Map.of("review", workspace, "session", worktree));
        JSONObject wrongReceipt = new JSONObject(Map.of("review", workspace, "session", session));
        AtomicBoolean draftEmpty = new AtomicBoolean(true);
        List<Call> calls = new ArrayList<>();
        List<SessionMessageRewind.Applied> applied = new ArrayList<>();
        SessionMessageRewind controller = new SessionMessageRewind(activity, ui, () -> trusted, draftEmpty::get,
                (method, body, result) -> calls.add(new Call(method, body, result)), applied::add);
        require(SessionMessageRewind.mayRestoreFiles(worktree, item) && !SessionMessageRewind.mayRestoreFiles(session, item),
                "only a supervised worktree can ask for a file preview");
        try {
            test.runOnMainSync(() -> {
                controller.show(worktree, item);
                require(calls.size() == 3 && choice(ui, SessionMessageRewind.Mode.WORKSPACE) == null
                        && choice(ui, SessionMessageRewind.Mode.BOTH) == null,
                        "no workspace option while inspecting host capability");
                Call conversationPreview = calls.get(0), filePreview = calls.get(1), bothPreview = calls.get(2);
                assertEnvelope(conversationPreview, trusted, SessionMessageRewind.PREVIEW);
                assertTarget(conversationPreview.body().optJSONObject("request"));
                assertEnvelope(filePreview, trusted, SessionMessageRewind.PREVIEW);
                assertWorkspaceTarget(filePreview.body().optJSONObject("request"));
                assertEnvelope(bothPreview, trusted, SessionMessageRewind.PREVIEW);
                assertModeTarget(bothPreview.body().optJSONObject("request"), "both");
                conversationPreview.result().complete(conversation, null);
                filePreview.result().complete(null, "unimplemented"); // An older host retains only conversation rewind.
                bothPreview.result().complete(null, "unimplemented");
                require(confirm(controller).isEnabled() && choice(ui, SessionMessageRewind.Mode.WORKSPACE) == null
                        && choice(ui, SessionMessageRewind.Mode.BOTH) == null,
                        "a workspace preview cannot fall back to a legacy file operation");
                controller.dismiss();
            });
            test.runOnMainSync(() -> {
                controller.show(worktree, item);
                calls.get(3).result().complete(conversation, null);
                calls.get(4).result().complete(noChanges, null);
                last(calls).result().complete(null, "unimplemented");
                require(confirm(controller).isEnabled() && choice(ui, SessionMessageRewind.Mode.WORKSPACE) == null
                        && message(controller).contains(ui.t("No workspace files changed since this turn.",
                        "此轮之后没有工作区文件变更。")),
                        "no changed files does not offer a workspace restore");
                controller.dismiss();
                controller.show(worktree, item);
                calls.get(6).result().complete(conversation, null);
                calls.get(7).result().complete(workspace, null);
                last(calls).result().complete(null, "unimplemented");
                choose(ui, SessionMessageRewind.Mode.WORKSPACE);
                require(choice(ui, SessionMessageRewind.Mode.CONVERSATION) != null
                        && ui.t("Restore files", "恢复文件").contentEquals(confirm(controller).getText()),
                        "choosing Files only does not confirm the action");
                String count = String.format(Locale.getDefault(), ui.t("Restore %d changed workspace files to before this turn.",
                        "将 %d 个已变更的工作区文件恢复到此轮对话之前。"), 3);
                require(message(controller).contains(count) && message(controller).contains(ui.t(
                        "Files added after this turn may be removed. The current branch and commit, staged changes, conversation history, and unsent draft are kept.",
                        "此轮之后新增的文件可能被移除。当前分支和提交、暂存内容、对话历史和未发送的草稿都会保留。")),
                        "file restore displays affected count and what is preserved");
                require(calls.size() == 9, "mode selection itself writes nothing");
                choose(ui, SessionMessageRewind.Mode.CONVERSATION);
                draftEmpty.set(false);
                confirm(controller).performClick();
                require(calls.size() == 9 && ui.t("Restore files", "恢复文件").contentEquals(confirm(controller).getText()),
                        "a new draft blocks conversation rewind without confirming the other mode");
                confirm(controller).performClick();
                Call approved = last(calls);
                assertWorkspaceConfirmation(approved, trusted, token);
                approved.result().complete(wrongReceipt, null);
                require(applied.isEmpty() && !confirm(controller).isEnabled(),
                        "a workspace receipt that rewound turns can't be accepted or retried automatically");
                controller.dismiss();
            });
            test.runOnMainSync(() -> {
                controller.show(worktree, item);
                require(calls.size() == 11, "existing draft allows only the workspace read");
                assertWorkspaceTarget(last(calls).body().optJSONObject("request"));
                last(calls).result().complete(conversation, null);
                require(!confirm(controller).isEnabled(), "untagged conversation review cannot authorize a file restore");
                controller.dismiss();
                controller.show(worktree, item);
                last(calls).result().complete(workspace, null);
                require(choice(ui, SessionMessageRewind.Mode.CONVERSATION) == null
                        && choice(ui, SessionMessageRewind.Mode.BOTH) == null && confirm(controller).isEnabled(),
                        "only Files is offered when the user has a draft");
                confirm(controller).performClick();
                Call approved = last(calls);
                assertWorkspaceConfirmation(approved, trusted, token);
                approved.result().complete(receipt, null);
                require(applied.size() == 1 && applied.get(0).restoredFilesOnly() && applied.get(0).draftText() == null
                        && applied.get(0).session() == worktree && !draftEmpty.get() && calls.size() == 13,
                        "verified file restore does not export or seed a draft or send another request");
            });
        } finally {
            test.runOnMainSync(controller::dismiss);
        }
        runFileChanges(test, activity, ui, trusted, item, worktree, workspace, token);
        runAttached(test, activity, ui, trusted, session, item, worktree, workspace, receipt, token);
        runCombined(test, activity, ui, trusted, item, worktree, conversation, workspace, token);
        runActive(test, activity, ui, trusted, item, worktree);
    }

    private static void runFileChanges(Instrumentation test, Activity activity, HermeshUi ui, SessionMessageRewind.Scope trusted,
                                       JSONObject item, JSONObject worktree, JSONObject workspace, String token) throws Exception {
        List<String> paths = List.of("notes/captured-later.txt", "资料/旧 文件.txt");
        JSONObject detailed = new JSONObject(workspace.toString()).put("workspaceChangedFiles", 5);
        detailed.put("workspaceFileChanges", new JSONObject(Map.of("replacedFiles", 2, "restoredFiles", 1, "removedFiles", 2,
                "removedPaths", new JSONArray(paths))));
        JSONObject badCounts = new JSONObject(detailed.toString());
        badCounts.optJSONObject("workspaceFileChanges").put("removedFiles", 3);
        JSONObject malformed = new JSONObject(detailed.toString()).put("workspaceFileChanges", JSONObject.NULL);
        JSONObject missingPaths = new JSONObject(detailed.toString());
        missingPaths.optJSONObject("workspaceFileChanges").remove("removedPaths");
        JSONObject wrongCounts = new JSONObject(detailed.toString());
        wrongCounts.optJSONObject("workspaceFileChanges").put("replacedFiles", 3).put("removedFiles", 1)
                .put("removedPaths", new JSONArray(List.of(paths.get(0))));
        JSONObject wrongPaths = withPaths(detailed, List.of("notes/other.txt", paths.get(1)));
        List<JSONObject> malformedReviews = new ArrayList<>(List.of(badCounts, malformed, missingPaths,
                withPaths(detailed, List.of(paths.get(0))), withPaths(detailed, List.of(paths.get(0), paths.get(0))),
                withPaths(detailed, List.of(paths.get(1), paths.get(0)))));
        for (String unsafe : List.of("../escape.txt", "/absolute.txt", ".git/config", "a\\b.txt", "a:b.txt", "a\"b.txt",
                "a/\u00a0b.txt", "a/b\nrest.txt", "a/b\u202erest.txt", "a/b\u2028rest.txt", "文".repeat(101))) {
            malformedReviews.add(withPaths(detailed, List.of(unsafe, paths.get(1))));
        }
        JSONObject noRemoval = new JSONObject(detailed.toString());
        noRemoval.put("workspaceFileChanges", new JSONObject(Map.of("restoredFiles", 5)));
        JSONObject zeroReceipt = new JSONObject(noRemoval.toString());
        zeroReceipt.optJSONObject("workspaceFileChanges").put("removedFiles", 0).put("replacedFiles", 0)
                .put("removedPaths", new JSONArray());
        List<String> fullList = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            fullList.add(String.format(Locale.ROOT, "%02d/file-%s.txt", i, "long-name-".repeat(23)));
        }
        fullList.add("资料/最后的文件.txt"); // BMP before the supplementary emoji in Go UTF-8 order.
        fullList.add("📁/final-file.txt");
        JSONObject full = new JSONObject(workspace.toString()).put("workspaceChangedFiles", 16)
                .put("workspaceFileChanges", new JSONObject(Map.of("removedFiles", 16, "removedPaths", new JSONArray(fullList))));
        List<Call> calls = new ArrayList<>();
        List<SessionMessageRewind.Applied> applied = new ArrayList<>();
        SessionMessageRewind controller = new SessionMessageRewind(activity, ui, () -> trusted, () -> false,
                (method, body, result) -> calls.add(new Call(method, body, result)), applied::add);
        try {
            test.runOnMainSync(() -> {
                for (JSONObject unverified : malformedReviews) {
                    int before = calls.size();
                    controller.show(worktree, item);
                    last(calls).result().complete(unverified, null);
                    confirm(controller).performClick();
                    require(calls.size() == before + 1 && !confirm(controller).isEnabled(),
                            "a malformed or incomplete removal list cannot downgrade to count-only");
                    controller.dismiss();
                }
                for (JSONObject wrongReceipt : List.of(wrongCounts, wrongPaths, missingPaths)) {
                    int before = calls.size();
                    controller.show(worktree, item);
                    last(calls).result().complete(detailed, null);
                    require(calls.size() == before + 1 && confirm(controller).isEnabled()
                            && message(controller).contains(fileChangeText(ui, 2, 1, 2))
                            && message(controller).contains(paths.get(0)) && message(controller).contains(paths.get(1)),
                            "every removal path and the count are visible before any write");
                    confirm(controller).performClick();
                    assertDetailedFiles(last(calls), trusted, token, 2, 1, 2, paths);
                    last(calls).result().complete(new JSONObject(Map.of("review", wrongReceipt, "session", worktree)), null);
                    require(applied.isEmpty() && !confirm(controller).isEnabled(),
                            "the receipt must preserve the exact names and counts");
                    controller.dismiss();
                }
                controller.show(worktree, item);
                last(calls).result().complete(noRemoval, null);
                require(message(controller).contains(fileChangeText(ui, 0, 5, 0)),
                        "omitted ProtoJSON count zeros are displayed as exact zero, including removals");
                confirm(controller).performClick();
                assertDetailedFiles(last(calls), trusted, token, 0, 5, 0, List.of());
                last(calls).result().complete(new JSONObject(Map.of("review", zeroReceipt, "session", worktree)), null);
                require(applied.size() == 1 && applied.get(0).restoredFilesOnly()
                        && applied.get(0).draftText() == null, "explicit zero and omitted category zero agree");
                controller.show(worktree, item);
                last(calls).result().complete(full, null);
                TextView list = rewindDetails(controller);
                require(list.getEllipsize() == null && fullList.stream().allMatch(name -> list.getText().toString().contains(name)),
                        "the longest allowed removal list displays all names without ellipsis");
                View view = list;
                while (view != null && !(view instanceof ScrollView)) view = view.getParent() instanceof View parent ? parent : null;
                require(view instanceof ScrollView && confirm(controller).isEnabled(),
                        "the whole path list remains scrollable and the review is valid in Go UTF-8 order");
                confirm(controller).performClick();
                assertDetailedFiles(last(calls), trusted, token, 0, 0, 16, fullList);
                last(calls).result().complete(new JSONObject(Map.of("review", full, "session", worktree)), null);
                require(applied.size() == 2 && applied.get(1).restoredFilesOnly(), "the complete reviewed path list can be confirmed");
            });
        } finally {
            test.runOnMainSync(controller::dismiss);
        }
    }

    private static JSONObject withPaths(JSONObject review, List<String> paths) throws Exception {
        JSONObject copy = new JSONObject(review.toString());
        copy.optJSONObject("workspaceFileChanges").put("removedPaths", new JSONArray(paths));
        return copy;
    }

    private static String fileChangeText(HermeshUi ui, long replaced, long restored, long removed) {
        return String.format(Locale.getDefault(), ui.t(
                "Replace existing files: %d\nRestore missing files: %d\nRemove files not in the checkpoint: %d",
                "覆盖现有文件：%d\n恢复缺失文件：%d\n移除检查点中不存在的文件：%d"), replaced, restored, removed);
    }

    private static void assertDetailedFiles(Call call, SessionMessageRewind.Scope trusted, String token,
                                            long replaced, long restored, long removed, List<String> paths) {
        assertEnvelope(call, trusted, SessionMessageRewind.APPLY);
        JSONObject request = call.body().optJSONObject("request");
        assertWorkspaceTarget(request.optJSONObject("target"));
        require(request.length() == 9 && token.equals(request.optString("expectedWorkspaceToken"))
                && "cp_fixture".equals(request.optString("expectedCheckpointId"))
                && LAST_SEQ.equals(request.optString("expectedLastEventSeq")), "confirmation still binds exact workspace proof");
        assertFileChangeCounts(request, replaced, restored, removed, paths);
    }

    private static void assertFileChangeCounts(JSONObject request, long replaced, long restored, long removed, List<String> paths) {
        JSONObject changes = request.optJSONObject("expectedWorkspaceFileChanges");
        require(changes != null && changes.length() == (paths.isEmpty() ? 3 : 4) && changes.optLong("replacedFiles", -1) == replaced
                && changes.optLong("restoredFiles", -1) == restored && changes.optLong("removedFiles", -1) == removed,
                "confirmation binds exact reviewed file counts");
        if (!paths.isEmpty()) {
            JSONArray names = changes.optJSONArray("removedPaths");
            require(names != null && names.length() == paths.size(), "confirmation contains every reviewed removal");
            for (int i = 0; i < paths.size(); i++) require(paths.get(i).equals(names.opt(i)), "confirmation preserves each name and its order");
        }
    }

    private static void runAttached(Instrumentation test, Activity activity, HermeshUi ui,
                                    SessionMessageRewind.Scope trusted, JSONObject direct, JSONObject item,
                                    JSONObject worktree, JSONObject workspace, JSONObject receipt, String token) throws Exception {
        JSONObject attached = new JSONObject(item.toString());
        attached.remove("text");
        attached.put("attachments", new JSONArray().put(new JSONObject(Map.of("filename", "sample.txt"))));
        JSONObject quoted = new JSONObject(item.toString());
        quoted.put("quotes", new JSONArray().put(new JSONObject(Map.of("itemId", "i_earlier", "text", "Quoted turn"))));
        require(SessionMessageRewind.mayRestoreFiles(worktree, attached)
                && SessionMessageRewind.mayRestoreFiles(worktree, quoted)
                && !SessionMessageRewind.eligible(worktree, attached)
                && !SessionMessageRewind.eligible(worktree, quoted)
                && !SessionMessageRewind.mayRestoreFiles(direct, attached),
                "attachments and quotes allow only the dedicated managed-worktree path");

        List<Call> calls = new ArrayList<>();
        List<SessionMessageRewind.Applied> applied = new ArrayList<>();
        SessionMessageRewind controller = new SessionMessageRewind(activity, ui, () -> trusted,
                (method, body, result) -> calls.add(new Call(method, body, result)), applied::add);
        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setRewindFromMessage(row -> SessionMessageRewind.mayRestoreFiles(worktree, row),
                row -> controller.show(worktree, row));
        AtomicReference<AlertDialog> host = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> host.set(new AlertDialog.Builder(activity).setView(transcript.item(attached)).show()));
            openMessageRewind(test, ui, false);
            test.runOnMainSync(() -> {
                require(calls.size() == 1, "opening a blank attachment message only probes the workspace");
                assertEnvelope(last(calls), trusted, SessionMessageRewind.PREVIEW);
                assertWorkspaceTarget(last(calls).body().optJSONObject("request"));
                last(calls).result().complete(workspace, null);
                require(choice(ui, SessionMessageRewind.Mode.CONVERSATION) == null
                        && choice(ui, SessionMessageRewind.Mode.BOTH) == null
                        && ui.t("Restore files", "恢复文件").contentEquals(confirm(controller).getText()),
                        "attachments cannot offer conversation rewind even with an empty composer");
                confirm(controller).performClick();
                assertWorkspaceConfirmation(last(calls), trusted, token);
                last(calls).result().complete(receipt, null);
                require(applied.size() == 1 && applied.get(0).restoredFilesOnly() && applied.get(0).draftText() == null,
                        "the exact attachment message restores files without modifying the draft");

                controller.show(worktree, quoted);
                require(calls.size() == 3, "a quoted message only probes the workspace");
                assertWorkspaceTarget(last(calls).body().optJSONObject("request"));
            });
        } finally {
            test.runOnMainSync(() -> {
                controller.dismiss();
                if (host.get() != null) host.get().dismiss();
            });
        }
    }

    private static void runCombined(Instrumentation test, Activity activity, HermeshUi ui,
                                    SessionMessageRewind.Scope trusted, JSONObject item, JSONObject worktree,
                                    JSONObject conversation, JSONObject workspace, String token) throws Exception {
        JSONObject both = new JSONObject(workspace.toString());
        both.put("target", SessionMessageRewind.target(worktree, item).packet(SessionMessageRewind.Mode.BOTH))
                .put("mode", "both").put("draftText", DRAFT);
        JSONObject blankChanges = new JSONObject(both.toString());
        blankChanges.remove("workspaceChangedFiles");
        JSONObject differentDraft = new JSONObject(both.toString()).put("draftText", DRAFT.trim());
        JSONObject updated = new JSONObject(worktree.toString());
        updated.optJSONObject("progress").put("turnCount", 1);
        JSONObject success = new JSONObject(Map.of("review", both, "session", updated));
        JSONObject wrongTurnCount = new JSONObject(Map.of("review", both, "session", worktree));
        JSONObject wrongDraft = new JSONObject(Map.of("review", differentDraft, "session", updated));
        List<String> removed = List.of("notes/remove-with-conversation.txt");
        JSONObject detailedBoth = new JSONObject(both.toString()).put("workspaceFileChanges", new JSONObject(
                Map.of("replacedFiles", 1, "restoredFiles", 1, "removedFiles", 1, "removedPaths", new JSONArray(removed))));
        JSONObject detailedSuccess = new JSONObject(Map.of("review", detailedBoth, "session", updated));
        List<Call> calls = new ArrayList<>();
        List<SessionMessageRewind.Applied> applied = new ArrayList<>();
        AtomicBoolean draftEmpty = new AtomicBoolean(true);
        SessionMessageRewind controller = new SessionMessageRewind(activity, ui, () -> trusted, draftEmpty::get,
                (method, body, result) -> calls.add(new Call(method, body, result)), applied::add);
        try {
            test.runOnMainSync(() -> {
                for (JSONObject invalid : List.of(workspace, blankChanges, differentDraft)) {
                    offerCombined(controller, ui, calls, worktree, item, conversation, workspace, invalid);
                    require(choice(ui, SessionMessageRewind.Mode.CONVERSATION) != null
                            && choice(ui, SessionMessageRewind.Mode.WORKSPACE) != null
                            && choice(ui, SessionMessageRewind.Mode.BOTH) == null,
                            "a downgrade, zero file change, or different draft cannot offer combined apply");
                    controller.dismiss();
                }
                offerCombined(controller, ui, calls, worktree, item, conversation, workspace, both);
                choose(ui, SessionMessageRewind.Mode.BOTH);
                String detail = message(controller);
                require(detail.contains(String.format(Locale.getDefault(), ui.t("Restore %d changed workspace files to before this turn.",
                        "将 %d 个已变更的工作区文件恢复到此轮对话之前。"), 3))
                        && detail.contains(String.format(Locale.getDefault(), ui.t("This will remove %d turns, including the selected turn.",
                                "此操作会移除 %d 轮对话（包括所选轮次）。"), 3))
                        && detail.contains(DRAFT) && ui.t("Restore files and rewind", "恢复文件并回退")
                        .contentEquals(confirm(controller).getText()), "combined review discloses both counts and the exact unsent text");
                int reads = calls.size();
                draftEmpty.set(false);
                confirm(controller).performClick();
                require(calls.size() == reads && choice(ui, SessionMessageRewind.Mode.BOTH) == null
                        && ui.t("Restore files", "恢复文件").contentEquals(confirm(controller).getText()),
                        "typing a draft after preview blocks combined apply without downgrading");
                controller.dismiss();
                draftEmpty.set(true);
            });
            test.runOnMainSync(() -> {
                for (JSONObject invalid : List.of(wrongTurnCount, wrongDraft)) {
                    offerCombined(controller, ui, calls, worktree, item, conversation, workspace, both);
                    choose(ui, SessionMessageRewind.Mode.BOTH);
                    confirm(controller).performClick();
                    Call apply = last(calls);
                    assertCombinedConfirmation(apply, trusted, token);
                    apply.result().complete(invalid, null);
                    require(applied.isEmpty() && !confirm(controller).isEnabled(),
                            "an incorrect combined receipt can't seed a draft or retry automatically");
                    controller.dismiss();
                }
                offerCombined(controller, ui, calls, worktree, item, conversation, workspace, both);
                choose(ui, SessionMessageRewind.Mode.BOTH);
                confirm(controller).performClick();
                Call apply = last(calls);
                assertCombinedConfirmation(apply, trusted, token);
                apply.result().complete(success, null);
                apply.result().complete(success, null);
                require(applied.size() == 1 && applied.get(0).mode() == SessionMessageRewind.Mode.BOTH
                        && applied.get(0).restoredFiles() && !applied.get(0).restoredFilesOnly()
                        && DRAFT.equals(applied.get(0).draftText()) && applied.get(0).session() == updated,
                        "one confirmed combined apply restores the exact unsent draft once");
                offerCombined(controller, ui, calls, worktree, item, conversation, workspace, detailedBoth);
                choose(ui, SessionMessageRewind.Mode.BOTH);
                require(message(controller).contains(fileChangeText(ui, 1, 1, 1)) && message(controller).contains(removed.get(0)),
                        "combined preview also discloses the exact file to be removed");
                confirm(controller).performClick();
                Call detailed = last(calls);
                assertCombinedConfirmation(detailed, trusted, token, true);
                assertFileChangeCounts(detailed.body().optJSONObject("request"), 1, 1, 1, removed);
                detailed.result().complete(detailedSuccess, null);
                require(applied.size() == 2 && DRAFT.equals(applied.get(1).draftText()),
                        "the detailed combined receipt must still carry verified unsent draft text");
            });
        } finally {
            test.runOnMainSync(controller::dismiss);
        }
    }

    private static void offerCombined(SessionMessageRewind controller, HermeshUi ui, List<Call> calls, JSONObject worktree, JSONObject item,
                                      JSONObject conversation, JSONObject workspace, JSONObject both) {
        int start = calls.size();
        controller.show(worktree, item);
        require(calls.size() == start + 3, "three independently scoped previews and no write");
        calls.get(start).result().complete(conversation, null);
        calls.get(start + 1).result().complete(workspace, null);
        require(choice(ui, SessionMessageRewind.Mode.BOTH) == null, "combined scope remains absent while its own preview is pending");
        last(calls).result().complete(both, null);
    }

    private static void assertCombinedConfirmation(Call call, SessionMessageRewind.Scope trusted, String token) {
        assertCombinedConfirmation(call, trusted, token, false);
    }

    private static void assertCombinedConfirmation(Call call, SessionMessageRewind.Scope trusted, String token, boolean detailed) {
        assertEnvelope(call, trusted, SessionMessageRewind.APPLY);
        JSONObject request = call.body().optJSONObject("request");
        assertModeTarget(request.optJSONObject("target"), "both");
        require(request.length() == (detailed ? 10 : 9) && request.optString("commandId").matches("[A-Za-z0-9_-]{8,80}")
                && LAST_SEQ.equals(request.optString("expectedLastEventSeq")) && request.optInt("beforeRunOrdinal") == 2
                && "r_tail".equals(request.optString("expectedTailRunId")) && request.optInt("expectedTailOrdinal") == 4
                && "cp_fixture".equals(request.optString("expectedCheckpointId"))
                && token.equals(request.optString("expectedWorkspaceToken"))
                && "7ee4adf2a63d7563d78f05d00d82202e93d5bb451af014627a77d2eff4d52326".equals(
                request.optString("expectedDraftSha256")), "combined apply binds the exact draft digest without sending the draft");
    }

    private static void runActive(Instrumentation test, Activity activity, HermeshUi ui, SessionMessageRewind.Scope trusted,
                                  JSONObject item, JSONObject worktree) throws Exception {
        String activeId = "r_current";
        String advanced = "9007199254741004";
        JSONObject running = new JSONObject(worktree.toString()).put("status", "SESSION_STATUS_RUNNING")
                .put("activeRunId", activeId).put("activeProviderSessionId", "ps_fixture");
        running.optJSONObject("progress").put("lastEventSeq", LAST_SEQ);
        JSONObject staleIdle = new JSONObject(worktree.toString());
        staleIdle.optJSONObject("progress").put("lastEventSeq", LAST_SEQ);
        JSONObject stopped = new JSONObject(worktree.toString()).put("queueHeld", true);
        stopped.optJSONObject("progress").put("lastEventSeq", advanced);
        JSONObject newerRunning = new JSONObject(running.toString());
        newerRunning.optJSONObject("progress").put("lastEventSeq", advanced);
        JSONObject review = new JSONObject(Map.of("target", SessionMessageRewind.target(running, item).packet(),
                "activeRunId", activeId, "activeRunOrdinal", 4, "expectedLastEventSeq", LAST_SEQ));
        JSONObject wrong = new JSONObject(review.toString()).put("activeRunId", "r_replaced");
        JSONObject stopReceipt = new JSONObject(Map.of("review", review, "stopRequested", true));
        AtomicReference<SessionMessageRewind.Scope> scope = new AtomicReference<>(trusted);
        List<Call> calls = new ArrayList<>();
        List<SessionMessageRewind.Applied> applied = new ArrayList<>();
        SessionMessageRewind controller = new SessionMessageRewind(activity, ui, scope::get,
                (method, body, result) -> calls.add(new Call(method, body, result)), applied::add);
        require(SessionMessageRewind.mayStopBeforeRewind(running, item, true)
                && !SessionMessageRewind.eligible(running, item) && !SessionMessageRewind.mayRestoreFiles(running, item),
                "a running owner session must first use the dedicated stop review");
        running.put("pendingRequestId", "req_pending");
        require(!SessionMessageRewind.mayStopBeforeRewind(running, item, true), "cannot stop through a pending work request");
        running.remove("pendingRequestId");
        running.remove("activeProviderSessionId");
        require(!SessionMessageRewind.mayStopBeforeRewind(running, item, true), "a cold session has no attached run to stop");
        running.put("activeProviderSessionId", "ps_fixture");
        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setRewindFromMessage(row -> SessionMessageRewind.mayStopBeforeRewind(running, row, true),
                row -> controller.show(running, row));
        AtomicReference<AlertDialog> host = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> host.set(new AlertDialog.Builder(activity).setView(transcript.item(item)).show()));
            openMessageRewind(test, ui, true);
            test.runOnMainSync(() -> {
                assertStopPreview(last(calls), trusted, activeId);
                require(calls.size() == 1 && !confirm(controller).isEnabled(), "wait for an exact stop preview");
                last(calls).result().complete(null, "unimplemented");
                confirm(controller).performClick();
                require(calls.size() == 1 && !confirm(controller).isEnabled(),
                        "an older host permits no unverified or legacy interrupt");
                controller.dismiss();
                controller.show(running, item);
                last(calls).result().complete(wrong, null);
                require(calls.size() == 2 && !confirm(controller).isEnabled(), "reject a different active run in a stop preview");
                controller.dismiss();
                controller.show(running, item);
                last(calls).result().complete(review, null);
                require(confirm(controller).isEnabled() && ui.t("Stop this run", "停止此次运行")
                        .contentEquals(confirm(controller).getText())
                        && stopDetails(controller).contains(ui.t("This step only stops the run. It does not rewind the conversation or restore files. You will review any rewind separately.",
                        "此步骤仅停止运行，不回退对话或恢复文件。回退范围需要另行确认。")),
                        "first confirmation only describes stopping the exact active run");
                controller.sessionUpdated(newerRunning);
                confirm(controller).performClick();
                require(calls.size() == 3 && !confirm(controller).isEnabled(), "a newer run revision requires a new preview");
                controller.dismiss();
            });
            test.runOnMainSync(() -> {
                controller.show(running, item);
                last(calls).result().complete(review, null);
                require(confirm(controller).performClick(), "explicitly request the exact stop");
                Call request = last(calls);
                assertEnvelope(request, trusted, SessionMessageRewind.STOP_REQUEST);
                JSONObject body = request.body().optJSONObject("request");
                JSONObject exported = body.optJSONObject("review");
                require(calls.size() == 5 && body.length() == 2 && exported.length() == 4
                        && body.optString("commandId").matches("[A-Za-z0-9_-]{8,80}")
                        && LAST_SEQ.equals(exported.opt("expectedLastEventSeq"))
                        && exported.optLong("activeRunOrdinal") == 4 && activeId.equals(exported.optString("activeRunId")),
                        "stop confirmation only sends the exact reviewed revision and command ID");
                assertTarget(exported.optJSONObject("target"));
                confirm(controller).performClick();
                request.result().complete(stopReceipt, null);
                controller.sessionUpdated(staleIdle);
                require(calls.size() == 5 && !confirm(controller).isEnabled() && applied.isEmpty(),
                        "a stop acknowledgement and stale idle snapshot do not authorize anything further");
                controller.sessionUpdated(stopped);
                require(calls.size() == 8 && applied.isEmpty() && !confirm(controller).isEnabled(),
                        "fresh idle state opens three independent previews without applying a rewind");
                for (Call next : calls.subList(5, 8)) assertEnvelope(next, trusted, SessionMessageRewind.PREVIEW);
                controller.dismiss();
            });
            test.runOnMainSync(() -> {
                controller.show(running, item);
                last(calls).result().complete(review, null);
                confirm(controller).performClick();
                Call request = last(calls);
                controller.sessionUpdated(stopped);
                require(calls.size() == 10, "fresh idle before a trusted stop receipt cannot open rewind by itself");
                scope.set(null);
                request.result().complete(stopReceipt, null);
                require(controller.window() == null && calls.size() == 10 && applied.isEmpty(),
                        "a changed workspace cannot use a delayed stop receipt");
            });
        } finally {
            test.runOnMainSync(() -> {
                controller.dismiss();
                if (host.get() != null) host.get().dismiss();
            });
        }
    }

    private static void assertStopPreview(Call call, SessionMessageRewind.Scope trusted, String activeId) {
        assertEnvelope(call, trusted, SessionMessageRewind.STOP_PREVIEW);
        JSONObject request = call.body().optJSONObject("request");
        require(request.length() == 2 && activeId.equals(request.optString("activeRunId")), "stop preview identifies the exact active run");
        assertTarget(request.optJSONObject("target"));
    }

    private static void assertWorkspaceTarget(JSONObject target) {
        assertModeTarget(target, "workspace");
    }

    private static void assertModeTarget(JSONObject target, String mode) {
        require(target != null && target.length() == 6 && "m_fixture".equals(target.optString("machineId"))
                && "s_fixture".equals(target.optString("sessionId")) && "i_fixture".equals(target.optString("itemId"))
                && "r_fixture".equals(target.optString("runId")) && ITEM_SEQ.equals(target.opt("itemSeq"))
                && mode.equals(target.optString("mode")), "workspace mode is bound to the exact source message");
    }

    private static void assertWorkspaceConfirmation(Call call, SessionMessageRewind.Scope trusted, String token) {
        assertEnvelope(call, trusted, SessionMessageRewind.APPLY);
        JSONObject request = call.body().optJSONObject("request");
        assertWorkspaceTarget(request.optJSONObject("target"));
        require(request.length() == 8 && request.optString("commandId").matches("[A-Za-z0-9_-]{8,80}")
                && LAST_SEQ.equals(request.optString("expectedLastEventSeq")) && request.optInt("beforeRunOrdinal") == 2
                && "r_tail".equals(request.optString("expectedTailRunId")) && request.optInt("expectedTailOrdinal") == 4
                && "cp_fixture".equals(request.optString("expectedCheckpointId"))
                && token.equals(request.optString("expectedWorkspaceToken")), "confirmation echoes only the precise revision and workspace proof");
    }

    private static void openMessageRewind(Instrumentation test, HermeshUi ui, boolean copyable) {
        test.waitForIdleSync();
        test.runOnMainSync(() -> require(visible(view -> ui.t("Message actions", "消息操作")
                .equals(view.getContentDescription())).performClick(), "open actual transcript message actions"));
        test.waitForIdleSync();
        test.runOnMainSync(() -> {
            require((recognize(view -> view instanceof TextView text
                    && ui.t("Copy message", "复制消息").contentEquals(text.getText())) != null) == copyable,
                    "copy is offered only for a message with text");
            String option = ui.t("Rewind from here…", "从这里回退…");
            View row = visible(view -> view instanceof TextView label && option.contentEquals(label.getText()));
            while (row.getParent() instanceof View parent) {
                if (parent instanceof AdapterView<?> list) {
                    int index = list.getPositionForView(row);
                    require(index != AdapterView.INVALID_POSITION && list.performItemClick(row, index, list.getItemIdAtPosition(index)),
                            "open the selected message's rewind preview from the popup");
                    return;
                }
                row = parent;
            }
            throw new AssertionError("rewind choice did not belong to the actual popup");
        });
        test.waitForIdleSync();
    }

    private static View visible(Predicate<View> test) {
        View result = recognize(test);
        if (result == null) throw new AssertionError("message action missing");
        return result;
    }

    private static View recognize(Predicate<View> test) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            View hit = visible(root, test);
            if (hit != null) return hit;
        }
        return null;
    }

    private static View visible(View view, Predicate<View> test) {
        if (!view.isShown()) return null;
        if (test.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View hit = visible(group.getChildAt(i), test);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static JSONObject review(JSONObject target, String tail, int ordinal, int later, String draft) throws Exception {
        JSONObject review = new JSONObject(Map.of("target", target, "beforeRunOrdinal", 2,
                "expectedLastEventSeq", LAST_SEQ, "expectedTailRunId", tail, "expectedTailOrdinal", ordinal, "draftText", draft));
        if (later != 0) review.put("laterRunCount", later);
        return review;
    }

    private static void assertEnvelope(Call call, SessionMessageRewind.Scope scope, String method) {
        require(method.equals(call.method()) && call.body().length() == 3
                && scope.ownerId().equals(call.body().optString("ownerId"))
                && scope.deviceKeyId().equals(call.body().optString("deviceKeyId")), "native request scoped to trusted owner and device");
    }

    private static void assertTarget(JSONObject target) {
        require(target != null && target.length() == 5 && "m_fixture".equals(target.optString("machineId"))
                && "s_fixture".equals(target.optString("sessionId")) && "i_fixture".equals(target.optString("itemId"))
                && "r_fixture".equals(target.optString("runId")) && ITEM_SEQ.equals(target.opt("itemSeq")),
                "packet identifies the exact machine, conversation, item, turn, and full sequence");
    }

    private static Call last(List<Call> calls) { return calls.get(calls.size() - 1); }
    private static Button confirm(SessionMessageRewind controller) {
        return controller.window().getButton(AlertDialog.BUTTON_POSITIVE);
    }
    private static RadioButton choice(HermeshUi ui, SessionMessageRewind.Mode mode) {
        String label = switch (mode) {
            case CONVERSATION -> ui.t("Conversation only", "仅回退对话");
            case WORKSPACE -> ui.t("Files only", "仅恢复文件");
            case BOTH -> ui.t("Files and conversation", "文件和对话");
        };
        return (RadioButton) recognize(view -> view instanceof RadioButton option && label.contentEquals(option.getText()));
    }
    private static void choose(HermeshUi ui, SessionMessageRewind.Mode mode) {
        RadioButton choice = choice(ui, mode);
        require(choice != null && choice.performClick() && choice.isChecked(), "select the verified rewind mode");
    }
    private static TextView rewindDetails(SessionMessageRewind controller) {
        TextView text = controller.window().getWindow().getDecorView().findViewWithTag("rewind-details");
        require(text != null, "dialog message is visible");
        return text;
    }
    private static String message(SessionMessageRewind controller) {
        return rewindDetails(controller).getText().toString();
    }
    private static String stopDetails(SessionMessageRewind controller) {
        TextView text = controller.window().findViewById(android.R.id.message);
        require(text != null, "stop review message is visible");
        return text.getText().toString();
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
