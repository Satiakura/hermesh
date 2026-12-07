package ai.hermesh.android;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.CheckedTextView;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Exercises the shipped activity and arm64 Go library without changing an existing pairing. */
public final class StartupInstrumentation extends Instrumentation {
    private static final String LOCAL_FIXTURE_INVITE = "hermesh://invite?relay=https%3A%2F%2Fexample.invalid"
            + "&owner=o_0123456789abcdefghijklmn&key=MDEyMzQ1Njc4OWFiY2RlZg";
    private static final String LOCAL_FIXTURE_APPROVAL = "hermesh://pair?code=7ABC-DEFG-HJKM";
    private Bundle arguments;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args == null ? new Bundle() : args;
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Activity activity = null;
        int resultCode = Activity.RESULT_CANCELED;
        try {
            require(Build.VERSION.SDK_INT >= 31, "Android 12 or newer is required.");
            require(Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a"),
                    "The device must support the arm64-v8a APK.");
            Intent launch = getTargetContext().getPackageManager()
                    .getLaunchIntentForPackage(getTargetContext().getPackageName());
            require(launch != null && launch.getComponent() != null, "Hermesh has no launcher activity.");
            if ("true".equals(arguments.getString("fixtureCodingAgentLogin"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                CodingAgentLoginInstrumentation.run(this, activity);
                MachineAgentLoginInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nCoding agent login guidance, scoped recheck, retained draft and attachment fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureCodingStartPermissions"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                CodingStartPermissionsInstrumentation.run(this, activity);
                StartSessionDefaultsInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nCoding start permissions, exact catalog and recent-choice fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureCodingStartWorkspace"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                StartSessionOptionsTests.run();
                CodingStartWorkspaceInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nCoding workspace choices, offline review and checkout fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureCodingRewindCommand"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                SessionRewindCommandInstrumentation.run(this, activity);
                SessionMessageRewindTests.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nCoding rewind command, exact review and confirmation fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerProviderHandoff"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerProviderHandoffInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer provider handoff, approval link and exact computer fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerLiveBrowser"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerLiveBrowserInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer remote browser, exact input, scope and completion fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureExecutionNetwork"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                ExecutionNetworkInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nExecution computer network defaults, exact override, test and redaction fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerModelKeyLifecycle"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerModelKeyLifecycleInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer model key replacement, removal, scoped confirmation and readback fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerModelKeySetup"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerModelKeyInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer model key scope, credential prompt, readback and readiness fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerFamilyArchive"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerFamilyArchiveInstrumentation.verify(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer family archive review, stale scope, partial result and exact undo fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureGrantScopeEdit"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                GrantScopeEditInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nGrant scope selection, review and stale revision fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureGrantWakeHistory"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                GrantWakeHistoryInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nGrant wake status, exact history and stale result fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureGrantWakeStop"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                GrantWakeStopInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nExact stop-waking confirmation, readback and scope fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureGrantWakeCheck"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                GrantWakeCheckInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nManual waking exact selection, confirmation and outcome fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureAgentPairingDeferral"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                AgentPairingDeferralInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nAgent pairing local deferral, exact lookup and scope fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureSessionHierarchy"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                SessionLibraryCases.verify();
                SessionFamilyTests.verify();
                SessionManualOrderTests.verify(activity);
                WorkspaceHierarchyInstrumentation.verify(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer session families, workspace sorting and exact drawer navigation fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureOfflineNewSessionHer"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                NewSessionHerInstrumentation.runOffline(this, activity);
                HerQueuedStartInstrumentation.run(this, activity);
                WorkspaceCleanupInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nOffline Her starts, scoped model cache, durable queue and attachment gallery fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureNewSessionHer"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerStartTargetsTests.verify();
                NewSessionHerInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer new session roles, consent, scoped creation and coding draft fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureCodingToolGroups"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                CodingToolGroupsTests.verify();
                CodingToolGroupsInstrumentation.run(this, activity);
                SessionLatestInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nCoding tool groups, exact detail and timeline history fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerComposerConnectors"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerConnectorsTests.check();
                HerConnectorPanelTests.check();
                HerComposerConnectorsInstrumentation.run(this, activity);
                HerComposerAttachmentsInstrumentation.verify(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer composer connectors, exact scope and attachment fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerProgressSource"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerProgressOriginTests.check();
                HerProgressSourceInstrumentation.run(this, activity);
                HerWorkingLinePageInstrumentation.run(this, activity);
                HerRoutineRunRecoveryInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer progress sources, exact conversation reveal and scheduled run recovery fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureHerWorkingLine"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                HerAgentRecordsTests.check();
                HerWorkingLineInstrumentation.run(this, activity);
                HerWorkingLinePageInstrumentation.run(this, activity);
                HerProgressFeedInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nHer conversation working line, exact agent navigation and progress fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureCodingPlan"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                CodingPlanRouteCases.verify();
                CodingPlanReviewPanelInstrumentation.run(this, activity);
                SessionLatestInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nInline coding plan review, exact approval and feedback fixtures passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixturePortChanges"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                if (!before.optBoolean("initialized") && !before.optBoolean("removed") && !before.optBoolean("signedOut")) {
                    LinuxInstallGuideInstrumentation.run(this, activity);
                    JoinHttpNoticeInstrumentation.run(this, activity);
                }
                SelfHostedRelaySetupInstrumentation.run(this, activity);
                FirstOwnerGuideInstrumentation.run(this, activity);
                SessionChangesInstrumentation.verify(this, activity);
                CodingAttachmentPreviewInstrumentation.run(this, activity);
                CodingQuestionRouteCases.verify();
                CodingQuestionPanelInstrumentation.run(this, activity);
                CodingPlanRouteCases.verify();
                CodingPlanReviewPanelInstrumentation.run(this, activity);
                SessionLatestInstrumentation.run(this, activity);
                HerAgentStopInstrumentation.run(this, activity);
                HerProgressFeedInstrumentation.run(this, activity);
                HerWorkingLineInstrumentation.run(this, activity);
                HerWorkingLinePageInstrumentation.run(this, activity);
                HerProgressSourceInstrumentation.run(this, activity);
                Bundle newFlows = new Bundle();
                newFlows.putString("stream", "\nOnboarding, coding reviews, and Her working conversation and progress passed.\n");
                sendStatus(0, newFlows);
                HerModelRefreshInstrumentation.run(this, activity);
                HerChatGptDisconnectInstrumentation.run(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nPairing and first-task onboarding, coding previews and guided questions, and Her model and progress controls passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            if ("true".equals(arguments.getString("fixtureCoreParity"))) {
                activity = launchFromShell(launch.getComponent());
                JSONObject before = awaitInitialWorld(activity);
                OnboardingNotificationsInstrumentation.run(this, activity);
                NotificationSealTests.run(getTargetContext());
                TrustedDeviceReviewInstrumentation.verify(this, activity);
                FirstOwnerGuideInstrumentation.run(this, activity);
                SelfHostedRelaySetupInstrumentation.run(this, activity);
                MachinePairingGuideCases.verify(this, activity);
                StartSessionAddProjectInstrumentation.verify(this, activity);
                SessionUnifiedModelsInstrumentation.verify(this, activity);
                SessionChangesInstrumentation.verify(this, activity);
                CodingAttachmentPreviewInstrumentation.run(this, activity);
                SessionImageLightboxInstrumentation.run(this, activity);
                SessionReplyImagesCases.verify();
                SessionFileVersionsInstrumentation.run(this, activity);
                HerRoutineStepsInstrumentation.verify(this, activity);
                HerDeliveryThumbnailInstrumentation.run(this, activity);
                HerDeliveryGalleryInstrumentation.verify(this, activity);
                HerDeliveryVersionsInstrumentation.verify(this, activity);
                HerDeliveryShareInstrumentation.run(this, activity);
                HerInlinePhotoInstrumentation.run(this, activity);
                HerOfflineInlinePhotoInstrumentation.run(this, activity);
                HerOwnerTextInstrumentation.run(this, activity);
                HerSwipeReplyInstrumentation.run(this, activity);
                HerMarkdownInstrumentation.run(this, activity);
                HerModelRefreshInstrumentation.run(this, activity);
                HerChatGptDisconnectInstrumentation.run(this, activity);
                HerAgentStopInstrumentation.run(this, activity);
                HerProgressFeedInstrumentation.run(this, activity);
                HerWorkingLineInstrumentation.run(this, activity);
                HerWorkingLinePageInstrumentation.run(this, activity);
                HerProgressSourceInstrumentation.run(this, activity);
                HerBrowserSitesInstrumentation.run(this, activity);
                CodingNoticeAnswerInstrumentation.run(this, activity);
                CodingQuestionRouteCases.verify();
                CodingQuestionPanelInstrumentation.run(this, activity);
                CodingPlanRouteCases.verify();
                CodingPlanReviewPanelInstrumentation.run(this, activity);
                CodingRequestOutcomeInstrumentation.run(this, activity);
                SessionBackgroundTasksInstrumentation.run(this, activity);
                SessionWakeLinksInstrumentation.run(this, activity);
                ProviderMaintenanceCases.verify(this, activity);
                requireSameIdentity(before, readStatus());
                result.putString("stream", "\nPairing, self-host relay discovery and agent maintenance, coding changes and history, project and model pickers, "
                        + "conversation media and file versions, Her Markdown and model refresh, site permissions and routine steps passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            SessionLibraryCases.verify();
            SessionQueueCases.verify();
            SessionQuotesCases.verify();
            SessionCheckpointCases.check();
            StartSessionOptionsTests.run();
            OfflineSessionStartCases.run(getTargetContext());
            CodingSessionCases.verify(getContext());
            DraftReplacementCases.verify(getTargetContext());
            WorkOverviewCases.verify();
            PushSettingsCases.verify();
            EnvironmentSettingsTests.check();
            ScreenEntryCases.verify();
            ScreenViewportTests.run();
            MachineAgentTests.run();
            ProfilesTests.check();
            HerServiceTests.check();
            HerAgentRecordsTests.check();
            HerProgressOriginTests.check();
            HerAgentUsageTests.check();
            HerApprovalTests.run();
            HerConversationPermissionsTests.run();
            HerTranscriptTests.check();
            HerEnvironmentTests.check();
            HerModelProvidersTests.run();
            HerWorkspacePanelTests.check();
            HerMemoryPagesTests.run();
            HerAuthoringTests.check();
            HerConnectorsTests.check();
            HerConnectorAddTests.run();
            HerConnectorAuthTests.check();
            HerConnectorTokenTests.run();
            HerConnectorPanelTests.check();
            activity = launchFromShell(launch.getComponent());
            Activity fixtureHost = activity;
            runOnMainSync(() -> AdaptiveSessionLayoutCases.verify(fixtureHost));
            ThemeParityInstrumentation.run(this, activity);
            WorkspaceDrawerInstrumentation.verify(this, activity);
            OnboardingOtherWaysTests.run(this, activity);
            CodingAttachmentDraftCases.verify(this, activity);
            CodingAttachmentPreviewInstrumentation.run(this, activity);
            MachinePairingGuideCases.verify(this, activity);
            FirstComputerInstrumentation.verify(this, activity);
            ProviderMaintenanceCases.verify(this, activity);
            SelfHostedRelaySetupInstrumentation.run(this, activity);
            ProjectFolderCreateCases.verify(this, activity);
            ProjectGrantDisclosureInstrumentation.run(this, activity);
            WorktreeReleaseCases.verify(this, activity);
            HostedAccountDeletionCases.verify(this, activity);
            WorkspaceEraseInstrumentation.run(this, activity);
            WorkspaceCleanupInstrumentation.run(this, activity);
            GrantApprovalScopeTests.check(this, activity);
            GrantActivityTests.check(this, activity);
            AgentPairingGuideTests.check(this, activity);
            MarkdownInstrumentation.run(this, activity);
            ConversationMediaInstrumentation.run(this, activity);
            SessionImageLightboxInstrumentation.run(this, activity);
            SessionReplyImagesCases.verify();
            SessionShareInstrumentation.run(this, activity);
            SessionFileVersionsInstrumentation.run(this, activity);
            SessionFileLinksInstrumentation.run(this, activity);
            SessionFileMarkdownInstrumentation.verify(this, activity);
            TranscriptModelSwitchTests.check(this, activity);
            SessionInfoInstrumentation.run(this, activity);
            SessionPickerSearchTests.run(this, activity);
            SessionModelInstrumentation.run(this, activity);
            SessionModeInstrumentation.run(this, activity);
            PlanRevisionTests.check(this, activity);
            SessionRetryInstrumentation.run(this, activity);
            SessionFailureRecoveryInstrumentation.run(this, activity);
            SessionBackgroundTasksInstrumentation.run(this, activity);
            SessionWorkStatusInstrumentation.verify(this, activity);
            SessionTodoProgressInstrumentation.run(this, activity);
            SessionWakeLinksInstrumentation.run(this, activity);
            StartSessionDefaultsInstrumentation.run(this, activity);
            StartSessionAddProjectInstrumentation.verify(this, activity);
            SessionUnifiedModelsInstrumentation.verify(this, activity);
            SessionChangesInstrumentation.verify(this, activity);
            SessionForkFromMessageTests.check(this, activity);
            SessionWholeForkInstrumentation.run(this, activity);
            SessionMessageRewindTests.run(this, activity);
            MachinePairingReviewInstrumentation.run(this, activity);
            CodingNoticeAnswerInstrumentation.run(this, activity);
            CodingQuestionRouteCases.verify();
            CodingQuestionPanelInstrumentation.run(this, activity);
            CodingPlanRouteCases.verify();
            CodingPlanReviewPanelInstrumentation.run(this, activity);
            CodingRequestOutcomeInstrumentation.run(this, activity);
            TrustedDeviceSetupInstrumentation.run(this, activity);
            HerDeliveryInstrumentation.run(this, activity);
            HerDeliverySearchTests.run(this, activity);
            HerDeliveryRevealInstrumentation.verify(this, activity);
            HerDeliverySeenInstrumentation.verify(this, activity);
            HerBrowserStatusTests.run(this, activity);
            HerWebSearchTests.run(this, activity);
            HerWaitingDiscardInstrumentation.verify(this, activity);
            HerOtherWaitingInstrumentation.verify(this, activity);
            SessionSendMenuInstrumentation.run(this, activity);
            HerConversationActionsTests.run(this, activity);
            HerTextRecoveryInstrumentation.verify(this, activity);
            HerCodingSessionInstrumentation.run(this, activity);
            HerStructuredCardsInstrumentation.run(this, activity);
            HerManualLoginCardInstrumentation.run(this, activity);
            HerUnreadEnvironmentInstrumentation.run(this, activity);
            HerHistoryNavigationInstrumentation.run(this, activity);
            HerDeliveryShareInstrumentation.run(this, activity);
            HerDeliveryThumbnailInstrumentation.run(this, activity);
            HerDeliveryGalleryInstrumentation.verify(this, activity);
            HerDeliveryVersionsInstrumentation.verify(this, activity);
            HerInlinePhotoInstrumentation.run(this, activity);
            HerOfflineInlinePhotoInstrumentation.run(this, activity);
            HerOwnerTextInstrumentation.run(this, activity);
            HerSwipeReplyInstrumentation.run(this, activity);
            HerMarkdownInstrumentation.run(this, activity);
            HerModelRefreshInstrumentation.run(this, activity);
            HerChatGptDisconnectInstrumentation.run(this, activity);
            HerAgentStopInstrumentation.run(this, activity);
            HerBrowserSitesInstrumentation.run(this, activity);
            HerRoutineSourceInstrumentation.verify(this, activity);
            FirstOwnerGuideInstrumentation.run(this, activity);
            OnboardingNotificationsInstrumentation.run(this, activity);
            TrustedDeviceReviewInstrumentation.verify(this, activity);
            HerPermissionModesInstrumentation.verify(this, activity);
            HerModelVisibilityInstrumentation.run(this, activity);
            HerChatGptAuthInstrumentation.run(this, activity);
            HerNotificationSettingsTests.run(this, activity);
            HerRoutineStopInstrumentation.verify(this, activity);
            HerRoutineActionsInstrumentation.verify(this, activity);
            HerRoutineRevealInstrumentation.verify(this, activity);
            HerRoutineCheckInstrumentation.verify(this, activity);
            HerRoutineStepsInstrumentation.verify(this, activity);
            HerSkillsInstrumentation.verify(this, activity);
            HerProgressInstrumentation.verify(this, activity);
            HerProgressFeedInstrumentation.run(this, activity);
            HerWorkingLineInstrumentation.run(this, activity);
            HerWorkingLinePageInstrumentation.run(this, activity);
            HerProgressSourceInstrumentation.run(this, activity);
            HerQuoteInstrumentation.verify(this, activity);
            HerQuoteNavigationInstrumentation.verify(this, activity);
            HerMemoryClearInstrumentation.verify(this, activity);
            HerRoutineRemoveInstrumentation.verify(this, activity);
            HerConversationClearInstrumentation.verify(this, activity);
            HerComposerAttachmentsInstrumentation.verify(this, activity);
            HerComposerConnectorsInstrumentation.run(this, activity);
            HerLongPasteInstrumentation.verify(this, activity);
            SessionGitStatusInstrumentation.run(this, activity);
            SessionGitRefreshInstrumentation.run(this, activity);
            SessionPullRefreshInstrumentation.run(this, activity);
            SessionLatestInstrumentation.run(this, activity);
            CodingToolGroupsTests.verify();
            CodingToolGroupsInstrumentation.run(this, activity);
            SessionQueueInlineCases.verify(this, activity);
            SessionHistoryPagingInstrumentation.run(this, activity);
            WorkOverviewFlowInstrumentation.run(this, activity);
            JSONObject status = awaitInitialWorld(activity);
            PairingAddressTests.check();
            PairingAppLinksInstrumentation.verifyConfigured(this);
            PairingApprovalScanTests.run();
            HostedSignInTests.check(getTargetContext());
            DeviceSignerTests.check();
            NotificationSealTests.run(getTargetContext());
            PushSettingsCases.verifyAndroid(getTargetContext());
            HerSharingConsentTests.check(this, activity);
            checkNotificationConsent(activity);
            checkHerConnectorAddConsent(activity);
            ScreenEntryCases.verifyUi(this, activity);
            checkScreenTransportRejection(status);
            ScreenCodecTests.run();
            ScreenViewerInstrumentation.run(this, activity);
            ScreenTouchInstrumentation.run(this, activity);
            ScreenTrackpadInstrumentation.run(this, activity);
            ScreenKeyboardTests.run(this, activity);

            String invite = arguments.getString("fixtureInvite");
            String expectedPairFailure = arguments.getString("fixturePairFailure");
            require(blank(expectedPairFailure) || !blank(invite) && !hasFixtureChecks(),
                    "An expected pairing failure requires a fixture invitation and no paired workspace checks.");
            if (status.optBoolean("initialized") || status.optBoolean("removed")
                    || status.optBoolean("signedOut")) {
                require(blank(invite), "Use an unpaired installation to submit a fixture invitation.");
                if (status.optBoolean("removed")) {
                    require(!hasFixtureChecks(), "Fixture checks require an active trusted device.");
                    awaitText(activity, "This device was removed", "此设备已被移除", 5000);
                    checkProfiles(activity, false);
                } else if (status.optBoolean("signedOut")) {
                    require(!hasFixtureChecks(), "Fixture checks require a signed-in workspace.");
                    awaitText(activity, "Sign in again", "重新登录", 5000);
                    checkProfiles(activity, false);
                } else {
                    awaitText(activity, "Sessions", "会话", 5000);
                    chooseWorkspaceMenu(activity, "Settings", "设置");
                    checkProfiles(activity, true);
                    requireSameIdentity(status, readStatus());
                    runOnMainSync(activity::onBackPressed);
                    awaitText(activity, "Sessions", "会话", 5000);
                    checkWorkspace(activity);
                }
                result.putString("stream", "\nHermesh Android existing workspace startup passed.\n");
                resultCode = Activity.RESULT_OK;
                return;
            }
            checkWelcomeAppearance(activity);
            KeyguardManager keyguard = getTargetContext().getSystemService(KeyguardManager.class);
            boolean secure = keyguard != null && keyguard.isDeviceSecure();
            if (secure) {
                awaitText(activity, "Screen lock is set up. Android will verify your identity during pairing.",
                        "已设置系统锁屏。配对时，Android 会验证你的身份。", 5000);
            } else {
                awaitText(activity,
                        "Android reports no screen lock PIN, pattern, or password for the profile running Hermesh. Set one before pairing.",
                        "Android 未在 Hermesh 所在的用户或工作资料中检测到锁屏 PIN、图案或密码。请设置后再配对。", 5000);
                awaitText(activity, "Open Android security settings", "打开 Android 安全设置", 5000);
            }

            HostedScreenLockInstrumentation.run(this, activity);
            checkDemo(activity, status);
            checkMoreOptions(activity);
            LinuxInstallGuideInstrumentation.run(this, activity);
            JoinHttpNoticeInstrumentation.run(this, activity);
            requireSameIdentity(status, readStatus());
            if ("true".equals(arguments.getString("scanner"))) checkScanner(activity);
            openOtherWays(activity, "Join an existing workspace", "加入现有工作台");
            awaitText(activity, "Join workspace", "加入工作台", 5000);
            click(activity, "Request pairing", "请求配对");
            EditText address = (EditText) awaitView(activity, view -> view instanceof EditText edit
                    && matches(edit.getError(), "Enter an address or link.", "请输入地址或链接。"), 5000,
                    "the empty address validation");
            if (!secure) {
                runOnMainSync(() -> address.setText("https://example.invalid/o_0123456789abcdefghijklmn"));
                click(activity, "Request pairing", "请求配对");
                awaitDialog("Screen lock required to pair", "配对需要安全锁屏", "Open settings", "打开设置");
                String cancel = getTargetContext().getString(android.R.string.cancel);
                clickDialog("Screen lock required to pair", "配对需要安全锁屏", cancel, cancel);
                awaitText(activity, "Join workspace", "加入工作台", 5000);
            }

            if (!blank(invite)) {
                require(secure, "Real relay pairing requires a PIN, pattern, or password on this Android profile.");
                pairThroughInvitation(activity, invite, expectedPairFailure, status);
            } else {
                require(!hasFixtureChecks(), "Pair this debug installation or pass a fixture invitation first.");
                openInvitation(activity, LOCAL_FIXTURE_INVITE);
                Activity oldActivity = activity;
                runOnMainSync(oldActivity::finish);
                await(() -> oldActivity.isDestroyed() ? oldActivity.getWindow().getDecorView() : null,
                        10000, "the first activity to close");
                activity = launchFromShell(launch.getComponent(), true);
                checkColdInvitation(activity, secure, status);
                PairingAppLinksInstrumentation.verifyWarm(this, activity);
                requireSameIdentity(status, readStatus());
            }
            result.putString("stream", "\nHermesh Android startup and "
                    + (blank(invite) ? "invitation navigation"
                    : blank(expectedPairFailure) ? "trusted device pairing" : "expected pairing failure")
                    + " passed. Secure screen lock: " + secure + ".\n");
            resultCode = Activity.RESULT_OK;
        } catch (Throwable failure) {
            Throwable cause = failure.getCause();
            result.putString("stream", "\nHermesh Android smoke test failed: "
                    + failure.getClass().getSimpleName() + ": " + failure.getMessage()
                    + (cause == null ? "" : " (" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ")")
                    + "\n");
        } finally {
            if (activity != null) {
                Activity opened = activity;
                runOnMainSync(opened::finish);
            }
            finish(resultCode, result);
        }
    }

    private JSONObject awaitInitialWorld(Activity activity) throws Exception {
        awaitView(activity, view -> view instanceof TextView text
                && (matches(text.getText(), "Sign in with account", "使用账号登录")
                || matches(text.getText(), "Sign in again", "重新登录")
                || matches(text.getText(), "Sessions", "会话")
                || matches(text.getText(), "This device was removed", "此设备已被移除")),
                30000, "the first world snapshot");
        JSONObject status = readStatus();
        require(!status.optBoolean("localMachineEnabled"), "The client started an execution machine.");
        require(!blank(status.optString("version")), "The native core returned no version.");
        return status;
    }

    private Activity launchFromShell(ComponentName launcher) throws IOException {
        return launchFromShell(launcher, false);
    }

    private Activity launchFromShell(ComponentName launcher, boolean coldInvitation) throws IOException {
        ActivityMonitor monitor = addMonitor(launcher.getClassName(), null, false);
        try {
            // Some devices block an instrumentation process from launching itself in the background.
            UiAutomation automation = getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
            require(automation != null, "Could not connect to UiAutomation.");
            // UiAutomation passes the fixture URL as a single argument with no shell quoting.
            String command = coldInvitation
                    ? "am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d "
                            + PairingAppLinksInstrumentation.INVITE + " -p " + launcher.getPackageName()
                    : "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "
                            + launcher.flattenToShortString();
            try (var output = new BufferedReader(new InputStreamReader(
                    new ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)),
                    StandardCharsets.UTF_8))) {
                for (String line; (line = output.readLine()) != null; ) {
                    require(!line.contains("Error") && !line.contains("Exception") && !line.contains("unable to resolve"), line);
                }
            }
            Activity activity = monitor.waitForActivityWithTimeout(15000);
            require(activity != null, coldInvitation ? "Hermesh did not open the HTTPS test invitation."
                    : "Hermesh did not create its launcher activity.");
            return activity;
        } finally {
            removeMonitor(monitor);
        }
    }

    private void checkColdInvitation(Activity activity, boolean secure, JSONObject before) throws Exception {
        awaitText(activity, "Join workspace", "加入工作台", 15000);
        awaitInvitationField(activity, PairingAppLinksInstrumentation.INVITE);
        requireSameIdentity(before, readStatus());
        if (!secure) {
            click(activity, "Request pairing", "请求配对");
            awaitDialog("Screen lock required to pair", "配对需要安全锁屏", "Open settings", "打开设置");
            String cancel = getTargetContext().getString(android.R.string.cancel);
            clickDialog("Screen lock required to pair", "配对需要安全锁屏", cancel, cancel);
            awaitInvitationField(activity, PairingAppLinksInstrumentation.INVITE);
        }

        openBrowsableLink(activity, "hermesh://pair?code=not-a-pairing-code");
        awaitText(activity, "This pairing link is invalid.", "此配对链接无效。", 5000);
        openBrowsableLink(activity, LOCAL_FIXTURE_APPROVAL);
        awaitText(activity, "Join or sign in to the workspace before reviewing this pairing request.",
                "请先加入工作台或登录，再查看这条配对请求。", 10000);
        runOnMainSync(() -> require(find(activity.getWindow().getDecorView(), label("Approve", "批准")) == null,
                "An unpaired approval link exposed a pairing approval action."));
        requireSameIdentity(before, readStatus());
    }

    private void checkDemo(Activity activity, JSONObject before) throws Exception {
        Appearance.Mode realAppearance = Appearance.saved(activity);
        Activity demo = openChild(activity, "ai.hermesh.android.DemoActivity", "Try it first", "先体验");
        try {
            awaitText(demo, "Demo workspace", "演示工作台", 5000);
            awaitText(demo, "Demo mode · No real tasks run", "演示模式 · 不会运行真实任务", 5000);
            chooseWorkspaceMenu(demo, "Search", "搜索");
            EditText search = (EditText) awaitView(demo, view -> view instanceof EditText edit
                    && matches(edit.getHint(), "Search sessions", "搜索会话"), 5000, "demo menu search");
            runOnMainSync(() -> search.setText("hermesh deliberately unmatched 538"));
            awaitText(demo, "No sessions to show", "没有可显示的会话", 5000);
            chooseWorkspaceMenu(demo, "New session", "新建会话");
            awaitText(demo, "Release checklist", "发布检查清单", 5000);
            click(demo, "Review demo request", "查看演示请求");
            clickDialog("Simulated approval request", "模拟授权请求", "Approve example change", "批准示例变更");
            awaitText(demo, "Demo result: The release checklist is ready.", "演示结果：发布检查清单已就绪。", 5000);

            chooseWorkspaceMenu(demo, "Her", "Her");
            EditText input = (EditText) awaitView(demo, view -> view instanceof EditText edit
                    && matches(edit.getHint(), "Message demo Her", "给演示 Her 发消息"), 5000, "demo Her composer");
            runOnMainSync(() -> input.setText("How is the release checklist?"));
            click(demo, "Send in demo", "在演示中发送");
            awaitText(demo,
                    "In this demo, I can help you review the release checklist and follow up on the sample sessions.",
                    "在此演示中，我可以帮你检查发布清单，并跟进示例会话。", 5000);
            checkDemoSettings(demo);
            demo = changeDemoAppearance(demo);
            assertDemoAppearance(demo);
            click(demo, "Exit demo", "退出演示");
            await(() -> activity.hasWindowFocus() ? activity.getWindow().getDecorView() : null,
                    10000, "the actual Hermesh workspace returning to the foreground");
            awaitText(activity, "More options", "更多选项", 5000);
            requireSameIdentity(before, readStatus());
            require(Appearance.saved(activity) == realAppearance, "Demo changed the real Hermesh appearance preference.");
        } finally {
            runOnMainSync(demo::finish);
        }
    }

    private void checkDemoSettings(Activity demo) {
        chooseWorkspaceMenu(demo, "Settings", "设置");
        awaitText(demo, "Demo settings", "演示设置", 5000);
        click(demo, "Demo computer", "演示电脑");
        awaitText(demo, "Demo environment", "演示运行环境", 5000);
        awaitText(demo, "Accepting demo tasks", "接收演示任务中", 5000);
        click(demo, "Pause demo tasks", "暂停演示任务");
        awaitText(demo, "Demo tasks paused", "已暂停演示任务", 5000);
        click(demo, "Resume demo tasks", "恢复演示任务");
        awaitText(demo, "Accepting demo tasks", "接收演示任务中", 5000);
    }

    private Activity changeDemoAppearance(Activity demo) {
        String title = "Appearance", zhTitle = "外观";
        chooseWorkspaceMenu(demo, "Settings", "设置");
        awaitText(demo, "Demo settings", "演示设置", 5000);
        click(demo, title, zhTitle);
        awaitDialog(title, zhTitle,
                view -> view instanceof CheckedTextView choice && choice.isChecked()
                        && matches(choice.getText(), "System", "跟随系统"), 5000, "the Demo default appearance");
        ActivityMonitor monitor = addMonitor(demo.getClass().getName(), null, false);
        try {
            clickDialog(title, zhTitle, "Dark", "深色");
            Activity recreated = monitor.waitForActivityWithTimeout(10000);
            require(recreated != null && recreated != demo, "The Demo did not recreate with the selected appearance.");
            return recreated;
        } finally {
            removeMonitor(monitor);
        }
    }

    private void assertDemoAppearance(Activity demo) {
        awaitText(demo, "Demo settings", "演示设置", 5000);
        require(Appearance.dark(demo), "The recreated Demo did not apply its dark theme.");
        String title = "Appearance", zhTitle = "外观";
        click(demo, title, zhTitle);
        awaitDialog(title, zhTitle,
                view -> view instanceof CheckedTextView choice && choice.isChecked()
                        && matches(choice.getText(), "Dark", "深色"), 5000, "Dark to remain selected after recreation");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog(title, zhTitle, cancel, cancel);
        awaitText(demo, "Demo settings", "演示设置", 5000);
    }

    private static void requireSameIdentity(JSONObject before, JSONObject after) {
        for (String field : new String[] {"initialized", "localMachineEnabled", "ownerId", "deviceKeyId", "signedOut"}) {
            require(Objects.equals(before.opt(field), after.opt(field)), "Actual workspace changed: " + field);
        }
    }

    private static JSONObject readStatus() throws Exception {
        byte[] status = NativeCore.unary("/hermesh.local.v1.LocalService/GetStatus",
                "{}".getBytes(StandardCharsets.UTF_8), 5000);
        return new JSONObject(new String(status, StandardCharsets.UTF_8));
    }

    private static void checkScreenTransportRejection(JSONObject status) throws Exception {
        byte[] packet = new byte[11];
        packet[0] = 'v';
        packet[1] = 1;
        require(ScreenViewer.videoPacket(packet) && !ScreenViewer.videoPacket(Arrays.copyOf(packet, 10)),
                "The viewer did not distinguish a video packet from a header without a frame.");
        packet[1] = 2;
        require(!ScreenViewer.videoPacket(packet), "The viewer accepted an unknown video flag.");

        String machine = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
        try {
            long invalid = NativeCore.openScreen("", machine);
            NativeCore.closeScreen(invalid);
            throw new AssertionError("Native screen transport accepted an empty workspace.");
        } catch (NativeCore.RpcException rejected) {
            require("invalid_argument".equals(rejected.code), "Unexpected error for an invalid screen workspace.");
        }
        // Only a fresh client uses the asynchronous rejection case. Never replace
        // a paired device's viewer or address a machine saved on the device.
        if (status.optBoolean("initialized") || status.optBoolean("signedOut") || status.optBoolean("removed")
                || !blank(status.optString("ownerId"))) return;
        long id = NativeCore.openScreen("o_aaaaaaaaaaaaaaaaaaaaaaaa", machine);
        require(id > 0, "The native screen transport returned no reader handle.");
        FutureTask<byte[]> receive = new FutureTask<>(() -> NativeCore.nextScreenPacket(id));
        Thread reader = new Thread(receive, "fixture-screen-rejection");
        reader.setDaemon(true);
        reader.start();
        try {
            receive.get(5, TimeUnit.SECONDS);
            throw new AssertionError("An unpaired viewer returned a frame or closed without an authorization error.");
        } catch (ExecutionException rejected) {
            require(rejected.getCause() instanceof NativeCore.RpcException error
                    && "failed_precondition".equals(error.code), "The unpaired screen viewer failed incorrectly.");
        } finally {
            NativeCore.closeScreen(id);
        }
        require(NativeCore.nextScreenPacket(id) == null, "The rejected viewer left its reader open.");
    }

    private void checkMoreOptions(Activity activity) throws Exception {
        checkProfiles(activity, false);
        openOtherWays(activity, "Use your own server…", "使用自己的服务器…");
        awaitText(activity, "Relay setup", "中继设置", 5000);
        awaitText(activity, "Claim code", "认领码", 5000);
        runOnMainSync(activity::onBackPressed);
        Activity guide = openChild("ai.hermesh.android.InstallGuideActivity", "the computer installation guide",
                () -> openOtherWays(activity, "Not installed on a computer yet", "还没在电脑上安装"));
        try {
            awaitText(guide, "Install Hermesh on your computer", "先在电脑上安装 Hermesh", 5000);
            awaitText(guide, "https://hermesh.io/download", "https://hermesh.io/download", 5000);
            awaitText(guide, "Scan QR code", "扫描二维码", 5000);
            click(guide, "Paste an invitation", "粘贴邀请链接");
            awaitText(activity, "Join workspace", "加入工作台", 5000);
        } finally {
            runOnMainSync(guide::finish);
        }
        runOnMainSync(activity::onBackPressed);
        awaitText(activity, "More options", "更多选项", 5000);
    }

    private void checkProfiles(Activity activity, boolean confirmAdd) throws Exception {
        String title = "Accounts on this device", translatedTitle = "此设备上的账号";
        JSONObject state = readStatus();
        if (!state.optBoolean("removed") && state.optBoolean("signedOut")) {
            openOtherWays(activity, "Switch Hermesh account", "切换 Hermesh 账号");
        } else if (!state.optBoolean("initialized") && !state.optBoolean("removed")) {
            openOtherWays(activity, "Workspaces on this device", "此设备上的工作台");
        } else click(activity, "Workspaces on this device", "此设备上的工作台");
        awaitDialog(title, translatedTitle, view -> view instanceof TextView text
                && (text.getText().toString().startsWith("Current account")
                || text.getText().toString().startsWith("当前账号")), 10000, "the current device profile");
        if (confirmAdd) {
            clickDialog(title, translatedTitle, "Add another account", "添加其他账号");
            String cancel = getTargetContext().getString(android.R.string.cancel);
            clickDialog("Add another account?", "添加其他账号？", cancel, cancel);
        }
        clickDialog(title, translatedTitle, "Done", "完成");
    }

    private void checkScanner(Activity activity) {
        require(getTargetContext().checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED, "Grant camera access before the optional scanner test.");
        Activity scanner = openChild(activity, "ai.hermesh.android.QrScanActivity",
                "Scan the QR code on your computer", "扫描电脑上的二维码");
        try {
            awaitText(scanner, "Scan an invitation", "扫描邀请二维码", 5000);
            awaitText(scanner, "Computer setup guide", "电脑端安装指南", 5000);
            click(scanner, "Paste an invitation", "粘贴邀请链接");
            awaitText(activity, "Join workspace", "加入工作台", 5000);
        } finally {
            runOnMainSync(scanner::finish);
        }
        runOnMainSync(activity::onBackPressed);
        awaitText(activity, "More options", "更多选项", 5000);
    }

    private Activity openChild(Activity activity, String className, String en, String zh) {
        return openChild(className, en, () -> click(activity, en, zh));
    }

    private Activity openChild(String className, String description, Runnable open) {
        ActivityMonitor match = addMonitor(className, null, false);
        try {
            open.run();
            Activity child = match.waitForActivityWithTimeout(10000);
            require(child != null, "Hermesh did not open " + description);
            return child;
        } finally {
            removeMonitor(match);
        }
    }

    private void openOtherWays(Activity activity, String en, String zh) {
        click(activity, "More options", "更多选项");
        clickDialog("More options", "更多选项", en, zh);
    }

    private void chooseWorkspaceMenu(Activity activity, String en, String zh) {
        clickIcon(activity, "Open menu", "打开菜单");
        View choice = await(() -> {
            for (View window : WindowInspector.getGlobalWindowViews()) {
                if (!window.hasWindowFocus()) continue;
                View pane = find(window, view -> matches(view.getAccessibilityPaneTitle(), "Workspace menu", "工作台菜单"));
                if (pane == null) continue;
                View candidate = find(pane, view -> label(en, zh).test(view)
                        || view.isClickable() && matches(view.getContentDescription(), en, zh));
                if (candidate != null) return candidate;
            }
            return null;
        }, 5000, en + " in the workspace menu");
        click(choice, en);
    }

    private void pairThroughInvitation(Activity activity, String invite, String expectedFailure, JSONObject before)
            throws Exception {
        PairingAddress target = PairingAddress.parse(invite);
        require(!target.inviteKey.isEmpty(), "Use a one-time trusted-device invitation, not a connection address.");
        openInvitation(activity, invite);
        Bundle instructions = new Bundle();
        instructions.putString("stream", "\nIf Hermesh shows Confirm authorization, tap Authenticate, "
                + "then authenticate in the Android system prompt. "
                + "Wait for the next instruction before approving on the trusted device.\n");
        sendStatus(1, instructions);
        click(activity, "Request pairing", "请求配对");
        long deadline = SystemClock.uptimeMillis() + 180000;
        Predicate<View> waiting = label("Waiting for approval", "等待授权");
        Predicate<View> sessions = label("Sessions", "会话");
        Predicate<View> digits = label("Confirm approval", "确认授权");
        Predicate<View> problem = view -> view instanceof TextView text && text.isShown()
                && text.getAccessibilityLiveRegion() == View.ACCESSIBILITY_LIVE_REGION_POLITE
                && text.getCurrentTextColor() == HermeshUi.RED && !blank(text.getText().toString());
        View stage = awaitView(activity, waiting.or(sessions).or(digits).or(problem), 180000, "a pairing status");
        boolean showedWaiting = waiting.test(stage);
        if (showedWaiting) {
            awaitText(activity, "PAIRING REQUEST CODE", "配对请求码", 5000);
            awaitView(activity, view -> view instanceof TextView text
                            && text.getText().toString().matches("[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){2}"),
                    5000, "the pairing request code value");
            Bundle ready = new Bundle();
            ready.putString("stream", "\nAndroid is waiting for approval. " + (blank(expectedFailure)
                    ? "Approve this request on the trusted test device now.\n"
                    : "Trigger the expected failure on the test workspace.\n"));
            sendStatus(1, ready);
            stage = awaitView(activity, sessions.or(digits).or(problem),
                    Math.max(500, deadline - SystemClock.uptimeMillis()), "the approval or pairing failure");
        }
        require(!digits.test(stage), "A one-time invitation unexpectedly required a two-digit match.");
        if (!blank(expectedFailure)) {
            require(problem.test(stage) && ((TextView) stage).getText().toString().contains(expectedFailure),
                    "Hermesh did not show the expected inline pairing failure.");
            awaitText(activity, "Join workspace", "加入工作台", 5000);
            requireSameIdentity(before, readStatus());
            return;
        }
        require(!problem.test(stage), "Hermesh displayed an inline pairing error instead of joining the workspace.");
        require(showedWaiting, "The invitation did not expose its waiting-for-approval request. Approve only after the test prompts.");
        JSONObject paired = readStatus();
        require(paired.optBoolean("initialized") && !paired.optBoolean("localMachineEnabled")
                        && target.owner.equals(paired.optString("ownerId")), "Android did not join the invitation's workspace.");
        checkWorkspace(activity);
    }

    private boolean hasFixtureChecks() {
        return "true".equals(arguments.getString("fixtureOverview"))
                || "true".equals(arguments.getString("fixtureGrants"))
                || !blank(arguments.getString("fixtureGrantReview"))
                || !blank(arguments.getString("fixtureGrantActivity"))
                || "true".equals(arguments.getString("fixtureNotifications"))
                || "true".equals(arguments.getString("fixtureWorkspaceErasePreview"))
                || "true".equals(arguments.getString("fixtureStartOptions"))
                || "true".equals(arguments.getString("fixtureMachinePairingGuide"))
                || "true".equals(arguments.getString("fixtureApprovalScanner"))
                || !blank(arguments.getString("fixtureApprovalQrCode"))
                || !blank(arguments.getString("fixtureApprovalQrLabel"))
                || !blank(arguments.getString("fixtureEnvironment"))
                || !blank(arguments.getString("fixtureEnvironmentProjectId"))
                || !blank(arguments.getString("fixtureMachineAgent"))
                || !blank(arguments.getString("fixtureMachineProvider"))
                || "true".equals(arguments.getString("fixtureProjectFolderCreate"))
                || !blank(arguments.getString("fixtureHerMessage"))
                || "true".equals(arguments.getString("fixtureHerEnvironment"))
                || "true".equals(arguments.getString("fixtureHerBrowser"))
                || "true".equals(arguments.getString("fixtureHerConversationPermissions"))
                || !blank(arguments.getString("fixtureHerModelProvider"))
                || !blank(arguments.getString("fixtureHerWorkspaceTasks"))
                || !blank(arguments.getString("fixtureHerProgressAgent"))
                || !blank(arguments.getString("fixtureHerProgressStep"))
                || !blank(arguments.getString("fixtureHerEarlierStep"))
                || "true".equals(arguments.getString("fixtureHerAuthoring"))
                || !blank(arguments.getString("fixtureHerDelivery"))
                || !blank(arguments.getString("fixtureHerDeliveryExcerpt"))
                || !blank(arguments.getString("fixtureHerDeliverySearch"))
                || "true".equals(arguments.getString("fixtureHerLargeDelivery"))
                || !blank(arguments.getString("fixtureHerConnector"))
                || !blank(arguments.getString("fixtureHerConnectorTool"))
                || !blank(arguments.getString("fixtureHerConnectorAuth"))
                || "true".equals(arguments.getString("fixtureHerConnectorAdd"))
                || !blank(arguments.getString("fixtureQueueSession"))
                || "true".equals(arguments.getString("fixtureQueueBatch"))
                || !blank(arguments.getString("fixtureSearchTitle"))
                || "true".equals(arguments.getString("fixtureAttachmentPicker"))
                || !blank(arguments.getString("fixtureAttachmentName"))
                || !blank(arguments.getString("fixtureAttachmentExcerpt"))
                || "true".equals(arguments.getString("fixtureSessionInfo"))
                || "true".equals(arguments.getString("fixtureSessionModel"))
                || "true".equals(arguments.getString("fixtureSessionMode"))
                || "true".equals(arguments.getString("fixtureSessionRetry"))
                || !blank(arguments.getString("fixtureSessionTitle"));
    }

    private void checkWorkspace(Activity activity) {
        if ("true".equals(arguments.getString("fixtureOverview"))) checkOverview(activity);
        String grantReview = arguments.getString("fixtureGrantReview");
        String grantActivity = arguments.getString("fixtureGrantActivity");
        if ("true".equals(arguments.getString("fixtureGrants")) || !blank(grantReview) || !blank(grantActivity)) {
            checkGrants(activity, grantReview, grantActivity);
        }
        if ("true".equals(arguments.getString("fixtureNotifications"))) checkNotificationSettings(activity);
        if ("true".equals(arguments.getString("fixtureWorkspaceErasePreview"))) checkWorkspaceErasePreview(activity);
        if ("true".equals(arguments.getString("fixtureStartOptions"))) checkStartOptions(activity);
        if ("true".equals(arguments.getString("fixtureMachinePairingGuide"))) checkMachinePairingGuide(activity);
        String approvalQr = arguments.getString("fixtureApprovalQrCode");
        String approvalLabel = arguments.getString("fixtureApprovalQrLabel");
        require(blank(approvalQr) == blank(approvalLabel), "The fixture QR code and machine label are required together.");
        if ("true".equals(arguments.getString("fixtureApprovalScanner")) || !blank(approvalQr)) {
            checkApprovalScanner(activity, approvalQr, approvalLabel);
        }
        String machine = arguments.getString("fixtureEnvironment");
        String project = arguments.getString("fixtureEnvironmentProjectId");
        String agent = arguments.getString("fixtureMachineAgent");
        String provider = arguments.getString("fixtureMachineProvider");
        boolean newFolder = "true".equals(arguments.getString("fixtureProjectFolderCreate"));
        require(!blank(machine) || blank(project) && blank(agent) && blank(provider) && !newFolder,
                "Machine project and coding agent checks require fixtureEnvironment.");
        if (!blank(machine)) checkEnvironment(activity, machine, project, agent, provider, newFolder);
        String herMessage = arguments.getString("fixtureHerMessage");
        boolean herEnvironment = "true".equals(arguments.getString("fixtureHerEnvironment"));
        boolean herBrowser = "true".equals(arguments.getString("fixtureHerBrowser"));
        boolean herPermissions = "true".equals(arguments.getString("fixtureHerConversationPermissions"));
        String herTasks = arguments.getString("fixtureHerWorkspaceTasks");
        String herProgress = arguments.getString("fixtureHerProgressAgent");
        require(!blank(herProgress) || blank(arguments.getString("fixtureHerProgressStep"))
                && blank(arguments.getString("fixtureHerEarlierStep")), "Her progress steps require fixtureHerProgressAgent.");
        boolean authoring = "true".equals(arguments.getString("fixtureHerAuthoring"));
        String delivery = arguments.getString("fixtureHerDelivery");
        String deliveryExcerpt = arguments.getString("fixtureHerDeliveryExcerpt");
        boolean largeDelivery = "true".equals(arguments.getString("fixtureHerLargeDelivery"));
        require(blank(deliveryExcerpt) || !blank(delivery), "fixtureHerDeliveryExcerpt requires fixtureHerDelivery.");
        require(!largeDelivery || !blank(delivery) && blank(deliveryExcerpt),
                "fixtureHerLargeDelivery requires fixtureHerDelivery and no preview excerpt.");
        String connector = arguments.getString("fixtureHerConnector");
        require(blank(arguments.getString("fixtureHerConnectorTool")) || !blank(connector),
                "fixtureHerConnectorTool requires fixtureHerConnector.");
        String connectorAuth = arguments.getString("fixtureHerConnectorAuth");
        require(blank(connectorAuth) || !blank(connector) && ("sign-in".equals(connectorAuth) || "sign-out".equals(connectorAuth)),
                "fixtureHerConnectorAuth requires fixtureHerConnector and must be sign-in or sign-out.");
        boolean addConnector = "true".equals(arguments.getString("fixtureHerConnectorAdd"));
        if (herEnvironment || herBrowser || herPermissions || !blank(herMessage) || !blank(herTasks) || authoring || !blank(delivery)
                || !blank(arguments.getString("fixtureHerDeliverySearch")) || !blank(arguments.getString("fixtureHerModelProvider"))
                || !blank(connector) || addConnector || !blank(herProgress)) {
            checkHer(activity, herMessage, herEnvironment, herTasks, authoring, delivery, deliveryExcerpt);
        }
        String searchTitle = arguments.getString("fixtureSearchTitle");
        if (!blank(searchTitle)) checkLibrary(activity, searchTitle);
        String queueSession = arguments.getString("fixtureQueueSession");
        boolean queueBatch = "true".equals(arguments.getString("fixtureQueueBatch"));
        require(!queueBatch || !blank(queueSession), "fixtureQueueBatch requires fixtureQueueSession.");
        if (!blank(queueSession)) checkQueue(activity, queueSession, queueBatch);
        checkFixtureSession(activity);
    }

    private void checkMachinePairingGuide(Activity activity) {
        String guide = "Add a machine", zhGuide = "添加机器";
        String code = "Enter a pairing code or link", zhCode = "输入配对码或链接";
        chooseWorkspaceMenu(activity, "Machines", "机器");
        awaitText(activity, "Connected machines", "工作台中的机器", 5000);
        click(activity, guide, zhGuide);
        awaitDialog(guide, zhGuide, "Install the app", "安装桌面应用");
        clickDialog(guide, zhGuide, "Windows", "Windows");
        clickDialog(guide, zhGuide, "Terminal command", "终端命令");
        clickDialog(guide, zhGuide, "Linux", "Linux");
        awaitDialog(guide, zhGuide, "Review pairing requests", "查看配对请求");
        clickDialog(guide, zhGuide, "Enter a pairing code", "输入配对码");
        awaitDialog(code, zhCode, "Find", "查找");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog(code, zhCode, cancel, cancel);
        awaitText(activity, "Account and devices", "账号与设备", 5000);
        clickIcon(activity, "Back", "返回");
        awaitText(activity, "Sessions", "会话", 5000);
    }

    private void checkApprovalScanner(Activity activity, String qr, String machineLabel) {
        boolean camera = getTargetContext().getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY);
        if (camera || !blank(qr)) require(getTargetContext().checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED, "Grant camera access before the optional approval scanner test.");
        require(blank(qr) || camera && PairingApprovalScan.code(qr) != null,
                "Use a valid pairing QR fixture on a device with a camera.");
        chooseWorkspaceMenu(activity, "Settings", "设置");
        QrScanActivity scanner = (QrScanActivity) openChild(activity, "ai.hermesh.android.QrScanActivity",
                "Scan a pairing code", "扫描配对二维码");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        try {
            awaitText(scanner, "Scan a pairing code", "扫描配对二维码", 5000);
            if (blank(qr)) {
                click(scanner, "Enter the pairing code instead", "改为输入配对码");
                String title = "Enter a pairing code or link", zhTitle = "输入配对码或链接";
                awaitDialog(title, zhTitle, "Find", "查找", 30000);
                clickDialog(title, zhTitle, cancel, cancel);
            } else {
                runOnMainSync(() -> scanner.acceptBarcode("https://example.invalid/not-a-pairing-code"));
                awaitText(scanner, "This QR code does not contain a Hermesh pairing code.",
                        "此二维码不包含 Hermesh 配对码。", 5000);
                runOnMainSync(() -> scanner.acceptBarcode(qr));
                String title = "Approve pairing for " + machineLabel, zhTitle = "批准配对：" + machineLabel;
                awaitDialog(title, zhTitle, "Approve", "批准", 45000);
                clickDialog(title, zhTitle, cancel, cancel);
            }
        } finally {
            runOnMainSync(scanner::finish);
        }
        clickIcon(activity, "Back", "返回");
        awaitText(activity, "Sessions", "会话", 5000);
    }

    private void checkWorkspaceErasePreview(Activity activity) {
        chooseWorkspaceMenu(activity, "Settings", "设置");
        click(activity, "Erase workspace…", "清除整个工作台…");
        String title = "Erase workspace", zhTitle = "清除工作台";
        awaitDialog(title, zhTitle, view -> view instanceof EditText edit
                        && matches(edit.getHint(), "Type the account or relay address", "输入账号或中继地址"),
                30000, "the read-only workspace erase preview");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog(title, zhTitle, cancel, cancel);
        clickIcon(activity, "Back", "返回");
        awaitText(activity, "Sessions", "会话", 5000);
    }

    private void checkLibrary(Activity activity, String title) {
        EditText search = (EditText) awaitView(activity, view -> view instanceof EditText edit
                && matches(edit.getHint(), "Search sessions", "搜索会话"), 5000, "session search");
        click(activity, "View options", "显示选项");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog("View options", "显示选项", cancel, cancel);
        AtomicReference<String> previous = new AtomicReference<>();
        runOnMainSync(() -> {
            previous.set(search.getText().toString());
            search.setText(title);
        });
        try {
            awaitText(activity, title, title, 30000);
            runOnMainSync(() -> search.setText("hermesh fixture intentionally unmatched 6641D9"));
            awaitText(activity, "No sessions to show", "没有可显示的会话", 5000);
        } finally {
            runOnMainSync(() -> search.setText(previous.get()));
        }
    }

    private void checkStartOptions(Activity activity) {
        chooseWorkspaceMenu(activity, "New session", "新建会话");
        String title = "New coding session", zhTitle = "新建编码会话";
        awaitDialog(title, zhTitle, "Reasoning effort", "推理强度", 25000);
        clickDialog(title, zhTitle, "Project default", "项目默认设置");
        clickDialog("Workspace", "工作区", "Separate Git worktree", "独立 Git 工作树");
        awaitDialog(title, zhTitle, "Start branch", "起始分支", 25000);
        awaitDialog(title, zhTitle, "Start from remote", "从远程分支开始");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog(title, zhTitle, cancel, cancel);
    }

    private void checkEnvironment(Activity activity, String name, String project, String agent, String provider,
                                  boolean newFolder) {
        chooseWorkspaceMenu(activity, "Machines", "机器");
        awaitText(activity, "Connected machines", "工作台中的机器", 5000);
        awaitText(activity, name, name, 30000);
        click(activity, name, name);
        awaitDialog(name, name, "Projects", "项目");
        String ok = getTargetContext().getString(android.R.string.ok);
        if (!blank(project)) {
            String cancel = getTargetContext().getString(android.R.string.cancel);
            clickDialog(name, name, "Edit project · " + project, "编辑项目 · " + project);
            awaitDialog("Edit project", "编辑项目", project, project, 30000);
            clickDialog("Edit project", "编辑项目", cancel, cancel);
            clickDialog(name, name, "Worktree storage", "工作树存储");
            awaitDialog("Worktree storage", "工作树存储", view -> view instanceof TextView text
                    && (matches(text.getText(), "Automatic cleanup is on", "自动清理已开启")
                    || matches(text.getText(), "Automatic cleanup is off", "自动清理已关闭")),
                    30000, "the machine's current worktree storage policy");
            clickDialog("Worktree storage", "工作树存储", ok, ok);
        }
        if (!blank(agent)) {
            String title = "Coding agents", zhTitle = "编码智能体";
            clickDialog(name, name, title, zhTitle);
            awaitDialog(title, zhTitle, agent, agent, 30000);
            clickDialog(title, zhTitle, ok, ok);
        }
        if (!blank(provider)) {
            String title = "Install or sign in to coding agents", zhTitle = "安装或登录编码智能体";
            clickDialog(name, name, title, zhTitle);
            awaitDialog(title, zhTitle, provider, provider, 30000);
            awaitDialog(title, zhTitle, "Refresh provider status", "刷新代理状态", 30000);
            clickDialog(title, zhTitle, ok, ok);
        }
        if (newFolder) {
            clickDialog(name, name, "Add project", "添加项目");
            String browser = "Browse folders", zhBrowser = "浏览目录";
            String folder = "New folder", zhFolder = "新建目录";
            clickDialog(browser, zhBrowser, "New folder…", "新建目录…");
            String cancel = getTargetContext().getString(android.R.string.cancel);
            clickDialog(folder, zhFolder, cancel, cancel);
            clickDialog(browser, zhBrowser, cancel, cancel);
        }
        clickDialog(name, name, ok, ok);
        chooseWorkspaceMenu(activity, "Sessions", "会话");
    }

    private void checkGrants(Activity activity, String pendingLabel, String detailLabel) {
        chooseWorkspaceMenu(activity, "Settings", "设置");
        awaitText(activity, "Account and devices", "账号与设备", 5000);
        click(activity, "Agent access and MCP", "代理授权和 MCP");
        String grants = "Agent grants", zhGrants = "智能体授权";
        awaitDialog(grants, zhGrants, "CLI connections", "CLI 连接");
        awaitDialog(grants, zhGrants, "MCP connections", "MCP 连接");
        if (!blank(pendingLabel)) {
            String review = "Approve " + pendingLabel, zhReview = "批准 " + pendingLabel;
            clickDialog(grants, zhGrants, "Review " + pendingLabel, "审查 " + pendingLabel);
            awaitDialog(review, zhReview, "Machine", "机器");
            awaitDialog(review, zhReview, "Projects", "项目");
            awaitDialog(review, zhReview, "Coding agents", "编码智能体");
            awaitDialog(review, zhReview, view -> !view.isEnabled()
                            && label("Review and sign", "审查并签名").test(view),
                    5000, "the disabled signing action before selecting access");
            String cancel = getTargetContext().getString(android.R.string.cancel);
            clickDialog(review, zhReview, cancel, cancel);
        }
        String ok = getTargetContext().getString(android.R.string.ok);
        if (!blank(detailLabel)) {
            click(awaitDialog(grants, zhGrants, view -> view.isClickable() && view instanceof TextView text
                            && text.getText().toString().startsWith(detailLabel + " · "),
                    30000, "the named grant row"), detailLabel);
            awaitDialog(detailLabel, detailLabel, "Grant activity", "授权活动");
            awaitDialog(detailLabel, detailLabel, view -> view instanceof TextView text
                            && (text.getText().toString().startsWith("Last online")
                            || text.getText().toString().startsWith("上次在线")),
                    5000, "the named grant's last online activity");
            awaitDialog(detailLabel, detailLabel, label("Recently synced sessions", "最近同步的会话")
                            .or(label("No synced sessions from this agent.", "还没有同步到该智能体发起的会话。")),
                    5000, "the named grant's synced session section");
            clickDialog(detailLabel, detailLabel, ok, ok);
        }
        clickDialog(grants, zhGrants, ok, ok);
        runOnMainSync(activity::onBackPressed);
        awaitText(activity, "Sessions", "会话", 5000);
    }

    private void checkNotificationConsent(Activity activity) {
        boolean enabled = PushSettings.enabled(activity);
        boolean systemAllowed = PushSettings.systemAllowed(activity);
        AtomicBoolean onEnable = new AtomicBoolean();
        AtomicBoolean onChange = new AtomicBoolean();
        runOnMainSync(() -> PushSettings.show(activity, false, () -> onEnable.set(true), () -> onChange.set(true)));
        checkUnconfiguredNotificationDialog();
        require(!onEnable.get() && !onChange.get(), "An unconfigured build offered to change notifications.");
        if (!enabled || !systemAllowed) {
            runOnMainSync(() -> PushSettings.show(activity, true, () -> onEnable.set(true), () -> onChange.set(true)));
            if (enabled) {
                awaitDialog("Notifications", "通知", "Android is blocking Hermesh notifications.", "Android 已阻止 Hermesh 通知。");
            } else {
                awaitDialog("Notifications", "通知", "Push notifications are off on this device.", "此设备未开启推送通知。");
            }
            require(!onEnable.get() && !onChange.get(), "Opening the notification dialog started opt-in.");
            if (enabled) clickDialog("Notifications", "通知", "Allow Android notifications", "允许 Android 通知");
            else clickDialog("Notifications", "通知", "Enable notifications", "开启通知");
            require(onEnable.get() && !onChange.get(), "An explicit tap did not invoke the isolated opt-in callback.");
        }
        require(PushSettings.enabled(activity) == enabled && PushSettings.systemAllowed(activity) == systemAllowed,
                "The test changed a notification setting or Android permission.");
    }

    private void checkUnconfiguredNotificationDialog() {
        awaitDialog("Notifications", "通知", "Encrypted push is not configured in this build.", "此版本尚未配置加密推送。");
        View category = awaitDialog("Notifications", "通知",
                view -> !view.isEnabled() && label("Her replies", "Her 的回复").test(view),
                5000, "disabled notification categories in an unconfigured build");
        runOnMainSync(() -> require(find(category.getRootView(), label("Enable notifications", "开启通知")) == null,
                "An unconfigured build exposed a notification opt-in command."));
        String ok = getTargetContext().getString(android.R.string.ok);
        clickDialog("Notifications", "通知", ok, ok);
    }

    private void checkNotificationSettings(Activity activity) {
        boolean systemAllowed = PushSettings.systemAllowed(activity);
        chooseWorkspaceMenu(activity, "Settings", "设置");
        click(activity, "Notifications", "通知");
        checkUnconfiguredNotificationDialog();
        require(PushSettings.systemAllowed(activity) == systemAllowed, "Viewing notifications changed Android permission.");
        runOnMainSync(activity::onBackPressed);
        awaitText(activity, "Sessions", "会话", 5000);
    }

    private void checkQueue(Activity activity, String title, boolean batch) {
        awaitText(activity, title, title, 30000);
        click(activity, title, title);
        clickIcon(activity, "Session actions", "会话操作");
        clickDialog(title, title, "Queued messages", "排队消息");
        String text = arguments.getString("fixtureQueueMessage");
        if (blank(text) && !batch) {
            awaitDialog("Queued messages", "排队中的消息",
                    "There are no queued turns.", "没有排队中的轮次。", 30000);
        } else if (!blank(text)) {
            awaitDialog("Queued messages", "排队中的消息", text, text, 30000);
        }
        if (batch) {
            String en = "Merge into one", zh = "合并为一条";
            click(awaitDialog("Queued messages", "排队中的消息",
                    view -> view.isEnabled() && label(en, zh).test(view), 30000, en), en);
            String cancel = getTargetContext().getString(android.R.string.cancel);
            clickDialog("Merge these queued messages?", "合并这些排队消息？", cancel, cancel);
            if (!blank(text)) awaitDialog("Queued messages", "排队中的消息", text, text);
        }
        String ok = getTargetContext().getString(android.R.string.ok);
        clickDialog("Queued messages", "排队中的消息", ok, ok);
        runOnMainSync(activity::onBackPressed);
        awaitText(activity, "Sessions", "会话", 5000);
    }

    private void checkHer(Activity activity, String excerpt, boolean environment, String tasks,
                          boolean authoring, String delivery, String deliveryExcerpt) {
        chooseWorkspaceMenu(activity, "Her", "Her");
        awaitText(activity, "Environment", "环境", 5000);
        awaitText(activity, "Conversation", "对话", 5000);
        if (!blank(excerpt)) {
            awaitView(activity, view -> view instanceof TextView text
                    && text.getText().toString().contains(excerpt), 30000, "the known Her reply");
        }
        String connector = arguments.getString("fixtureHerConnector");
        boolean addConnector = "true".equals(arguments.getString("fixtureHerConnectorAdd"));
        boolean browser = "true".equals(arguments.getString("fixtureHerBrowser"));
        boolean permissions = "true".equals(arguments.getString("fixtureHerConversationPermissions"));
        String deliverySearch = arguments.getString("fixtureHerDeliverySearch");
        String modelProvider = arguments.getString("fixtureHerModelProvider");
        String progressAgent = arguments.getString("fixtureHerProgressAgent");
        if (environment || browser || permissions || !blank(modelProvider) || !blank(tasks) || !blank(delivery)
                || !blank(deliverySearch) || !blank(connector) || addConnector || !blank(progressAgent)) {
            String title = "Her environment", zhTitle = "Her 的运行环境";
            openHerEnvironment(activity);
            awaitDialog(title, zhTitle, "Model", "模型");
            awaitDialog(title, zhTitle, "Storage", "存储空间");
            if (environment) {
                awaitDialog(title, zhTitle, view -> view instanceof TextView text
                        && (text.getText().toString().startsWith("Total: ")
                        || text.getText().toString().startsWith("总计：")), 30000, "the machine's Her storage usage");
            }
            if (browser) {
                clickDialog(title, zhTitle, "Browser", "浏览器");
                awaitDialog("Browser", "浏览器", "Refresh", "刷新", 30000);
                awaitDialog("Browser", "浏览器", "Browser control", "浏览器控制", 30000);
                awaitDialog("Browser", "浏览器", "Site permissions", "站点权限");
                clickDialog("Browser", "浏览器", "Done", "完成");
            }
            if (permissions) {
                awaitDialog(title, zhTitle, "Conversation permissions", "对话权限", 30000);
                String review = "Review permission modes", zhReview = "查看权限模式";
                clickDialog(title, zhTitle, review, zhReview);
                awaitDialog(review, zhReview, label("Full access", "完全访问")
                        .or(label("Full access · Current", "完全访问 · 当前")), 5000, "the full access explanation row");
                clickDialog(review, zhReview, "Done", "完成");
                Predicate<View> manual = label("Before acting: Ask every time", "执行前：每次都询问");
                Predicate<View> ask = view -> view.isClickable() && view.isEnabled()
                        && label("Ask every time", "每次都询问").test(view);
                View choice = awaitDialog(title, zhTitle, manual.or(ask), 30000, "a known Her permission mode");
                AtomicBoolean mayTighten = new AtomicBoolean();
                runOnMainSync(() -> mayTighten.set(ask.test(choice)));
                if (mayTighten.get()) {
                    click(choice, "Ask every time");
                    String confirm = "Ask every time in this conversation?", zhConfirm = "在此对话中每次都询问？";
                    awaitDialog(confirm, zhConfirm, "Apply", "应用");
                    String cancel = getTargetContext().getString(android.R.string.cancel);
                    clickDialog(confirm, zhConfirm, cancel, cancel);
                    awaitDialog(title, zhTitle, "Ask every time", "每次都询问");
                }
            }
            if (!blank(modelProvider)) {
                String providers = "Model providers", zhProviders = "模型服务";
                clickDialog(title, zhTitle, providers, zhProviders);
                click(awaitDialog(providers, zhProviders, view -> view.isClickable() && label(modelProvider, modelProvider).test(view),
                        30000, "the named model provider"), modelProvider);
                awaitDialog(modelProvider, modelProvider, "Model availability", "模型可用性");
                clickDialog(modelProvider, modelProvider, "Done", "完成");
                clickDialog(providers, zhProviders, "Done", "完成");
            }
            if (!blank(tasks) || !blank(delivery) || !blank(deliverySearch) || !blank(progressAgent)) {
                String workspace = "Workspace details", zhWorkspace = "工作区详情";
                clickDialog(title, zhTitle, workspace, zhWorkspace);
                if (!blank(tasks)) {
                    clickDialog(workspace, zhWorkspace, "Scheduled tasks", "定时任务");
                    String expected = tasks.equals("empty") ? "No scheduled tasks yet." : tasks;
                    String zhExpected = tasks.equals("empty") ? "暂无定时任务。" : tasks;
                    awaitDialog(workspace, zhWorkspace, expected, zhExpected, 30000);
                    clickDialog(workspace, zhWorkspace, "Back", "返回");
                    awaitDialog(workspace, zhWorkspace, "Memory", "记忆");
                    awaitDialog(workspace, zhWorkspace, "Files Her sent", "Her 发送的文件");
                }
                if (!blank(progressAgent)) checkHerProgress(workspace, zhWorkspace, progressAgent);
                if (!blank(deliverySearch)) {
                    checkHerDeliverySearch(workspace, zhWorkspace, deliverySearch);
                    if (!blank(delivery)) clickDialog(workspace, zhWorkspace, "Back", "返回");
                }
                if (!blank(delivery)) checkHerDelivery(workspace, zhWorkspace, delivery, deliveryExcerpt);
                clickDialog(workspace, zhWorkspace, "Done", "完成");
            }
            if (addConnector) {
                clickDialog(title, zhTitle, "Connectors", "连接器");
                checkHerConnectorAdd();
            }
            if (!blank(connector)) {
                clickDialog(title, zhTitle, "Connectors", "连接器");
                checkHerConnector(connector, arguments.getString("fixtureHerConnectorTool"),
                        arguments.getString("fixtureHerConnectorAuth"));
            }
            clickDialog(title, zhTitle, "Done", "完成");
        }
        if (authoring) checkHerAuthoring(activity);
        chooseWorkspaceMenu(activity, "Sessions", "会话");
    }

    private void checkHerProgress(String title, String zhTitle, String agent) {
        clickDialog(title, zhTitle, "Progress", "进度");
        View row = awaitDialog(title, zhTitle, label(agent, agent), 30000, "the named delegated task");
        click(row, agent);
        awaitDialog(title, zhTitle, "Delegated task", "委派任务");
        String step = arguments.getString("fixtureHerProgressStep");
        if (!blank(step)) {
            awaitDialog(title, zhTitle, view -> view instanceof TextView text
                    && text.getText().toString().contains(step), 5000, "the known current step");
        }
        String earlier = arguments.getString("fixtureHerEarlierStep");
        if (!blank(earlier)) {
            clickDialog(title, zhTitle, "Earlier steps", "更早步骤");
            awaitDialog(title, zhTitle, view -> view instanceof TextView text
                    && text.getText().toString().contains(earlier), 30000, "the known earlier step");
        }
        clickDialog(title, zhTitle, "Back", "返回");
        awaitDialog(title, zhTitle, "Progress", "进度");
        clickDialog(title, zhTitle, "Back", "返回");
        awaitDialog(title, zhTitle, "Scheduled tasks", "定时任务");
    }

    private void checkWelcomeAppearance(Activity activity) {
        View heading = awaitText(activity, "Welcome to Hermesh", "欢迎使用 Hermesh", 5000);
        TextView demo = (TextView) awaitText(activity, "Try it first", "先体验", 5000);
        TextView scan = (TextView) awaitText(activity, "Scan the QR code on your computer", "扫描电脑上的二维码", 5000);
        TextView signIn = (TextView) awaitText(activity, "Sign in with account", "使用账号登录", 5000);
        SessionModelInstrumentation.onMain(this, () -> {
            int[] demoAt = new int[2], headingAt = new int[2];
            demo.getLocationInWindow(demoAt);
            heading.getLocationInWindow(headingAt);
            require(heading.isAccessibilityHeading() && demoAt[1] < headingAt[1],
                    "The welcome preview action should sit on the brand row above the title.");
            require(scan.getCurrentTextColor() == 0xff09090b && signIn.getCurrentTextColor() == 0xfffafafa,
                    "The welcome should show a white primary action and a lighter label on its secondary action.");
            int lightIcons = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            var insets = activity.getWindow().getInsetsController();
            require(insets != null && (insets.getSystemBarsAppearance() & lightIcons) == 0,
                    "Android system icons should stay legible over the ink welcome.");
        });
    }

    private void checkHerConnector(String connector, String tool, String auth) {
        String title = "Connectors", zhTitle = "连接器";
        awaitDialog(title, zhTitle, "Connected", "已连接", 30000);
        click(awaitDialog(title, zhTitle, view -> view.isClickable() && label(connector, connector).test(view),
                30000, "the connected " + connector + " entry"), connector);
        if ("sign-in".equals(auth)) awaitDialog(title, zhTitle, "Sign in with browser", "在浏览器登录");
        if ("sign-out".equals(auth)) awaitDialog(title, zhTitle, "Sign out", "退出登录");
        if (!blank(tool)) {
            clickDialog(title, zhTitle, "Tools", "工具");
            awaitDialog(title, zhTitle, tool, tool, 30000);
        } else {
            awaitDialog(title, zhTitle, "Tools", "工具");
        }
        clickDialog(title, zhTitle, "Done", "完成");
    }

    private void checkHerConnectorAdd() {
        String title = "Connectors", zhTitle = "连接器";
        clickDialog(title, zhTitle, "Add a custom connector", "添加自定义连接器");
        checkHerConnectorAddForm();
        awaitDialog(title, zhTitle, "Add a custom connector", "添加自定义连接器");
        clickDialog(title, zhTitle, "Done", "完成");
    }

    private void checkHerConnectorAddConsent(Activity activity) {
        var add = new HerConnectorAdd(activity, new HermeshUi(activity), null);
        AtomicBoolean saved = new AtomicBoolean();
        try {
            // No connector transport is supplied: validation and cancel must never use it.
            runOnMainSync(() -> add.show("m_fixture", Set.of(), () -> true, (name, rows) -> saved.set(true)));
            checkHerConnectorAddForm();
            require(!saved.get(), "Canceling connector review reported a saved connector.");
        } finally {
            runOnMainSync(add::dismiss);
        }
    }

    private void checkHerConnectorAddForm() {
        String form = "Add a custom connector", zhForm = "添加自定义连接器";
        String review = "Check this address?", zhReview = "检查此地址？";
        String fixtureUrl = "https://example.invalid/mcp";
        // The local form accepts the address, but an explicit confirmation gates the first host request.
        EditText address = (EditText) awaitDialog(form, zhForm, view -> view instanceof EditText edit
                        && matches(edit.getHint(), "HTTPS address", "HTTPS 地址"),
                5000, "the custom connector HTTPS address");
        runOnMainSync(() -> address.setText("http://example.invalid/mcp"));
        clickDialog(form, zhForm, "Review address", "审核地址");
        awaitDialog(form, zhForm, view -> view == address && address.getError() != null,
                5000, "the inline HTTPS validation");
        runOnMainSync(() -> address.setText(fixtureUrl));
        clickDialog(form, zhForm, "Review address", "审核地址");
        awaitDialog(review, zhReview, view -> view instanceof TextView text
                && text.getText().toString().contains(fixtureUrl), 5000, "the precise uncontacted HTTPS address");
        awaitDialog(review, zhReview, "Check address", "检查地址");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog(review, zhReview, cancel, cancel);
    }

    private void checkHerDelivery(String workspace, String zhWorkspace, String file, String excerpt) {
        clickDialog(workspace, zhWorkspace, "Files Her sent", "Her 发送的文件");
        click(awaitDialog(workspace, zhWorkspace, file, file, 30000), file);
        clickDialog(workspace, zhWorkspace, "Open sent version", "打开已发送版本");
        awaitDialog(file, file, "Save a copy", "保存副本", 35000);
        if (!blank(excerpt)) {
            awaitDialog(file, file, view -> view instanceof TextView text
                    && text.getText().toString().contains(excerpt), 5000, "the verified Her file contents");
        }
        if ("true".equals(arguments.getString("fixtureHerLargeDelivery"))) {
            awaitDialog(file, file, view -> view instanceof TextView text
                            && (text.getText().toString().contains("Save this verified sent version without opening a preview.")
                            || text.getText().toString().contains("可以保存此已验证的发送版本，无需预览。")),
                    5000, "the large delivery save-only explanation");
        }
        clickDialog(file, file, "Close", "关闭");
    }

    private void checkHerDeliverySearch(String workspace, String zhWorkspace, String filename) {
        String search = "Search files", zhSearch = "搜索文件";
        clickDialog(workspace, zhWorkspace, "Files Her sent", "Her 发送的文件");
        clickDialog(workspace, zhWorkspace, search, zhSearch);
        EditText query = (EditText) awaitDialog(search, zhSearch, view -> view instanceof EditText edit
                        && matches(edit.getHint(), "Search names or what Her said", "搜索文件名或 Her 的说明"),
                5000, "the sent-file search text field");
        runOnMainSync(() -> query.setText(filename));
        clickDialog(search, zhSearch, "Search", "搜索");
        awaitDialog(workspace, zhWorkspace, "Search: " + filename, "搜索：" + filename);
        awaitDialog(workspace, zhWorkspace, view -> view.isClickable() && label(filename, filename).test(view),
                30000, "the matching sent file");
    }

    private void checkHerAuthoring(Activity activity) {
        awaitText(activity, "Main conversation", "主对话", 10000);
        Predicate<View> composer = view -> view instanceof EditText edit
                && matches(edit.getHint(), "Message Her…", "给 Her 发消息…");
        EditText before = (EditText) awaitView(activity, composer, 15000, "the Her composer");
        AtomicReference<String> original = new AtomicReference<>();
        runOnMainSync(() -> original.set(before.getText().toString()));
        try {
            openHerEnvironment(activity);
            clickDialog("Her environment", "Her 的运行环境", "Workspace details", "工作区详情");
            clickDialog("Workspace details", "工作区详情", "Scheduled tasks", "定时任务");
            clickDialog("Workspace details", "工作区详情", "New scheduled task", "新建定时任务");
            clickDialog("Draft a scheduled task?", "起草定时任务？", "Open draft", "打开草稿");
            String prefix = original.get().isBlank() ? "" : original.get() + "\n\n";
            awaitView(activity, view -> composer.test(view) && matches(((EditText) view).getText(),
                    prefix + "Set up a scheduled task for me: ", prefix + "请帮我设置定时任务："),
                    15000, "an unsent scheduled task draft preserving existing text");
        } finally {
            runOnMainSync(() -> {
                View current = find(activity.getWindow().getDecorView(), composer);
                if (current instanceof EditText edit) edit.setText(original.get());
            });
        }
    }

    private void openHerEnvironment(Activity activity) {
        String en = "Environment settings", zh = "环境设置";
        click(awaitView(activity, view -> view.isEnabled() && label(en, zh).test(view), 15000, en), en);
    }

    private void checkOverview(Activity activity) {
        chooseWorkspaceMenu(activity, "Overview", "概览");
        awaitText(activity, "Workspace overview", "工作台概览", 5000);
        click(activity, "Usage", "用量");
        awaitText(activity, "Sessions at work", "有活动的会话", 30000);
        click(activity, "Filter usage", "筛选用量");
        awaitDialog("Filter usage", "筛选用量", "Machine or project", "机器或项目");
        String cancel = getTargetContext().getString(android.R.string.cancel);
        clickDialog("Filter usage", "筛选用量", cancel, cancel);
        checkOverviewDay(activity);
        click(activity, "Today", "今天");
        awaitText(activity, "WORKING SESSIONS BY HOUR", "每小时有活动的会话", 30000);
        awaitText(activity, "Show bucket counts", "查看分时段计数", 5000);
        click(activity, "Limits", "额度");
        awaitText(activity,
                "These are the latest limits reported by your machines. Providers that do not report usage may have no data here.",
                "这里显示各台机器最近上报的额度。不会报告用量的服务商可能没有数据。", 5000);
        chooseWorkspaceMenu(activity, "Sessions", "会话");
        awaitText(activity, "Show archived", "显示已归档", 5000);
    }

    private void checkOverviewDay(Activity activity) {
        String title = "Last 18 weeks", zhTitle = "最近 18 周";
        awaitText(activity, title, zhTitle, 30000);
        click(activity, "Show daily counts", "查看每日用量");
        TextView day = (TextView) awaitDialog(title, zhTitle, view -> view instanceof TextView text
                && text.getText().toString().contains("  ·  ")
                && (text.getText().toString().endsWith(" tokens")
                || text.getText().toString().endsWith(" 个标记")), 5000, "a day with its token count");
        AtomicReference<String> date = new AtomicReference<>();
        runOnMainSync(() -> date.set(day.getText().toString().split("  ·  ", 2)[0]));
        click(day, "daily work details");
        awaitDialog(date.get(), date.get(), view -> view instanceof TextView text
                && (text.getText().toString().contains("Agent work time: ")
                || text.getText().toString().contains("智能体工作时长：")), 5000, "the selected day's work details");
        String ok = getTargetContext().getString(android.R.string.ok);
        clickDialog(date.get(), date.get(), ok, ok);
    }

    private void checkFixtureSession(Activity activity) {
        String title = arguments.getString("fixtureSessionTitle");
        boolean attachmentPicker = "true".equals(arguments.getString("fixtureAttachmentPicker"));
        String attachment = arguments.getString("fixtureAttachmentName");
        String attachmentExcerpt = arguments.getString("fixtureAttachmentExcerpt");
        boolean sessionInfo = "true".equals(arguments.getString("fixtureSessionInfo"));
        boolean sessionModel = "true".equals(arguments.getString("fixtureSessionModel"));
        boolean sessionMode = "true".equals(arguments.getString("fixtureSessionMode"));
        boolean retry = "true".equals(arguments.getString("fixtureSessionRetry"));
        require(!blank(title) || !sessionInfo && !sessionModel && !sessionMode && !retry && !attachmentPicker
                        && blank(attachment) && blank(attachmentExcerpt),
                "Session mode, model, info, retry and attachment checks require fixtureSessionTitle.");
        require(blank(attachmentExcerpt) || !blank(attachment), "fixtureAttachmentExcerpt requires fixtureAttachmentName.");
        if (!blank(title)) {
            awaitText(activity, title, title, 30000);
            click(activity, title, title);
            awaitView(activity, view -> view instanceof EditText edit
                    && matches(edit.getHint(), "Message this session…", "发送消息到此会话…"),
                    15000, "the conversation composer");
            String excerpt = arguments.getString("fixtureMessage");
            if (!blank(excerpt)) {
                awaitView(activity, view -> view instanceof TextView text
                        && text.getText().toString().contains(excerpt), 30000, "the fixture message");
            }
            if (sessionInfo) {
                String info = "Session info", zhInfo = "会话信息";
                clickIcon(activity, "Session actions", "会话操作");
                clickDialog(title, title, info, zhInfo);
                awaitDialog(info, zhInfo, "Environment", "运行环境", 30000);
                awaitDialog(info, zhInfo, "Coding agent", "编码智能体");
                awaitDialog(info, zhInfo, "Session ID", "会话 ID");
                clickDialog(info, zhInfo, "Close", "关闭");
            }
            if (sessionModel) {
                String model = "Model and reasoning", zhModel = "模型与推理";
                clickIcon(activity, "Session actions", "会话操作");
                clickDialog(title, title, "Model settings", "模型设置");
                awaitDialog(model, zhModel, "Model", "模型", 30000);
                String cancel = getTargetContext().getString(android.R.string.cancel);
                clickDialog(model, zhModel, cancel, cancel);
            }
            if (sessionMode) {
                String mode = "Session mode", zhMode = "会话模式";
                clickIcon(activity, "Session actions", "会话操作");
                clickDialog(title, title, mode, zhMode);
                awaitDialog(mode, zhMode, "Code", "编码", 30000);
                awaitDialog(mode, zhMode, "Plan", "规划");
                String cancel = getTargetContext().getString(android.R.string.cancel);
                clickDialog(mode, zhMode, cancel, cancel);
            }
            if (retry) {
                String action = "Retry failed turn", zhAction = "重试失败轮次";
                click(awaitText(activity, action, zhAction, 30000), action);
                awaitDialog(action, zhAction, "Retry", "重试");
                String cancel = getTargetContext().getString(android.R.string.cancel);
                clickDialog(action, zhAction, cancel, cancel);
                awaitText(activity, action, zhAction, 5000);
            }
            if (attachmentPicker) checkAttachmentPicker(activity);
            if (!blank(attachment)) {
                click(awaitText(activity, attachment, attachment, 30000), attachment);
                awaitDialog(attachment, attachment, "Save a copy", "保存副本", 35000);
                if (!blank(attachmentExcerpt)) {
                    awaitDialog(attachment, attachment, view -> view instanceof TextView text
                            && text.getText().toString().contains(attachmentExcerpt), 5000,
                            "the verified text attachment preview");
                }
                clickDialog(attachment, attachment, "Close", "关闭");
            }
        }
    }

    private void checkAttachmentPicker(Activity activity) {
        IntentFilter filter = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT);
        filter.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            filter.addDataType("*/*");
        } catch (IntentFilter.MalformedMimeTypeException invalid) {
            throw new AssertionError(invalid);
        }
        ActivityMonitor picker = addMonitor(filter, new ActivityResult(Activity.RESULT_CANCELED, null), true);
        try {
            Predicate<View> attach = view -> view.isEnabled() && view.isClickable()
                    && matches(view.getContentDescription(), "Attach files", "添加附件");
            click(awaitView(activity, attach, 15000, "the attachment-capable composer"), "Attach files");
            await(() -> picker.getHits() == 1 ? activity.getWindow().getDecorView() : null, 5000,
                    "the Android open document request");
            awaitView(activity, attach, 5000, "the attachment composer after picker cancellation");
        } finally {
            removeMonitor(picker);
        }
    }

    private void openInvitation(Activity activity, String invite) {
        openBrowsableLink(activity, invite);
        awaitInvitationField(activity, invite);
    }

    private void openBrowsableLink(Activity activity, String link) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(link))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(getTargetContext().getPackageName());
        ResolveInfo handler = getTargetContext().getPackageManager().resolveActivity(intent, 0);
        require(handler != null && handler.activityInfo.exported
                        && activity.getClass().getName().equals(handler.activityInfo.name),
                "The browsable link does not resolve to Hermesh.");
        runOnMainSync(() -> activity.startActivity(intent));
    }

    private void awaitInvitationField(Activity activity, String invite) {
        awaitView(activity, view -> view instanceof EditText edit && invite.contentEquals(edit.getText()),
                10000, "the invitation in the join form");
    }

    private void click(Activity activity, String en, String zh) {
        click(awaitText(activity, en, zh, 5000), en);
    }

    private void clickIcon(Activity activity, String en, String zh) {
        click(awaitView(activity, view -> view.isClickable()
                && matches(view.getContentDescription(), en, zh), 5000, en), en);
    }

    private void clickDialog(String titleEn, String titleZh, String buttonEn, String buttonZh) {
        click(awaitDialog(titleEn, titleZh, buttonEn, buttonZh), buttonEn);
    }

    private View awaitDialog(String titleEn, String titleZh, String textEn, String textZh) {
        return awaitDialog(titleEn, titleZh, textEn, textZh, 5000);
    }

    private View awaitDialog(String titleEn, String titleZh, String textEn, String textZh, long timeoutMs) {
        return awaitDialog(titleEn, titleZh, label(textEn, textZh), timeoutMs, textEn);
    }

    private View awaitDialog(String titleEn, String titleZh, Predicate<View> predicate, long timeoutMs, String label) {
        return await(() -> {
            for (View window : WindowInspector.getGlobalWindowViews()) {
                if (window.isShown() && window.hasWindowFocus() && find(window, label(titleEn, titleZh)) != null) {
                    View found = find(window, predicate);
                    if (found != null) return found;
                }
            }
            return null;
        }, timeoutMs, label);
    }

    private void click(View found, String label) {
        AtomicBoolean clicked = new AtomicBoolean();
        runOnMainSync(() -> {
            View current = found;
            while (!current.isClickable() && current.getParent() instanceof View parent) {
                if (parent instanceof AdapterView<?> list) {
                    int position = list.getPositionForView(current);
                    if (position != AdapterView.INVALID_POSITION) {
                        clicked.set(list.performItemClick(current, position, list.getItemIdAtPosition(position)));
                        return;
                    }
                }
                current = parent;
            }
            clicked.set(current.performClick());
        });
        require(clicked.get(), "Could not activate " + label);
    }

    private View awaitText(Activity activity, String en, String zh, long timeoutMs) {
        return awaitView(activity, label(en, zh), timeoutMs, en);
    }

    private View awaitView(Activity activity, Predicate<View> predicate, long timeoutMs, String label) {
        return await(() -> find(activity.getWindow().getDecorView(), predicate), timeoutMs, label);
    }

    private View await(Supplier<View> read, long timeoutMs, String label) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        AtomicReference<View> found = new AtomicReference<>();
        do {
            runOnMainSync(() -> found.set(read.get()));
            if (found.get() != null) return found.get();
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Timed out waiting for " + label);
    }

    private static View find(View view, Predicate<View> predicate) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), predicate);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Predicate<View> label(String en, String zh) {
        return view -> view instanceof TextView text && matches(text.getText(), en, zh);
    }

    private static boolean matches(CharSequence text, String en, String zh) {
        return text != null && (en.contentEquals(text) || zh.contentEquals(text));
    }

    private static boolean blank(String text) {
        return text == null || text.trim().isEmpty();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
