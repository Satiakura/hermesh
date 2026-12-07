package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Previously accepted coding session choices, local to this trusted profile and target. */
final class StartSessionDefaults {
    private static final int LIMIT = 24;
    private static final Object LOCK = new Object();
    private static final Map<WorkspaceTarget, String> CHECKOUTS = new LinkedHashMap<>();
    private final SharedPreferences local;

    StartSessionDefaults(Context context) {
        this(context.getSharedPreferences("coding-start-defaults", Context.MODE_PRIVATE));
    }

    StartSessionDefaults(SharedPreferences local) {
        this.local = local;
    }

    List<Choice> load(String owner, String device) {
        List<Choice> choices = new ArrayList<>();
        try {
            JSONArray rows = new JSONArray(local.getString(owner + "/" + device, "[]"));
            for (int i = 0; i < Math.min(rows.length(), LIMIT); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                Choice choice = new Choice(row.optString("machine"), row.optString("project"), row.optString("provider"),
                        row.optString("model"), row.optString("effortId"), row.optString("effort"));
                if (choice.valid()) choices.add(choice);
            }
        } catch (JSONException ignored) {
            // A damaged preference is equivalent to no previous choices.
        }
        return choices;
    }

    void remember(String owner, String device, Choice choice) {
        if (!choice.valid()) return;
        synchronized (LOCK) {
            JSONArray rows = new JSONArray().put(choice.json());
            for (Choice prior : load(owner, device)) {
                if (rows.length() == LIMIT) break;
                if (!prior.matches(choice.machine(), choice.project())) rows.put(prior.json());
            }
            local.edit().putString(owner + "/" + device, rows.toString()).apply();
        }
    }

    WorkspaceChoice workspace(WorkspaceTarget target) {
        if (target == null) return WorkspaceChoice.DEFAULT;
        try {
            JSONObject saved = new JSONObject(local.getString(target.key(), "{}"));
            if (!target.path().equals(saved.opt("path"))) return WorkspaceChoice.DEFAULT;
            String mode = text(saved, "workspace");
            if (!mode.isEmpty() && !"WORKSPACE_WORKTREE".equals(mode) && !"WORKSPACE_IN_PLACE".equals(mode)) {
                return WorkspaceChoice.DEFAULT;
            }
            return new WorkspaceChoice(mode, text(saved, "base"), text(saved, "fetchBase"));
        } catch (JSONException ignored) {
            return WorkspaceChoice.DEFAULT;
        }
    }

    void rememberWorkspace(WorkspaceTarget target, WorkspaceChoice choice) {
        if (target == null) return;
        synchronized (LOCK) {
            SharedPreferences.Editor edit = local.edit();
            if (WorkspaceChoice.DEFAULT.equals(choice)) edit.remove(target.key());
            else edit.putString(target.key(), new JSONObject(Map.of("path", target.path(), "workspace", choice.mode(),
                    "base", choice.base(), "fetchBase", choice.fetchBase())).toString());
            edit.apply();
        }
    }

    String pendingCheckout(WorkspaceTarget target) {
        synchronized (LOCK) {
            return target == null ? "" : CHECKOUTS.getOrDefault(target, "");
        }
    }

    void setPendingCheckout(WorkspaceTarget target, String branch) {
        if (target == null) return;
        synchronized (LOCK) {
            CHECKOUTS.remove(target);
            if (!branch.isEmpty()) CHECKOUTS.put(target, branch);
            while (CHECKOUTS.size() > LIMIT) CHECKOUTS.remove(CHECKOUTS.keySet().iterator().next());
        }
    }

    void clearPendingCheckout(String owner, String device, String machine, String project) {
        synchronized (LOCK) {
            CHECKOUTS.keySet().removeIf(target -> target.owner().equals(owner) && target.device().equals(device)
                    && target.machine().equals(machine) && target.project().equals(project));
        }
    }

    boolean eraseWorkspace(String owner) {
        synchronized (LOCK) {
            SharedPreferences.Editor edit = local.edit();
            for (String key : local.getAll().keySet()) {
                if (key.startsWith(owner + "/")) edit.remove(key);
            }
            CHECKOUTS.keySet().removeIf(target -> target.owner().equals(owner));
            return edit.commit();
        }
    }

    private static String text(JSONObject object, String key) {
        return object.opt(key) instanceof String value ? value : "";
    }

    record WorkspaceTarget(String owner, String device, String machine, String project, String path) {
        String key() { return owner + "/" + device + "/workspace/" + machine.length() + ":" + machine + project; }
    }

    record WorkspaceChoice(String mode, String base, String fetchBase) {
        static final WorkspaceChoice DEFAULT = new WorkspaceChoice("", "", "");
    }

    record Choice(String machine, String project, String provider, String model, String effortId, String effort) {
        boolean matches(String machine, String project) {
            return this.machine.equals(machine) && this.project.equals(project);
        }

        boolean valid() {
            return !machine.isEmpty() && !project.isEmpty() && !provider.isEmpty()
                    && List.of(machine, project, provider, model, effortId, effort).stream().allMatch(s -> s.length() <= 512);
        }

        JSONObject json() {
            return new JSONObject(java.util.Map.of("machine", machine, "project", project, "provider", provider,
                    "model", model, "effortId", effortId, "effort", effort));
        }
    }
}
