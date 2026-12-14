/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;

import com.aws.greengrass.config.Configuration;
import com.aws.greengrass.config.ConfigurationReader;
import com.aws.greengrass.config.ConfigurationWriter;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.FailureHandlingPolicy;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.CommitableWriter;
import com.aws.greengrass.util.NucleusPaths;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.io.JsonEOFException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.PREV_VERSION_CONFIG_KEY;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DeploymentDirectoryManager.BOOTSTRAP_TASK_FILE;
import static com.aws.greengrass.deployment.DeploymentDirectoryManager.DEPLOYMENT_METADATA_FILE;
import static com.aws.greengrass.deployment.DeploymentDirectoryManager.ROLLBACK_SNAPSHOT_FILE;
import static com.aws.greengrass.deployment.DeploymentDirectoryManager.TARGET_CONFIG_FILE;
import static com.aws.greengrass.deployment.model.Deployment.DeploymentStage.DEFAULT;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionOfType;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.io.FileMatchers.anExistingDirectory;
import static org.hamcrest.io.FileMatchers.anExistingFile;
import static org.hamcrest.io.FileMatchers.anExistingFileOrDirectory;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.internal.verification.VerificationModeFactory.times;

@ExtendWith({GGExtension.class, MockitoExtension.class})
class DeploymentDirectoryManagerTest {
    private static final String mockArn = "arn:aws:greengrass:us-east-1:12345678910:configuration:thinggroup/group1:1";
    private static final String expectedDirectoryName =
            "arn.aws.greengrass.us-east-1.12345678910.configuration.thinggroup+group1.1";
    @TempDir
    Path deploymentsDir;
    @Mock
    private Kernel kernel;
    @Mock
    private NucleusPaths nucleusPaths;

    private DeploymentDirectoryManager deploymentDirectoryManager;

    @BeforeEach
    void beforeEach() {
        doReturn(deploymentsDir).when(nucleusPaths).deploymentPath();
        deploymentDirectoryManager = new DeploymentDirectoryManager(kernel, nucleusPaths);
    }

    @Test
    void WHEN_create_new_deployment_dir_THEN_setup_directory_and_symlink() throws Exception {
        Path actual = createNewDeploymentDir(mockArn);
        assertThat(actual.toFile(), anExistingDirectory());
        assertEquals(deploymentsDir.resolve(expectedDirectoryName), actual);
        assertEquals(actual, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
    }

    @Test
    void GIVEN_deployment_dir_exists_WHEN_create_new_deployment_dir_THEN_reset_directory_and_symlink() throws Exception {
        Path actual = createNewDeploymentDir(mockArn);
        Path oldFile = actual.resolve("oldfile");
        Files.createFile(oldFile);
        assertThat(oldFile.toFile(), anExistingFile());
        deploymentDirectoryManager.persistLastSuccessfulDeployment();
        assertThat(oldFile.toFile(), anExistingFile());
        assertThat(deploymentDirectoryManager.getPreviousSuccessDir().toFile(), anExistingDirectory());

        createNewDeploymentDir(mockArn);
        assertThat(oldFile.toFile(), not(anExistingFileOrDirectory()));
        assertEquals(deploymentsDir.resolve(expectedDirectoryName), actual);
        assertEquals(actual, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertThat(deploymentDirectoryManager.getPreviousSuccessDir().toFile(), not(anExistingFileOrDirectory()));
    }

    @Test
    void GIVEN_ongoing_dir_WHEN_deployment_succeeds_THEN_persist_deployment_info() throws Exception {
        Path actual = createNewDeploymentDir(mockArn);

        deploymentDirectoryManager.persistLastSuccessfulDeployment();
        assertEquals(actual, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir()));
        assertThat(deploymentDirectoryManager.getOngoingDir().toFile(), not(anExistingFileOrDirectory()));
        assertThat(deploymentDirectoryManager.getPreviousFailureDir().toFile(), not(anExistingFileOrDirectory()));
    }

    @Test
    void GIVEN_ongoing_dir_WHEN_deployment_fails_THEN_persist_deployment_info() throws Exception {
        Path actual = createNewDeploymentDir(mockArn);
        deploymentDirectoryManager.persistLastFailedDeployment();
        assertEquals(actual, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousFailureDir()));
        assertThat(deploymentDirectoryManager.getOngoingDir().toFile(), not(anExistingFileOrDirectory()));
        assertThat(deploymentDirectoryManager.getPreviousSuccessDir().toFile(), not(anExistingFileOrDirectory()));
    }

    @Test
    void GIVEN_finished_link_and_ongoing_point_to_same_directory_WHEN_resolved_THEN_repair_stale_ongoing()
            throws Exception {
        Path actual = createNewDeploymentDir(mockArn);
        Files.createSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir(), actual);

        assertFalse(deploymentDirectoryManager.hasOngoingDeploymentDirectory());
        assertFalse(Files.exists(deploymentDirectoryManager.getOngoingDir(), LinkOption.NOFOLLOW_LINKS));
        assertEquals(actual, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir()));
    }

    @Test
    void GIVEN_terminal_baseline_already_reported_WHEN_assessed_again_THEN_do_not_republish() throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.FAILED_UNVERIFIED);
        deployment.setTerminalOutcomeReported(true);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(directory.resolve(ROLLBACK_SNAPSHOT_FILE));

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
        assertEquals(directory, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertTrue(Files.exists(directory.resolve(ROLLBACK_SNAPSHOT_FILE)));
    }

    @Test
    void GIVEN_ongoing_and_previous_failure_share_invalid_directory_WHEN_terminal_checked_THEN_preserve_directory()
            throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        Files.write(directory.resolve(ROLLBACK_SNAPSHOT_FILE), "invalid".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(deploymentDirectoryManager.getPreviousFailureDir(), directory);

        assertNull(deploymentDirectoryManager.findTerminalDeployment(deployment));
        assertTrue(Files.exists(directory));
        assertEquals(directory, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousFailureDir()));
        assertFalse(Files.exists(deploymentDirectoryManager.getOngoingDir(), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void GIVEN_ongoing_and_previous_success_share_invalid_directory_WHEN_terminal_checked_THEN_infer_success()
            throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        Files.write(directory.resolve(ROLLBACK_SNAPSHOT_FILE), "invalid".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir(), directory);

        Deployment terminal = deploymentDirectoryManager.findTerminalDeployment(deployment);

        assertNotNull(terminal);
        assertEquals(Deployment.TerminalOutcome.SUCCESSFUL, terminal.getTerminalOutcome());
        assertTrue(Files.exists(directory));
        assertEquals(directory, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir()));
        assertFalse(Files.exists(deploymentDirectoryManager.getOngoingDir(), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void GIVEN_atomic_finished_link_move_fails_WHEN_deployment_succeeds_THEN_plain_move_preserves_result(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, AtomicMoveNotSupportedException.class);
        Path actual = createNewDeploymentDir(mockArn);
        AtomicInteger atomicMoves = new AtomicInteger();
        AtomicInteger plainMoves = new AtomicInteger();
        DeploymentDirectoryManager manager = new DeploymentDirectoryManager(kernel, nucleusPaths) {
            @Override
            void moveOngoingToFinishedLink(Path finishedLink, boolean atomic) throws IOException {
                if (atomic) {
                    atomicMoves.incrementAndGet();
                    throw new AtomicMoveNotSupportedException("ongoing", "previous-success", "test");
                }
                plainMoves.incrementAndGet();
                super.moveOngoingToFinishedLink(finishedLink, false);
            }
        };
        Path finishedLink = manager.getPreviousSuccessDir();

        manager.persistLastSuccessfulDeployment();

        assertEquals(1, atomicMoves.get());
        assertEquals(1, plainMoves.get());
        assertEquals(actual, Files.readSymbolicLink(finishedLink));
        assertFalse(Files.exists(manager.getOngoingDir(), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void GIVEN_finished_link_moves_fail_WHEN_deployment_succeeds_THEN_recreate_link_without_losing_result(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, AccessDeniedException.class);
        Path actual = createNewDeploymentDir(mockArn);
        DeploymentDirectoryManager manager = new DeploymentDirectoryManager(kernel, nucleusPaths) {
            @Override
            void moveOngoingToFinishedLink(Path finishedLink, boolean atomic) throws IOException {
                throw new AccessDeniedException(getOngoingDir().toString(), finishedLink.toString(), "test");
            }
        };

        manager.persistLastSuccessfulDeployment();

        assertEquals(actual, Files.readSymbolicLink(manager.getPreviousSuccessDir()));
        assertFalse(Files.exists(manager.getOngoingDir(), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void GIVEN_success_link_without_terminal_marker_WHEN_same_id_redelivered_THEN_infer_success() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        deploymentDirectoryManager.persistLastSuccessfulDeployment();

        Deployment terminal = deploymentDirectoryManager.findTerminalDeployment(deployment);

        assertNotNull(terminal);
        assertEquals(Deployment.TerminalOutcome.SUCCESSFUL, terminal.getTerminalOutcome());
        Deployment differentDelivery = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        differentDelivery.setId("new-configuration-arn");
        assertNull(deploymentDirectoryManager.findTerminalDeployment(differentDelivery));
    }

    @Test
    void GIVEN_previous_deployment_WHEN_new_deployment_finishes_THEN_cleanup_previous_deployment() throws Exception {
        Path actual1 = createNewDeploymentDir(mockArn);
        deploymentDirectoryManager.persistLastFailedDeployment();

        String mockArn2 = "arn:aws:greengrass:us-east-1:12345678910:configuration:thinggroup/group1:2";
        String expectedDirectoryName2 =
                "arn.aws.greengrass.us-east-1.12345678910.configuration.thinggroup+group1.2";
        Path actual2 = createNewDeploymentDir(mockArn2);
        deploymentDirectoryManager.persistLastSuccessfulDeployment();

        assertThat(actual1.toFile(), not(anExistingFileOrDirectory()));
        assertThat(deploymentDirectoryManager.getOngoingDir().toFile(), not(anExistingFileOrDirectory()));
        assertThat(deploymentDirectoryManager.getPreviousFailureDir().toFile(), not(anExistingFileOrDirectory()));
        assertEquals(actual2, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir()));
        assertEquals(deploymentsDir.resolve(expectedDirectoryName2), actual2);
    }

    @Test
    void GIVEN_deployment_WHEN_write_to_file_and_read_THEN_restore_deployment(ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, JsonParseException.class);
        ignoreExceptionOfType(context, JsonEOFException.class);

        Path actual1 = createNewDeploymentDir(mockArn);
        DeploymentDocument document = mock(DeploymentDocument.class);
        doReturn("mockId").when(document).getDeploymentId();
        Deployment expected = new Deployment(document, Deployment.DeploymentType.IOT_JOBS, "mockId", DEFAULT);
        deploymentDirectoryManager.writeDeploymentMetadata(expected);
        Path metadataFile = actual1.resolve(DEPLOYMENT_METADATA_FILE);
        assertThat(metadataFile.toFile(), anExistingFile());
        Deployment actual = deploymentDirectoryManager.readDeploymentMetadata();
        assertEquals(expected, actual);

        try (CommitableWriter writer = CommitableWriter.commitOnClose(metadataFile)) {
            writer.write("{\"corrupted\"");
        }
        assertThat(actual1.resolve(DEPLOYMENT_METADATA_FILE + "~").toFile(), anExistingFile());
        assertThat(actual1.resolve(DEPLOYMENT_METADATA_FILE + "+").toFile(), not(anExistingFile()));
        Deployment backup = deploymentDirectoryManager.readDeploymentMetadata();
        assertEquals(expected, backup);
        assertThat(actual1.resolve(DEPLOYMENT_METADATA_FILE + "~").toFile(), not(anExistingFile()));
        assertThat(actual1.resolve(DEPLOYMENT_METADATA_FILE + "+").toFile(), not(anExistingFile()));

        try (CommitableWriter writer = CommitableWriter.commitOnClose(metadataFile)) {
            writer.write("again failure to write");
        }
        Deployment backupAgain = deploymentDirectoryManager.readDeploymentMetadata();
        assertEquals(expected, backupAgain);
        assertThat(actual1.resolve(DEPLOYMENT_METADATA_FILE + "~").toFile(), not(anExistingFile()));
        assertThat(actual1.resolve(DEPLOYMENT_METADATA_FILE + "+").toFile(), not(anExistingFile()));
    }

    @Test
    void GIVEN_file_path_WHEN_take_config_snapshot_THEN_call_kernel() throws Exception {
        deploymentDirectoryManager.takeConfigSnapshot(mock(Path.class));
        verify(kernel, times(1)).writeEffectiveConfigAsTransactionLog(any());
    }

    @Test
    void GIVEN_ongoing_dir_WHEN_get_file_THEN_resolve_path() throws Exception {
        Path actual = createNewDeploymentDir(mockArn);
        assertEquals(actual.resolve(ROLLBACK_SNAPSHOT_FILE), deploymentDirectoryManager.getSnapshotFilePath());
        assertEquals(actual.resolve(TARGET_CONFIG_FILE), deploymentDirectoryManager.getTargetConfigFilePath());
        assertEquals(actual.resolve(BOOTSTRAP_TASK_FILE), deploymentDirectoryManager.getBootstrapTaskFilePath());
    }

    @Test
    void GIVEN_deployment_metadata_WHEN_attempts_recorded_and_metadata_rewritten_THEN_count_is_preserved()
            throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment first = deployment("gg-id", Deployment.DeploymentType.SHADOW, FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(first);

        Set<String> baselineBroken = new HashSet<>(Collections.singletonList("baseline-broken"));
        assertEquals(1, deploymentDirectoryManager.recordProcessingAttempt(true, baselineBroken));
        assertEquals(2, deploymentDirectoryManager.recordProcessingAttempt(true,
                new HashSet<>(Collections.singletonList("broken-by-attempt"))));

        Deployment redelivered = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(redelivered);
        Deployment recorded = deploymentDirectoryManager.readDeploymentMetadata();
        assertEquals(2, recorded.getProcessingAttempts());
        assertEquals(baselineBroken, recorded.getRollbackBaselineBrokenServices());
    }

    @Test
    void GIVEN_carried_snapshot_without_broken_set_WHEN_first_attempt_recorded_THEN_leave_set_unknown()
            throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setRollbackSnapshotCarried(true);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);

        deploymentDirectoryManager.recordProcessingAttempt(true,
                new HashSet<>(Collections.singletonList("broken-by-unverified-config")));

        assertNull(deploymentDirectoryManager.readDeploymentMetadata().getRollbackBaselineBrokenServices());
    }

    @Test
    void GIVEN_interrupted_local_deployment_below_limit_WHEN_assessed_THEN_requeue_it_once() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment local = deployment("local-id", Deployment.DeploymentType.LOCAL, FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(local);
        deploymentDirectoryManager.recordProcessingAttempt(true);

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        assertEquals(local, deploymentDirectoryManager.takeDeploymentToRequeueAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentToRequeueAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    @Test
    void GIVEN_interrupted_cloud_deployment_below_limit_WHEN_assessed_THEN_leave_it_for_cloud_redelivery()
            throws Exception {
        createNewDeploymentDir(mockArn);
        deploymentDirectoryManager.writeDeploymentMetadata(
                deployment("gg-id", Deployment.DeploymentType.SHADOW, FailureHandlingPolicy.ROLLBACK));
        deploymentDirectoryManager.recordProcessingAttempt(true);

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentToRequeueAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    @Test
    void GIVEN_terminal_local_deployment_WHEN_assessed_THEN_do_not_requeue_it() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment local = deployment("local-id", Deployment.DeploymentType.LOCAL, FailureHandlingPolicy.ROLLBACK);
        local.setProcessingAttempts(1);
        local.setTerminalOutcome(Deployment.TerminalOutcome.CANCELED);
        deploymentDirectoryManager.writeDeploymentMetadata(local);

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentToRequeueAtLaunch());
        assertEquals(local, deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    @Test
    void GIVEN_snapshot_carried_to_new_deployment_WHEN_metadata_written_THEN_record_snapshot_origin()
            throws Exception {
        Path first = createNewDeploymentDir(mockArn);
        Deployment source = deployment(mockArn, Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        Set<String> baselineBroken = new HashSet<>(Collections.singletonList("baseline-broken"));
        source.setRollbackBaselineBrokenServices(baselineBroken);
        deploymentDirectoryManager.writeDeploymentMetadata(source);
        writeValidSnapshot(first.resolve(ROLLBACK_SNAPSHOT_FILE));

        createNewDeploymentDir(mockArn + "-next");
        Deployment next = deployment(mockArn + "-next", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(next);

        Deployment recorded = deploymentDirectoryManager.readDeploymentMetadata();
        assertTrue(recorded.getRollbackSnapshotCarried());
        assertEquals(baselineBroken, recorded.getRollbackBaselineBrokenServices());
        assertEquals(Optional.of(baselineBroken),
                deploymentDirectoryManager.rollbackBaselineBrokenServices(next));
        assertNull(recorded.getProcessingAttempts());
        assertTrue(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig(next));
        Deployment differentDelivery = deployment(mockArn + "-next", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        differentDelivery.setId("different-transport-id");
        assertFalse(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig(differentDelivery));
    }

    @Test
    void GIVEN_own_snapshot_WHEN_metadata_read_THEN_not_marked_as_carried() throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(directory.resolve(ROLLBACK_SNAPSHOT_FILE));

        assertFalse(Boolean.TRUE.equals(deploymentDirectoryManager.readDeploymentMetadata()
                .getRollbackSnapshotCarried()));
        assertFalse(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig());
    }

    @Test
    void GIVEN_own_snapshot_and_prior_applied_attempt_WHEN_checked_THEN_live_config_is_unverified()
            throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(directory.resolve(ROLLBACK_SNAPSHOT_FILE));
        deploymentDirectoryManager.recordProcessingAttempt(true);

        assertTrue(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig());
        assertTrue(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig(deployment));
    }

    @Test
    void GIVEN_ongoing_belongs_to_another_delivery_WHEN_queried_THEN_do_not_apply_its_recovery_state()
            throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment ongoing = deployment("gg-id-a", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(ongoing);
        deploymentDirectoryManager.recordProcessingAttempt(true);
        Deployment other = deployment("gg-id-b", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.DO_NOTHING);

        assertFalse(deploymentDirectoryManager.ongoingDeploymentMatches(other));
        assertFalse(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig(other));
        assertFalse(deploymentDirectoryManager.ongoingDeploymentRollsBackOnFailure(other));
    }

    @Test
    void GIVEN_ongoing_deployment_WHEN_activation_success_is_recorded_THEN_require_matching_id() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);

        Deployment differentDelivery = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        differentDelivery.setId("different-external-id");
        assertFalse(deploymentDirectoryManager.markOngoingDeploymentSuccessfulIfCurrent(differentDelivery));
        assertNull(deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcome());
        assertTrue(deploymentDirectoryManager.markOngoingDeploymentSuccessfulIfCurrent(deployment));
        assertEquals(Deployment.TerminalOutcome.SUCCESSFUL,
                deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcome());
    }

    @Test
    void GIVEN_cancellation_recorded_WHEN_activation_finishes_THEN_cancellation_is_not_overwritten() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.CANCELED);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);

        assertFalse(deploymentDirectoryManager.markOngoingDeploymentSuccessfulIfCurrent(deployment));
        assertEquals(Deployment.TerminalOutcome.CANCELED,
                deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcome());
    }

    @Test
    void GIVEN_terminal_outcome_WHEN_reported_THEN_persist_for_matching_delivery_only() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.FAILED_UNVERIFIED);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        Deployment differentDelivery = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        differentDelivery.setId("different-external-id");

        assertFalse(deploymentDirectoryManager.markOngoingDeploymentTerminalReportedIfCurrent(
                differentDelivery, Deployment.TerminalOutcome.FAILED_UNVERIFIED));
        assertNull(deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcomeReported());
        assertTrue(deploymentDirectoryManager.markOngoingDeploymentTerminalReportedIfCurrent(
                deployment, Deployment.TerminalOutcome.FAILED_UNVERIFIED));
        assertTrue(deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcomeReported());
    }

    @Test
    void GIVEN_success_recorded_WHEN_cancellation_arrives_THEN_success_is_not_overwritten() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.SUCCESSFUL);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);

        deploymentDirectoryManager.markOngoingDeploymentTerminal("gg-id", Deployment.TerminalOutcome.CANCELED);

        assertEquals(Deployment.TerminalOutcome.SUCCESSFUL,
                deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcome());
    }

    @Test
    void GIVEN_successful_record_left_on_ongoing_WHEN_next_deployment_starts_THEN_do_not_carry_old_snapshot()
            throws Exception {
        Path successfulDir = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.SUCCESSFUL);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(successfulDir.resolve(ROLLBACK_SNAPSHOT_FILE));

        Path next = deploymentDirectoryManager.createNewDeploymentDirectory(mockArn + "-next");

        assertEquals(successfulDir, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir()));
        assertEquals(next, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertFalse(Files.exists(next.resolve(ROLLBACK_SNAPSHOT_FILE)));
    }

    @Test
    void GIVEN_cancelled_iot_job_WHEN_exact_job_redelivered_THEN_clear_cancellation_and_retry() throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.IOT_JOBS,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.CANCELED);
        deployment.setTerminalOutcomeReported(true);
        deployment.setProcessingAttempts(1);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(directory.resolve(ROLLBACK_SNAPSHOT_FILE));

        assertNull(deploymentDirectoryManager.findTerminalDeployment(deployment));

        Deployment recorded = deploymentDirectoryManager.readDeploymentMetadata();
        assertNull(recorded.getTerminalOutcome());
        assertNull(recorded.getTerminalOutcomeReported());
        assertEquals(1, recorded.getProcessingAttempts());
        assertTrue(Files.exists(directory.resolve(ROLLBACK_SNAPSHOT_FILE)));
    }

    @Test
    void GIVEN_cancelled_iot_job_WHEN_cancellation_clear_fails_THEN_keep_terminal(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, IOException.class);
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.IOT_JOBS,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.CANCELED);
        deployment.setTerminalOutcomeReported(true);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        DeploymentDirectoryManager manager = spy(deploymentDirectoryManager);
        doThrow(new IOException("disk full")).when(manager)
                .clearCanceledIotJobForRedelivery(any(Path.class), any(Deployment.class));

        Deployment terminal = manager.findTerminalDeployment(deployment);

        assertNotNull(terminal);
        assertEquals(Deployment.TerminalOutcome.CANCELED, terminal.getTerminalOutcome());
        assertTrue(terminal.getTerminalOutcomeReported());
        assertEquals(Deployment.TerminalOutcome.CANCELED,
                deploymentDirectoryManager.readDeploymentMetadata().getTerminalOutcome());
    }

    @Test
    void GIVEN_cancelled_shadow_deployment_WHEN_redelivered_THEN_keep_terminal_outcome() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.CANCELED);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);

        assertEquals(Deployment.TerminalOutcome.CANCELED,
                deploymentDirectoryManager.findTerminalDeployment(deployment).getTerminalOutcome());
    }

    @Test
    void GIVEN_exhausted_terminal_previous_failure_WHEN_same_id_redelivered_THEN_find_terminal_record()
            throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setProcessingAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        deployment.setTerminalOutcome(Deployment.TerminalOutcome.INTERRUPTED_RESTORED);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        deploymentDirectoryManager.persistLastFailedDeployment();

        assertEquals(deployment, deploymentDirectoryManager.findTerminalDeployment(deployment));
        Deployment different = deployment("different-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        assertNull(deploymentDirectoryManager.findTerminalDeployment(different));
    }

    @Test
    void GIVEN_exhausted_rollback_deployment_with_valid_snapshot_WHEN_assessed_THEN_restore_and_report_once()
            throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        Path snapshot = dir.resolve(ROLLBACK_SNAPSHOT_FILE);
        writeValidSnapshot(snapshot);

        assertEquals(snapshot, deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        deploymentDirectoryManager.recordLaunchRestoreSucceeded();
        Deployment abandoned = deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch();
        assertEquals(deployment, abandoned);
        assertEquals(Deployment.TerminalOutcome.INTERRUPTED_RESTORED, abandoned.getTerminalOutcome());
        assertNull(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    @Test
    void GIVEN_final_attempt_succeeded_before_result_poll_WHEN_assessed_THEN_report_success_without_restore()
            throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        writeValidSnapshot(dir.resolve(ROLLBACK_SNAPSHOT_FILE));
        deploymentDirectoryManager.markOngoingDeploymentTerminal(
                "gg-id", Deployment.TerminalOutcome.SUCCESSFUL);

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        Deployment terminal = deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch();
        assertEquals(Deployment.TerminalOutcome.SUCCESSFUL, terminal.getTerminalOutcome());
        assertTrue(Files.isSymbolicLink(deploymentDirectoryManager.getOngoingDir()));

        deploymentDirectoryManager.settleTerminalDeployment(terminal);
        assertEquals(dir, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousSuccessDir()));
        assertFalse(Files.exists(deploymentDirectoryManager.getOngoingDir(), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void GIVEN_exhausted_deployment_without_rollback_WHEN_assessed_THEN_keep_applied_config_and_report() throws Exception {
        createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.DO_NOTHING);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS, false);

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        Deployment abandoned = deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch();
        assertEquals(deployment, abandoned);
        assertEquals(Deployment.TerminalOutcome.INTERRUPTED_ROLLBACK_NOT_REQUESTED,
                abandoned.getTerminalOutcome());
    }

    @Test
    void GIVEN_exhausted_rollback_deployment_with_invalid_snapshot_WHEN_assessed_THEN_report_unusable_snapshot(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, JsonParseException.class);
        Path dir = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        Files.write(dir.resolve(ROLLBACK_SNAPSHOT_FILE), "not a tlog".getBytes(StandardCharsets.UTF_8));

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        Deployment abandoned = deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch();
        assertEquals(Deployment.TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK,
                abandoned.getTerminalOutcome());
    }

    @Test
    void GIVEN_bootstrap_deployment_WHEN_assessed_THEN_bootstrap_path_owns_it() throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        deploymentDirectoryManager.writeDeploymentMetadata(
                deployment("gg-id", Deployment.DeploymentType.SHADOW, FailureHandlingPolicy.ROLLBACK));
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        Files.createFile(dir.resolve(BOOTSTRAP_TASK_FILE));

        assertNull(deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentToRequeueAtLaunch());
        assertNull(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    @Test
    void GIVEN_existing_valid_snapshot_WHEN_snapshot_requested_again_THEN_keep_original() throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        Path snapshot = dir.resolve(ROLLBACK_SNAPSHOT_FILE);
        writeValidSnapshot(snapshot);
        byte[] before = Files.readAllBytes(snapshot);

        deploymentDirectoryManager.takeRollbackSnapshotUnlessPresent();

        assertEquals(new String(before, StandardCharsets.UTF_8),
                new String(Files.readAllBytes(snapshot), StandardCharsets.UTF_8));
        verify(kernel, never()).writeEffectiveConfigAsTransactionLog(any());
    }

    @Test
    void GIVEN_snapshot_with_version_and_previous_version_WHEN_reading_baseline_THEN_return_both() throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        writeValidSnapshot(dir.resolve(ROLLBACK_SNAPSHOT_FILE));

        Map<String, Set<String>> versions = deploymentDirectoryManager.findRollbackBaselineVersions();

        assertEquals(new HashSet<>(Arrays.asList("1.0.0", "0.9.0")), versions.get("component"));
    }

    @Test
    void GIVEN_interrupted_thread_WHEN_validating_snapshot_THEN_valid_file_is_not_rejected() throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        Path snapshot = dir.resolve(ROLLBACK_SNAPSHOT_FILE);
        writeValidSnapshot(snapshot);

        Thread.currentThread().interrupt();
        try {
            assertTrue(ConfigurationReader.validateTlog(snapshot));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_same_deployment_redelivered_WHEN_directory_created_THEN_reuse_snapshot_and_metadata() throws Exception {
        Path first = createNewDeploymentDir(mockArn);
        writeValidSnapshot(first.resolve(ROLLBACK_SNAPSHOT_FILE));
        Path metadata = first.resolve(DEPLOYMENT_METADATA_FILE);
        Files.write(metadata, "record".getBytes(StandardCharsets.UTF_8));

        Path redelivered = createNewDeploymentDir(mockArn);

        assertEquals(first, redelivered);
        assertTrue(Files.exists(redelivered.resolve(ROLLBACK_SNAPSHOT_FILE)));
        assertEquals("record", new String(Files.readAllBytes(metadata), StandardCharsets.UTF_8));
    }

    @Test
    void GIVEN_different_deployment_supersedes_unfinished_WHEN_directory_created_THEN_carry_snapshot_before_repoint()
            throws Exception {
        Path first = createNewDeploymentDir(mockArn);
        writeValidSnapshot(first.resolve(ROLLBACK_SNAPSHOT_FILE));
        String nextArn = mockArn + "-next";

        Path next = createNewDeploymentDir(nextArn);

        assertEquals(next, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertTrue(Files.exists(next.resolve(ROLLBACK_SNAPSHOT_FILE)));
        assertFalse(Files.exists(first));
    }

    @Test
    void GIVEN_carried_directory_orphaned_before_link_switch_WHEN_redelivered_THEN_adopt_without_deleting_snapshot()
            throws Exception {
        String deploymentId = mockArn + "-next";
        Path orphaned = createNewDeploymentDir(deploymentId);
        Deployment deployment = deployment(deploymentId, Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setRollbackSnapshotCarried(true);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(orphaned.resolve(ROLLBACK_SNAPSHOT_FILE));
        Files.delete(deploymentDirectoryManager.getOngoingDir());

        Path recovered = deploymentDirectoryManager.createNewDeploymentDirectory(deploymentId);

        assertEquals(orphaned, recovered);
        assertEquals(orphaned, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertTrue(Files.exists(orphaned.resolve(ROLLBACK_SNAPSHOT_FILE)));
        assertTrue(deploymentDirectoryManager.readDeploymentMetadata().getRollbackSnapshotCarried());
    }

    @Test
    void GIVEN_failed_carried_deployment_redelivered_WHEN_directory_created_THEN_start_fresh_ongoing()
            throws Exception {
        Path failed = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment(mockArn, Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deployment.setRollbackSnapshotCarried(true);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        writeValidSnapshot(failed.resolve(ROLLBACK_SNAPSHOT_FILE));
        Path staleArtifact = Files.createFile(failed.resolve("stale-artifact"));
        deploymentDirectoryManager.persistLastFailedDeployment();

        Path redelivered = deploymentDirectoryManager.createNewDeploymentDirectory(mockArn);

        assertEquals(failed, redelivered);
        assertTrue(deploymentDirectoryManager.hasOngoingDeploymentDirectory());
        assertEquals(redelivered, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertFalse(Files.exists(deploymentDirectoryManager.getPreviousFailureDir(), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(staleArtifact));
    }

    @Test
    void GIVEN_atomic_link_repoint_unsupported_WHEN_superseding_THEN_plain_move_repoints_without_delete_window(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, AtomicMoveNotSupportedException.class);
        createNewDeploymentDir(mockArn);
        DeploymentDirectoryManager manager = spy(deploymentDirectoryManager);
        doReturn(true).when(manager).useAtomicOngoingLinkMove();
        doThrow(new AtomicMoveNotSupportedException("ongoing.new", "ongoing", "test"))
                .doCallRealMethod().when(manager).moveOngoingLink(any(), anyBoolean());

        Path next = manager.createNewDeploymentDirectory(mockArn + "-next");

        assertEquals(next, Files.readSymbolicLink(manager.getOngoingDir()));
        verify(manager).moveOngoingLink(any(), eq(true));
        verify(manager).moveOngoingLink(any(), eq(false));
    }

    @Test
    void GIVEN_platform_without_atomic_link_replace_WHEN_superseding_THEN_use_plain_move_only() throws Exception {
        createNewDeploymentDir(mockArn);
        DeploymentDirectoryManager manager = spy(deploymentDirectoryManager);
        doReturn(false).when(manager).useAtomicOngoingLinkMove();

        Path next = manager.createNewDeploymentDirectory(mockArn + "-next");

        assertEquals(next, Files.readSymbolicLink(manager.getOngoingDir()));
        verify(manager, never()).moveOngoingLink(any(), eq(true));
        verify(manager).moveOngoingLink(any(), eq(false));
    }

    @Test
    void GIVEN_invalid_snapshot_WHEN_superseding_THEN_retire_it_without_blocking_later_deployments(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, JsonParseException.class);
        Path first = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        Files.write(first.resolve(ROLLBACK_SNAPSHOT_FILE), "not a tlog".getBytes(StandardCharsets.UTF_8));

        Path next = createNewDeploymentDir(mockArn + "-next");
        assertEquals(next, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertEquals(first, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousFailureDir()));
        assertEquals(Deployment.TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK,
                deploymentDirectoryManager.findTerminalDeployment(deployment).getTerminalOutcome());
        assertEquals(deployment, deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    @Test
    void GIVEN_restore_was_selected_WHEN_loading_snapshot_fails_THEN_failure_outcome_is_reported() throws Exception {
        Path dir = createNewDeploymentDir(mockArn);
        deploymentDirectoryManager.writeDeploymentMetadata(
                deployment("gg-id", Deployment.DeploymentType.SHADOW, FailureHandlingPolicy.ROLLBACK));
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        writeValidSnapshot(dir.resolve(ROLLBACK_SNAPSHOT_FILE));
        deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch();

        deploymentDirectoryManager.recordLaunchRestoreFailed();

        assertEquals(Deployment.TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK,
                deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch().getTerminalOutcome());
    }

    @Test
    void GIVEN_valid_snapshot_restore_not_attempted_WHEN_failure_recorded_THEN_carry_baseline_forward()
            throws Exception {
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        recordAttempts(DeploymentDirectoryManager.DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        Path snapshot = directory.resolve(ROLLBACK_SNAPSHOT_FILE);
        writeValidSnapshot(snapshot);
        byte[] expectedSnapshot = Files.readAllBytes(snapshot);
        assertEquals(snapshot, deploymentDirectoryManager.assessUnfinishedDeploymentAtLaunch());

        deploymentDirectoryManager.recordLaunchRestoreNotAttempted();
        Deployment terminal = deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch();
        deploymentDirectoryManager.settleTerminalDeployment(terminal);
        assertEquals(directory, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        Path next = deploymentDirectoryManager.createNewDeploymentDirectory(mockArn + "-next");

        assertEquals(Deployment.TerminalOutcome.FAILED_UNVERIFIED, terminal.getTerminalOutcome());
        assertEquals(next, Files.readSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertArrayEquals(expectedSnapshot, Files.readAllBytes(next.resolve(ROLLBACK_SNAPSHOT_FILE)));
        assertTrue(deploymentDirectoryManager.readDeploymentMetadata().getRollbackSnapshotCarried());
    }

    @Test
    void GIVEN_same_id_with_invalid_snapshot_WHEN_terminal_checked_THEN_retire_and_do_not_reapply(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, JsonParseException.class);
        Path directory = createNewDeploymentDir(mockArn);
        Deployment deployment = deployment("gg-id", Deployment.DeploymentType.SHADOW,
                FailureHandlingPolicy.ROLLBACK);
        deploymentDirectoryManager.writeDeploymentMetadata(deployment);
        Files.write(directory.resolve(ROLLBACK_SNAPSHOT_FILE), "not a tlog".getBytes(StandardCharsets.UTF_8));

        Deployment terminal = deploymentDirectoryManager.findTerminalDeployment(deployment);

        assertEquals(Deployment.TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK,
                terminal.getTerminalOutcome());
        assertFalse(Files.isSymbolicLink(deploymentDirectoryManager.getOngoingDir()));
        assertEquals(directory, Files.readSymbolicLink(deploymentDirectoryManager.getPreviousFailureDir()));
        assertNull(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
        assertEquals(terminal, deploymentDirectoryManager.findTerminalDeployment(deployment));
    }

    private void recordAttempts(int attempts) throws IOException {
        recordAttempts(attempts, true);
    }

    private void recordAttempts(int attempts, boolean rollbackOnFailure) throws IOException {
        for (int i = 0; i < attempts; i++) {
            deploymentDirectoryManager.recordProcessingAttempt(rollbackOnFailure);
        }
    }

    private static Deployment deployment(String id, Deployment.DeploymentType type,
                                         FailureHandlingPolicy failureHandlingPolicy) {
        DeploymentDocument document = DeploymentDocument.builder().deploymentId(id)
                .failureHandlingPolicy(failureHandlingPolicy).build();
        return new Deployment(document, type, id, DEFAULT);
    }

    private static void writeValidSnapshot(Path path) throws Exception {
        try (Context context = new Context()) {
            Configuration configuration = new Configuration(context);
            configuration.lookup(SERVICES_NAMESPACE_TOPIC, "component", VERSION_CONFIG_KEY).withValue("1.0.0");
            configuration.lookup(SERVICES_NAMESPACE_TOPIC, "component", PREV_VERSION_CONFIG_KEY).withValue("0.9.0");
            context.waitForPublishQueueToClear();
            ConfigurationWriter.dump(configuration, path);
        }
    }

    private Path createNewDeploymentDir(String arn) throws IOException {
        return deploymentDirectoryManager.createNewDeploymentDirectory(arn);
    }
}
