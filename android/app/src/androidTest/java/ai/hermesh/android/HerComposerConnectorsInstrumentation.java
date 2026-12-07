package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Mounted composer → menu → actual connector panel. No real connector or account is used. */
final class HerComposerConnectorsInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String FIRST = "m_cccccccccccccccccccccccc", SECOND = "m_dddddddddddddddddddddddd";
    private static final String START_DRAFT = "  Keep my Her draft.\nSecond line.  ", OTHER_DRAFT = "Other conversation draft.";
    private static final String FIRST_CONNECTOR = "fixture-primary-connector", SECOND_CONNECTOR = "fixture-other-connector";
    private static final String DOCUMENT = "composer-connector-fixture.txt";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String add = ui.t("Add photos or files", "添加照片或文件"), connectors = ui.t("Connectors", "连接器");
        String files = ui.t("Files", "文件"), photos = ui.t("Photos", "照片");
        String manage = ui.t("Manage Connectors", "管理连接器");
        String confirm = ui.t("Change connector access?", "更改连接器访问权限？");
        String connected = ui.t("Connected", "已连接");
        String refreshed = ui.t("Available · 7 tools", "可用 · 7 个工具"), turnedOff = ui.t("Turned off", "已关闭");
        String reconnect = ui.t("Connect to this machine to read or change its connectors.", "连接到此机器后可读取或更改连接器。");
        String addCustom = ui.t("Add a Custom Connector…", "添加自定义连接器…");
        String message = ui.t("Message Her…", "给 Her 发消息…");
        HerPage[] page = {null};
        Dialog[] host = {null};
        HerChatGptAuth[] auth = {null};
        List<String> reads = new ArrayList<>();
        int[] firstTools = {2}, writes = {0};
        boolean[] enabled = {true}, holdReadback = {true};
        AtomicReference<HerService.SettingsResult> readback = new AtomicReference<>();
        List<String> originalReads = List.of(FIRST, FIRST, FIRST, FIRST);
        List<String> allReads = List.of(FIRST, FIRST, FIRST, FIRST, SECOND);
        JSONObject world = world(true);
        String nonce = UUID.randomUUID().toString();
        HerReplyDraft.Target first = target(FIRST, nonce), second = target(SECOND, nonce);
        AtomicReference<HerService.AttachmentScope> scope = new AtomicReference<>();
        HerAttachmentDraft original = new HerAttachmentDraft(activity.getNoBackupFilesDir(), first);
        byte[] bytes = "Unsent fixture attachment\n".getBytes(StandardCharsets.UTF_8);
        try {
            original.copy(new ByteArrayInputStream(bytes), DOCUMENT, false, bytes.length, () -> true);
            onMain(test, () -> {
                auth[0] = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected account RPC: " + method); },
                        ignored -> { throw new AssertionError("Unexpected browser handoff"); }, ignored -> {});
                page[0] = new HerPage(activity, () -> {}, null, auth[0], ignored -> {},
                        ignored -> { throw new AssertionError("Opening Connectors does not open the document picker"); },
                        (owner, device, session, machine) -> { throw new AssertionError("Unrelated coding action"); },
                        (machine, task) -> {});
                page[0].setComposerAttachmentScope(scope::get);
                page[0].setComposerConnectorTransport((machine, call, complete) -> {
                    switch (call.method) {
                        case "mcp/list" -> {
                            require((FIRST.equals(machine) || SECOND.equals(machine)) && call.params.length() == 0,
                                    "Only an exact fixture machine may read a connector list");
                            reads.add(machine);
                            if (FIRST.equals(machine) && !enabled[0] && holdReadback[0]) {
                                require(readback.compareAndSet(null, complete), "Exactly one connector readback is requested");
                            } else complete.complete(listing(machine, firstTools[0], enabled[0]), null);
                        }
                        case "config/write" -> {
                            JSONArray changes = call.params.optJSONArray("edits");
                            JSONObject edit = changes == null ? null : changes.optJSONObject(0);
                            require(FIRST.equals(machine) && reads.equals(List.of(FIRST, FIRST, FIRST)) && writes[0] == 0
                                            && call.params.length() == 2 && "user".equals(call.params.opt("layer"))
                                            && changes != null && changes.length() == 1 && edit != null && edit.length() == 3
                                            && ("mcp_servers." + FIRST_CONNECTOR + ".enabled").equals(edit.opt("key_path"))
                                            && "replace".equals(edit.opt("merge")) && Boolean.FALSE.equals(edit.opt("value")),
                                    "Confirm changes exactly the freshly listed connector in its selected machine's user layer");
                            writes[0]++;
                            enabled[0] = false;
                            complete.complete(fields("status", "ok"), null);
                        }
                        default -> throw new AssertionError("Unexpected connector RPC: " + call.method);
                    }
                });
                Dialog dialog = new Dialog(activity);
                host[0] = dialog;
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.setContentView(page[0].view());
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                select(page[0], scope, world, first, true);
                EditText draft = composer(page[0].view(), message);
                require(draft != null && draft.isEnabled(), "Open a writable fixture conversation");
                draft.setText(START_DRAFT);
                draft.setSelection(7);
            });
            await(test, () -> host[0].getWindow().getDecorView().hasWindowFocus()
                    && text(page[0].view(), DOCUMENT) != null, "host and original file draft");
            openMenu(test, page[0], add, photos, files, connectors);
            onMain(test, () -> {
                View menu = menu(photos, files, connectors);
                require(reads.isEmpty(), "The menu does not make a connector request");
                action(text(menu, connectors)).run();
            });
            await(test, () -> connectorPanel(connectors, FIRST_CONNECTOR) != null, "original machine quick connector panel");
            onMain(test, () -> {
                require(reads.equals(List.of(FIRST)), "Open the list only for the exact selected machine");
                View panel = connectorPanel(connectors, FIRST_CONNECTOR);
                require(text(panel, FIRST_CONNECTOR) instanceof Switch toggle && toggle.isChecked() && toggle.isEnabled()
                                && text(panel, manage) != null && connectorPanel(connectors, SECOND_CONNECTOR) == null,
                        "The native quick panel shows the selected machine's configured connector and management entry");
                firstTools[0] = 7;
                page[0].onHerState(state(first, true, 1));
            });
            await(test, () -> text(connectorPanel(connectors, FIRST_CONNECTOR), refreshed) != null, "live connector list refresh");
            onMain(test, () -> {
                require(reads.equals(List.of(FIRST, FIRST)), "One live connector revision refreshes only the open machine");
                View panel = connectorPanel(connectors, FIRST_CONNECTOR);
                action(text(panel, FIRST_CONNECTOR)).run();
            });
            await(test, () -> confirmation(confirm) != null, "native connector access confirmation");
            onMain(test, () -> {
                require(reads.equals(List.of(FIRST, FIRST)) && writes[0] == 0, "The quick switch makes no write before confirmation");
                click(confirmation(confirm), android.R.id.button2, "Cancel access change");
            });
            await(test, () -> confirmation(confirm) == null, "cancel access change");
            onMain(test, () -> {
                View panel = connectorPanel(connectors, FIRST_CONNECTOR);
                require(text(panel, FIRST_CONNECTOR) instanceof Switch toggle && toggle.isChecked(),
                        "Cancelling leaves the connector enabled");
                action(text(panel, FIRST_CONNECTOR)).run();
            });
            await(test, () -> confirmation(confirm) != null, "review the quick switch again");
            onMain(test, () -> click(confirmation(confirm), android.R.id.button1, "Confirm the one selected connector change"));
            await(test, () -> readback.get() != null, "confirmation dispatch and pending readback");
            onMain(test, () -> {
                View panel = connectorPanel(connectors, FIRST_CONNECTOR);
                require(writes[0] == 1 && readback.get() != null && text(panel, FIRST_CONNECTOR) instanceof Switch toggle
                                && toggle.isChecked(),
                        "Write acknowledgement alone does not mark the native switch as disabled");
                holdReadback[0] = false;
                readback.getAndSet(null).complete(listing(FIRST, firstTools[0], enabled[0]), null);
            });
            await(test, () -> text(connectorPanel(connectors, FIRST_CONNECTOR), turnedOff) != null, "authoritative connector readback");
            onMain(test, () -> {
                View panel = connectorPanel(connectors, FIRST_CONNECTOR);
                require(reads.equals(originalReads) && text(panel, FIRST_CONNECTOR) instanceof Switch toggle
                                && !toggle.isChecked(),
                        "Only the exact readback updates the visible switch");
                action(text(panel, manage)).run();
            });
            await(test, () -> text(connectorPanel(connectors, FIRST_CONNECTOR), connected) != null,
                    "original machine full connector management");
            onMain(test, () -> click(connectorPanel(connectors, FIRST_CONNECTOR), android.R.id.button1, "Close connector panel"));
            await(test, () -> connectorPanel(connectors, FIRST_CONNECTOR) == null, "close connector panel");
            onMain(test, () -> {
                EditText draft = composer(page[0].view(), message);
                require(START_DRAFT.contentEquals(draft.getText()) && draft.getSelectionStart() == 7
                                && draft.getSelectionEnd() == 7 && text(page[0].view(), DOCUMENT) != null,
                        "Opening and closing Connectors preserves the exact unsent text, selection, and attachment chip");
            });

            openMenu(test, page[0], add, photos, files, connectors);
            onMain(test, () -> {
                Runnable expired = action(text(menu(photos, files, connectors), connectors));
                select(page[0], scope, world, second, true);
                EditText draft = composer(page[0].view(), message);
                require(draft.getText().length() == 0, "The original draft stays in the original conversation");
                draft.setText(OTHER_DRAFT);
                expired.run();
                require(reads.equals(originalReads) && writes[0] == 1, "A retained menu action cannot launch a request after switching");
            });
            await(test, () -> menu(photos, files, connectors) == null, "dismiss the stale menu");
            onMain(test, () -> require(connectorPanel(connectors, FIRST_CONNECTOR) == null
                            && connectorPanel(connectors, SECOND_CONNECTOR) == null
                            && text(page[0].view(), DOCUMENT) == null
                            && OTHER_DRAFT.contentEquals(composer(page[0].view(), message).getText()),
                    "No connector sheet or draft change follows the old tap"));
            openMenu(test, page[0], add, photos, files, connectors);
            onMain(test, () -> action(text(menu(photos, files, connectors), connectors)).run());
            await(test, () -> connectorPanel(connectors, SECOND_CONNECTOR) != null, "new machine connector panel");
            onMain(test, () -> {
                require(reads.equals(allReads), "A fresh action opens only the new machine");
                select(page[0], scope, world, first, true);
                require(START_DRAFT.contentEquals(composer(page[0].view(), message).getText()), "The original draft is restored on return");
            });
            await(test, () -> connectorPanel(connectors, SECOND_CONNECTOR) == null, "changing scope closes the old panel");
            await(test, () -> text(page[0].view(), DOCUMENT) != null, "the original file remains in the original draft");
            onMain(test, () -> select(page[0], scope, world(false), second, false));
            openMenu(test, page[0], add, photos, files, connectors);
            onMain(test, () -> action(text(menu(photos, files, connectors), connectors)).run());
            await(test, () -> connectorPanel(connectors, reconnect) != null, "offline connector panel");
            onMain(test, () -> {
                View panel = connectorPanel(connectors, reconnect);
                View custom = text(panel, addCustom);
                require(reads.equals(allReads) && writes[0] == 1 && custom != null && !custom.isEnabled()
                                && text(panel, FIRST_CONNECTOR) == null,
                        "An offline composer can show the Connectors entry without network calls, cross-machine data, or enabled changes");
                click(panel, android.R.id.button1, "Close offline connector panel");
            });
            List<HerAttachmentDraft.Item> persisted = original.read();
            require(persisted.size() == 1
                            && Arrays.equals(bytes, Files.readAllBytes(original.file(persisted.get(0)).toPath()))
                            && new HerAttachmentDraft(activity.getNoBackupFilesDir(), second).read().isEmpty(),
                    "Connector navigation leaves the private file bytes untouched and never moves them to a new scope");
        } finally {
            onMain(test, () -> {
                if (page[0] != null) page[0].close();
                if (auth[0] != null) auth[0].close();
                if (host[0] != null) host[0].dismiss();
            });
            original.remove(original.read());
        }
    }

    private static JSONObject listing(String machine, int tools, boolean enabled) {
        boolean first = FIRST.equals(machine);
        return fields("servers", new JSONArray().put(fields("name", first ? FIRST_CONNECTOR : SECOND_CONNECTOR,
                "layer", "user", "editable", true, "enabled", !first || enabled, "transport", "http",
                "summary", "https://connector.example.invalid/mcp", "status", fields("state", "ok", "tools", first ? tools : 2))));
    }

    private static HerReplyDraft.Target target(String machine, String nonce) {
        return new HerReplyDraft.Target(OWNER, DEVICE, machine, "", "fixture-bot-" + machine.charAt(2),
                "", "fixture-chat-" + machine.charAt(2) + "-" + nonce);
    }

    private static JSONObject machine(String id, boolean online) {
        return fields("machineId", id, "machineName", "Fixture " + id.charAt(2), "online", online,
                "her", fields("enabled", true, "running", true, "modelReady", true, "methods", new JSONArray().put("mcp/list")));
    }

    private static JSONObject world(boolean secondOnline) {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true),
                "machines", new JSONArray().put(machine(FIRST, true)).put(machine(SECOND, secondOnline)), "sessions", new JSONArray());
    }

    private static void select(HerPage page, AtomicReference<HerService.AttachmentScope> scope, JSONObject world,
                               HerReplyDraft.Target target, boolean online) {
        scope.set(new HerService.AttachmentScope(target, online));
        page.showSession(world, target.machine(), target.task());
        page.onHerState(state(target, online, 0));
    }

    private static JSONObject state(HerReplyDraft.Target target, boolean online, int revision) {
        return fields("machineId", target.machine(), "sessionId", "", "conversation", "",
                "online", online, "environmentOnline", online, "connectorRevision", revision,
                "bot", fields("id", target.bot(), "default", true),
                "snapshot", fields("session", fields("session_id", target.session()),
                        "transcript", fields("items", new JSONArray())));
    }

    private static EditText composer(View parent, String label) {
        return (EditText) find(parent, v -> v instanceof EditText edit && label.contentEquals(edit.getHint()));
    }

    private static void openMenu(Instrumentation test, HerPage page, String add, String photos, String files, String entry) {
        BooleanSupplier anchored = () -> {
            View button = find(page.view(), v -> v instanceof TextView words && "＋".contentEquals(words.getText())
                    && add.contentEquals(words.getContentDescription()));
            return button != null && button.isEnabled() && button.isLaidOut() && button.hasWindowFocus();
        };
        await(test, anchored, "visible composer actions");
        onMain(test, () -> {
            View button = find(page.view(), v -> v instanceof TextView words && "＋".contentEquals(words.getText()));
            require(button != null && button.isEnabled() && button.performClick(), "Open the real Her composer plus button");
        });
        await(test, () -> menu(photos, files, entry) != null, "plus menu");
    }

    private static View menu(String photos, String files, String entry) {
        return shown(v -> text(v, photos) != null && text(v, files) != null && text(v, entry) != null);
    }

    private static View connectorPanel(String title, String row) {
        return shown(v -> text(v, title) != null && text(v, row) != null && v.findViewById(android.R.id.button1) != null);
    }

    private static View confirmation(String title) {
        return shown(v -> text(v, title) != null && v.findViewById(android.R.id.button2) != null);
    }

    private static void click(View panel, int id, String description) {
        View button = panel == null ? null : panel.findViewById(id);
        require(button != null && button.isEnabled() && button.performClick(), description);
    }

    private static Runnable action(View item) {
        for (View view = item; view != null; view = view.getParent() instanceof View parent ? parent : null) {
            if (view instanceof ListView list) {
                int index = list.getPositionForView(item);
                require(index >= 0, "Mounted native menu item");
                long id = list.getItemIdAtPosition(index);
                return () -> require(list.performItemClick(item, index, id), "Invoke the native menu item click");
            }
            if (view.isClickable()) {
                View button = view;
                return () -> require(button.performClick(), "Invoke the native menu button");
            }
        }
        throw new AssertionError("Her composer Connectors: missing menu action");
    }

    private static View shown(Predicate<View> match) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE && match.test(root)) return root;
        }
        return null;
    }

    private static View text(View root, String label) {
        return find(root, v -> v instanceof TextView t && label.contentEquals(t.getText()));
    }

    private static View find(View root, Predicate<View> match) {
        if (root == null || !root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View result = find(group.getChildAt(i), match);
            if (result != null) return result;
        }
        return null;
    }

    private static void await(Instrumentation test, BooleanSupplier ready, String phase) {
        long until = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] success = {false};
            onMain(test, () -> success[0] = ready.getAsBoolean());
            if (success[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < until);
        throw new AssertionError("Her composer Connectors: timed out waiting for " + phase);
    }

    private static void require(boolean value, String detail) {
        if (!value) throw new AssertionError("Her composer Connectors: " + detail);
    }
}
