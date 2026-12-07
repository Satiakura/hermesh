package ai.hermesh.android;

import org.commonmark.node.Code;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.Node;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Raster image references in an assistant reply. Parsing never reads a file or URL. */
final class SessionReplyImages {
    static final String SERVICE = "/hermesh.session.v1.SessionService/";
    static final String RESOLVE = "ResolveFilesReplyImageScoped", READ = "ReadFileReplyImageScoped";
    private static final int MAX_REFS = 12, MAX_MARKDOWN = 128 * 1024, MAX_BYTES = 10 << 20;
    private static final Parser PARSER = Parser.builder().maxOpenBlockParsers(48).maxInlineNesting(32).build();

    record Scope(String owner, String device, String machine, String session) {
        boolean valid() {
            return owner != null && !owner.isEmpty() && device != null && !device.isEmpty()
                    && machine != null && !machine.isEmpty() && session != null && !session.isEmpty();
        }
    }
    record Ref(String path, String caption) {
        String label() { return caption.isEmpty() ? path.substring(path.lastIndexOf('/') + 1) : caption; }
    }
    record Verified(ConversationMedia.Picture picture, int turn) { }

    interface Rpc {
        JSONObject call(String method, JSONObject request) throws Exception;
    }

    private record Candidate(Ref ref, boolean explicit) { }

    private SessionReplyImages() { }

    static List<Ref> collect(String markdown) {
        if (markdown == null || markdown.isEmpty() || markdown.length() > MAX_MARKDOWN) return List.of();
        return collect(PARSER.parse(markdown));
    }

    static List<Ref> collect(Node document) {
        var candidates = new LinkedHashMap<String, Candidate>();
        walk(document, candidates);
        List<Ref> refs = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates.values()) refs.add(candidate.ref());
        return List.copyOf(refs);
    }

    private static void walk(Node node, LinkedHashMap<String, Candidate> candidates) {
        if (node instanceof Code || node instanceof FencedCodeBlock || node instanceof IndentedCodeBlock
                || node instanceof HtmlBlock || node instanceof HtmlInline) return;
        if (node instanceof Image || node instanceof Link) {
            boolean explicit = node instanceof Image;
            String path = localPath(explicit ? ((Image) node).getDestination() : ((Link) node).getDestination());
            if (path != null) {
                Candidate previous = candidates.get(path);
                if (previous == null && candidates.size() < MAX_REFS || explicit && previous != null && !previous.explicit()) {
                    StringBuilder name = new StringBuilder();
                    caption(node, name);
                    candidates.put(path, new Candidate(new Ref(path, name.toString().trim()), explicit));
                }
            }
            if (explicit) return;
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) walk(child, candidates);
    }

    private static void caption(Node node, StringBuilder result) {
        if (result.length() >= 160) return;
        if (node instanceof Text || node instanceof Code) {
            String text = node instanceof Text plain ? plain.getLiteral() : ((Code) node).getLiteral();
            text.codePoints().limit(160 - result.length()).forEach(cp -> {
                int type = Character.getType(cp);
                if (result.length() + Character.charCount(cp) <= 160 && !Character.isISOControl(cp)
                        && type != Character.FORMAT && type != Character.LINE_SEPARATOR
                        && type != Character.PARAGRAPH_SEPARATOR) result.appendCodePoint(cp);
            });
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) caption(child, result);
    }

    private static String localPath(String candidate) {
        if (candidate == null || candidate.endsWith("/") || candidate.contains("#")) return null;
        while (candidate.startsWith("./")) candidate = candidate.substring(2);
        SessionFileLink parsed = SessionFileLink.parse(candidate, false);
        if (parsed == null || parsed.line() != 0 || parsed.path().getBytes(StandardCharsets.UTF_8).length > 1024 ||
                parsed.path().codePoints().anyMatch(cp -> Character.getType(cp) == Character.LINE_SEPARATOR
                        || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR)) return null;
        String path = parsed.path(), lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") ? path : null;
    }

    static Verified readVerified(Scope scope, String run, Ref ref) throws Exception {
        return readVerified(scope, run, ref, (method, body) -> new JSONObject(new String(
                NativeCore.unary(SERVICE + method, body.toString().getBytes(StandardCharsets.UTF_8), 20_000),
                StandardCharsets.UTF_8)));
    }

    static Verified readVerified(Scope scope, String run, Ref ref, Rpc rpc) throws Exception {
        if (scope == null || !scope.valid() || run == null || run.isEmpty() || run.length() > 256 || ref == null ||
                ref.path() == null || !ref.path().equals(localPath(ref.path()))) throw unreadable();
        String path = ref.path();
        JSONObject resolve = rpc.call(RESOLVE, request(scope, run, "paths", new JSONArray().put(path)));
        JSONArray files = resolve == null ? null : resolve.optJSONArray("files");
        JSONObject file = files != null && files.length() == 1 ? files.optJSONObject(0) : null;
        if (file == null || !path.equals(file.opt("asked")) || !path.equals(file.opt("path"))
                || !"FILE_REF_KIND_FILE".equals(file.opt("kind"))) throw unreadable();
        long size = decimal(file, "size", MAX_BYTES, false);
        long turn = decimal(file, "turn", Integer.MAX_VALUE, true);
        JSONObject result = rpc.call(READ, request(scope, run, "path", path));
        if (result == null || !path.equals(result.opt("path")) || !"FILE_CONTENT_KIND_IMAGE".equals(result.opt("kind"))
                || decimal(result, "turn", Integer.MAX_VALUE, true) != turn
                || decimal(result, "size", MAX_BYTES, false) != size
                || !(result.opt("image") instanceof String encoded) || encoded.length() != ((size + 2) / 3) * 4
                || !(result.opt("hash") instanceof String hash) || !hash.matches("[0-9a-f]{64}")) throw unreadable();
        byte[] bytes = Base64.getDecoder().decode(encoded);
        String mime = raster(bytes);
        if (bytes.length != size || mime.isEmpty() || !mime.equals(result.opt("mimeType"))
                || !digestHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(hash))
            throw unreadable();
        return new Verified(new ConversationMedia.Picture(path.substring(path.lastIndexOf('/') + 1), mime, bytes), (int) turn);
    }

    private static JSONObject request(Scope scope, String run, String key, Object value) throws Exception {
        JSONObject exact = new JSONObject().put("machineId", scope.machine()).put("sessionId", scope.session())
                .put("runId", run).put(key, value);
        return new JSONObject().put("ownerId", scope.owner()).put("deviceKeyId", scope.device()).put("request", exact);
    }

    private static String digestHex(byte[] digest) {
        StringBuilder text = new StringBuilder(digest.length * 2);
        for (byte value : digest) text.append(Character.forDigit((value & 0xff) >>> 4, 16))
                .append(Character.forDigit(value & 0xf, 16));
        return text.toString();
    }

    private static long decimal(JSONObject row, String field, long max, boolean zero) throws IOException {
        Object value = row.opt(field);
        if (value == null && zero) return 0;
        String raw = value instanceof String || value instanceof Integer || value instanceof Long ? value.toString() : "";
        if (!raw.matches("[0-9]{1,12}")) throw unreadable();
        long n = Long.parseLong(raw);
        if (n > max || n == 0 && !zero) throw unreadable();
        return n;
    }

    private static String raster(byte[] bytes) {
        if (bytes.length >= 8 && starts(bytes, 0, "\u0089PNG\r\n\u001a\n")) return "image/png";
        if (bytes.length >= 3 && starts(bytes, 0, "\u00ff\u00d8\u00ff")) return "image/jpeg";
        if (bytes.length >= 6 && (starts(bytes, 0, "GIF87a") || starts(bytes, 0, "GIF89a"))) return "image/gif";
        if (bytes.length >= 12 && starts(bytes, 0, "RIFF") && starts(bytes, 8, "WEBP")) return "image/webp";
        return "";
    }

    private static boolean starts(byte[] bytes, int start, String magic) {
        for (int i = 0; i < magic.length(); i++) if ((bytes[start + i] & 0xff) != magic.charAt(i)) return false;
        return true;
    }

    private static IOException unreadable() { return new IOException("The reply image could not be verified."); }
}
