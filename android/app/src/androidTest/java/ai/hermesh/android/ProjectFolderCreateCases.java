package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class ProjectFolderCreateCases {
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx";
    private static final String PARENT = "/code/fixture";
    private static final String CHILD = "/code/fixture/Git space";

    private record Request(String method, JSONObject fields, EnvironmentSettings.Result result) {}

    static void verifyNames() {
        require(ProjectFolderCreate.eligible(MACHINE, "C:\\code")
                        && ProjectFolderCreate.eligible(MACHINE, PARENT)
                        && !ProjectFolderCreate.eligible("machine label", PARENT)
                        && !ProjectFolderCreate.eligible(MACHINE, "~/not-canonical"),
                "Creation must be scoped to a selected machine and confirmed absolute parent");
        require(ProjectFolderCreate.validName("my project", false)
                        && ProjectFolderCreate.validName("项目", true)
                        && !ProjectFolderCreate.validName("../other", false)
                        && !ProjectFolderCreate.validName("child\\other", false)
                        && !ProjectFolderCreate.validName(".hidden", false)
                        && !ProjectFolderCreate.validName("line\nbreak", false)
                        && !ProjectFolderCreate.validName(new String(new char[86]).replace('\0', '汉'), false)
                        && !ProjectFolderCreate.validName("bad:name", true)
                        && !ProjectFolderCreate.validName("Con.txt", true)
                        && !ProjectFolderCreate.validName("Lpt².log", true)
                        && !ProjectFolderCreate.validName("dot.", true),
                "Use one portable folder name within the host byte limit");
        require("C:\\code\\child".equals(ProjectFolderCreate.childPath("C:\\code", "child", true))
                        && "C:\\child".equals(ProjectFolderCreate.childPath("C:\\", "child", true))
                        && "/code/work\\group/child".equals(ProjectFolderCreate.childPath("/code/work\\group", "child", false)),
                "The browser must use the selected host’s path separators");
    }

    static void verify(Instrumentation test, Activity activity) throws Exception {
        verifyNames();
        HermeshUi ui = new HermeshUi(activity);
        String addProject = ui.t("Add project", "添加项目");
        String newFolder = ui.t("New folder…", "新建目录…");
        String create = ui.t("Create", "创建");
        String git = ui.t("Git repository", "Git 仓库");
        String choose = ui.t("Choose this folder", "选择此目录");
        String cancel = activity.getString(android.R.string.cancel);
        String ok = activity.getString(android.R.string.ok);
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("machineName", "Folder fixture")
                .put("online", true).put("status", new JSONObject().put("platform", "linux")
                        .put("methods", new JSONArray().put("ApplySettings")));
        JSONObject parent = listing("~", PARENT), changed = listing("~", "/code/other"),
                child = listing("~/Git space", CHILD).put("repo", true);
        AtomicReference<Request> pending = new AtomicReference<>();
        EnvironmentSettings.Rpc rpc = (method, request, result) -> {
            require(("ListMachineFolders".equals(method) || "CreateMachineFolder".equals(method))
                            && pending.compareAndSet(null, new Request(method, request, result)),
                    "Browsing and creating a folder must not register a project automatically");
        };

        onMain(test, () -> EnvironmentSettings.show(activity, machine, null, rpc));
        onMain(test, () -> {
            click(addProject);
            require(find(newFolder, false) == null, "Read the selected parent before exposing the write action");
            respond(pending, "ListMachineFolders", "~", parent);
            click(newFolder);
            require(find(PARENT, true) != null && find(MACHINE, true) != null,
                    "The form displays the exact machine and parent before mutation");
            click(cancel);
        });
        onMain(test, () -> {
            require(pending.get() == null, "Cancel must not send any operation");
            click(newFolder);
            EditText input = input();
            input.setText("../other");
            click(create);
            require(input.getError() != null && pending.get() == null, "A traversal name must not reach the RPC");
            input.setText("Empty space");
            click(create);
            respond(pending, "ListMachineFolders", PARENT, changed);
            require(pending.get() == null && input.getError() != null, "A changed parent must not receive a write");
            click(create);
            respond(pending, "ListMachineFolders", PARENT, parent);
            Request request = take(pending, "CreateMachineFolder");
            require(request.fields.length() == 4 && PARENT.equals(request.fields.optString("parent"))
                            && "Empty space".equals(request.fields.optString("name")) && Boolean.FALSE.equals(request.fields.opt("gitInit")),
                    "A plain folder is a single explicit RPC with Git disabled");
            request.result.complete(null, "Already exists");
            require(pending.get() == null && "Already exists".contentEquals(input.getError())
                            && "Empty space".contentEquals(input.getText()),
                    "A host refusal preserves the form and does not retry");
            input.setText("Git space");
            View option = find(git, false);
            require(option instanceof RadioButton && option.isEnabled(), "Missing enabled Git repository option");
            RadioButton gitOption = (RadioButton) option;
            require(!gitOption.isChecked(), "The empty folder should be selected by default");
            gitOption.performClick();
            require(gitOption.isChecked(), "Clicking the Git repository option must select it");
            click(create);
            respond(pending, "ListMachineFolders", PARENT, parent);
            request = take(pending, "CreateMachineFolder");
            require(request.fields.length() == 4 && PARENT.equals(request.fields.optString("parent"))
                            && "Git space".equals(request.fields.optString("name")) && Boolean.TRUE.equals(request.fields.opt("gitInit")),
                    "Git initialization uses only the existing typed flag");
            request.result.complete(new JSONObject(), null);
            respond(pending, "ListMachineFolders", CHILD, child);
            require(find(CHILD, false) != null && find(choose, false) != null && pending.get() == null,
                    "Open only the machine-verified new directory and let the user choose it separately");
            click(cancel);
        });
        onMain(test, () -> click(ok));
    }

    private static JSONObject listing(String path, String full) throws Exception {
        return new JSONObject().put("path", path).put("fullPath", full);
    }

    private static Request take(AtomicReference<Request> pending, String method) {
        Request result = pending.getAndSet(null);
        require(result != null && method.equals(result.method) && MACHINE.equals(result.fields.optString("machineId")),
                "Expected " + method + " on the same selected machine");
        return result;
    }

    private static void respond(AtomicReference<Request> pending, String method, String path, JSONObject response) {
        Request read = take(pending, method);
        require(read.fields.length() == 2 && path.equals(read.fields.optString("path")), "Expected folder path " + path);
        read.result.complete(response, null);
    }

    private static View find(String label, boolean substring) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), label, substring);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, String label, boolean substring) {
        if (label == null ? view instanceof EditText
                : view instanceof TextView text && (substring ? text.getText().toString().contains(label)
                : label.contentEquals(text.getText()))) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), label, substring);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static EditText input() {
        View view = find(null, false);
        require(view instanceof EditText, "Missing folder name input");
        return (EditText) view;
    }

    private static void click(String label) {
        View view = find(label, false);
        require(view != null && view.performClick(), "Missing action: " + label);
    }

    private static void onMain(Instrumentation test, Runnable check) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                check.run();
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Project folder creation smoke failed", error.get());
        test.waitForIdleSync();
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
