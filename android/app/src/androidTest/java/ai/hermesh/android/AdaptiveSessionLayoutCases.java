package ai.hermesh.android;

import android.app.Activity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

final class AdaptiveSessionLayoutCases {
    static void verify(Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        LinearLayout list = ui.column();
        LinearLayout conversation = ui.column();
        EditText drafts = ui.input("Fixture draft", true);
        drafts.setText("Keep this draft during resize");
        conversation.addView(drafts);
        AdaptiveSessionLayout active = new AdaptiveSessionLayout(activity, list, conversation, true);

        resize(active, ui.dp(411), ui.dp(732));
        require(list.getVisibility() == View.GONE && conversation.getWidth() == active.getWidth(),
                "A narrow conversation did not fill the window.");
        resize(active, ui.dp(960), ui.dp(740));
        require(active.isExpanded() && list.getVisibility() == View.VISIBLE && list.getWidth() >= ui.dp(300)
                && conversation.getWidth() > list.getWidth(),
                "An expanded window did not show both list and conversation.");
        resize(active, ui.dp(500), ui.dp(620));
        require(!active.isExpanded() && list.getVisibility() == View.GONE
                && conversation.getChildAt(0) == drafts
                && "Keep this draft during resize".contentEquals(drafts.getText()),
                "Returning to a narrow window replaced the active composer.");

        View sessions = ui.column();
        View explanation = ui.column();
        AdaptiveSessionLayout noSelection = new AdaptiveSessionLayout(activity, sessions, explanation, false);
        resize(noSelection, ui.dp(400), ui.dp(740));
        require(sessions.getWidth() == noSelection.getWidth() && explanation.getVisibility() == View.GONE,
                "Before selecting a session the list should fill a narrow screen.");
        resize(noSelection, ui.dp(880), ui.dp(740));
        require(sessions.getVisibility() == View.VISIBLE && explanation.getVisibility() == View.VISIBLE,
                "An expanded session list should show its detail placeholder.");
    }

    private static void resize(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private static void require(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }
}
