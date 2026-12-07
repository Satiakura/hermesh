package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

/** Renders session items without loading HTML, resources, or executable content. */
final class TranscriptViews {
    interface ReplyImageGallery {
        void open(SessionImageThumbnails.Scope scope, String runId, String itemId,
                  List<SessionReplyImages.Ref> images, int index);
    }

    private static final String PREFIX = "TURN_ITEM_KIND_";
    private static final int DETAIL_LIMIT = 24_000;
    private final HermeshUi ui;
    private final MarkdownMessage markdown;
    private final Consumer<JSONObject> openAttachment;
    private SessionQuotes sessionQuotes;
    private SessionImageThumbnails sessionImages;
    private ReplyImageGallery replyImageGallery;
    private BiConsumer<String, SessionFileLink> openFile;
    private Consumer<SessionInfoPage.Ref> openSession;
    private Consumer<ConversationMedia.ToolBlob> openToolBlob;
    private Predicate<JSONObject> canForkFromMessage;
    private Consumer<JSONObject> forkFromMessage;
    private Predicate<JSONObject> canRewindFromMessage;
    private Consumer<JSONObject> rewindFromMessage;

    TranscriptViews(HermeshUi ui) {
        this(ui, null);
    }

    TranscriptViews(HermeshUi ui, Consumer<JSONObject> openAttachment) {
        this.ui = ui;
        this.openAttachment = openAttachment;
        markdown = new MarkdownMessage(ui);
    }

    void setSessionQuotes(SessionQuotes quotes) { sessionQuotes = quotes; }

    void setSessionImages(SessionImageThumbnails images) { sessionImages = images; }

    void setReplyImageGallery(ReplyImageGallery gallery) { replyImageGallery = gallery; }

    void setSessionFileLinks(BiConsumer<String, SessionFileLink> opener) { openFile = opener; }

    void setSessionLinks(Consumer<SessionInfoPage.Ref> opener) { openSession = opener; }

    void setToolBlobs(Consumer<ConversationMedia.ToolBlob> opener) { openToolBlob = opener; }

    void setForkFromMessage(Predicate<JSONObject> available, Consumer<JSONObject> open) {
        canForkFromMessage = available;
        forkFromMessage = open;
    }

    void setRewindFromMessage(Predicate<JSONObject> available, Consumer<JSONObject> open) {
        canRewindFromMessage = available;
        rewindFromMessage = open;
    }

    View item(JSONObject item) {
        return item(item, null);
    }

    View item(JSONObject item, JSONObject outcome) {
        return item(item, outcome, null);
    }

    View groupedTool(JSONObject item, Runnable onExpanded) {
        return item(item, null, onExpanded);
    }

    private View item(JSONObject item, JSONObject outcome, Runnable onExpanded) {
        String kind = value(item, "kind");
        if (kind.startsWith(PREFIX)) kind = kind.substring(PREFIX.length());
        String text = value(item, "text");
        switch (kind) {
            case "USER_MESSAGE":
                return message(item, true);
            case "ASSISTANT_MESSAGE":
                return message(item, false);
            case "TOOL_CALL":
            case "COMMAND_EXECUTION":
                return tool(item, kind.equals("COMMAND_EXECUTION"), onExpanded);
            case "FILE_CHANGE": {
                String path = value(item, "filePath");
                int additions = item.optInt("additions");
                int deletions = item.optInt("deletions");
                String summary = first(path, ui.t("File changed", "文件变更"));
                if (additions > 0 || deletions > 0) summary += "  +" + additions + "  −" + deletions;
                LinearLayout content = detailContent();
                addDetail(content, text, "");
                String input = value(item, "input");
                ConversationMedia.ToolBlob fullInput = toolBlob(item, ConversationMedia.ToolField.INPUT, input);
                toolField(content, ui.t("Input", "输入"), input, item.optBoolean("inputTruncated"),
                        item.optLong("inputSize"), fullInput);
                String diff = value(item, "diff");
                ConversationMedia.ToolBlob fullDiff = toolBlob(item, ConversationMedia.ToolField.DIFF, diff);
                toolField(content, ui.t("Diff", "差异"), diff, item.optBoolean("outputTruncated"),
                        item.optLong("outputSize"), fullDiff);
                BiConsumer<String, SessionFileLink> fileOpener = openFile;
                SessionFileLink link = fileOpener == null ? null : SessionFileLink.parse(path, false);
                if (link != null) {
                    if (content.getChildCount() != 0) ui.space(content, 8);
                    ui.add(content, ui.action(ui.t("Open session file", "打开会话文件"), false,
                            () -> fileOpener.accept(item.optString("runId"), link)), MATCH, WRAP);
                }
                return expandable(summary, content, onExpanded);
            }
            case "REASONING":
                return text.isEmpty() ? null : detail(ui.t("Reasoning", "推理"), text, "");
            case "PROPOSED_PLAN":
                return detail(first(value(item, "planTitle"), ui.t("Proposed plan", "建议方案")), text, "");
            case "MODEL_SWITCH":
            case "HANDOFF":
                return modelTransition(item);
            case "TODO_LIST":
                return todos(item);
            case "ERROR": {
                JSONObject failure = item.optJSONObject("failure");
                return notice(first(text, value(failure, "message"), ui.t("The turn failed", "执行失败")),
                        RED, RED_LIGHT);
            }
            case "RUNTIME_REQUEST":
                // Pending requests are rendered separately with controls.
                if (outcome != null) return CodingRequestOutcome.view(ui, outcome);
                return text.isEmpty() ? null : notice(text, MUTED, LIGHT);
            case "WORKSPACE": {
                JSONObject workspace = item.optJSONObject("workspace");
                return detail(ui.t("Workspace", "工作区"),
                        first(text, value(workspace, "branch")), value(workspace, "path"));
            }
            case "MESSAGE_RECEIVED":
            case "MESSAGE_SENT":
                return mail(item, kind.equals("MESSAGE_RECEIVED"));
            default:
                return text.isEmpty() ? null : notice(text, MUTED, LIGHT);
        }
    }

    private View modelTransition(JSONObject item) {
        JSONObject from = item.optJSONObject("fromSelection");
        JSONObject to = item.optJSONObject("toSelection");
        if (from == null || to == null) return null;
        String previousProvider = selectionPart(from, "instanceId");
        String nextProvider = selectionPart(to, "instanceId");
        String previousModel = selectionPart(from, "model");
        String nextModel = selectionPart(to, "model");
        if ("default".equals(previousModel)) previousModel = "";
        if ("default".equals(nextModel)) nextModel = "";
        boolean crossProvider = !previousProvider.equals(nextProvider);
        if (!crossProvider && previousModel.equals(nextModel)) return null;
        String previous = selectionLabel(previousProvider, previousModel, crossProvider);
        String next = selectionLabel(nextProvider, nextModel, crossProvider);
        // A handoff may contain private summarization text; use only the two structured selections.
        TextView marker = ui.text(previous + " → " + next, 12, MUTED, false);
        marker.setGravity(Gravity.CENTER);
        ui.limit(marker, 3);
        ui.pad(marker, 10, 5, 10, 5);
        marker.setContentDescription(String.format(ui.t("Switched from %1$s to %2$s", "从 %1$s 切换到 %2$s"),
                previous, next));
        return marker;
    }

    private String selectionLabel(String provider, String model, boolean crossProvider) {
        if (model.isEmpty()) return first(provider, ui.t("Default model", "默认模型"));
        return crossProvider && !provider.isEmpty() ? provider + " · " + model : model;
    }

    private static String selectionPart(JSONObject selection, String key) {
        if (!(selection.opt(key) instanceof String raw)) return "";
        StringBuilder part = new StringBuilder();
        raw.strip().codePoints().limit(96).forEach(cp -> {
            int type = Character.getType(cp);
            part.appendCodePoint(type == Character.FORMAT || Character.isISOControl(cp) || Character.isSpaceChar(cp) ? ' ' : cp);
        });
        return part.toString().strip();
    }

    private View message(JSONObject item, boolean user) {
        String text = value(item, "text");
        boolean streaming = item.optBoolean("streaming");
        JSONArray attachments = item.optJSONArray("attachments");
        JSONArray sentQuotes = item.optJSONArray("quotes");
        boolean hasAttachments = attachments != null && attachments.length() != 0;
        boolean hasQuotes = sessionQuotes != null && sentQuotes != null && sentQuotes.length() != 0;
        if (text.isEmpty() && !streaming && !hasAttachments && !hasQuotes) return null;
        JSONObject actor = item.optJSONObject("actor");
        String who = user ? ui.t("You", "你") : ui.t("Assistant", "助手");
        String label = value(actor, "label");
        String actorKind = value(actor, "kind");
        if (user && !label.isEmpty() && !actorKind.equals("ACTOR_KIND_OWNER")) who = label;
        if (!user && !label.isEmpty()) who = label;
        if (streaming) who += " · " + ui.t("writing", "回复中");

        // The user bubble has an inset at the start; replies use the full transcript width.
        LinearLayout placement = ui.row();
        placement.setGravity(Gravity.TOP | Gravity.END);
        if (user) ui.space(placement, 34);
        LinearLayout bubble = ui.card(user ? BLUE_LIGHT : SURFACE, user ? 0 : FAINT, 14);
        TextView heading = ui.eyebrow(who, user ? BLUE_INK : MUTED);
        if (user && SessionForkFromMessage.messageCandidate(item)
                && ((!blank(text) && (forkFromMessage != null || rewindFromMessage != null))
                || (rewindFromMessage != null && (hasAttachments || hasQuotes)))) {
            LinearLayout headingRow = ui.row();
            ui.flex(headingRow, heading);
            TextView actions = ui.text("⋯", 20, BLUE_INK, true);
            actions.setGravity(Gravity.CENTER);
            actions.setContentDescription(ui.t("Message actions", "消息操作"));
            actions.setOnClickListener(anchor -> messageActions(anchor, item, text));
            ui.add(headingRow, actions, 48, 48);
            ui.add(bubble, headingRow, MATCH, WRAP);
        } else ui.add(bubble, heading, MATCH, WRAP);
        if (sessionQuotes != null) sessionQuotes.sentPanels(bubble, item);
        if (!text.isEmpty()) {
            heading.setOnLongClickListener(view -> {
                markdown.copy(view.getContext(), ui.t("Message", "消息"), text);
                return true;
            });
            ui.space(bubble, 8);
            LinearLayout words = sessionQuotes == null ? bubble : ui.column();
            MarkdownMessage renderer = conversationMarkdown(item);
            if (user) ui.add(words, text(text, 15, INK), MATCH, WRAP);
            else renderer.render(words, text);
            if (sessionQuotes != null) {
                ui.add(bubble, words, MATCH, WRAP);
                sessionQuotes.install(words, item, who);
            }
        }
        if (!user && !streaming && !text.isEmpty()) replyImages(bubble, item, text);
        if (attachments != null) attach(bubble, attachments, user && "ACTOR_KIND_OWNER".equals(actorKind),
                item.optString("sessionId"));
        ui.flex(placement, bubble);
        return placement;
    }

    private void replyImages(LinearLayout bubble, JSONObject item, String text) {
        ReplyImageGallery gallery = replyImageGallery;
        SessionImageThumbnails.Scope scope = gallery == null || sessionImages == null ? null : sessionImages.scope();
        if (scope == null) return;
        String messageSession = item.optString("sessionId");
        if (!messageSession.isEmpty() && !scope.session().equals(messageSession)) return;
        String run = item.optString("runId"), itemId = item.optString("itemId");
        String status = item.optString("status");
        if (!status.isEmpty() && !"completed".equals(status)
                || !run.matches("[A-Za-z0-9_.:-]{1,192}") || !itemId.matches("[A-Za-z0-9_.:-]{1,256}")) return;
        List<SessionReplyImages.Ref> images = SessionReplyImages.collect(text);
        if (images.isEmpty()) return;
        LinearLayout row = ui.row();
        for (int i = 0; i < images.size(); i++) {
            int index = i;
            SessionReplyImages.Ref ref = images.get(i);
            String label = ref.label();
            TextView chip = ui.action(label, false, null);
            chip.setMaxWidth(ui.dp(172));
            ui.limit(chip, 1);
            chip.setContentDescription(ui.t("Open image: ", "打开图片：") + label);
            chip.setOnClickListener(view -> {
                if (view.isAttachedToWindow() && scope.equals(sessionImages.scope())) gallery.open(scope, run, itemId, images, index);
            });
            if (i != 0) ui.space(row, 8);
            ui.add(row, chip, WRAP, WRAP);
        }
        HorizontalScrollView strip = new HorizontalScrollView(row.getContext());
        strip.addView(row, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        ui.space(bubble, 8);
        ui.add(bubble, strip, MATCH, WRAP);
    }

    private void messageActions(View anchor, JSONObject item, String text) {
        PopupMenu menu = new PopupMenu(anchor.getContext(), anchor);
        if (!blank(text)) {
            menu.getMenu().add(ui.t("Copy message", "复制消息")).setOnMenuItemClickListener(choice -> {
                markdown.copy(anchor.getContext(), ui.t("Message", "消息"), text);
                return true;
            });
        }
        if (canForkFromMessage != null && canForkFromMessage.test(item)) {
            menu.getMenu().add(ui.t("Fork from here…", "从这里分叉…")).setOnMenuItemClickListener(choice -> {
                if (canForkFromMessage.test(item)) forkFromMessage.accept(item);
                return true;
            });
        }
        if (canRewindFromMessage != null && canRewindFromMessage.test(item)) {
            menu.getMenu().add(ui.t("Rewind from here…", "从这里回退…")).setOnMenuItemClickListener(choice -> {
                if (canRewindFromMessage.test(item)) rewindFromMessage.accept(item);
                return true;
            });
        }
        if (menu.getMenu().size() == 0) menu.getMenu().add(ui.t("No actions available", "暂无可用操作")).setEnabled(false);
        menu.show();
    }

    private static boolean blank(String text) {
        return text.codePoints().allMatch(Character::isWhitespace);
    }

    private MarkdownMessage conversationMarkdown(JSONObject item) {
        BiConsumer<String, SessionFileLink> fileOpener = openFile;
        Consumer<SessionInfoPage.Ref> sessionOpener = openSession;
        if (fileOpener == null && sessionOpener == null) return markdown;
        String run = item.optString("runId");
        return new MarkdownMessage(ui, fileOpener == null ? null : link -> fileOpener.accept(run, link), sessionOpener);
    }

    private View mail(JSONObject item, boolean incoming) {
        String address = value(item, "mailAddress");
        String peer = first(value(item, "mailName"), address);
        String label = peer.isEmpty()
                ? (incoming ? ui.t("Message received", "收到消息") : ui.t("Message sent", "发送消息"))
                : (incoming ? ui.t("Message from ", "消息来自 ") : ui.t("Message to ", "消息发往 ")) + peer;
        LinearLayout card = ui.card(LIGHT, 0, 13);
        ui.add(card, ui.title(label, 14), MATCH, WRAP);
        if (incoming && "queued".equals(value(item, "mailDelivered"))) {
            ui.space(card, 5);
            ui.add(card, ui.pill(ui.t("Queued for next turn", "等待下一轮"), AMBER, AMBER_LIGHT), WRAP, WRAP);
        }
        String content = value(item, "text");
        if (!content.isEmpty()) {
            ui.space(card, 8);
            conversationMarkdown(item).render(card, content);
        }
        Consumer<SessionInfoPage.Ref> opener = openSession;
        SessionInfoPage.Ref ref = opener == null ? null : SessionInfoPage.Ref.parse(address);
        if (ref != null && !ref.sessionId().equals(item.optString("sessionId"))) {
            ui.space(card, 8);
            ui.add(card, ui.action(ui.t("Open linked session", "打开关联会话"), false, () -> opener.accept(ref)),
                    MATCH, WRAP);
        }
        return card;
    }

    private void attach(LinearLayout bubble, JSONArray attachments, boolean fromOwner, String messageSession) {
        LinearLayout row = ui.row();
        SessionImageThumbnails thumbnails = fromOwner ? sessionImages : null;
        SessionImageThumbnails.Scope source = thumbnails == null ? null : thumbnails.scope();
        Map<Integer, ConversationMedia.Ref> photos = new LinkedHashMap<>();
        if (source != null && (messageSession.isEmpty() || source.session().equals(messageSession))) {
            for (int i = 0; i < attachments.length(); i++) {
                ConversationMedia.Ref ref = SessionImageThumbnails.imageRef(attachments.optJSONObject(i),
                        ui.t("Attachment", "附件"));
                if (ref != null) photos.put(i, ref);
            }
        }
        List<ConversationMedia.Ref> gallery = List.copyOf(photos.values());
        int imageIndex = 0;
        for (int i = 0; i < attachments.length(); i++) {
            JSONObject attachment = attachments.optJSONObject(i);
            if (attachment == null) continue;
            if (row.getChildCount() != 0) ui.space(row, 8);
            if (photos.containsKey(i)) {
                ui.add(row, thumbnails.tile(row.getContext(), source, gallery, imageIndex++), 72, 72);
                continue;
            }
            String name = ConversationMedia.displayName(attachment, ui.t("Attachment", "附件"));
            TextView chip = openAttachment == null
                    ? ui.pill(name, BLUE_INK, LIGHT) : ui.action(name, false, () -> openAttachment.accept(attachment));
            chip.setMaxWidth(ui.dp(200));
            ui.limit(chip, 1);
            ui.add(row, chip, WRAP, WRAP);
        }
        if (row.getChildCount() == 0) return;
        HorizontalScrollView scroller = new HorizontalScrollView(row.getContext());
        scroller.addView(row, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        ui.space(bubble, 8);
        ui.add(bubble, scroller, MATCH, WRAP);
    }

    private View tool(JSONObject item, boolean execution, Runnable onExpanded) {
        String toolName = value(item, "toolName");
        if (toolName.isEmpty()) toolName = execution ? ui.t("Command execution", "命令执行") : ui.t("Tool call", "工具调用");
        String state = item.optBoolean("streaming") ? "running" : value(item, "status");
        String status = switch (state) {
            case "running", "in_progress" -> ui.t("Running", "进行中");
            case "pending", "queued" -> ui.t("Waiting", "等待中");
            case "failed", "error" -> ui.t("Failed", "失败");
            case "cancelled", "canceled" -> ui.t("Canceled", "已取消");
            default -> "";
        };
        if (!status.isEmpty()) toolName += " · " + status;
        int exit = item.optInt("exitCode");
        if (exit != 0) toolName += " · " + ui.t("Exit ", "退出码 ") + exit;

        LinearLayout content = detailContent();
        JSONObject failure = item.optJSONObject("failure");
        String summary = value(item, "text");
        String failureMessage = value(failure, "message");
        if (!summary.isEmpty()) ui.add(content, text(shortDetail(summary), 14, INK), MATCH, WRAP);
        if (!failureMessage.isEmpty() && !failureMessage.equals(summary)) {
            if (content.getChildCount() != 0) ui.space(content, 8);
            ui.add(content, text(shortDetail(failureMessage), 14, RED), MATCH, WRAP);
        }
        String command = value(item, "command"), input = value(item, "input");
        ConversationMedia.ToolBlob fullInput = toolBlob(item, ConversationMedia.ToolField.INPUT, input);
        toolField(content, ui.t("Command", "命令"), command, false, 0, null);
        if (!input.equals(command) || item.optBoolean("inputTruncated") || fullInput != null) {
            toolField(content, ui.t("Input", "输入"), input, item.optBoolean("inputTruncated"),
                    item.optLong("inputSize"), fullInput);
        }
        String output = value(item, "output");
        ConversationMedia.ToolBlob fullOutput = "denied".equals(state) || "running".equals(state) || "in_progress".equals(state)
                ? null : toolBlob(item, ConversationMedia.ToolField.OUTPUT, output);
        toolField(content, ui.t("Output", "输出"), output, item.optBoolean("outputTruncated"),
                item.optLong("outputSize"), fullOutput);
        return expandable(toolName, content, onExpanded);
    }

    private ConversationMedia.ToolBlob toolBlob(JSONObject item, ConversationMedia.ToolField field, String source) {
        return openToolBlob == null ? null : ConversationMedia.toolReference(item, field, source);
    }

    private void toolField(LinearLayout content, String label, String source, boolean truncated, long size,
                           ConversationMedia.ToolBlob blob) {
        if (source.isEmpty() && !truncated && size <= 0 && blob == null) return;
        if (content.getChildCount() != 0) ui.space(content, 10);
        ui.add(content, ui.eyebrow(label, MUTED), MATCH, WRAP);
        if (truncated || blob != null || size > 0) {
            String details = size > 0 ? Formatter.formatShortFileSize(content.getContext(), size) : "";
            if (truncated || blob != null) details += (details.isEmpty() ? "" : " · ")
                    + ui.t("Preview shortened on the machine", "远程环境已截短预览");
            ui.space(content, 4);
            ui.add(content, text(details, 12, MUTED), MATCH, WRAP);
        }
        if (!source.isEmpty()) {
            ui.space(content, 5);
            ui.add(content, markdown.code("", shortDetail(source)), MATCH, WRAP);
        }
        if (blob != null) {
            ui.space(content, 5);
            String action = switch (blob.field()) {
                case INPUT -> ui.t("View full input", "查看完整输入");
                case OUTPUT -> ui.t("View full output", "查看完整输出");
                case DIFF -> ui.t("View full diff", "查看完整差异");
            };
            ui.add(content, ui.action(action, false, () -> openToolBlob.accept(blob)), MATCH, WRAP);
        } else if (truncated && size > ConversationMedia.MAX_BYTES) {
            ui.add(content, text(ui.t("The full text exceeds the 8 MiB viewing limit.", "完整文本超过 8 MiB 的查看上限。"),
                    12, MUTED), MATCH, WRAP);
        }
    }

    private View todos(JSONObject item) {
        JSONArray steps = item.optJSONArray("todoSteps");
        if (steps == null || steps.length() == 0) return null;
        StringBuilder checklist = new StringBuilder();
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            String content = value(step, "text");
            if (content.isEmpty()) continue;
            if (checklist.length() > 0) checklist.append('\n');
            String status = value(step, "status");
            checklist.append(status.equals("completed") || status.equals("done") ? "✓  "
                    : status.equals("in_progress") ? "◐  " : "○  ").append(content);
        }
        return detail(ui.t("Task list", "任务列表"), checklist.toString(), "");
    }

    private View notice(String value, int color, int background) {
        TextView line = text(value, 13, color);
        ui.pad(line, 13, 10, 13, 10);
        line.setBackground(ui.shape(background, 12, 0));
        return line;
    }

    private View detail(String label, String prose, String code) {
        LinearLayout content = detailContent();
        addDetail(content, prose, code);
        return expandable(label, content);
    }

    private LinearLayout detailContent() {
        LinearLayout content = ui.column();
        ui.pad(content, 9, 5, 9, 9);
        return content;
    }

    private void addDetail(LinearLayout content, String prose, String code) {
        if (!prose.isEmpty()) ui.add(content, text(shortDetail(prose), 14, INK), MATCH, WRAP);
        if (!prose.isEmpty() && !code.isEmpty()) ui.space(content, 8);
        if (!code.isEmpty()) ui.add(content, markdown.code("", shortDetail(code)), MATCH, WRAP);
    }

    private View expandable(String label, LinearLayout content) {
        return expandable(label, content, null);
    }

    private View expandable(String label, LinearLayout content, Runnable onExpanded) {
        if (content.getChildCount() == 0) return notice(label, MUTED, LIGHT);
        LinearLayout entry = ui.card(LIGHT, 0, 5);
        content.setVisibility(View.GONE);

        TextView toggle = ui.action("▸  " + label, MUTED, LIGHT, 0, null);
        toggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        ui.limit(toggle, 2);
        toggle.setOnClickListener(v -> {
            boolean expanded = content.getVisibility() == View.GONE;
            content.setVisibility(expanded ? View.VISIBLE : View.GONE);
            toggle.setText((expanded ? "▾  " : "▸  ") + label);
            toggle.setStateDescription(expanded ? ui.t("Expanded", "已展开") : ui.t("Collapsed", "已折叠"));
            if (expanded && onExpanded != null) onExpanded.run();
        });
        toggle.setStateDescription(ui.t("Collapsed", "已折叠"));
        ui.add(entry, toggle, MATCH, WRAP);
        ui.add(entry, content, MATCH, WRAP);
        return entry;
    }

    private TextView text(CharSequence value, int sp, int color) {
        return markdown.selectable(value, sp, color, false);
    }

    private String shortDetail(String text) {
        if (text.length() <= DETAIL_LIMIT) return text;
        int end = DETAIL_LIMIT;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "\n… " + ui.t("Preview shortened", "预览已缩短");
    }

    private static String value(JSONObject object, String key) {
        return object == null || object.isNull(key) ? "" : object.optString(key, "");
    }

    private static String first(String... values) {
        for (String value : values) if (!TextUtils.isEmpty(value)) return value;
        return "";
    }
}
