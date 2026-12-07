package ai.hermesh.android;

import android.widget.EditText;
import android.widget.LinearLayout;
import java.util.function.Consumer;

/** The two actions offered only for a verified, refused plain-text message. */
final class HerTextRecovery {
    private HerTextRecovery() {}

    static LinearLayout actions(HermeshUi ui, HerService.TextRefusal message,
                                Consumer<HerService.TextRefusal> retry, Consumer<HerService.TextRefusal> edit) {
        LinearLayout actions = ui.row();
        ui.flex(actions, ui.action(ui.t("Try again", "再试一次"), false, () -> retry.accept(message)));
        ui.space(actions, 8);
        ui.flex(actions, ui.action(ui.t("Edit", "编辑"), false, () -> edit.accept(message)));
        return actions;
    }

    static void restore(EditText composer, String refused) {
        String draft = composer.getText().toString();
        composer.setText(draft.isEmpty() ? refused : refused + "\n" + draft);
        composer.setSelection(composer.length());
        composer.requestFocus();
    }
}
