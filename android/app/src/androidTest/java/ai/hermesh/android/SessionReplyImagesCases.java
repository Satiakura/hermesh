package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercises the candidates and exact native JSON verified by the on-demand coding image viewer. */
final class SessionReplyImagesCases {
    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGPg9Wr+DwADHAHaFcjlQAAAAABJRU5ErkJggg==";
    private static final String HASH = "fcfc58ecadd13eb29df42d562a53b85505fbd9218c692052168ce7cb802eadb3";
    private static final String PATH = "docs/New chart.PNG", RUN = "fixture-reply-turn";
    private static final SessionReplyImages.Scope SCOPE =
            new SessionReplyImages.Scope("fixture-owner", "fixture-device", "fixture-machine", "fixture-session");

    static void verify() throws Exception {
        String sample = """
                [Duplicate link](docs/New%20chart.PNG) and ![Useful **caption**](./docs/New%20chart.PNG)
                [Report](docs/report.webp) [Again](docs/report.webp)

                > ![Reference style][ref]

                [ref]: ./diagrams/sample.gif

                `![Inline code](private.png)` ![Hosted](https://invalid.example/screenshot.png)
                ![Embedded](data:image/png;base64,AAAA) ![File](file:///private/unsafe.png)
                ![Folder escape](../outside.png) ![Encoded escape](%2e%2e/outside.png)
                ![Repo metadata](x/.git/secret.png) ![Encoded slash](x%2Fsecret.png)
                ![Double escape](x%252fsecret.png) ![Absolute](/secret.png)
                ![Line anchor](valid.png#L1) ![Wrong extension](figure.svg)

                <img src="html.png">

                ```md
                ![Code sample](code.png)
                ```
                """;
        List<SessionReplyImages.Ref> refs = SessionReplyImages.collect(sample);
        require(refs.equals(List.of(new SessionReplyImages.Ref(PATH, "Useful caption"),
                        new SessionReplyImages.Ref("docs/report.webp", "Report"),
                        new SessionReplyImages.Ref("diagrams/sample.gif", "Reference style"))),
                "images must come from Markdown AST, de-duplicate and preserve the stronger explicit caption");
        StringBuilder longReply = new StringBuilder();
        for (int i = 0; i < 30; ++i) longReply.append("![Item](image-").append(i).append(".png)\n");
        require(SessionReplyImages.collect(longReply.toString()).size() == 12, "image candidates must be bounded");

        SessionReplyImages.Ref ref = refs.get(0);
        AtomicInteger calls = new AtomicInteger();
        var positive = SessionReplyImages.readVerified(SCOPE, RUN, ref, (method, envelope) -> {
            JSONObject req = checkedRequest(envelope);
            int step = calls.incrementAndGet();
            if (step == 1) {
                require(method.equals(SessionReplyImages.RESOLVE) && req.length() == 4
                        && req.getJSONArray("paths").getString(0).equals(PATH), "resolve must name the exact requested path");
                return resolution(PATH, true);
            }
            require(step == 2 && method.equals(SessionReplyImages.READ) && req.length() == 4 && PATH.equals(req.opt("path")),
                    "read must follow resolution and keep the run and exact path");
            return png(true);
        });
        require(calls.get() == 2 && positive.turn() == 2 && positive.picture().name().equals("New chart.PNG")
                        && positive.picture().mime().equals("image/png")
                        && java.util.Arrays.equals(positive.picture().bytes(), Base64.getDecoder().decode(PNG)),
                "must only show verified PNG bytes and verified historical turn");
        var current = SessionReplyImages.readVerified(SCOPE, RUN, ref,
                (method, req) -> method.equals(SessionReplyImages.RESOLVE) ? resolution(PATH, false) : png(false));
        require(current.turn() == 0, "current file must not be passed off as a snapshot");

        reject(ref, (method, req) -> {
            require(method.equals(SessionReplyImages.RESOLVE), "a forged resolution must prevent requesting bytes");
            return resolution("/unrelated/secret.png", true);
        });
        reject(ref, (method, req) -> method.equals(SessionReplyImages.RESOLVE) ? resolution(PATH, true) : png(false));
        reject(ref, (method, req) -> method.equals(SessionReplyImages.RESOLVE) ? resolution(PATH, true)
                : png(true).put("hash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
        reject(ref, (method, req) -> method.equals(SessionReplyImages.RESOLVE) ? resolution(PATH, true)
                : png(true).put("mimeType", "image/jpeg"));
        reject(ref, (method, req) -> method.equals(SessionReplyImages.RESOLVE) ? resolution(PATH, true)
                : png(true).put("path", "other.png"));
        reject(new SessionReplyImages.Ref("https://invalid.example/screenshot.png", ""), (method, req) -> {
            throw new AssertionError("a directly constructed remote image must not invoke native");
        });
    }

    private static JSONObject checkedRequest(JSONObject envelope) throws Exception {
        JSONObject req = envelope.getJSONObject("request");
        require(envelope.length() == 3 && SCOPE.owner().equals(envelope.opt("ownerId"))
                        && SCOPE.device().equals(envelope.opt("deviceKeyId")) && SCOPE.machine().equals(req.opt("machineId"))
                        && SCOPE.session().equals(req.opt("sessionId")) && RUN.equals(req.opt("runId")),
                "the read must retain original workspace, device, machine, session and run");
        return req;
    }

    private static JSONObject resolution(String path, boolean historical) throws Exception {
        JSONObject exact = new JSONObject().put("asked", PATH).put("path", path)
                .put("kind", "FILE_REF_KIND_FILE").put("size", "70");
        if (historical) exact.put("turn", 2);
        return new JSONObject().put("files", new JSONArray().put(exact));
    }

    private static JSONObject png(boolean historical) throws Exception {
        JSONObject result = new JSONObject().put("path", PATH).put("kind", "FILE_CONTENT_KIND_IMAGE").put("size", "70")
                .put("hash", HASH).put("image", PNG).put("mimeType", "image/png");
        if (historical) result.put("turn", 2);
        return result;
    }

    private static void reject(SessionReplyImages.Ref ref, SessionReplyImages.Rpc rpc) throws Exception {
        try {
            SessionReplyImages.readVerified(SCOPE, RUN, ref, rpc);
            throw new AssertionError("unverified or out-of-scope image was accepted");
        } catch (IOException changed) {
            // This image is not offered to the gallery decoder.
        }
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
