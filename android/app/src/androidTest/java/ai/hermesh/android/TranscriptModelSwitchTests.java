package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;

/** Renders server-shaped transcript events on an isolated Android dialog. */
final class TranscriptModelSwitchTests {
    static void check(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        TranscriptViews transcript = new TranscriptViews(ui);
        AtomicReference<AlertDialog> host = new AtomicReference<>();
        AtomicReference<TextView> model = new AtomicReference<>();
        AtomicReference<TextView> provider = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> {
                LinearLayout rows = ui.column();
                model.set((TextView) transcript.item(item("MODEL_SWITCH",
                        selection("scripted", "scripted-fast"), selection("scripted", "scripted-pro"))));
                provider.set((TextView) transcript.item(item("HANDOFF",
                        selection("scripted", "scripted-pro"), selection("second", " default "))));
                require(model.get() != null && provider.get() != null, "structured model and provider rows");
                rows.addView(model.get());
                rows.addView(provider.get());
                host.set(new AlertDialog.Builder(activity).setView(rows).show());
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(readOnly(model.get()) && "scripted-fast → scripted-pro".contentEquals(model.get().getText()),
                        "the same-provider switch shows the two models without repeating the provider");
                require(readOnly(provider.get()) && "scripted · scripted-pro → second".contentEquals(provider.get().getText()),
                        "the provider handoff identifies both providers and keeps default model fallback");
                require(ui.t("Switched from scripted · scripted-pro to second", "从 scripted · scripted-pro 切换到 second")
                                .contentEquals(provider.get().getContentDescription()),
                        "a screen reader announces the transition in order");
                JSONObject defaultModel = selection("scripted", "default");
                require(transcript.item(item("MODEL_SWITCH", defaultModel, selection("scripted", ""))) == null,
                        "default and empty models represent the same selection");
                require(transcript.item(item("HANDOFF", selection("", ""), selection("", ""))) == null,
                        "unstructured handoff text does not become a transition");
                require(transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_HANDOFF",
                        "text", "Private context", "toSelection", selection("scripted", "pro")))) == null,
                        "a handoff requires both structured endpoints");
                TextView clean = (TextView) transcript.item(item("HANDOFF", selection("a\nb\u202e", "same"),
                        selection("c", "same")));
                require("a b · same → c · same".contentEquals(clean.getText()),
                        "format characters cannot alter the displayed handoff label");
            });
        } finally {
            test.runOnMainSync(() -> { if (host.get() != null) host.get().dismiss(); });
        }
    }

    private static JSONObject selection(String provider, String model) {
        return new JSONObject(Map.of("instanceId", provider, "model", model, "options",
                Map.of("effort", Map.of("stringValue", "Sensitive unrelated option"))));
    }

    private static JSONObject item(String kind, JSONObject from, JSONObject to) {
        return new JSONObject(Map.of("kind", "TURN_ITEM_KIND_" + kind, "status", "completed",
                "fromSelection", from, "toSelection", to, "text", "Private summarized history",
                "handoffStrategy", "Unrelated handoff payload"));
    }

    private static boolean readOnly(TextView row) {
        return row.isShown() && !row.isClickable() && !row.isTextSelectable() && row.getUrls().length == 0;
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
