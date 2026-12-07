package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.InetAddresses;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

/** Reviews one live browser card. Android can end it for manual handling, without taking any inputs. */
final class HerManualLogin {
    static final String REVIEW = "cards/mobile_manual_review", DECLINE = "cards/mobile_manual_decline";
    static final String ANDROID_REVIEW = "AndroidReviewHerBrowserManualDefer";
    static final String ANDROID_DECLINE = "AndroidDeferHerBrowserManual";
    private static final Pattern CARD = Pattern.compile("c_[a-z0-9]{10}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");

    interface Transport { Connection connect(HerReplyDraft.Target source, String card); }

    interface Connection {
        boolean current();
        void review(HerService.SettingsResult done);
        void decline(String digest, HerService.SettingsResult done);
    }

    record Candidate(String call, String card, Instant expires, boolean verifyOnly) {
        boolean live() {
            Instant now = Instant.now();
            return expires.isAfter(now) && !expires.isAfter(now.plusSeconds(360));
        }
    }

    private record Position(int index, JSONObject value) {}
    private record Decision(HerReplyDraft.Target source, String card) {}
    private record Offer(HerManualLoginCard.Review review, String digest) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final Runnable change;
    private final BiPredicate<HerReplyDraft.Target, Candidate> current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Decision> handled = new HashSet<>();
    private final Runnable expireRows;
    private Transport transport;
    private Flow flow;

    private final class Flow {
        final HerReplyDraft.Target source;
        final Candidate candidate;
        final Connection connection;
        final LinearLayout body;
        final AlertDialog dialog;
        Offer offer;
        boolean submitting;

        Flow(HerReplyDraft.Target source, Candidate candidate, Connection connection) {
            this.source = source;
            this.candidate = candidate;
            this.connection = connection;
            body = ui.column();
            ui.pad(body, 20, 8, 20, 12);
            dialog = new AlertDialog.Builder(activity).setTitle(candidate.verifyOnly
                            ? ui.t("Verification request", "验证请求") : ui.t("Sign-in request", "登录请求"))
                    .setView(ui.scroll(body)).setNegativeButton(android.R.string.cancel, null).create();
            dialog.setOnDismissListener(ignored -> {
                if (flow == this) flow = null;
            });
        }
    }

    HerManualLogin(Activity activity, HermeshUi ui, Transport transport,
                   BiPredicate<HerReplyDraft.Target, Candidate> current, Runnable change) {
        this.activity = activity;
        this.ui = ui;
        this.transport = transport;
        this.current = current;
        this.change = change;
        expireRows = change::run;
    }

    void setTransport(Transport replacement) {
        dismiss();
        transport = replacement;
    }

    void reset() {
        dismiss();
        handled.clear();
        main.removeCallbacks(expireRows);
    }

    void refresh(HerReplyDraft.Target selected, Instant nextExpiry) {
        handled.removeIf(decision -> !decision.source.equals(selected));
        if (flow != null && !valid(flow)) dismiss();
        main.removeCallbacks(expireRows);
        if (nextExpiry != null) {
            main.postDelayed(expireRows, Math.max(1, nextExpiry.toEpochMilli() - Instant.now().toEpochMilli() + 1));
        }
    }

    boolean handled(HerReplyDraft.Target source, Candidate candidate) {
        return source != null && handled.contains(new Decision(source, candidate.card));
    }

    void open(HerReplyDraft.Target source, Candidate candidate, String computer) {
        if (flow != null || activity.isFinishing() || activity.isDestroyed()
                || !current.test(source, candidate) || handled(source, candidate)) return;
        Connection connection = transport.connect(source, candidate.card);
        if (connection == null || !connection.current()) return;
        Flow attempt = new Flow(source, candidate, connection);
        flow = attempt;
        show(attempt, HerManualLoginCard.State.LOADING);
        attempt.dialog.show();
        connection.review((reply, error) -> {
            if (!valid(attempt)) return;
            attempt.offer = error == null ? offer(reply, source, candidate, computer) : null;
            show(attempt, attempt.offer == null ? HerManualLoginCard.State.FAILED : HerManualLoginCard.State.READY);
        });
    }

    private void submit(Flow attempt) {
        if (!valid(attempt) || attempt.submitting || attempt.offer == null) return;
        attempt.submitting = true;
        show(attempt, HerManualLoginCard.State.SUBMITTING);
        String digest = attempt.offer.digest;
        attempt.connection.decline(digest, (reply, error) -> {
            if (flow != attempt) return;
            if (!valid(attempt)) {
                dismiss();
                return;
            }
            if (error == null && reply != null && reply.length() == 5 && scope(reply, attempt.source, attempt.candidate)
                    && digest.equals(reply.opt("digest")) && Boolean.TRUE.equals(reply.opt("declined"))) {
                handled.add(new Decision(attempt.source, attempt.candidate.card));
                dismiss();
                change.run();
            } else show(attempt, HerManualLoginCard.State.FAILED);
        });
    }

    private void show(Flow attempt, HerManualLoginCard.State state) {
        attempt.body.removeAllViews();
        ui.add(attempt.body, HerManualLoginCard.create(activity, ui, state,
                attempt.offer == null ? null : attempt.offer.review, () -> submit(attempt)), MATCH, WRAP);
    }

    private boolean valid(Flow attempt) {
        return flow == attempt && attempt.dialog.isShowing() && attempt.connection.current()
                && current.test(attempt.source, attempt.candidate);
    }

    private void dismiss() {
        Flow previous = flow;
        flow = null;
        if (previous != null) previous.dialog.dismiss();
    }

    private static Offer offer(JSONObject reply, HerReplyDraft.Target source, Candidate candidate, String computer) {
        if (reply == null || reply.length() != 11 || !scope(reply, source, candidate) || !"fill".equals(reply.opt("mode"))
                || !"open".equals(reply.opt("state")) || !(reply.opt("verifyOnly") instanceof Boolean verify)
                || candidate.verifyOnly != verify || !candidate.expires.equals(timestamp(string(reply, "expiresAt")))) return null;
        String origin = string(reply, "origin"), host = string(reply, "host");
        String asked = string(reply, "askedBy"), digest = string(reply, "digest");
        if (!validOrigin(origin, host) || !("her".equals(asked) || "owner".equals(asked))
                || !DIGEST.matcher(digest).matches()) return null;
        HerManualLoginCard.Kind kind = verify ? HerManualLoginCard.Kind.VERIFY : HerManualLoginCard.Kind.SIGN_IN;
        return new Offer(new HerManualLoginCard.Review(kind, origin, computer, candidate.expires, "her".equals(asked)), digest);
    }

    private static boolean scope(JSONObject reply, HerReplyDraft.Target source, Candidate candidate) {
        return source.bot().equals(reply.opt("bot")) && source.session().equals(reply.opt("session"))
                && candidate.card.equals(reply.opt("card"));
    }

    private static boolean validOrigin(String origin, String host) {
        if (origin.isEmpty() || origin.length() > 512 || host.isEmpty()) return false;
        try {
            URI url = URI.create(origin);
            String name = url.getHost();
            return name != null && host.equalsIgnoreCase(url.getRawAuthority()) && url.getRawUserInfo() == null
                    && url.getRawPath().isEmpty() && url.getRawFragment() == null && url.getRawQuery() == null
                    && ("https".equals(url.getScheme()) || "http".equals(url.getScheme())
                    && ("localhost".equalsIgnoreCase(name)
                    || InetAddresses.parseNumericAddress(name.replace("[", "").replace("]", "")).isLoopbackAddress()));
        } catch (IllegalArgumentException ignored) { return false; }
    }

    static boolean advertised(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        boolean read = false, write = false;
        for (int i = 0; methods != null && i < methods.length(); i++) {
            read |= REVIEW.equals(methods.opt(i));
            write |= DECLINE.equals(methods.opt(i));
        }
        return read && write;
    }

    static boolean validCardId(String card) { return card != null && CARD.matcher(card).matches(); }
    static boolean validDigest(String digest) { return digest != null && DIGEST.matcher(digest).matches(); }

    /** Only a unique, later successful send_to_user receipt can offer a card. History alone cannot submit it. */
    static Map<String, Candidate> candidates(JSONArray entries, JSONObject states) {
        if (entries == null) return Map.of();
        Map<String, Position> calls = new HashMap<>(), results = new HashMap<>();
        Set<String> duplicate = new HashSet<>(), resolved = new HashSet<>(), duplicateCards = new HashSet<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            if ("tool_result".equals(entry.opt("type"))) {
                String call = string(entry, "call_id");
                if (!call.isEmpty() && results.putIfAbsent(call, new Position(i, entry.optJSONObject("result"))) != null) duplicate.add(call);
            } else if ("card_resolved".equals(entry.opt("type"))) {
                resolved.add(string(entry, "card_id"));
            } else if ("message".equals(entry.opt("type"))) {
                JSONObject message = entry.optJSONObject("message");
                if (message == null || !"assistant".equals(message.opt("role"))) continue;
                JSONArray blocks = message.optJSONArray("content");
                for (int j = 0; blocks != null && j < blocks.length(); j++) {
                    JSONObject block = blocks.optJSONObject(j);
                    if (block == null || !"tool_call".equals(block.opt("type"))) continue;
                    String id = string(block, "id");
                    if (!id.isEmpty() && id.length() <= 256 && calls.putIfAbsent(id, new Position(i, block)) != null) duplicate.add(id);
                }
            }
        }
        Map<String, Candidate> byCard = new HashMap<>();
        for (Map.Entry<String, Position> entry : calls.entrySet()) {
            String call = entry.getKey();
            Position result = results.get(call);
            if (duplicate.contains(call) || result == null || result.index <= entry.getValue().index) continue;
            Candidate candidate = candidate(call, entry.getValue().value, result.value);
            if (candidate != null && byCard.putIfAbsent(candidate.card, candidate) != null) duplicateCards.add(candidate.card);
        }
        Map<String, Candidate> byCall = new HashMap<>();
        for (Candidate candidate : byCard.values()) {
            Object state = states.opt(candidate.card);
            if (!duplicateCards.contains(candidate.card) && !resolved.contains(candidate.card)
                    && (state == null || "open".equals(state))) byCall.put(candidate.call, candidate);
        }
        return Map.copyOf(byCall);
    }

    private static Candidate candidate(String call, JSONObject part, JSONObject receipt) {
        JSONObject args = part.optJSONObject("arguments");
        if (receipt == null || !"send_to_user".equals(part.opt("name")) || !part.isNull("arguments_error")
                || !call.equals(receipt.opt("call_id")) || !"send_to_user".equals(receipt.opt("tool_name"))
                || !Boolean.FALSE.equals(receipt.opt("is_error")) || args == null || !"card".equals(args.opt("type"))) return null;
        JSONObject details = receipt.optJSONObject("details"), card = details == null ? null : details.optJSONObject("card");
        if (card == null || !"site_login".equals(card.opt("kind"))) return null;
        String id = string(card, "id");
        if (!validCardId(id) || !id.equals(args.opt("card"))) return null;
        Instant expires = timestamp(string(card, "expires_at"));
        JSONObject body = card.optJSONObject("body");
        if (expires == null || body == null || !"fill".equals(body.opt("mode"))) return null;
        JSONArray fields = body.optJSONArray("fields");
        if (fields == null || fields.length() < 1 || fields.length() > 3) return null;
        boolean verify = true;
        for (int i = 0; i < fields.length(); i++) {
            JSONObject field = fields.optJSONObject(i);
            String kind = field == null ? "" : string(field, "kind");
            if (!Set.of("email", "username", "password", "one_time_code").contains(kind)) return null;
            verify &= "one_time_code".equals(kind);
        }
        return new Candidate(call, id, expires, verify);
    }

    private static Instant timestamp(String value) {
        if (value.isEmpty() || value.length() > 64) return null;
        try { return OffsetDateTime.parse(value).toInstant(); }
        catch (DateTimeParseException ignored) { return null; }
    }

    private static String string(JSONObject object, String key) {
        return object.opt(key) instanceof String text ? text : "";
    }
}
