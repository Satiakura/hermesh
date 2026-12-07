package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Parse and describe the signed-grant reach returned by the scoped native read. */
final class ProjectGrantDisclosure {
    static final String METHOD = "AndroidProjectGrantDisclosure";

    interface Reader {
        void read(String machine, String project, EnvironmentSettings.Result result);
    }

    record Reach(List<String> allProjects, List<String> namedProject) { }

    private ProjectGrantDisclosure() { }

    static Reach parse(JSONObject response) {
        if (response == null) return null;
        JSONArray all = response.optJSONArray("allProjects"), named = response.optJSONArray("namedProject");
        if (all == null || named == null || (long) all.length() + named.length() > 512) return null;
        List<String> allLabels = labels(all), namedLabels = labels(named);
        return allLabels == null || namedLabels == null ? null : new Reach(allLabels, namedLabels);
    }

    private static List<String> labels(JSONArray values) {
        List<String> labels = new ArrayList<>(values.length());
        for (int i = 0; i < values.length(); i++) {
            if (!(values.opt(i) instanceof String label) || label.isBlank()
                    || label.codePointCount(0, label.length()) > 128 || label.codePoints().anyMatch(codePoint -> {
                        int type = Character.getType(codePoint);
                        return Character.isISOControl(codePoint) || type == Character.FORMAT
                                || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                                || type == Character.SURROGATE;
                    })) return null;
            labels.add(label);
        }
        return List.copyOf(labels);
    }

    static List<String> messages(HermeshUi ui, Reach reach, String project) {
        if (reach == null) return List.of(ui.t(
                "Could not check existing agent grants. This project may already be covered.",
                "无法核验现有智能体授权。此项目可能已在授权范围内。"));
        List<String> messages = new ArrayList<>(2);
        if (!reach.allProjects().isEmpty()) {
            String names = String.join(ui.t(", ", "、"), reach.allProjects());
            messages.add(names + ui.t(" may use every project on this computer, including this one once added.",
                    " 获准访问这台电脑上的所有项目，包括添加后的这个项目。"));
        }
        if (!reach.namedProject().isEmpty()) {
            String names = String.join(ui.t(", ", "、"), reach.namedProject());
            messages.add(names + ui.t(" may use a project called “" + project + "”, including this folder once added.",
                    " 获准访问名为「" + project + "」的项目，包括添加后的这个目录。"));
        }
        return messages;
    }
}
