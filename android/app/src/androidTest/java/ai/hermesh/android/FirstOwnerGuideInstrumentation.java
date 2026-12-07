package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.SessionModelInstrumentation.click;

/** Real setup-guide widgets with a signed-World-shaped fixture. No pairing or task is submitted. */
final class FirstOwnerGuideInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", DEVICE = repeat('b', 52);
    private static final String COMPUTER = "m_cccccccccccccccccccccccc", OTHER = "m_dddddddddddddddddddddddd";
    private static final String CLIENT = "c_eeeeeeeeeeeeeeeeeeeeeeee", OTHER_CLIENT = "c_ffffffffffffffffffffffff";
    private static final String GRANT = "g_" + repeat('a', 26), PROJECT = "notes", AGENT = "codex";
    private static final String SESSION = "s_cccccccc_one", RELAY = "https://relay.example.test";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        SharedPreferences prefs = activity.getSharedPreferences("first_owner_guide_instrumentation", Context.MODE_PRIVATE);
        JSONObject owner = status(DEVICE, true);
        JSONObject otherDevice = status(repeat('c', 52), true);
        List<String> events = new ArrayList<>();
        record PendingReply(FirstOwnerGuide.TaskPreview target, BooleanSupplier current, EnvironmentSettings.Result result) {}
        class Flow {
            JSONObject world = world(owner, 0, none(), none(), none(), none());
            FirstOwnerGuide.AgentDiscovery discovery;
            BooleanSupplier scanCurrent;
            EnvironmentSettings.Result scanResult;
            int scans;
            BooleanSupplier pickerCurrent;
            boolean registered;
            int picks, writes, disclosures;
            final List<PendingReply> replies = new ArrayList<>();
            final FirstOwnerGuide.Actions actions = new FirstOwnerGuide.Actions() {
                public void connectComputer() { events.add("computer"); }
                public Runnable addProject(PairingApprovalScan.Scope scope, JSONObject machine,
                                           BooleanSupplier current, Runnable closed) {
                    require(OWNER.equals(scope.owner()) && DEVICE.equals(scope.device())
                            && COMPUTER.equals(machine.optString("machineId")), "picker opened on another workstation");
                    pickerCurrent = current;
                    picks++;
                    String folder = "/home/guide/" + PROJECT;
                    return EnvironmentSettings.showProjectPicker(activity, machine, none(), (method, request, result) -> {
                        require(current.getAsBoolean() && COMPUTER.equals(request.optString("machineId")),
                                "picker RPC lost its guide scope");
                        switch (method) {
                            case "ListMachineFolders" -> {
                                String path = request.optString("path");
                                if ("~".equals(path)) result.complete(fields("path", "~", "fullPath", "/home/guide",
                                        "folders", array(fields("name", PROJECT, "path", folder))), null);
                                else if (folder.equals(path)) result.complete(fields("path", path, "fullPath", folder), null);
                                else throw new AssertionError("unexpected folder: " + path);
                            }
                            case "ListProjects" -> result.complete(registered ? fields("projects", array(fields(
                                    "machineId", COMPUTER, "projectId", PROJECT, "path", folder,
                                    "workspace", "WORKSPACE_IN_PLACE"))) : new JSONObject(), null);
                            case "AddProject" -> {
                                require(disclosures == 1 && PROJECT.equals(request.optString("projectId"))
                                        && folder.equals(request.optString("path"))
                                        && "WORKSPACE_IN_PLACE".equals(request.optString("workspace")),
                                        "confirmed project differed from the disclosure or selected folder");
                                writes++;
                                registered = true;
                                result.complete(new JSONObject(), null);
                            }
                            default -> throw new AssertionError("unexpected project RPC: " + method);
                        }
                    }, (id, project, result) -> {
                        require(COMPUTER.equals(id) && PROJECT.equals(project), "other project disclosure was requested");
                        disclosures++;
                        result.complete(fields("allProjects", none(), "namedProject", none()), null);
                    }, current, saved -> guide.update(), closed);
                }
                public void configureCodingAgents(JSONObject machine) { events.add("coding:" + machine.optString("machineId")); }
                public void checkAgents(FirstOwnerGuide.AgentDiscovery target, BooleanSupplier current,
                                        EnvironmentSettings.Result result) {
                    scans++;
                    discovery = target;
                    scanCurrent = current;
                    scanResult = result;
                }
                public void connectAgent() { events.add("agent"); }
                public void readFirstAnswer(FirstOwnerGuide.TaskPreview target, BooleanSupplier current,
                                            EnvironmentSettings.Result result) {
                    require(target.scope().matches(owner) && COMPUTER.equals(target.machine())
                            && SESSION.equals(target.session()) && CLIENT.equals(target.client())
                            && PROJECT.equals(target.project()) && AGENT.equals(target.agent()) && current.getAsBoolean(),
                            "first reply scope did not match the exact installed project and granting client");
                    replies.add(new PendingReply(target, current, result));
                }
                public void openSession(String id, String machine) { events.add(id + "/" + machine); }
            };
            FirstOwnerGuide guide;
            AlertDialog popup;
            final LinearLayout overview = ui.column();
            void recreate() {
                if (guide != null) guide.dismiss();
                guide = new FirstOwnerGuide(activity, ui, () -> world, actions, prefs);
            }
            void open() {
                popup = guide.show();
                require(popup != null && popup.isShowing(), "setup guide was not available");
            }
            View button(String en, String zh) {
                return text(popup.getWindow().getDecorView(), ui.t(en, zh));
            }
            void overview() {
                overview.removeAllViews();
                guide.render(overview);
            }
        }
        Flow flow = new Flow();
        try {
            test.runOnMainSync(() -> {
                prefs.edit().clear().commit();
                flow.recreate();
                flow.overview();
                require(flow.overview.getChildCount() == 0 && flow.guide.show() == null,
                        "an initialized device without a first-owner setup was enrolled");
                flow.guide.recordCreatedOwner(owner);
                flow.open();
                require(flow.button("Add a machine", "添加机器") == null,
                        "a cold or unchecked world offered an add-machine action");
                flow.world = world(owner, 1, none(), none(), none(), none());
                flow.guide.update();
                press(flow.button("Add a machine", "添加机器"), "fresh setup missed the existing machine guide");
                require(events.equals(List.of("computer")) && !flow.popup.isShowing(),
                        "adding a computer did not hand off to its existing guide");

                JSONObject offline = fields("machineId", COMPUTER, "machineName", "Studio");
                flow.world = world(owner, 1, array(offline), none(), none(), none());
                flow.open();
                require(flow.button("Add a machine", "添加机器") == null
                        && flow.button("Add a project", "添加项目") == null,
                        "a registered offline computer was treated as absent or ready");
                // Once chosen, the exact computer resumes its stage, even when Watch reorders peers.
                JSONObject emptyAgents = fields("machineId", COMPUTER, "machineName", "Studio", "online", true,
                        "status", fields("agents", none()));
                flow.world = world(owner, 1, array(emptyAgents, machine(OTHER, true, false)),
                        array(project(OTHER), project(COMPUTER)), none(), none());
                flow.guide.update();
                View check = flow.button("Check coding agents", "检查编码智能体");
                require(flow.button("No coding agents found yet.", "尚未发现编码智能体。") != null
                        && flow.button("Open agent access", "打开智能体授权") == null && flow.scans == 0,
                        "discovery did not wait for the user on the paired machine");
                press(check, "the paired machine could not be scanned");
                check.performClick();
                require(flow.scans == 1 && flow.discovery.machine().equals(COMPUTER)
                        && flow.discovery.scope().owner().equals(OWNER) && flow.discovery.scope().device().equals(DEVICE)
                        && flow.discovery.worldGeneration() == 1 && flow.scanCurrent.getAsBoolean(),
                        "a scan was duplicate, unscoped or sent to a different machine");
                flow.scanResult.complete(new JSONObject(), null);
                require(flow.button("Check finished. Waiting for the latest results from this computer.",
                        "检查已结束，正在等待这台电脑的最新结果。") != null
                        && flow.button("Open agent access", "打开智能体授权") == null,
                        "an empty acknowledgement advanced onboarding without Watch evidence");
                flow.world = world(owner, 1, array(machine(COMPUTER, false, false), machine(OTHER, true, false)),
                        array(project(OTHER), project(COMPUTER)), none(), none());
                flow.guide.update();
                require(flow.button("Codex · Not signed in", "Codex · 未登录") != null
                        && flow.button("Add a project", "添加项目") == null,
                        "a present but unsigned agent was not shown in discovery");
                View configureCoding = flow.button("Open coding agent settings", "打开编码智能体设置");
                press(configureCoding, "discovery did not route to the existing coding agent settings");
                require(events.equals(List.of("computer", "coding:" + COMPUTER)) && !flow.popup.isShowing(),
                        "coding settings used a different computer or left the same guide open");
                flow.open();
                press(flow.button("Check coding agents", "检查编码智能体"), "could not explicitly retry discovery");
                flow.scanResult.complete(null, "offline");
                require(flow.button("Could not check this computer. Try again when it is connected.",
                                "无法检查这台电脑。请在连接后重试。") != null,
                        "scan failure was reported as success");
                press(flow.button("Check coding agents", "检查编码智能体"), "could not retry after failure");
                var oldScan = flow.scanResult;
                var oldAuthority = flow.scanCurrent;
                flow.world = world(owner, 2, array(offline, machine(OTHER, true, false)),
                        array(project(OTHER), project(COMPUTER)), none(), none());
                flow.guide.update();
                oldScan.complete(new JSONObject(), null);
                require(!oldAuthority.getAsBoolean() && flow.button("Check coding agents", "检查编码智能体") == null,
                        "offline paired computer kept scan authority after reconnect generation");
                flow.world = world(owner, 3, array(machine(COMPUTER, false, false), machine(OTHER, true, false)),
                        array(project(OTHER), project(COMPUTER)), none(), none());
                flow.guide.update();
                press(flow.button("Check coding agents", "检查编码智能体"), "resumed machine missed a new check");
                View staleSettings = flow.button("Open coding agent settings", "打开编码智能体设置");
                flow.world = world(otherDevice, 2, array(machine(COMPUTER, true, false)), array(project(COMPUTER)),
                        none(), none());
                staleSettings.performClick();
                flow.guide.update();
                flow.scanResult.complete(new JSONObject(), null);
                require(events.size() == 2 && !flow.popup.isShowing() && !flow.scanCurrent.getAsBoolean(),
                        "a stale guide button or probe crossed devices");
                flow.overview();
                require(flow.overview.getChildCount() == 0, "the other device inherited the guide");

                flow.world = world(owner, 3, array(machine(COMPUTER, true, false), machine(OTHER, true, false)),
                        array(project(OTHER)), none(), none());
                flow.recreate();
                flow.open();
                require(flow.button("Add a project", "添加项目") != null
                        && flow.button("Check coding agents", "检查编码智能体") == null,
                        "an authenticated coding agent did not reveal the separate project stage");
                press(flow.button("Add a project", "添加项目"), "project picker was not reachable directly from the guide");
                require(flow.picks == 1 && flow.pickerCurrent.getAsBoolean() && flow.writes == 0,
                        "opening the picker lost session or performed a write");
                flow.world = world(owner, 4, array(offline, machine(OTHER, true, false)), array(project(OTHER)), none(), none());
                flow.guide.update();
                require(!flow.pickerCurrent.getAsBoolean(), "the old onboarding folder picker survived offline reset");
                flow.world = world(owner, 4, array(machine(COMPUTER, true, false), machine(OTHER, true, false)),
                        array(project(OTHER)), none(), none());
                flow.guide.update();
                press(flow.button("Add a project", "添加项目"), "a fresh same-machine picker could not be opened");
            });
            String browse = ui.t("Browse folders", "浏览目录"), add = ui.t("Add project", "添加项目");
            click(test, browse, PROJECT + " ›");
            click(test, browse, ui.t("Choose this folder", "选择此目录"));
            test.runOnMainSync(() -> require(flow.disclosures == 1 && flow.writes == 0,
                    "choosing a folder wrote or skipped the grant disclosure"));
            // The dialog title and positive button share their wording.
            AtomicBoolean confirmed = new AtomicBoolean();
            long deadline = SystemClock.uptimeMillis() + 4_000;
            do {
                test.runOnMainSync(() -> {
                    for (View window : WindowInspector.getGlobalWindowViews()) {
                        if (window.hasWindowFocus() && text(window, add) != null) {
                            View confirm = window.findViewById(android.R.id.button1);
                            if (confirm != null && confirm.isEnabled()) confirmed.set(confirm.performClick());
                        }
                    }
                });
                if (confirmed.get()) break;
                SystemClock.sleep(40);
            } while (SystemClock.uptimeMillis() < deadline);
            require(confirmed.get(), "could not press the project confirmation");
            test.runOnMainSync(() -> {
                require(flow.writes == 1 && flow.button("Open agent access", "打开智能体授权") == null,
                        "project receipt was missing or incorrectly treated as current Watch state");
                flow.world = world(owner, 4, array(machine(OTHER, true, false), machine(COMPUTER, true, false)),
                        array(project(OTHER), project(COMPUTER)), none(), none());
                flow.guide.update();
                require(flow.button("Open agent access", "打开智能体授权") != null && !flow.pickerCurrent.getAsBoolean(),
                        "same-machine Watch update did not resume guide or close its picker");
                flow.guide.dismiss();
                flow.recreate();
                flow.overview();
                press(text(flow.overview, ui.t("Continue setup", "继续设置")), "app recreation lost Get Started");
                flow.open();
                press(flow.button("Open agent access", "打开智能体授权"), "the authenticated agent and project did not advance");
                require(events.equals(List.of("computer", "coding:" + COMPUTER, "agent")),
                        "guide changed access instead of opening the existing screen");

                JSONObject activeComputer = machine(COMPUTER, true, false);
                JSONObject validGrant = grant(COMPUTER, false, Instant.now().plusSeconds(3600));
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)),
                        array(grant(OTHER, false, Instant.now().plusSeconds(3600)),
                                grant(COMPUTER, true, Instant.now().plusSeconds(3600)),
                                grant(COMPUTER, false, Instant.now().minusSeconds(3600))), none());
                flow.open();
                require(flow.button("Copy task", "复制任务") == null, "out-of-scope or inactive grants advanced setup");
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)), array(validGrant),
                        array(session(OTHER_CLIENT, COMPUTER, "SESSION_STATUS_IDLE", false),
                                session(CLIENT, OTHER, "SESSION_STATUS_IDLE", false),
                                session(CLIENT, COMPUTER, "SESSION_STATUS_IDLE", true)));
                flow.guide.update();
                require(flow.button("Copy task", "复制任务") != null && flow.button("Open first task", "打开首次任务") == null,
                        "an unrelated or locally queued session was exposed as the first task");
                require(flow.replies.isEmpty(), "a first-reply read started without an exact first task");
                JSONObject running = session(CLIENT, COMPUTER, "SESSION_STATUS_RUNNING", false, "7");
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)), array(validGrant), array(running));
                flow.guide.update();
                require(flow.button("Done", "完成") == null, "an active task completed the guide early");
                PendingReply cached = flow.replies.get(0);
                require(cached.target().revision() == 7 && cached.target().worldGeneration() == 3,
                        "first-reply read did not use the current Watch revision");
                cached.result().complete(fields("fromCache", true, "projection",
                        fields("session", running, "items", array(item(SESSION, "1", "ASSISTANT_MESSAGE", "Cached reply")))), null);
                require(flow.button("Latest reply", "最新回复").getVisibility() == View.GONE,
                        "a local cached reply appeared in the first-owner guide");
                JSONObject newer = session(CLIENT, COMPUTER, "SESSION_STATUS_RUNNING", false, "8");
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)), array(validGrant), array(newer));
                flow.guide.update();
                require(flow.replies.size() == 2, "a fresh live revision did not refresh the first answer");
                flow.replies.get(1).result().complete(reply(session(CLIENT, OTHER, "SESSION_STATUS_RUNNING", false, "8"),
                        item(SESSION, "2", "ASSISTANT_MESSAGE", "Other machine reply")), null);
                require(flow.button("Latest reply", "最新回复").getVisibility() == View.GONE,
                        "the guide rendered a reply from another machine");
                JSONObject mostRecent = session(CLIENT, COMPUTER, "SESSION_STATUS_RUNNING", false, "9");
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)), array(validGrant), array(mostRecent));
                flow.guide.update();
                require(flow.replies.size() == 3, "the next Watch revision did not request a new answer");
                JSONObject latest = session(CLIENT, COMPUTER, "SESSION_STATUS_RUNNING", false, "10");
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)), array(validGrant), array(latest));
                flow.guide.update();
                require(flow.replies.size() == 3, "updates did not coalesce while a read was in flight");
                flow.replies.get(2).result().complete(reply(mostRecent,
                        item(SESSION, "4", "ASSISTANT_MESSAGE", "Stale event")), null);
                require(flow.replies.size() == 4 && flow.button("Stale event", "Stale event") == null,
                        "old event revision appeared or dropped the request for the newer one");
                String fullText = "Latest\n  " + "🙂".repeat(500);
                String excerpt = "Latest " + "🙂".repeat(473) + "…";
                flow.replies.get(3).result().complete(reply(latest,
                        item(SESSION, "5", "ASSISTANT_MESSAGE", fullText),
                        item(SESSION, "3", "ASSISTANT_MESSAGE", "Older assistant"),
                        item(SESSION, "6", "USER_MESSAGE", "Private prompt"),
                        item(SESSION, "7", "REASONING", "Private reasoning"),
                        item("s_sibling", "8", "ASSISTANT_MESSAGE", "Other session")), null);
                require(flow.button(excerpt, excerpt) != null && flow.button(fullText, fullText) == null
                                && flow.button("Private prompt", "Private prompt") == null
                                && flow.button("Private reasoning", "Private reasoning") == null
                                && flow.button("Other session", "Other session") == null,
                        "guide failed to show only the latest bounded assistant reply");
                flow.world = world(owner, 4, array(activeComputer), array(project(COMPUTER)), array(validGrant), array(latest));
                flow.guide.update();
                require(flow.replies.size() == 5 && flow.button(excerpt, excerpt) == null,
                        "a new inventory generation reused the old first reply");
                PendingReply afterReset = flow.replies.get(4);
                flow.world = world(status(DEVICE, false), 4, array(activeComputer), array(project(COMPUTER)),
                        array(validGrant), array(latest));
                flow.guide.update();
                afterReset.result().complete(reply(latest, item(SESSION, "5", "ASSISTANT_MESSAGE", "Late reply")), null);
                require(!afterReset.current().getAsBoolean() && flow.button("Late reply", "Late reply") == null,
                        "an offline transition retained authority or displayed an old reply");
                flow.world = world(owner, 4, array(activeComputer), array(project(COMPUTER)), array(validGrant), array(latest));
                flow.guide.update();
                require(flow.replies.size() == 6, "a legitimate reconnect did not restart the preview");
                PendingReply leaving = flow.replies.get(5);
                press(flow.button("Open first task", "打开首次任务"), "the exact live first task could not be opened");
                require(!leaving.current().getAsBoolean(), "opening the task left a preview read authorized");
                require(events.equals(List.of("computer", "coding:" + COMPUTER, "agent", SESSION + "/" + COMPUTER)),
                        "the wrong session opened");
                flow.world = world(owner, 3, array(activeComputer), array(project(COMPUTER)), array(validGrant),
                        array(session(CLIENT, COMPUTER, "SESSION_STATUS_IDLE", false)));
                flow.open();
                press(flow.button("Done", "完成"), "the settled first task could not complete the guide");
                flow.recreate();
                flow.overview();
                require(flow.overview.getChildCount() == 0, "completion did not survive recreation");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (flow.guide != null) flow.guide.dismiss();
                prefs.edit().clear().commit();
            });
        }
    }

    private static JSONObject status(String device, boolean connected) {
        return fields("initialized", true, "ownerId", OWNER, "deviceKeyId", device, "relayUrl", RELAY,
                "relayConnected", connected);
    }

    private static JSONObject world(JSONObject status, int version, JSONArray machines, JSONArray projects,
                                    JSONArray clients, JSONArray sessions) {
        return fields("status", status, "worldGeneration", version, "machines", machines, "projects", projects,
                "clients", clients, "sessions", sessions);
    }

    private static JSONObject machine(String id, boolean signedIn, boolean syncing) {
        return fields("machineId", id, "machineName", "Studio", "online", true, "syncing", syncing,
                "status", fields("agents", array(fields("name", AGENT, "available", true, "loggedIn", signedIn))));
    }

    private static JSONObject project(String machine) {
        return fields("machineId", machine, "projectId", PROJECT);
    }

    private static JSONObject grant(String machine, boolean revoked, Instant expires) {
        return fields("clientId", CLIENT, "grantId", GRANT, "revoked", revoked, "expiresAt", expires.toString(),
                "spec", fields("machineIds", array(machine), "projectIds", array(PROJECT), "agents", array(AGENT)));
    }

    private static JSONObject session(String client, String machine, String status, boolean queued) {
        return session(client, machine, status, queued, "1");
    }

    private static JSONObject session(String client, String machine, String status, boolean queued, String revision) {
        return fields("sessionId", SESSION, "machineId", machine, "projectId", PROJECT, "agent", AGENT, "createdBy", client,
                "status", status, "offlineQueued", queued, "createdAt", "2026-01-01T00:00:00Z",
                "progress", fields("turnCount", 1, "lastEventSeq", revision));
    }

    private static JSONObject item(String session, String seq, String kind, String text) {
        return fields("sessionId", session, "seq", seq, "kind", "TURN_ITEM_KIND_" + kind, "text", text,
                "itemId", "msg_" + seq, "runId", "run_first");
    }

    private static JSONObject reply(JSONObject session, JSONObject... items) {
        return fields("projection", fields("session", session, "items", array((Object[]) items)));
    }

    private static JSONArray array(Object... items) { return new JSONArray(List.of(items)); }
    private static JSONArray none() { return new JSONArray(); }
    private static JSONObject fields(Object... pairs) { return HerService.fields(pairs); }
    private static String repeat(char value, int size) {
        char[] chars = new char[size];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static TextView text(View parent, String label) {
        if (parent instanceof TextView t && label.contentEquals(t.getText())) return t;
        if (parent instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView value = text(group.getChildAt(i), label);
                if (value != null) return value;
            }
        }
        return null;
    }

    private static void press(View button, String reason) {
        require(button != null && button.performClick(), reason);
    }

    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError("First owner guide: " + why);
    }
}
