package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** History provides the usage filter choices, independently of the current machine catalog. */
final class WorkFilters {
    record Filter(String agent, String machine, String project, String client) {
        static final Filter ALL = new Filter("", "", "", "");

        Filter {
            if (machine.isEmpty() && !project.isEmpty()) throw new IllegalArgumentException("A project needs its machine");
        }

        Filter agent(String choice) { return new Filter(choice, machine, project, client); }
        Filter place(String machine, String project) { return new Filter(agent, machine, project, client); }
        Filter client(String choice) { return new Filter(agent, machine, project, choice); }

        JSONObject addTo(JSONObject query) throws JSONException {
            JSONObject fields = new JSONObject();
            if (!agent.isEmpty()) fields.put("agent", agent);
            if (!machine.isEmpty()) fields.put("machineId", machine);
            if (!project.isEmpty()) fields.put("projectId", project);
            if (!client.isEmpty()) fields.put("client", client);
            if (fields.length() != 0) query.put("filter", fields);
            return query;
        }
    }

    record Choice(String id, long sessions, long tokens, List<Choice> projects) {}
    record Choices(List<Choice> agents, List<Choice> machines, List<Choice> clients) {}

    private static final class Count {
        long sessions, tokens;
        final Map<String, Count> projects = new LinkedHashMap<>();
    }

    static Choices choices(JSONObject answer, Filter filter) {
        Map<String, Count> agents = new LinkedHashMap<>();
        Map<String, Count> machines = new LinkedHashMap<>();
        Map<String, Count> clients = new LinkedHashMap<>();
        for (String field : List.of("rangeSessions", "rangeTurns")) {
            JSONArray rows = answer == null ? null : answer.optJSONArray(field);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                JSONObject group = row == null ? null : row.optJSONObject("group");
                if (group == null) continue;
                String agent = group.optString("agent"), machine = group.optString("machineId"),
                        project = group.optString("projectId"), client = group.optString("client");
                long sessions = row.optLong("sessions");
                long tokens = row.optLong("inputTokens") + row.optLong("outputTokens");
                boolean byAgent = filter.agent().isEmpty() || filter.agent().equals(agent);
                boolean byPlace = (filter.machine().isEmpty() || filter.machine().equals(machine))
                        && (filter.project().isEmpty() || filter.project().equals(project));
                boolean byClient = filter.client().isEmpty() || filter.client().equals(client);
                if (byPlace && byClient && !agent.isEmpty()) add(agents, agent, sessions, tokens);
                if (byAgent && byPlace && !client.isEmpty()) add(clients, client, sessions, tokens);
                if (byAgent && byClient && !machine.isEmpty()) {
                    Count place = add(machines, machine, sessions, tokens);
                    if (!project.isEmpty()) add(place.projects, project, sessions, tokens);
                }
            }
        }
        retain(agents, filter.agent());
        retain(clients, filter.client());
        retain(machines, filter.machine());
        if (!filter.machine().isEmpty()) retain(machines.get(filter.machine()).projects, filter.project());
        return new Choices(ranked(agents), ranked(machines), ranked(clients));
    }

    private static Count add(Map<String, Count> counts, String id, long sessions, long tokens) {
        Count value = counts.computeIfAbsent(id, k -> new Count());
        value.sessions += sessions;
        value.tokens += tokens;
        return value;
    }

    private static void retain(Map<String, Count> counts, String id) {
        if (!id.isEmpty()) counts.computeIfAbsent(id, k -> new Count());
    }

    private static List<Choice> ranked(Map<String, Count> counts) {
        List<Choice> choices = new ArrayList<>();
        counts.forEach((id, count) -> choices.add(new Choice(id, count.sessions, count.tokens, ranked(count.projects))));
        choices.sort(Comparator.comparingLong(Choice::sessions).reversed()
                .thenComparing(Comparator.comparingLong(Choice::tokens).reversed()).thenComparing(Choice::id));
        return choices;
    }
}
