package ai.hermesh.android;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** A candidate path only; the session's ResolveFiles result must authorize anything that reads it. */
record SessionFileLink(String path, int line, int endLine) {
    enum Kind { FILE, FOLDER, INVALID }

    private static final Pattern ANCHOR = Pattern.compile("L([1-9][0-9]{0,6})(?:-L?([1-9][0-9]{0,6}))?");
    private static final Pattern SUFFIX = Pattern.compile("(.+):([1-9][0-9]{0,6})(?:-([1-9][0-9]{0,6})|:[1-9][0-9]{0,6})?");
    private static final Pattern WINDOWS_DEVICE = Pattern.compile("(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?");
    private static final Pattern HIDDEN = Pattern.compile("[\\p{Cc}\\p{Cf}]");

    static SessionFileLink parse(String reference, boolean inferredFromCode) {
        if (reference == null || reference.isEmpty() || reference.length() > 2048
                || !reference.equals(reference.trim()) || HIDDEN.matcher(reference).find()
                || reference.contains("\\") || reference.contains("?")
                || inferredFromCode && reference.contains(" ")) return null;
        String raw = reference;
        int start = 0, end = 0;
        int hash = raw.indexOf('#');
        if (hash >= 0) {
            Matcher anchor = ANCHOR.matcher(raw.substring(hash + 1));
            if (!anchor.matches()) return null;
            start = Integer.parseInt(anchor.group(1));
            end = anchor.group(2) == null ? 0 : Integer.parseInt(anchor.group(2));
            raw = raw.substring(0, hash);
        } else if (raw.indexOf(':') >= 0) {
            Matcher suffix = SUFFIX.matcher(raw);
            if (!suffix.matches() || !looksLikeFile(suffix.group(1))) return null;
            raw = suffix.group(1);
            start = Integer.parseInt(suffix.group(2));
            end = suffix.group(3) == null ? 0 : Integer.parseInt(suffix.group(3));
        }
        if (end != 0 && end < start) return null;
        if (raw.startsWith("./")) raw = raw.substring(2);
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%25")) return null;
        String decoded;
        try {
            URI uri = new URI(raw.replace(" ", "%20"));
            if (uri.isAbsolute() || uri.getRawAuthority() != null) return null;
            decoded = uri.getPath();
        } catch (URISyntaxException invalid) {
            return null;
        }
        if (decoded == null || decoded.isEmpty() || decoded.startsWith("/") || decoded.startsWith("~")
                || decoded.matches(".*[\\\\:%<>\"|?*#\\uFFFD].*") || HIDDEN.matcher(decoded).find()) return null;
        if (decoded.endsWith("/")) decoded = decoded.substring(0, decoded.length() - 1);
        for (String element : decoded.split("/", -1)) {
            String folded = element.toLowerCase(Locale.ROOT);
            if (element.isEmpty() || !element.equals(element.trim()) || element.endsWith(".")
                    || ".git".equals(folded) || WINDOWS_DEVICE.matcher(folded).matches()) return null;
        }
        if (inferredFromCode && (!looksLikeFile(decoded) || decoded.matches(".*[;&$`].*"))) return null;
        return new SessionFileLink(decoded, start, end);
    }

    private static boolean looksLikeFile(String path) {
        return path.contains("/") || path.contains(".") || switch (path) {
            case "Makefile", "Dockerfile", "LICENSE", "README", "NOTICE", "BUILD", "WORKSPACE" -> true;
            default -> false;
        };
    }

    Kind resolvedKind(JSONObject result) {
        JSONArray files = result == null ? null : result.optJSONArray("files");
        if (files == null || files.length() != 1) return Kind.INVALID;
        JSONObject matched = files.optJSONObject(0);
        if (matched == null || !path.equals(matched.optString("asked")) || !path.equals(matched.optString("path"))) {
            return Kind.INVALID;
        }
        return switch (matched.optString("kind")) {
            case "FILE_REF_KIND_FILE" -> Kind.FILE;
            case "FILE_REF_KIND_FOLDER" -> line == 0 ? Kind.FOLDER : Kind.INVALID;
            default -> Kind.INVALID;
        };
    }
}
