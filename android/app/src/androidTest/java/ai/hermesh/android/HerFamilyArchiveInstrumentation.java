package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the real family archive and undo dialogs with reversible in-memory replies. */
final class HerFamilyArchiveInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MAC = "m_cccccccccccccccccccccccc", PC = "m_dddddddddddddddddddddddd";
    private static final String ROOT = "s_01arz3ndektsv4rrffq69g5fav", LOCAL = "s_01arz3ndektsv4rrffq69g5faw";
    private static final String REMOTE = "s_01arz3ndektsv4rrffq69g5fax";
    private static final String ROOT_TITLE = "Fixture Her family";
    private static final String REVIEWED_REMOTE_TITLE = "Fixture work on the other computer";
    private static final String REVIEW = "a".repeat(64), RECEIPT = "b".repeat(64), PARTIAL_RECEIPT = "c".repeat(64);
    private static final HerConversationActions.Scope SCOPE = new HerConversationActions.Scope(OWNER, DEVICE, MAC, ROOT);

    private record Call(HerConversationActions.Scope scope, HerFamilyArchive.Action action, JSONObject request,
                        HerService.SettingsResult reply) {}

    static void verify(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String confirm = ui.t("Archive conversation and its work?", "归档对话及其任务？");
        String blocked = ui.t("Cannot archive this conversation yet", "暂时无法归档此对话");
        String running = ui.t("Still running", "仍在运行");
        String archive = ui.t("Archive", "归档");
        String completed = ui.t("Archive completed", "归档完成");
        String partial = ui.t("Archive partly completed", "归档部分完成");
        String undone = ui.t("Archive undone", "已撤销归档");
        String undo = ui.t("Undo", "撤销");
        String invalid = ui.t("Could not confirm the archive change", "无法确认归档更改");
        String notConfirmed = ui.t("Not confirmed", "未确认");
        Fixture f = new Fixture(activity, ui);
        try {
            onMain(test, () -> f.preview().reply.complete(offer(false), null));
            await(test, () -> window(blocked), "the blocked family review");
            onMain(test, () -> {
                View result = window(blocked);
                View accept = action(result, archive);
                require((accept == null || !accept.isEnabled()) && label(result, running) != null
                                && label(result, REVIEWED_REMOTE_TITLE) != null,
                        "A running child on the other computer visibly blocks the family archive");
                if (accept != null) accept.performClick();
                require(f.writes().isEmpty(), "A busy family cannot write even if an old action is invoked");
                f.archive.invalidate();
            });

            onMain(test, () -> f.preview().reply.complete(offer(true), null));
            await(test, () -> window(confirm), "the ordinary cancellable family confirmation");
            onMain(test, () -> click(window(confirm).findViewById(android.R.id.button2), "Cancel the reviewed archive"));
            test.waitForIdleSync();
            onMain(test, () -> require(window(confirm) == null && f.writes().isEmpty(),
                    "Cancel dismisses the real confirmation without archiving"));

            onMain(test, () -> {
                Call request = f.preview();
                f.screen = false;
                f.archive.invalidate();
                request.reply.complete(offer(true), null);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(window(confirm) == null && f.writes().isEmpty(),
                        "A review reply arriving after changing screen cannot mount a confirmation");
                f.screen = true;
                f.preview().reply.complete(offer(true), null);
            });
            await(test, () -> window(confirm), "a fresh family confirmation");
            onMain(test, () -> {
                View stale = action(window(confirm), archive);
                require(stale != null && stale.isEnabled(), "The reviewed idle family may be confirmed");
                f.screen = false;
                f.archive.invalidate();
                stale.performClick();
                require(f.writes().isEmpty(), "The old confirmation cannot archive after the exact screen changes");
                f.screen = true;
                f.preview().reply.complete(offer(true), null);
            });

            await(test, () -> window(confirm), "a confirmable plan");
            onMain(test, () -> {
                click(action(window(confirm), archive), "Confirm archive for the reviewed family");
                Call request = f.write(0, HerFamilyArchive.Action.COMMIT, "review", REVIEW);
                request.reply.complete(outcome("archived", RECEIPT, List.of(root(), local(), row(MAC, REMOTE, "Unrelated work")),
                        List.of()), null);
            });
            await(test, () -> window(invalid), "refusal of a mismatched family result");
            onMain(test, () -> {
                require(f.applied.isEmpty() && action(window(invalid), undo) == null,
                        "A receipt naming an unrelated task cannot update the workspace or offer Undo");
                f.archive.invalidate();
                f.preview().reply.complete(offer(true), null);
            });

            await(test, () -> window(confirm), "a fresh review before successful archiving");
            onMain(test, () -> {
                click(action(window(confirm), archive), "Archive the exact conversation and reviewed work");
                Call request = f.write(1, HerFamilyArchive.Action.COMMIT, "review", REVIEW);
                require(window(completed) == null && f.applied.isEmpty(),
                        "The interface waits for a verified result before reporting a completed archive");
                request.reply.complete(outcome("archived", RECEIPT,
                        List.of(root(), local(), row(PC, REMOTE, "Unreviewed result title")), List.of()), null);
            });
            await(test, () -> window(completed), "acknowledgement of the complete family archive");
            onMain(test, () -> {
                View result = window(completed);
                require(f.applied.size() == 1 && result != null && label(result, REVIEWED_REMOTE_TITLE) != null
                                && label(result, "Unreviewed result title") == null
                                && exact(f.applied.get(0).optJSONArray("sessions"), PC, REMOTE),
                        "The acknowledged result includes the exact delegated task on the second computer");
                View button = action(result, undo);
                click(button, "Undo only from the accepted archive receipt");
                button.performClick();
                Call request = f.write(2, HerFamilyArchive.Action.UNDO, "receipt", RECEIPT);
                require(f.writes().size() == 3, "The same Undo button cannot issue duplicate requests");
                request.reply.complete(outcome("restored", "", all(), List.of()), null);
            });
            await(test, () -> window(undone), "restoration acknowledged for the full family");
            onMain(test, () -> {
                require(f.applied.size() == 2 && action(window(undone), undo) == null,
                        "A confirmed Undo updates the workspace once and cannot recursively offer Undo");
                f.archive.invalidate();
                f.preview().reply.complete(offer(true), null);
            });

            await(test, () -> window(confirm), "the review before a partial archive");
            onMain(test, () -> {
                click(action(window(confirm), archive), "Confirm the reviewed family a final time");
                Call request = f.write(3, HerFamilyArchive.Action.COMMIT, "review", REVIEW);
                request.reply.complete(outcome("partial", PARTIAL_RECEIPT, List.of(remote()), List.of(root(), local())), null);
            });
            await(test, () -> window(partial), "the explicit partial outcome");
            onMain(test, () -> {
                View result = window(partial);
                require(window(completed) == null && label(result, notConfirmed) != null
                                && label(result, REVIEWED_REMOTE_TITLE) != null && f.applied.size() == 3
                                && f.applied.get(2).optJSONArray("sessions").length() == 1,
                        "Partial results distinguish confirmed work from failed members without claiming a full archive");
                click(action(result, undo), "Undo the confirmed subset using its own receipt");
                Call request = f.write(4, HerFamilyArchive.Action.UNDO, "receipt", PARTIAL_RECEIPT);
                request.reply.complete(outcome("restored", "", List.of(remote()), List.of()), null);
            });
            await(test, () -> window(undone), "acknowledgement of only the restored subset");
            onMain(test, () -> require(f.applied.size() == 4
                            && f.applied.get(3).optJSONArray("sessions").length() == 1
                            && exact(f.applied.get(3).optJSONArray("sessions"), PC, REMOTE)
                            && f.writes().size() == 5,
                    "Undo the partial archive affects only its acknowledged member on the exact computer"));
        } finally {
            onMain(test, f.archive::invalidate);
        }
        verifySessionListEntry(test, activity, ui, confirm, archive);
    }

    private static void verifySessionListEntry(Instrumentation test, Activity activity, HermeshUi ui, String confirm,
                                               String archiveLabel) {
        require(activity instanceof MainActivity, "The entry fixture needs the actual launcher activity");
        AppEntry[] entry = {null};
        Fixture transport = new Fixture(activity, ui);
        try {
            onMain(test, () -> {
                entry[0] = new AppEntry((MainActivity) activity);
                entry[0].mount(transport.archive);
            });
            View row = await(test, () -> {
                View caption = label(activity.getWindow().getDecorView(), ROOT_TITLE);
                while (caption != null && !caption.isLongClickable())
                    caption = caption.getParent() instanceof View parent ? parent : null;
                return caption;
            }, "the real Her row in MainActivity’s sessions list");
            onMain(test, () -> require(row.performLongClick(), "Open the mounted Her row’s long-press menu"));
            View menu = await(test, () -> find(window(ROOT_TITLE), view -> view instanceof ListView),
                    "the native session actions list");
            onMain(test, () -> {
                ListView options = (ListView) menu;
                int archive = -1;
                for (int i = 0; i < options.getCount(); i++) {
                    if (archiveLabel.equals(options.getItemAtPosition(i))) {
                        archive = i;
                        break;
                    }
                }
                require(archive >= 0, "The actual Her menu offers Archive");
                View child = options.getChildAt(archive - options.getFirstVisiblePosition());
                require(options.performItemClick(child, archive, options.getItemIdAtPosition(archive)),
                        "Choose Archive from the mounted native menu");
                require(transport.calls.size() == 1 && transport.writes().isEmpty(),
                        "The app entry reads the family before presenting any mutation");
                Call sent = transport.calls.get(0);
                require(exactScope(sent) && sent.action == HerFamilyArchive.Action.PREVIEW && sent.request.length() == 4,
                        "MainActivity’s actual Archive binds the mounted workspace, device, computer and Her conversation");
                sent.reply.complete(offer(true), null);
            });
            await(test, () -> window(confirm), "the actual MainActivity entry’s reviewed family");
            onMain(test, () -> click(window(confirm).findViewById(android.R.id.button2), "Cancel the MainActivity archive offer"));
            test.waitForIdleSync();
            onMain(test, () -> require(transport.writes().isEmpty(), "The app-entry fixture never issues a write"));
        } finally {
            onMain(test, () -> {
                transport.archive.invalidate();
                if (entry[0] != null) entry[0].restore();
            });
        }
    }

    // Stock activity uses the live client's device guard; seed an unstarted client in memory
    // so the same guard and session menu run without touching a real workspace.
    private static final class AppEntry {
        private final MainActivity activity;
        private final Field world, client, controller;
        private final Method navigate;
        private final Object initialPage, sessionsPage;
        private final JSONObject initialWorld;
        private final HermeshClient initialClient;
        private final HerFamilyArchive initialArchive;
        private final HermeshClient fixtureClient;

        AppEntry(MainActivity activity) {
            this.activity = activity;
            try {
                world = member(MainActivity.class, "world");
                client = member(MainActivity.class, "client");
                controller = member(MainActivity.class, "herFamilyArchive");
                Field page = member(MainActivity.class, "page");
                navigate = MainActivity.class.getDeclaredMethod("navigate", page.getType());
                navigate.setAccessible(true);
                initialPage = page.get(activity);
                Object match = null;
                for (Object candidate : page.getType().getEnumConstants()) {
                    if ("SESSIONS".equals(candidate.toString())) match = candidate;
                }
                require(match != null, "MainActivity has a Sessions page");
                sessionsPage = match;
                initialWorld = (JSONObject) world.get(activity);
                initialClient = (HermeshClient) client.get(activity);
                initialArchive = (HerFamilyArchive) controller.get(activity);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Her family archive: incompatible MainActivity fixture", failure);
            }
            fixtureClient = new HermeshClient(activity);
        }

        void mount(HerFamilyArchive archive) {
            JSONObject status = fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", false);
            JSONObject parent = fields("machineId", MAC, "sessionId", ROOT, "title", ROOT_TITLE, "projectId", "scratch",
                    "agent", "her", "status", "SESSION_STATUS_IDLE", "updatedAt", "2026-12-07T00:00:00Z");
            JSONObject fixtureWorld = fields("status", status, "sessions", new JSONArray().put(parent),
                    "machines", new JSONArray().put(fields("machineId", MAC, "machineName", "Fixture computer", "online", true)));
            try {
                member(HermeshClient.class, "status").set(fixtureClient, status);
                member(HermeshClient.class, "ready").setBoolean(fixtureClient, true);
                world.set(activity, fixtureWorld);
                client.set(activity, fixtureClient);
                controller.set(activity, archive);
                navigate.invoke(activity, sessionsPage);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Her family archive: could not mount the actual session list", failure);
            }
        }

        void restore() {
            fixtureClient.close();
            try {
                client.set(activity, initialClient);
                controller.set(activity, initialArchive);
                world.set(activity, initialWorld);
                navigate.invoke(activity, initialPage);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Her family archive: could not restore the launcher", failure);
            }
        }

        private static Field member(Class<?> type, String name) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
    }

    private static final class Fixture {
        final List<Call> calls = new ArrayList<>();
        final List<JSONObject> applied = new ArrayList<>();
        final HerFamilyArchive archive;
        boolean screen = true;

        Fixture(Activity activity, HermeshUi ui) {
            archive = new HerFamilyArchive(activity, ui,
                    (scope, action, request, reply) -> calls.add(new Call(scope, action, request, reply)), applied::add);
        }

        Call preview() {
            int before = calls.size();
            require(archive.review(SCOPE, ROOT_TITLE, () -> screen), "Show the family review from the selected screen");
            require(calls.size() == before + 1, "Opening the actual dialog requests one family preview");
            Call sent = calls.get(before);
            require(exactScope(sent) && sent.action == HerFamilyArchive.Action.PREVIEW && sent.request.length() == 4,
                    "Read only the selected owner, device, computer and named Her conversation");
            return sent;
        }

        List<Call> writes() {
            return calls.stream().filter(call -> call.action != HerFamilyArchive.Action.PREVIEW)
                    .collect(Collectors.toList());
        }

        Call write(int index, HerFamilyArchive.Action action, String key, String proof) {
            List<Call> writes = writes();
            require(writes.size() == index + 1, "The exact acknowledged action sends only one mutation");
            Call sent = writes.get(index);
            require(exactScope(sent) && sent.action == action && proof.equals(sent.request.optString(key))
                            && sent.request.length() == 5,
                    "The mutation uses only the reviewed proof for the exact family, without client-controlled work targets");
            return sent;
        }
    }

    private static boolean exactScope(Call sent) {
        return SCOPE.equals(sent.scope) && OWNER.equals(sent.request.opt("owner")) && DEVICE.equals(sent.request.opt("device"))
                && MAC.equals(sent.request.opt("machine")) && ROOT.equals(sent.request.opt("session"));
    }

    private static JSONObject offer(boolean quiet) {
        return fields("review", quiet ? REVIEW : "", "parent", root(), "children", new JSONArray(List.of(local(), remote())),
                "archivable", quiet, "blockers", quiet ? new JSONArray()
                        : new JSONArray().put(fields("machineId", PC, "sessionId", REMOTE, "title", REVIEWED_REMOTE_TITLE,
                                "reason", "active")));
    }

    private static JSONObject outcome(String outcome, String receipt, List<JSONObject> applied, List<JSONObject> failed) {
        return fields("outcome", outcome, "receipt", receipt, "sessions", new JSONArray(applied), "failed", new JSONArray(failed));
    }

    private static List<JSONObject> all() { return List.of(root(), local(), remote()); }
    private static JSONObject root() { return row(MAC, ROOT, ROOT_TITLE); }
    private static JSONObject local() { return row(MAC, LOCAL, "Fixture work on the first computer"); }
    private static JSONObject remote() { return row(PC, REMOTE, REVIEWED_REMOTE_TITLE); }
    private static JSONObject row(String machine, String session, String title) {
        return fields("machineId", machine, "sessionId", session, "title", title);
    }

    private static boolean exact(JSONArray rows, String machine, String session) {
        if (rows == null) return false;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && machine.equals(row.optString("machineId")) && session.equals(row.optString("sessionId"))) return true;
        }
        return false;
    }

    private static View await(Instrumentation test, Supplier<View> read, String phase) {
        View[] result = new View[1];
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            onMain(test, () -> result[0] = read.get());
            if (result[0] != null) return result[0];
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her family archive: timed out awaiting " + phase);
    }

    private static View window(String title) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (root.isAttachedToWindow() && root.isShown() && label(root, title) != null) return root;
        }
        return null;
    }

    private static View label(View root, String value) {
        return find(root, view -> view instanceof TextView text
                && (value.contentEquals(text.getText()) || text.getText().toString().contains(value)));
    }

    private static View action(View root, String value) {
        return find(root, view -> view instanceof TextView text && view.isClickable() && value.contentEquals(text.getText()));
    }

    private static View find(View view, Predicate<View> predicate) {
        if (view == null || !view.isShown()) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View child = find(group.getChildAt(i), predicate);
            if (child != null) return child;
        }
        return null;
    }

    private static void click(View button, String phase) {
        require(button != null && button.isEnabled() && button.performClick(), phase);
    }

    private static void require(boolean valid, String phase) {
        if (!valid) throw new AssertionError("Her family archive: " + phase);
    }
}
