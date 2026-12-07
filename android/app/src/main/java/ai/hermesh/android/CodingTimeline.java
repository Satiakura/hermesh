package ai.hermesh.android;

import android.view.View;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

/** Mounts the ordered coding transcript; the same item remains an anchor if its tool group grows. */
final class CodingTimeline {
    private record ItemInRun(String run, String item) {}
    record Running(Set<String> runs, Set<ItemInRun> background) {
        static final Running NONE = new Running(Set.of(), Set.of());

        static Running read(String sessionId, JSONObject session, JSONObject projection, boolean live) {
            if (!live || !sessionId.equals(session.optString("sessionId"))) return NONE;
            Set<String> runs = new HashSet<>();
            String active = session.optString("activeRunId");
            if (!active.isEmpty() && switch (session.optString("status")) {
                case "SESSION_STATUS_PREPARING", "SESSION_STATUS_RUNNING", "SESSION_STATUS_WAITING_INPUT" -> true;
                default -> false;
            }) runs.add(active);
            JSONArray rows = projection.optJSONArray("checklistRuns");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || row.optString("runId").isEmpty()) continue;
                switch (row.optString("status")) {
                    case "RUN_STATUS_PREPARING", "RUN_STATUS_RUNNING", "RUN_STATUS_WAITING_REQUEST" ->
                            runs.add(row.optString("runId"));
                    default -> runs.remove(row.optString("runId"));
                }
            }
            Set<ItemInRun> background = new HashSet<>();
            JSONArray tasks = projection.optJSONArray("backgroundTasks");
            for (int i = 0; tasks != null && i < tasks.length(); i++) {
                JSONObject row = tasks.optJSONObject(i);
                if (row == null || !sessionId.equals(row.optString("sessionId"))
                        || !"BACKGROUND_TASK_STATUS_RUNNING".equals(row.optString("status"))) continue;
                String run = row.optString("runId"), item = row.optString("itemId");
                if (!run.isEmpty() && !item.isEmpty()) background.add(new ItemInRun(run, item));
            }
            return new Running(Set.copyOf(runs), Set.copyOf(background));
        }

        boolean contains(JSONObject item) {
            if (item.optString("kind").endsWith("FILE_CHANGE")) return false;
            String status = item.optString("status"), run = item.optString("runId");
            return ("running".equals(status) || "in_progress".equals(status) || item.optBoolean("streaming"))
                    && (runs.contains(run) || background.contains(new ItemInRun(run, item.optString("itemId"))));
        }
    }

    private record Mounted(CodingToolGroups.Key first, View view) {}
    private record Cached(String contents, View view) {}

    private final HermeshUi ui;
    private final LinearLayout transcript;
    private final TranscriptViews transcriptViews;
    private Map<CodingToolGroups.Key, Cached> singles = Map.of();
    private Map<CodingToolGroups.Key, Fold> folds = Map.of();
    private List<Mounted> mounted = List.of();

    CodingTimeline(HermeshUi ui, LinearLayout transcript, TranscriptViews transcriptViews) {
        this.ui = ui;
        this.transcript = transcript;
        this.transcriptViews = transcriptViews;
    }

    void clear() {
        singles = Map.of();
        folds = Map.of();
        mounted = List.of();
    }

    boolean render(String sessionId, JSONArray messages, JSONObject outcomes, boolean earlier, boolean preservePrepend,
                   boolean toBottom, SessionLatest latest, Function<JSONObject, View> beforeItem, Running running) {
        int previousY = latest.scroll().getScrollY(), oldTop = 0;
        CodingToolGroups.Key anchor = null;
        if (preservePrepend && !toBottom) {
            for (Mounted row : mounted) {
                int top = latest.topOf(row.view());
                if (top >= 0 && top + row.view().getHeight() > previousY) {
                    anchor = row.first();
                    oldTop = top;
                    break;
                }
            }
        }
        for (Mounted row : mounted) {
            if (row.view() instanceof CodingToolGroupView group) group.preserveViewport();
        }
        transcript.removeAllViews();
        if (earlier) {
            ui.add(transcript, ui.action(ui.t("Load earlier messages", "加载更早消息"), false, latest::readEarlier), MATCH, WRAP);
            ui.space(transcript, 12);
        }
        Map<CodingToolGroups.Key, Cached> nextSingles = new HashMap<>();
        Map<CodingToolGroups.Key, Fold> nextFolds = new HashMap<>();
        Set<Fold> claimed = new HashSet<>();
        List<Mounted> nextMounted = new ArrayList<>();
        View newAnchor = null;
        for (CodingToolGroups.Row row : CodingToolGroups.rows(messages, sessionId)) {
            JSONObject first = row.items().get(0);
            View view;
            if (row.grouped()) {
                Fold fold = null;
                for (CodingToolGroups.Key key : row.itemKeys()) {
                    Fold previous = folds.get(key);
                    if (previous != null && claimed.add(previous)) {
                        fold = previous;
                        break;
                    }
                }
                if (fold == null) fold = new Fold();
                fold.update(row, running);
                for (CodingToolGroups.Key key : row.itemKeys()) nextFolds.put(key, fold);
                view = fold.view;
            } else {
                JSONObject outcome = outcomes.optJSONObject(first.optString("itemId"));
                String contents = first.toString() + (outcome == null ? "" : outcome.toString());
                Cached cached = singles.get(row.key());
                if (cached == null || !cached.contents().equals(contents))
                    cached = new Cached(contents, transcriptViews.item(first, outcome));
                nextSingles.put(row.key(), cached);
                view = cached.view();
            }
            if (view == null) continue;
            View prefix = beforeItem.apply(first);
            if (prefix != null) ui.add(transcript, prefix, MATCH, WRAP);
            ui.add(transcript, view, MATCH, WRAP);
            ui.space(transcript, 9);
            nextMounted.add(new Mounted(row.key(), view));
            if (anchor != null && row.itemKeys().contains(anchor)) newAnchor = view;
        }
        singles = nextSingles;
        folds = nextFolds;
        mounted = nextMounted;
        latest.restoreAfterChange(previousY, toBottom, newAnchor, oldTop);
        return !mounted.isEmpty();
    }

    private final class Fold {
        private final CodingToolGroupView view = new CodingToolGroupView(transcript.getContext(), ui);
        private String summary;
        private boolean running, expanded;
        private List<CodingToolGroupView.Step> steps;

        void update(CodingToolGroups.Row row, Running active) {
            summary = summary(row.summary());
            running = row.summary().running() && row.items().stream().anyMatch(active::contains);
            List<CodingToolGroupView.Step> children = new ArrayList<>(row.items().size());
            for (int i = 0; i < row.items().size(); i++) {
                JSONObject item = row.items().get(i);
                String id = row.itemKeys().get(i).toString();
                children.add(new CodingToolGroupView.Step(id, item.toString(),
                        () -> transcriptViews.groupedTool(item, () -> view.reveal(id))));
            }
            steps = List.copyOf(children);
            bind();
        }

        private void bind() {
            view.bind(summary, running, expanded, steps, () -> {
                if (!view.isAttachedToWindow() || !view.isShown()) return;
                expanded = !expanded;
                bind();
            });
        }
    }

    private String summary(CodingToolGroups.Summary summary) {
        List<String> labels = new ArrayList<>();
        for (CodingToolGroups.Bucket bucket : summary.buckets()) {
            int n = bucket.count();
            labels.add(switch (bucket.verb()) {
                case READ -> ui.t("Read " + n + (n == 1 ? " file" : " files"), "读取了 " + n + " 个文件");
                case SEARCH -> ui.t(n == 1 ? "Searched once" : "Searched " + n + " times", "搜索了 " + n + " 次");
                case EDIT -> ui.t("Edited " + n + (n == 1 ? " file" : " files"), "修改了 " + n + " 个文件");
                case SHELL -> ui.t("Ran " + n + (n == 1 ? " command" : " commands"), "运行了 " + n + " 条命令");
                case NETWORK -> ui.t("Fetched " + n + (n == 1 ? " page" : " pages"), "访问了 " + n + " 个网页");
                case MCP -> ui.t("Called " + n + (n == 1 ? " tool" : " tools"), "调用了 " + n + " 个工具");
                case OTHER -> ui.t("Used " + n + (n == 1 ? " tool" : " tools"), "使用了 " + n + " 个工具");
            });
        }
        return String.join(" · ", labels);
    }
}
