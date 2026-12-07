package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/** The selected model includes its agent; different agents can advertise the same slug. */
final class SessionModelPicker {
    record Choice(String agent, String slug) {}

    private SessionModelPicker() {}

    static List<JSONObject> models(JSONObject provider) {
        if (provider == null) return List.of();
        List<JSONObject> rows = StartSessionDialog.rows(provider, "models");
        rows.removeIf(model -> model.optString("slug").isEmpty());
        return rows;
    }

    static AlertDialog show(Activity activity, HermeshUi ui, List<JSONObject> providers, Choice current,
                            Function<JSONObject, String> defaultLabel, Consumer<Choice> selected) {
        List<SessionPickerSearch.Row<Choice>> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JSONObject provider : providers) {
            String agent = provider.optString("instanceId");
            List<JSONObject> entries = models(provider);
            if (agent.isEmpty() || !seen.add(agent) || entries.isEmpty()) continue;
            String name = StartSessionDialog.label(provider, "displayName", "instanceId");
            long sameName = providers.stream()
                    .filter(p -> name.equals(StartSessionDialog.label(p, "displayName", "instanceId"))).count();
            SessionPickerSearch.Group group = new SessionPickerSearch.Group(agent, sameName > 1 ? name + " · " + agent : name);
            if (defaultLabel != null) {
                String label = defaultLabel.apply(provider);
                rows.add(new SessionPickerSearch.Row<>(new Choice(agent, ""), label, List.of(label, name), true, group));
            }
            for (JSONObject model : entries) {
                String slug = model.optString("slug");
                rows.add(new SessionPickerSearch.Row<>(new Choice(agent, slug),
                        StartSessionDialog.label(model, "name", "slug"),
                        SessionPickerSearch.modelKeys(model, provider), true, group));
            }
        }
        return SessionPickerSearch.show(activity, ui, ui.t("Model", "模型"), SessionPickerSearch.Kind.MODEL,
                rows, current, selected);
    }
}
