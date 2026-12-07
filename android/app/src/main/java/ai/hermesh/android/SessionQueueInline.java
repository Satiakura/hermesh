package ai.hermesh.android;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HermeshUi.*;

/** Pending coding messages at the end of the transcript, separate from delivered turns. */
final class SessionQueueInline {
    private static final int ROWS = 3;

    record Scope(String owner, String device, String machine, String session) {
        boolean valid() {
            return !owner.isEmpty() && !device.isEmpty() && !machine.isEmpty() && !session.isEmpty();
        }

        boolean matches(JSONObject row) {
            return valid() && row != null && machine.equals(row.opt("machineId")) && session.equals(row.opt("sessionId"));
        }
    }

    private record Row(String run, String preview, boolean editable, String status) { }
    private record Display(Scope scope, List<Row> rows, boolean cached, int remaining) { }

    private final HermeshUi ui;
    private final SessionQueue queue;
    private final LinearLayout body;
    private BooleanSupplier authority = () -> false;
    private BooleanSupplier available = () -> false;
    private Display displayed;

    SessionQueueInline(HermeshUi ui, SessionQueue queue) {
        this.ui = ui;
        this.queue = queue;
        body = ui.column();
        body.setVisibility(View.GONE);
    }

    View view() { return body; }

    boolean update(Scope scope, JSONObject projection, boolean live, BooleanSupplier stillCurrent) {
        return update(scope, projection, live, stillCurrent, () -> live);
    }

    boolean update(Scope scope, JSONObject projection, boolean live, BooleanSupplier stillCurrent, BooleanSupplier stillLive) {
        authority = stillCurrent;
        available = stillLive;
        Display next = read(scope, projection, live);
        if (java.util.Objects.equals(next, displayed)) return false;
        displayed = next;
        body.removeAllViews();
        body.setVisibility(next == null ? View.GONE : View.VISIBLE);
        if (next == null) return true;
        ui.add(body, ui.eyebrow(ui.t("Queued messages", "排队中的消息"), MUTED), MATCH, WRAP);
        if (next.cached()) {
            ui.space(body, 6);
            ui.add(body, ui.text(ui.t("Last synced queue", "上次同步的队列"), 12, MUTED, false), MATCH, WRAP);
        }
        for (Row row : next.rows()) {
            ui.space(body, 8);
            LinearLayout card = ui.card(LIGHT, FAINT, 13);
            ui.add(card, ui.eyebrow(row.status(), AMBER), MATCH, WRAP);
            if (!row.preview().isEmpty()) {
                ui.space(card, 4);
                TextView preview = ui.text(row.preview(), 14, INK, false);
                ui.limit(preview, 3);
                ui.add(card, preview, MATCH, WRAP);
            }
            if (row.editable()) {
                ui.space(card, 4);
                ui.add(card, ui.action(ui.t("Message actions", "消息操作"), false,
                        () -> open(next.scope(), row.run())), MATCH, WRAP);
            }
            ui.add(body, card, MATCH, WRAP);
        }
        ui.space(body, 7);
        if (next.remaining() > 0) {
            ui.add(body, ui.text(ui.t("More queued messages: ", "更多排队消息：") + next.remaining(),
                    12, MUTED, false), MATCH, WRAP);
        }
        ui.add(body, ui.action(ui.t("Manage queued messages", "管理排队消息"), false,
                () -> open(next.scope(), "")), MATCH, WRAP);
        return true;
    }

    private void open(Scope selected, String run) {
        Display snapshot = displayed;
        if (snapshot == null || !snapshot.scope().equals(selected)
                || !run.isEmpty() && snapshot.rows().stream().noneMatch(row -> run.equals(row.run()) && row.editable())
                || !authority.getAsBoolean()) return;
        BooleanSupplier selectedScope = authority;
        queue.showInline(selected, run, selectedScope, () -> available.getAsBoolean());
    }

    private Display read(Scope scope, JSONObject projection, boolean live) {
        if (scope == null || projection == null) return null;
        JSONObject session = projection.optJSONObject("session");
        if (!scope.matches(session) || "SESSION_STATUS_ARCHIVED".equals(session.optString("status"))
                || "her".equalsIgnoreCase(session.optString("agent"))) return null;
        SessionQueue.Snapshot queueState = SessionQueue.readInline(projection, scope.session());
        if (queueState.runs().isEmpty()) return null;
        List<Row> rows = new ArrayList<>(ROWS);
        for (SessionQueue.Entry entry : queueState.runs().subList(0, Math.min(ROWS, queueState.runs().size()))) {
            String status = entry.offline() ? ui.t("Waiting on this device", "暂存于此设备")
                    : rows.isEmpty() && queueState.paused() ? ui.t("Queue paused", "队列已暂停")
                    : queueState.runs().size() == 1 ? ui.t("Next turn", "下一轮")
                    : ui.t("Next #", "队列编号 #") + (rows.size() + 1);
            String content = clip(entry.text(), 220);
            if (content.isEmpty() && entry.attachments().length() > 0)
                content = ui.t("Attachments: ", "附件：") + entry.attachments().length();
            if (!entry.own()) {
                String sender = clip(entry.sender(), 55);
                if (sender.isEmpty()) sender = ui.t("Another agent", "其他代理");
                content = ui.t("Message from ", "消息来源：") + sender + (content.isEmpty() ? "" : "\n" + content);
            }
            rows.add(new Row(entry.id(), content, !SessionSendMenu.shellDraft(entry.text()) &&
                    (live || entry.offline()), status));
        }
        return new Display(scope, List.copyOf(rows), !live, queueState.runs().size() - rows.size());
    }

    private static String clip(String value, int max) {
        String plain = value.replaceAll("[\\p{Cf}\\p{Cc}&&[^\\r\\n\\t]]", "").strip();
        int length = plain.codePointCount(0, plain.length());
        return length <= max ? plain : plain.substring(0, plain.offsetByCodePoints(0, max)) + "…";
    }
}
