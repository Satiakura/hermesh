package ai.hermesh.android;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** One foreground view of one pending Her browser approval. */
final class HerLiveBrowserTransport implements HerLiveBrowser.Transport {
    private static final ExecutorService IO = Executors.newCachedThreadPool();
    private static final int MAX_PACKET_BYTES = 4_000_000;
    private static final String UNAVAILABLE = "unavailable";
    private static final long CLOSED = -1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HerLiveBrowser.Target target;
    private final byte[] request;
    private final Consumer<JSONObject> frame;
    private final Runnable ended;
    // Zero before open, positive while streaming, and ~handle while awaiting a stop acknowledgement.
    private final AtomicLong stream = new AtomicLong();
    private final AtomicReference<JSONObject> pendingFrame = new AtomicReference<>();
    private boolean started;
    private String resolvedTab = "";

    HerLiveBrowserTransport(JSONObject scope, HerLiveBrowser.Target target,
                            Consumer<JSONObject> frame, Runnable ended) {
        this.target = target;
        this.request = request(scope, target);
        this.frame = frame;
        this.ended = ended;
    }

    @Override public void call(String method, JSONObject params, HerLiveBrowser.Result complete) {
        String tab = "browser/live_start".equals(method) ? target.tab() : resolvedTab;
        if (params == null || !target.session().equals(text(params, "session_id"))
                || !tab.equals(text(params, "tab")) || stream.get() == CLOSED) {
            complete.complete(null, UNAVAILABLE);
            return;
        }
        switch (method) {
            case "browser/live_start" -> {
                if (started || request == null) {
                    complete.complete(null, UNAVAILABLE);
                    return;
                }
                started = true;
                IO.execute(() -> read(complete));
            }
            case "browser/live_input" -> {
                long handle = stream.get();
                JSONObject event = params.optJSONObject("event");
                if (handle <= 0 || resolvedTab.isEmpty() || event == null) {
                    complete.complete(null, UNAVAILABLE);
                    return;
                }
                byte[] body = encode(HerService.fields("handle", handle, "event", event));
                IO.execute(() -> input(handle, body, complete));
            }
            case "browser/live_stop" -> {
                long handle = stream.get();
                if (handle <= 0 || resolvedTab.isEmpty() || !stream.compareAndSet(handle, ~handle)) {
                    complete.complete(null, UNAVAILABLE);
                    return;
                }
                pendingFrame.set(null);
                IO.execute(() -> stop(handle, complete));
            }
            default -> complete.complete(null, UNAVAILABLE);
        }
    }

    private void read(HerLiveBrowser.Result complete) {
        long handle = 0;
        boolean published = false;
        boolean opened = false;
        try {
            handle = NativeCore.openStream("android_her_live_browser", request);
            if (handle <= 0 || !stream.compareAndSet(0, handle)) return;
            published = true;
            long active = handle;
            String tab = "";
            while (stream.get() == active) {
                byte[] packet = NativeCore.nextFrame(active);
                if (stream.get() != active || packet == null || packet.length > MAX_PACKET_BYTES) break;
                JSONObject payload = parse(packet);
                String actualTab = text(payload, "tab");
                String type = text(payload, "type");
                if (!target.session().equals(text(payload, "session_id")) || actualTab.isEmpty()) break;
                if (!opened) {
                    if (!"opened".equals(type) || !target.tab().isEmpty() && !target.tab().equals(actualTab)) break;
                    tab = actualTab;
                    opened = true;
                    main.post(() -> {
                        if (stream.get() == active) {
                            resolvedTab = actualTab;
                            complete.complete(payload, null);
                        }
                    });
                } else {
                    if (!"frame".equals(type) || !tab.equals(actualTab)) break;
                    if (pendingFrame.getAndSet(payload) == null) {
                        main.post(() -> {
                            JSONObject image = pendingFrame.getAndSet(null);
                            if (image != null && stream.get() == active) frame.accept(image);
                        });
                    }
                }
            }
        } catch (NativeCore.RpcException | JSONException ignored) {
            // The approval may have expired, changed, or lost its connection.
        } finally {
            // If Stop or Cancel owns the handle now, it controls release and completion.
            if (!published || stream.compareAndSet(handle, 0)) {
                if (handle > 0) NativeCore.closeStream(handle);
                main.post(() -> {
                    if (stream.get() == CLOSED) return;
                    boolean wasOpened = !resolvedTab.isEmpty();
                    close();
                    if (wasOpened) ended.run();
                    else complete.complete(null, UNAVAILABLE);
                });
            }
        }
    }

    private void input(long handle, byte[] body, HerLiveBrowser.Result complete) {
        if (stream.get() != handle) return;
        JSONObject answer = acknowledge("AndroidHerLiveBrowserInput", body, 5_000);
        main.post(() -> {
            if (stream.get() == handle) complete.complete(answer, answer == null ? UNAVAILABLE : null);
        });
    }

    private void stop(long handle, HerLiveBrowser.Result complete) {
        if (stream.get() != ~handle) return;
        byte[] body = encode(HerService.fields("handle", handle));
        JSONObject answer = acknowledge("AndroidHerLiveBrowserStop", body, 6_000);
        main.post(() -> {
            if (!stream.compareAndSet(~handle, CLOSED)) return;
            pendingFrame.set(null);
            NativeCore.closeStream(handle);
            complete.complete(answer, answer == null ? UNAVAILABLE : null);
        });
    }

    private static JSONObject acknowledge(String method, byte[] body, int timeout) {
        try {
            JSONObject result = parse(NativeCore.unary(method, body, timeout));
            return result.length() == 0 ? result : null;
        } catch (NativeCore.RpcException | JSONException ignored) {
            return null;
        }
    }

    @Override public void close() {
        long handle = stream.getAndSet(CLOSED);
        pendingFrame.set(null);
        if (handle < CLOSED) handle = ~handle;
        // JNI removes the handle and cancels it; the reader finishes independently.
        if (handle > 0) NativeCore.closeStream(handle);
    }

    private static byte[] request(JSONObject scope, HerLiveBrowser.Target target) {
        if (scope == null || target.session().isEmpty() || !target.session().equals(text(scope, "session"))
                || !target.tab().equals(text(scope, "tab"))) return null;
        JSONObject request = new JSONObject();
        try {
            for (String key : new String[]{"owner", "device", "machine", "bot", "session", "connection", "approval"}) {
                String value = text(scope, key);
                if (value.isEmpty()) return null;
                request.put(key, value);
            }
            String agent = text(scope, "agent");
            if (!agent.isEmpty()) request.put("agent", agent);
            if (!target.tab().isEmpty()) request.put("tab", target.tab());
        } catch (JSONException ignored) {
            return null;
        }
        return encode(request);
    }

    private static String text(JSONObject json, String key) {
        return json.opt(key) instanceof String value ? value : "";
    }

    private static JSONObject parse(byte[] json) throws JSONException {
        if (json == null) throw new JSONException("Missing browser response");
        return new JSONObject(new String(json, StandardCharsets.UTF_8));
    }

    private static byte[] encode(JSONObject json) {
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }
}
