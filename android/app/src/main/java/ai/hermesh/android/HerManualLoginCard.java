package ai.hermesh.android;

import android.app.Activity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** A review of Her's verified sign-in or verification request. No browser or credential input. */
final class HerManualLoginCard {
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+");

    enum Kind { SIGN_IN, VERIFY }
    enum State { LOADING, READY, SUBMITTING, FAILED, UNAVAILABLE }

    record Review(Kind kind, String origin, String label, Instant expiresAt, boolean askedByHer) {
        Review(Kind kind, String origin, String label, Instant expiresAt) {
            this(kind, origin, label, expiresAt, false);
        }
    }

    private HerManualLoginCard() {}

    static View create(Activity activity, HermeshUi ui, State state, Review review, Runnable continueManually) {
        LinearLayout card = ui.card(SURFACE, FAINT, 12);
        LinearLayout head = ui.row();
        ui.add(head, ui.icon("shield", null, MUTED, LIGHT, null), 34, 34);
        ui.space(head, 9);
        boolean verify = review != null && review.kind() == Kind.VERIFY;
        ui.flex(head, ui.title(verify ? ui.t("Verification request", "验证请求")
                : ui.t("Sign-in request", "登录请求"), 15));
        ui.add(card, head, MATCH, WRAP);

        URI origin = state == State.READY && review != null ? displayOrigin(review.origin()) : null;
        if (origin == null || review.kind() == null || expired(review)) {
            String detail = switch (state) {
                case LOADING -> ui.t("Checking this sign-in request…", "正在核验此登录请求…");
                case SUBMITTING -> ui.t("Switching to manual entry…", "正在切换为手动操作…");
                case FAILED -> ui.t("Could not confirm this request. Check it on the execution computer.",
                        "无法确认此请求。请在运行任务的电脑上查看。");
                case READY, UNAVAILABLE -> unavailable(ui);
            };
            TextView status = text(card, ui, detail, state == State.FAILED ? AMBER : MUTED);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            return card;
        }

        // Only the verified origin appears here; never a page title, path or requested field.
        text(card, ui, review.origin(), INK).setTextDirection(View.TEXT_DIRECTION_LTR);
        String label = computerLabel(review.label());
        if (!label.isEmpty()) text(card, ui, ui.t("Computer: " + label, "电脑：" + label), MUTED);
        if (review.askedByHer()) text(card, ui, ui.t("Her initiated this request.", "这项请求由 Her 发起。"), AMBER);
        String expiry = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                .withLocale(activity.getResources().getConfiguration().getLocales().get(0))
                .withZone(ZoneId.systemDefault()).format(review.expiresAt());
        text(card, ui, ui.t("Expires: " + expiry, "到期时间：" + expiry), MUTED);
        TextView explanatory = text(card, ui, verify
                ? ui.t("This dismisses Her’s request so you can verify manually on the computer.",
                        "这会关闭 Her 的请求，让你在电脑上自行验证。")
                : ui.t("This dismisses Her’s request so you can sign in manually on the computer.",
                        "这会关闭 Her 的请求，让你在电脑上自行登录。"), MUTED);
        text(card, ui, ui.t("Hermesh won’t open a page or send credentials.", "Hermesh 不会打开页面或发送凭据。"), MUTED);

        if (continueManually != null) {
            String action = verify ? ui.t("Verify Manually", "手动验证") : ui.t("Sign In Manually", "手动登录");
            TextView button = ui.action(action, false, null);
            button.setOnClickListener(v -> {
                if (!button.isEnabled() || !card.isAttachedToWindow() || !card.isShown()
                        || activity.isFinishing() || activity.isDestroyed()) return;
                button.setEnabled(false);
                if (expired(review)) explanatory.setText(unavailable(ui));
                else continueManually.run();
            });
            ui.space(card, 9);
            ui.add(card, button, MATCH, WRAP);
        }
        return card;
    }

    private static TextView text(LinearLayout card, HermeshUi ui, String value, int color) {
        ui.space(card, 6);
        TextView text = ui.text(value, 14, color, false);
        ui.add(card, text, MATCH, WRAP);
        return text;
    }

    private static String unavailable(HermeshUi ui) {
        return ui.t("This sign-in request is no longer available.", "此登录请求已不可用。");
    }

    private static URI displayOrigin(String value) {
        if (value == null || value.length() > 320) return null;
        try {
            URI origin = new URI(value);
            return ("https".equals(origin.getScheme()) || "http".equals(origin.getScheme()))
                    && origin.getHost() != null && origin.getRawUserInfo() == null
                    && origin.getRawQuery() == null && origin.getRawFragment() == null
                    && "".equals(origin.getRawPath()) && origin.getPort() != 0 && origin.getPort() <= 65535
                    ? origin : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static boolean expired(Review review) {
        return review.expiresAt() == null || !review.expiresAt().isAfter(Instant.now());
    }

    private static String computerLabel(String name) {
        if (name == null) return "";
        String label = CONTROLS.matcher(name).replaceAll(" ").trim();
        int length = Math.min(100, label.codePointCount(0, label.length()));
        return label.substring(0, label.offsetByCodePoints(0, length));
    }
}
