package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.journeyapps.barcodescanner.CameraPreview;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;
import com.journeyapps.barcodescanner.DefaultDecoderFactory;
import java.util.Collections;

/** Reads an invitation or an approval code locally, according to the user's chosen flow. */
public final class QrScanActivity extends Activity {
    static final String EXTRA_INVITE = "ai.hermesh.android.extra.QR_INVITE";
    static final String EXTRA_APPROVAL_MODE = "ai.hermesh.android.extra.QR_APPROVAL_MODE";
    static final String EXTRA_APPROVAL_CODE = "ai.hermesh.android.extra.QR_APPROVAL_CODE";
    static final int RESULT_PASTE = RESULT_FIRST_USER;
    static final int RESULT_GUIDE = RESULT_FIRST_USER + 1;
    private static final int CAMERA_PERMISSION_REQUEST = 1;

    private HermeshUi ui;
    private DecoratedBarcodeView scanner;
    private TextView cameraStatus, cameraAction;
    private boolean hasCamera, asked, resumed, scanning, approval;

    @Override protected void onCreate(Bundle state) {
        Appearance.apply(this, Appearance.saved(this));
        super.onCreate(state);
        ui = new HermeshUi(this);
        asked = state != null && state.getBoolean("asked");
        approval = getIntent().getBooleanExtra(EXTRA_APPROVAL_MODE, false);
        hasCamera = getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY);
        LinearLayout root = OnboardingPage.mount(this, ui, approval
                ? ui.t("Scan a pairing code", "扫描配对二维码") : ui.t("Scan an invitation", "扫描邀请二维码"));
        LinearLayout body = ui.column();
        ui.pad(body, 18, 2, 18, 12);
        TextView directions = ui.text(approval ? ui.t(
                "Scan the QR code shown by the computer or agent requesting access. Review the request before approving.",
                "扫描请求连接的电脑或智能体显示的二维码。请先查看请求，再决定是否批准。") : ui.t(
                "On a trusted computer, open Hermesh and choose Add a Device. Point your camera at the QR code.",
                "在可信电脑上打开 Hermesh 并选择「添加设备」，然后用手机对准二维码。"), 15, MUTED, false);
        ui.add(body, directions, MATCH, WRAP);
        ui.space(body, 12);

        FrameLayout preview = new FrameLayout(this);
        preview.setBackground(ui.shape(DARK, 16, 0));
        preview.setClipToOutline(true);
        scanner = new DecoratedBarcodeView(this);
        scanner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        scanner.setStatusText("");
        scanner.setDecoderFactory(new DefaultDecoderFactory(Collections.singleton(BarcodeFormat.QR_CODE)));
        scanner.decodeContinuous(result -> acceptBarcode(result.getText()));
        scanner.getBarcodeView().addStateListener(new CameraPreview.StateListener() {
            @Override public void previewSized() {}
            @Override public void previewStarted() {}
            @Override public void previewStopped() {}
            @Override public void cameraClosed() {}
            @Override public void cameraError(Exception error) {
                if (!resumed || !scanning) return;
                scanning = false;
                scanner.setVisibility(View.INVISIBLE);
                showStatus(approval ? ui.t("The camera is unavailable. Try again or enter the pairing code.",
                        "无法使用相机。请重试，或直接输入配对码。") : ui.t("The camera is unavailable. Try again or paste an invitation.",
                        "无法使用相机。请重试，或粘贴邀请链接。"), true, true);
            }
        });
        preview.addView(scanner, new FrameLayout.LayoutParams(MATCH, MATCH));
        scanner.setVisibility(View.INVISIBLE);
        ui.flex(body, preview);

        ui.space(body, 9);
        cameraStatus = ui.text("", 13, MUTED, false);
        cameraStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(body, cameraStatus, MATCH, WRAP);
        cameraAction = ui.action(ui.t("Allow camera access", "允许使用相机"), true, this::enableCamera);
        ui.add(body, cameraAction, MATCH, WRAP);
        ui.space(body, 6);
        LinearLayout routes = ui.row();
        routes.setGravity(Gravity.BOTTOM);
        ui.flex(routes, ui.action(approval ? ui.t("Enter the pairing code instead", "改为输入配对码")
                : ui.t("Paste an invitation", "粘贴邀请链接"), false, () -> finishWith(RESULT_PASTE)));
        if (!approval) {
            ui.space(routes, 8);
            ui.flex(routes, ui.action(ui.t("Computer setup guide", "电脑端安装指南"), false, () -> finishWith(RESULT_GUIDE)));
        }
        ui.add(body, routes, MATCH, WRAP);
        ui.flex(root, body);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (!hasCamera) {
            showStatus(approval ? ui.t("This device has no camera. Enter the pairing code to continue.",
                    "此设备没有相机。请输入配对码继续。") : ui.t("This device has no camera. Paste an invitation to continue.",
                    "此设备没有相机。请粘贴邀请链接继续。"), false, false);
        } else if (cameraGranted()) {
            startScan();
        } else {
            showPermissionStatus();
            if (!asked) askPermission();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        scanning = false;
        scanner.pause();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("asked", asked);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] choices) {
        super.onRequestPermissionsResult(requestCode, permissions, choices);
        if (resumed && requestCode == CAMERA_PERMISSION_REQUEST) {
            if (cameraGranted()) startScan();
            else showPermissionStatus();
        }
    }

    private boolean cameraGranted() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void startScan() {
        if (scanning) return;
        showStatus("", false, false);
        scanning = true;
        scanner.setVisibility(View.VISIBLE);
        scanner.resume();
    }

    private void showPermissionStatus() {
        showStatus(approval ? ui.t("Allow camera access to scan, or enter the pairing code.",
                "请允许使用相机扫码，或直接输入配对码。") : ui.t("Camera access is needed to scan QR codes. You can also paste an invitation.",
                "扫描二维码需要相机权限。你也可以直接粘贴邀请链接。"), true, false);
    }

    private void showStatus(String message, boolean button, boolean retry) {
        if (!message.contentEquals(cameraStatus.getText())) cameraStatus.setText(message);
        cameraStatus.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        cameraAction.setText(retry ? ui.t("Try camera again", "重试相机") : ui.t("Allow camera access", "允许使用相机"));
        cameraAction.setVisibility(button ? View.VISIBLE : View.GONE);
    }

    private void enableCamera() {
        if (cameraGranted()) {
            startScan();
        } else if (asked && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } else {
            askPermission();
        }
    }

    private void askPermission() {
        asked = true;
        requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_PERMISSION_REQUEST);
    }

    private void finishWith(int result) {
        setResult(result);
        finish();
    }

    void acceptBarcode(String text) {
        if (!resumed || !scanning || isFinishing()) return;
        String code = approval ? PairingApprovalScan.code(text) : null;
        if (code != null) {
            setResult(RESULT_OK, new Intent().putExtra(EXTRA_APPROVAL_CODE, code));
            finish();
        } else if (!approval && isInvitation(text)) {
            setResult(RESULT_OK, new Intent().putExtra(EXTRA_INVITE, text.trim()));
            finish();
        } else {
            showStatus(approval ? ui.t("This QR code does not contain a Hermesh pairing code.",
                    "此二维码不包含 Hermesh 配对码。") : ui.t(
                    "This QR code is not a Hermesh invitation. Try the code shown in Hermesh.",
                    "这不是 Hermesh 邀请二维码。请扫描 Hermesh 中显示的二维码。"), false, false);
        }
    }

    static boolean isInvitation(String text) {
        if (text == null || text.length() > 4096) return false;
        try {
            PairingAddress.parse(text);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
