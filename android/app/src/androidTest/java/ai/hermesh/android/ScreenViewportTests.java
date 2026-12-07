package ai.hermesh.android;

final class ScreenViewportTests {
    public static void main(String[] args) { run(); }

    static void run() {
        ScreenViewport.Geometry viewport = new ScreenViewport.Geometry();
        require(!viewport.hit(0, 0), "no input coordinate until a picture and a frame are known");
        viewport.layout(393, 752);
        viewport.content(1920, 1200);
        near(viewport.scaledW(), 393, "portrait picture fits the full width");
        near(viewport.frameY(.5f), 376, "fitted video is centered");
        require(!viewport.hit(180, viewport.y - 1) && !viewport.hit(180, viewport.bottom() + 1),
                "letterbox does not reach host");
        require(!viewport.follow(.999f, .999f, 36) && viewport.fitted, "fit does not move under cursor follow");

        // Overscroll a remote toolbar as far as the safe center and pinch directly on it.
        viewport.pan(0, -2_000);
        near(viewport.bottom(), 376, "the entire remote bottom edge can reach the center");
        require(!viewport.hit(190, 377), "a fresh blank-area tap cannot become a remote click");
        near(viewport.videoY(377), (1200f - 1) / 1200f, "an active drag clamps at the last remote pixel");
        viewport.pan(0, 0);
        require(!viewport.follow(.5f, .98f, 36), "follow does not snap a panned toolbar back");
        float targetX = viewport.frameX(.5f), targetY = viewport.frameY(.975f);
        viewport.pinch(targetX, targetY, targetX, targetY, 3);
        near(viewport.frameX(.5f), targetX, "pinch keeps the captured x under the fingertips");
        near(viewport.frameY(.975f), targetY, "pinch keeps the captured y under the fingertips");
        viewport.pinch(targetX, targetY, targetX + 20, targetY - 16, 1.5f);
        require(viewport.hit(targetX + 20, targetY - 16), "moving pinch still hits its chosen toolbar pixel");
        near(viewport.videoX(targetX + 20), .5f, "inverse projection follows pinch x");
        near(viewport.videoY(targetY - 16), .975f, "inverse projection follows pinch y");
        require(!viewport.hit(viewport.x - 1, targetY - 16), "cropped content outside the view cannot receive taps");

        float centerX = viewport.videoX(393 / 2f), centerY = viewport.videoY(752 / 2f);
        viewport.layout(734, 372);
        near(viewport.videoX(734 / 2f), centerX, "rotation preserves the image point under the center");
        near(viewport.videoY(372 / 2f), centerY, "rotation preserves the image point under the center vertically");
        viewport.layout(734, 215);
        near(viewport.videoX(734 / 2f), centerX, "keyboard resize preserves center x");
        near(viewport.videoY(215 / 2f), centerY, "keyboard resize preserves center y");
        require(!viewport.fitted && !viewport.layout(734, 215), "unchanged layout never resets user zoom");

        for (int dx : new int[]{-10_000, 10_000}) {
            for (int dy : new int[]{-10_000, 10_000}) {
                viewport.pan(dx, dy);
                require(viewport.x <= 367 && viewport.right() >= 367
                                && viewport.y <= 107.5f && viewport.bottom() >= 107.5f,
                        "extreme pans cannot lose the entire image");
            }
        }

        viewport.reset();
        require(viewport.fitted, "Fit clears the transformed state");
        near(viewport.scaledH(), 215, "Fit makes the whole remote picture visible again");
        viewport.pinch(367, 107.5f, 367, 107.5f, 3);
        require(viewport.follow(.99f, .5f, 36) && viewport.frameX(.99f) < 734,
                "a pointer near a clipped right edge reveals the remote content");
        viewport.pinch(367, 107.5f, 367, 107.5f, 10_000);
        near(viewport.scale, Math.max(viewport.minScale * 6, 1.5f), "zoom has a finite upper bound");
        viewport.pinch(367, 107.5f, 367, 107.5f, .0001f);
        near(viewport.scale, viewport.minScale, "zoom cannot shrink below fit");
        viewport.content(1200, 1920);
        require(viewport.fitted && viewport.hit(367, 107.5f), "new video dimensions start fitted again");
        viewport.content(0, 0);
        require(!viewport.ready() && !viewport.hit(367, 107.5f), "video loss invalidates input projection");
    }

    private static void near(float actual, float expected, String message) {
        require(Math.abs(actual - expected) < .002f, message + ": expected " + expected + ", got " + actual);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
