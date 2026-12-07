package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Remembers local order for pinned and active session parents in each workspace. */
final class SessionManualOrder {
    static final String PREFERENCES = "session-manual-order";
    private static final Object LOCK = new Object();
    private static final Pattern OWNER = Pattern.compile("o_[a-z2-7]{24}");
    private static final Pattern SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    enum Group { PINNED, ACTIVE }

    private final SharedPreferences preferences;

    SessionManualOrder(Context context) {
        this(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE));
    }

    SessionManualOrder(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    List<String> load(String owner, Group group) {
        if (!validOwner(owner) || group == null) return List.of();
        try {
            JSONArray rows = new JSONArray(preferences.getString(key(owner, group), "[]"));
            Set<String> ids = new LinkedHashSet<>();
            for (int i = 0; i < rows.length(); i++) {
                if (rows.opt(i) instanceof String id && validSession(id)) ids.add(id);
            }
            return List.copyOf(ids);
        } catch (JSONException | ClassCastException invalid) {
            return List.of();
        }
    }

    /**
     * Reassign only the existing sort slots of remembered parents. Newly loaded
     * or ineligible rows keep their normal positions in the same section.
     */
    static <T> void apply(List<T> sorted, List<String> stored, Function<T, String> id, Predicate<T> eligible) {
        if (sorted.size() < 2 || stored.size() < 2) return;
        Map<String, T> remembered = new HashMap<>();
        List<Integer> slots = new ArrayList<>();
        Set<String> known = new HashSet<>(stored);
        for (int i = 0; i < sorted.size(); i++) {
            T row = sorted.get(i);
            String session = id.apply(row);
            if (known.contains(session) && eligible.test(row)) {
                if (remembered.put(session, row) != null) return;
                slots.add(i);
            }
        }
        int slot = 0;
        for (String session : new LinkedHashSet<>(stored)) {
            T row = remembered.get(session);
            if (row != null) sorted.set(slots.get(slot++), row);
        }
    }

    boolean move(String owner, Group group, List<String> visibleParents, String moved, String anchor, boolean after) {
        if (!validOwner(owner) || group == null || moved == null || anchor == null || moved.equals(anchor) || !exact(visibleParents)
                || !visibleParents.contains(moved) || !visibleParents.contains(anchor)) return false;
        List<String> ordered = new ArrayList<>(visibleParents);
        ordered.remove(moved);
        ordered.add(ordered.indexOf(anchor) + (after ? 1 : 0), moved);
        if (ordered.equals(visibleParents)) return false;
        synchronized (LOCK) {
            save(owner, group, merge(load(owner, group), ordered));
        }
        return true;
    }

    boolean setPinned(String owner, List<String> pinnedParents, String id, boolean pinned) {
        if (!validOwner(owner) || !validSession(id) || pinned && !exact(pinnedParents)) return false;
        synchronized (LOCK) {
            List<String> previous = load(owner, Group.PINNED);
            List<String> ordered = pinned ? merge(previous, pinnedParents) : new ArrayList<>(previous);
            ordered.remove(id);
            if (pinned) ordered.add(0, id);
            if (ordered.equals(previous)) return false;
            save(owner, Group.PINNED, ordered);
        }
        return true;
    }

    boolean reset(String owner, Group group) {
        if (!validOwner(owner) || group == null) return false;
        synchronized (LOCK) {
            if (!preferences.contains(key(owner, group))) return false;
            preferences.edit().remove(key(owner, group)).apply();
        }
        return true;
    }

    boolean eraseWorkspace(String owner) {
        if (!validOwner(owner)) return false;
        synchronized (LOCK) {
            return preferences.edit().remove(key(owner, Group.PINNED)).remove(key(owner, Group.ACTIVE)).commit();
        }
    }

    // Keep slots for hidden/unloaded IDs while adopting the order of visible parents.
    private static List<String> merge(List<String> previous, List<String> visible) {
        Set<String> shown = new HashSet<>(visible);
        Set<String> combined = new LinkedHashSet<>(previous);
        combined.addAll(visible);
        List<String> ordered = new ArrayList<>(combined.size());
        int i = 0;
        for (String id : combined) ordered.add(shown.contains(id) ? visible.get(i++) : id);
        return ordered;
    }

    private void save(String owner, Group group, List<String> order) {
        SharedPreferences.Editor edit = preferences.edit();
        if (order.isEmpty()) edit.remove(key(owner, group));
        else edit.putString(key(owner, group), new JSONArray(order).toString());
        edit.apply();
    }

    private static String key(String owner, Group group) { return owner + "/" + group.name(); }

    private static boolean validOwner(String owner) {
        return owner != null && OWNER.matcher(owner).matches();
    }

    private static boolean validSession(String id) {
        return id != null && SESSION.matcher(id).matches();
    }

    private static boolean exact(List<String> ids) {
        return ids != null && ids.stream().allMatch(SessionManualOrder::validSession)
                && new HashSet<>(ids).size() == ids.size();
    }
}
