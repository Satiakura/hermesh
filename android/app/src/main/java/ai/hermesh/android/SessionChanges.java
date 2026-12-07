package ai.hermesh.android;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** A structured view of the first signed patch page; later live pages stay separate. */
final class SessionChanges {
    static final int FILE_LIMIT = 200;
    private static final int DISPLAY_LINES = 1_200;
    private static final int DISPLAY_CHARS = 110_000;
    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d{1,9})(?:,(\\d{1,9}))? \\+(\\d{1,9})(?:,(\\d{1,9}))? @@(?: .*)?$");

    record File(String path, long additions, long deletions, Section section) {}
    record Page(List<File> files, boolean listLimited) {}
    record Section(String[] patch, int first, int end, boolean binary, boolean partial) {}
    record Preview(CharSequence text, boolean partial) {}

    private SessionChanges() {}

    static Page firstPage(JSONObject response) {
        JSONArray rows = response.optJSONArray("files");
        if (rows == null) return new Page(List.of(), false);
        boolean truncated = response.optBoolean("truncated");
        String patch = response.optString("diff");
        if (truncated) {
            // Offset pagination can end in the middle of a line. Don't show that line as complete.
            int lastLine = patch.lastIndexOf('\n');
            patch = lastLine < 0 ? "" : patch.substring(0, lastLine + 1);
        }
        String[] lines = patch.split("\n", -1);
        Map<String, String> headers = new HashMap<>();
        Set<String> exact = new HashSet<>();
        for (int i = 0; i < Math.min(rows.length(), FILE_LIMIT); i++) {
            JSONObject row = rows.optJSONObject(i);
            String path = row == null ? "" : row.optString("path");
            if (path.isEmpty()) continue;
            exact.add(path);
            headers.put("diff --git " + prefixed(path, "a/") + " " + prefixed(path, "b/"), path);
        }
        Map<String, Section> sections = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (int first = 0; first < lines.length;) {
            if (!lines[first].startsWith("diff --git ")) {
                first++;
                continue;
            }
            int end = first + 1;
            while (end < lines.length && !lines[end].startsWith("diff --git ")) end++;
            String before = "", after = "";
            boolean binary = false;
            for (int i = first + 1; i < end && !lines[i].startsWith("@@"); i++) {
                String line = lines[i];
                if (line.startsWith("--- ")) before = unprefixed(line.substring(4), "a/");
                if (line.startsWith("+++ ")) after = unprefixed(line.substring(4), "b/");
                binary |= line.startsWith("Binary files ") || line.equals("GIT binary patch");
            }
            String path = !after.isEmpty() ? after : !before.isEmpty() ? before : headers.get(lines[first]);
            if (exact.contains(path) && sections.put(path,
                    new Section(lines, first + 1, end, binary, truncated && end == lines.length)) != null)
                ambiguous.add(path);
            first = end;
        }
        ArrayList<File> files = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.length(), FILE_LIMIT); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String path = row.optString("path");
            if (!exact.remove(path)) continue;
            files.add(new File(path, row.optLong("additions"),
                    row.optLong("deletions"), ambiguous.contains(path) ? null : sections.get(path)));
        }
        return new Page(List.copyOf(files), rows.length() > FILE_LIMIT);
    }

    private static String prefixed(String path, String prefix) {
        return path.startsWith("\"") ? "\"" + prefix + path.substring(1) : prefix + path;
    }

    private static String unprefixed(String path, String prefix) {
        if (path.endsWith("\t")) path = path.substring(0, path.length() - 1);
        if (path.startsWith(prefix)) return path.substring(2);
        return path.startsWith("\"" + prefix) && path.endsWith("\"")
                ? "\"" + path.substring(3) : "";
    }

    static Preview preview(HermeshUi ui, Section section) {
        SpannableStringBuilder text = new SpannableStringBuilder();
        if (section == null || section.binary()) return new Preview(text, section != null && section.partial());
        int old = 0, next = 0, leftOld = 0, leftNew = 0, shown = 0;
        boolean inHunk = false, partial = section.partial();
        for (int i = section.first(); i < section.end(); i++) {
            String line = section.patch()[i];
            if (line.isEmpty()) continue;
            if (shown >= DISPLAY_LINES || text.length() + line.length() >= DISPLAY_CHARS) {
                partial = true;
                break;
            }
            char mark = line.charAt(0);
            int number = 0, fg = INK, bg = 0;
            if (line.startsWith("@@")) {
                Matcher hunk = HUNK.matcher(line);
                if (!hunk.matches() || leftOld != 0 || leftNew != 0) {
                    partial = true;
                    break;
                }
                old = Integer.parseInt(hunk.group(1));
                next = Integer.parseInt(hunk.group(3));
                leftOld = count(hunk.group(2));
                leftNew = count(hunk.group(4));
                inHunk = true;
                fg = MUTED;
            } else if (!inHunk) {
                continue;
            } else if (mark == '+' && leftNew > 0) {
                number = next++;
                leftNew--;
                fg = GREEN;
                bg = GREEN_LIGHT;
            } else if (mark == '-' && leftOld > 0) {
                number = old++;
                leftOld--;
                fg = RED;
                bg = RED_LIGHT;
            } else if (mark == ' ' && leftOld > 0 && leftNew > 0) {
                old++;
                number = next++;
                leftOld--;
                leftNew--;
            } else if (line.equals("\\ No newline at end of file")) {
                fg = MUTED;
            } else {
                partial = true;
                break;
            }
            int start = text.length();
            if (number != 0) text.append(Integer.toString(number)).append("  │  ");
            text.append(display(line)).append('\n');
            text.setSpan(new ForegroundColorSpan(ui.color(fg)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (bg != 0) text.setSpan(new BackgroundColorSpan(ui.color(bg)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            shown++;
        }
        return new Preview(text, partial || leftOld != 0 || leftNew != 0);
    }

    private static int count(String value) {
        return value == null ? 1 : Integer.parseInt(value);
    }

    // Paths and patches are visible text only; formatting controls cannot alter adjacent labels.
    static String display(String text) {
        StringBuilder visible = new StringBuilder(text.length());
        for (int i = 0; i < text.length();) {
            int code = text.codePointAt(i);
            i += Character.charCount(code);
            int type = Character.getType(code);
            if (code == '\t' || !(Character.isISOControl(code) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR))
                visible.appendCodePoint(code);
            else visible.append('�');
        }
        return visible.toString();
    }
}
