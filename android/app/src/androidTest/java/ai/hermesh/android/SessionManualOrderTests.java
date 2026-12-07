package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static ai.hermesh.android.SessionManualOrder.Group.ACTIVE;
import static ai.hermesh.android.SessionManualOrder.Group.PINNED;

final class SessionManualOrderTests {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "o_bbbbbbbbbbbbbbbbbbbbbbbb";

    static void verify(Context context) {
        String name = "session-manual-order-test-" + UUID.randomUUID();
        SharedPreferences prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE);
        try {
            SessionManualOrder order = new SessionManualOrder(prefs);
            require(order.move(OWNER, ACTIVE, List.of("a", "hidden", "c", "b"), "c", "b", true),
                    "Initial move inserts after the exact anchor");
            require(order.move(OWNER, ACTIVE, List.of("a", "b", "c"), "a", "b", true),
                    "Second move addresses only the parents in the shown section");
            require(!order.move(OWNER, ACTIVE, List.of("a", "b"), "a", "hidden", true)
                            && !order.move(OWNER, ACTIVE, List.of("a", "b", "b"), "a", "b", true)
                            && !order.move(OWNER, ACTIVE, List.of("a", "b"), "a", null, true),
                    "Hidden, duplicate or invalid anchors cannot change the remembered order");

            order = new SessionManualOrder(context.getSharedPreferences(name, Context.MODE_PRIVATE));
            require(order.load(OWNER, ACTIVE).equals(List.of("b", "hidden", "a", "c")),
                    "Reopening preserves both the manual move and the hidden ID's slot");
            List<Row> timeline = new ArrayList<>(List.of(new Row("c", true), new Row("fresh", true),
                    new Row("hidden", true), new Row("a", true), new Row("child", false), new Row("b", true)));
            SessionManualOrder.apply(timeline, order.load(OWNER, ACTIVE), Row::id, Row::parent);
            require(timeline.stream().map(Row::id).collect(Collectors.toList())
                            .equals(List.of("b", "fresh", "hidden", "a", "child", "c")),
                    "New or ineligible rows keep their chronological slots while manual order applies");
            List<Row> separated = new ArrayList<>(List.of(new Row("c", true), new Row("hidden", false),
                    new Row("b", true), new Row("a", true)));
            SessionManualOrder.apply(separated, order.load(OWNER, ACTIVE), Row::id, Row::parent);
            require(separated.stream().map(Row::id).collect(Collectors.toList()).equals(List.of("b", "hidden", "a", "c")),
                    "A formerly top-level row keeps its normal slot if it is now a child");

            require(order.load(OTHER, ACTIVE).isEmpty() && order.load(OWNER, PINNED).isEmpty(),
                    "Different workspaces and the pinned section do not inherit active ordering");
            require(order.setPinned(OWNER, List.of("old1", "old2"), "pin1", true)
                            && order.setPinned(OWNER, List.of("pin1", "old1"), "pin2", true),
                    "Each newly pinned parent moves ahead of the previously pinned section");
            require(order.load(OWNER, PINNED).equals(List.of("pin2", "pin1", "old1", "old2")),
                    "A new pin retains the unseen previously pinned parent");
            require(order.setPinned(OWNER, List.of(), "pin1", false)
                            && order.load(OWNER, PINNED).equals(List.of("pin2", "old1", "old2"))
                            && !order.load(OWNER, ACTIVE).isEmpty(),
                    "Unpin removes only the exact pinned row");
            require(order.setPinned(OTHER, List.of(), "pin1", true), "Store an independent workspace order");
            require(order.reset(OWNER, ACTIVE) && order.load(OWNER, ACTIVE).isEmpty()
                            && !order.load(OWNER, PINNED).isEmpty(),
                    "Reset restores only the requested section");
            require(order.eraseWorkspace(OWNER) && order.load(OWNER, PINNED).isEmpty()
                            && order.load(OTHER, PINNED).equals(List.of("pin1")),
                    "Erasing a workspace leaves another workspace's order intact");
        } finally {
            context.deleteSharedPreferences(name);
        }
    }

    private record Row(String id, boolean parent) {}

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
