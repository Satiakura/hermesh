# Hermesh for Android

Hermesh for Android is a trusted-device client for Android 12 and newer on
`arm64-v8a`. It connects to an existing Hermesh workspace. Coding agents and
projects live on your execution machines. The Android app calls the same Go
owner core as the iPhone app directly in its process. The core handles the
relay, end-to-end encryption, offline outbox, and local replica. Android
Keystore holds the device's non-exportable P-256 signing key.

## Connect your phone

1. Set a PIN, pattern, or password for the Android profile where Hermesh runs.
   If Android does not report a secure lock, tap **Open Android security settings**
   on the welcome screen.
2. In Hermesh on an existing trusted device, open **Add a Device**.
   Scan the QR code in the Android app, open the `hermesh://invite` link
   or the official `https://hermesh.io/j#…` link when the domain is associated,
   or use **More options → Join an existing workspace** to paste the invitation
   or workspace connection address (`relay.example.com/o_…`). You can also choose **Sign in with account**
   to use the hosted Hermesh service in your browser.
3. Follow the Android authentication prompt, approve the request on the
   existing device, and enter its two-digit code if asked. For a new
   self-hosted relay, choose **More options → Use your own server…**
   and enter its claim code.
   Use HTTPS for online relays; explicit `http://` is for trusted LAN testing.

Open the side menu to start or search sessions, switch to Her, open pinned
or grouped sessions, and manage machines and settings. From Android you can read
transcripts, send follow-ups, answer questions, review plans and tool requests,
and interrupt, rename, pin, archive or delete a session. The app also shows
workspace changes, work totals, machine and relay diagnostics, trusted devices,
and pending machine, device and agent pairing requests. Generate a one-time invitation
under **Settings → Add a trusted device**. Tap another trusted device to revoke its access.
In an active workspace, **Settings → Scan a pairing code** finds the request shown
on the requesting computer or agent. Check the request on the review screen before approving it.
You can hide an exact pending computer, device, or agent request from this phone's
list for now. Open its link or enter its code again to bring the review back.
Use **Agent access and MCP** to review pairing, renew or revoke grants, and manage
the relay's MCP setting. For an existing wake configuration, built-in history
shows recent attempts. With a relay that supports exact wake actions, you can
stop the selected configuration or wake that agent or bot once.

Use **Machines → Add a machine** for setup and pairing instructions on Mac,
Windows, or Linux. Under **Machines**, open an environment to rename it, pause or resume new tasks,
manage projects, view its Git worktree usage and policy, or set defaults for
installed coding agents. In a session, **Browse session files** opens
current and checkpoint files and can save a copy through Android's file picker.
Open **Queued messages** to edit, reorder, combine or steer supported queued messages, or resume the queue.
Attach files and pictures to a new or existing coding session when its agent supports them.
When a machine goes offline, its previously loaded agent catalog can be used
to queue a new supervised session. The same queued session opens when the
machine reconnects. If the phone could not confirm whether a request was
received, use **Retry same start** to check or resend that exact request.
To quote an earlier message, select its text and choose **Reply** or **Mark**.
Session lists and **Session info** show Git status and pull request details
reported by the execution machine. Eligible visible sessions refresh while
the app is in use. Pull down from the top of the session list or use
**Refresh Git status** to ask for an immediate update. If disconnected, the
app tries to reconnect the current workspace first.
Opening a pull request checks it with that machine and opens the verified link.
Choose **Fork session** from a coding session's menu to copy its current
history into a new session without sending a message or copying the draft.
Shared-directory sessions still use the same project files. For a dedicated
worktree, the execution machine creates a separate worktree from the last
eligible checkpoint when one is available.
**Checkpoints and history** opens the history, compares changes, and offers restore
and fork actions for eligible sessions.
On an updated execution machine, open **Rewind from here…** on an eligible
message. **Conversation only** keeps project files and brings the selected
text back as an unsent draft. **Files only** restores eligible regular files
in the session's dedicated Git worktree to the checkpoint immediately before
that message, keeping the branch, index, conversation and draft. The review
shows how many existing files will be replaced and missing files recreated,
and lists the relative path of each file to be removed. It keeps unrelated
untracked files and later edits to captured untracked files. **Files and
conversation** requires an empty composer and applies both changes using the
same reviewed checkpoint. Preview again if files or the conversation change
before confirmation. In an eligible running session, confirm stopping the
specific run first, then review and confirm the rewind after it becomes idle.
Open **Her** to chat or view the environment's models and storage. The environment
settings can change the model and thinking level of the current online conversation.
Tap a sent reply's quotation to find its original message in the loaded
conversation. In **Memory**, a supported online host can preview and move
only the selected assistant's memory files to Trash after confirmation.
In Her, use **Add attachment** to choose photos or files and review them
before sending. You can queue attachments offline in a conversation this
device has already verified. The message stays assigned to that conversation
after restart, even if the assistant has since opened a different main chat.
Queued messages are delivered in order within each conversation. A held message
does not block other conversations. If the destination no longer exists or
sharing was refused, review and discard the held message from the outbox.
Quoted replies need a live connection to verify the quoted text.
On a compatible host, **Her environment → Clear conversation** previews the
idle main chat. Confirm to move that chat and its own attachments into Her's
recoverable trash and reopen a fresh main chat. Memory, workspace files,
scheduled tasks, settings and other conversations are retained. Send or
discard waiting messages in the old conversation before clearing it.
You can view scheduled tasks and memory, open a draft to ask Her to change them,
pause or resume future runs, manually start an idle task, or stop a scheduled
task's current run without changing its schedule. A host that supports
reviewed deletion can remove an idle task after confirmation; past runs
remain recorded. Open a delivered run to find its exact message in the
loaded main conversation. **Skills** shows the current computer's catalog.
Open a skill to copy its invocation command or preview its text files on a
supported host. You can turn an individual skill on or off for new conversations.
For skills the host lists as removable, confirm moving the installed skill to
the computer's Trash. On a host that advertises guarded skill installation,
**Upload a Skill** accepts `.zip` and `.skill` archives up to 50 MiB. Select the
archive, review the destination, then confirm **Add** or **Replace**. If the
existing skill changes after review, open the archive again for a new review.
On Windows the previous version stays under a `.skill-recovery-…` folder
in Her's `skills` directory. Other supported hosts try the system Trash and
keep the recovery copy if Trash is unavailable.
Android checks the resulting catalog. Delivered snapshots up to 8 MiB can be verified,
previewed and saved through Android's file picker.
Her environment settings list configured connectors and their advertised
tools, and can add a compatible custom HTTPS connector after checking its
address on the selected computer. For supported OAuth connectors, sign in
using the system browser or sign out from the connector details. A temporary
loopback callback handles the sign-in; authorization stays on the selected
computer. Local command connectors and manual tokens still require that
computer.
To use a paired computer's desktop, open its settings under **Machines**.
Choose **View remote screen** to watch or **Control remote desktop** when the
computer allows input. Android asks you to authenticate for the chosen action.
Control mode supports taps, dragging, two-finger scrolling, and a remote
keyboard. **Direct touch** points at the picture; **Trackpad** moves a cursor
relative to your finger. The phone remembers your preferred control mode.
Pinch to zoom, choose **Pan view** to drag the picture
without operating the computer, or choose **Fit screen** to reset it. Use
**Clipboard** to copy text to the phone or paste phone text on the computer.
Machine settings can turn remote desktop on or off after confirmation and
refresh the setting from the machine. Update the host as well for the latest
input permission and mouse release handling.
On wide windows the session list stays beside the active conversation.
**Try it first** on the welcome screen starts an offline demo.
Choose **Settings → Workspaces on this device** to add or switch profiles.
If you forget a workspace on the phone, remove the phone from an existing
trusted device as well to revoke its access.

Her's full administrative tools and direct actions from notifications are
among the features still in progress.
See [PARITY.md](PARITY.md) for the iPhone feature checklist and acceptance tests.

The hosted **Delete hosted account…** entry is available only for consoles
explicitly enabled at build time. Set `HERMESH_ACCOUNT_DELETION_ORIGINS` to a
space-separated list of HTTPS origins with no trailing slashes, using the same
release gate as on iPhone. Enable only consoles that already serve and verify
account deletion. Tapping the entry opens `/account/delete` in the system
browser after confirmation, without credentials or query parameters.

## Enable background notifications

To build with Firebase Cloud Messaging (FCM), register `ai.hermesh.android`
in the Firebase project and put its `google-services.json` in `android/app/`
before building. Run the relay with `--fcm-project` (or set `HERMESH_FCM_PROJECT`)
and configure Google Application Default Credentials with permission to send
FCM messages for that project. Keep server credentials on the relay.

On a paired phone with Google Play services, open **Settings → Notifications**,
enable notifications, and allow them in Android. The relay sends data-only,
end-to-end encrypted notices, and the Android app shows a generic summary
after decryption. A tap opens the relevant Hermesh screen for normal review.
Without Firebase configuration, the app still syncs while open.

## Associate official Android App Links

The app requests association with `hermesh.io` for `/j` invitations and
`/p/…` approval links. Serve `/.well-known/assetlinks.json` over HTTPS
on that host without a redirect, with this statement and the SHA-256
fingerprint of the certificate used to sign the installed release:

```json
[{
  "relation": ["delegate_permission/common.handle_all_urls"],
  "target": {
    "namespace": "android_app",
    "package_name": "ai.hermesh.android",
    "sha256_cert_fingerprints": ["REPLACE_WITH_RELEASE_CERTIFICATE_SHA256"]
  }
}]
```

Do not use the local debug certificate in production. After installing the
distribution APK, run `adb shell pm verify-app-links --re-verify ai.hermesh.android`
and then `adb shell pm get-app-links ai.hermesh.android` to check that
`hermesh.io` is verified. Test a link from the browser without forcing the
recipient package. Custom `hermesh://` links, QR scanning and manual entry
can be used without this association.

## Build

Install JDK 17 or newer, the Go version in the root `go.mod`, Android SDK
Platform 36, and NDK r28 or newer. Point `ANDROID_HOME` at the Android SDK
or put `sdk.dir` in `android/local.properties`. The build selects an installed
NDK r28+ from the SDK; `ANDROID_NDK_HOME` can point to a specific install.
Gradle builds the Go core and JNI bridge into an AAR and packages exactly
one ABI. You do not need to install gomobile.

On Windows (PowerShell):

```powershell
cd android
.\gradlew.bat :app:assembleDebug :app:lintDebug
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
.\test-core.ps1
```

On Linux or macOS:

```sh
cd android
sh ./gradlew :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

See [TESTING.md](TESTING.md) for the instrumentation test and a real-relay
pairing check. The debug APK is for local installation; a distribution build
needs your release signing key.
