/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;


import com.aws.greengrass.config.ConfigurationReader;
import com.aws.greengrass.config.Node;
import com.aws.greengrass.config.PlatformResolver;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.Deployment.TerminalOutcome;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.FailureHandlingPolicy;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.util.Coerce;
import com.aws.greengrass.util.CommitableReader;
import com.aws.greengrass.util.CommitableWriter;
import com.aws.greengrass.util.NucleusPaths;
import com.aws.greengrass.util.SerializerFactory;
import com.aws.greengrass.util.Utils;
import lombok.AccessLevel;
import lombok.Getter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.inject.Inject;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.PREV_VERSION_CONFIG_KEY;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DeploymentConfigMerger.DEPLOYMENT_ID_LOG_KEY;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;

/**
 * Deployment directory manager preserves deployment artifacts for configuration rollback workflow and troubleshooting.
 */
@SuppressWarnings("PMD.ExcessiveClassLength")
public class DeploymentDirectoryManager {
    static final String ROLLBACK_SNAPSHOT_FILE = "rollback_snapshot.tlog";
    static final String TARGET_CONFIG_FILE = "target_config.tlog";
    static final String BOOTSTRAP_TASK_FILE = "bootstrap_task.json";
    static final String ROLLBACK_BOOTSTRAP_TASK_FILE = "rollback_bootstrap_task.json";
    static final String DEPLOYMENT_METADATA_FILE = "deployment_metadata.json";
    static final String CONFIG_SNAPSHOT_ERROR = "config_snapshot_error";
    /**
     * How many times a deployment that requires no Nucleus restart may be applied and interrupted before the
     * launch gives up on it and restores the configuration from before it.
     */
    static final int DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS = 3;

    private static final String LINK_LOG_KEY = "link";
    private static final String FILE_LOG_KEY = "file";
    private static final String DIRECTORY_LOG_KEY = "directory";
    private static final String ATTEMPTS_LOG_KEY = "attempts";
    private static final String TERMINAL_OUTCOME_LOG_KEY = "terminalOutcome";

    private static final String PREVIOUS_SUCCESS_LINK = "previous-success";
    private static final String PREVIOUS_FAILURE_LINK = "previous-failure";
    private static final String ONGOING_DEPLOYMENT_LINK = "ongoing";
    private static final Logger logger = LogManager.getLogger(DeploymentDirectoryManager.class);
    private final Kernel kernel;

    private final Path deploymentsDir;
    @Getter(AccessLevel.PACKAGE)
    private final Path previousSuccessDir;
    @Getter(AccessLevel.PACKAGE)
    private final Path previousFailureDir;
    @Getter(AccessLevel.PACKAGE)
    private final Path ongoingDir;
    /**
     * The unfinished deployment this launch must report as failed, until DeploymentService reports it. In memory
     * only: a crash before the report makes the next launch assess the same on-disk state again.
     */
    private final AtomicReference<Deployment> terminalDeploymentAtLaunch = new AtomicReference<>();
    /**
     * A local deployment interrupted before reaching its attempt limit. Local deployments have no cloud
     * re-delivery, so launch must put it back on the deployment queue. Kept until launch (not parseArgs) consumes it.
     */
    private final AtomicReference<Deployment> deploymentToRequeue = new AtomicReference<>();

    /**
     * Constructor of deployment directory manager for kernel.
     *
     * @param kernel a kernel instance
     * @param nucleusPaths nucleus paths
     */
    @Inject
    public DeploymentDirectoryManager(Kernel kernel, NucleusPaths nucleusPaths) {
        this.kernel = kernel;
        this.deploymentsDir = nucleusPaths.deploymentPath();
        this.previousFailureDir = deploymentsDir.resolve(PREVIOUS_FAILURE_LINK);
        this.previousSuccessDir = deploymentsDir.resolve(PREVIOUS_SUCCESS_LINK);
        this.ongoingDir = deploymentsDir.resolve(ONGOING_DEPLOYMENT_LINK);
    }

    /**
     * Persist the last failed deployment and clean up earlier deployments.
     */
    public void persistLastFailedDeployment() {
        persistPointerToLastFinishedDeployment(previousFailureDir);
    }

    /**
     * Persist the last successful deployment and clean up earlier deployments.
     */
    public void persistLastSuccessfulDeployment() {
        persistPointerToLastFinishedDeployment(previousSuccessDir);
    }

    private void persistPointerToLastFinishedDeployment(Path symlink) {
        logger.atInfo().kv(LINK_LOG_KEY, symlink).log("Persist link to last deployment");
        Path deploymentPath = resolveLink(ongoingDir);
        if (deploymentPath == null) {
            logger.atWarn().kv(LINK_LOG_KEY, ongoingDir).log("No ongoing deployment link to persist");
            return;
        }
        cleanupPreviousDeploymentUnlessCurrent(previousSuccessDir, deploymentPath);
        cleanupPreviousDeploymentUnlessCurrent(previousFailureDir, deploymentPath);
        try {
            moveOngoingToFinishedLink(symlink, true);
        } catch (IOException atomicMoveError) {
            logger.atWarn().kv(LINK_LOG_KEY, symlink).setCause(atomicMoveError)
                    .log("Unable to persist the finished deployment link atomically; retrying with a plain move");
            try {
                moveOngoingToFinishedLink(symlink, false);
            } catch (IOException moveError) {
                logger.atWarn().kv(LINK_LOG_KEY, symlink).setCause(moveError)
                        .log("Unable to move the finished deployment link in place; recreating it");
                try {
                    // Some Windows filesystems cannot rename this symlink. The read-side duplicate-link repair
                    // makes a crash between these two operations safe: the finished link is authoritative.
                    Files.deleteIfExists(symlink);
                    Files.createSymbolicLink(symlink, deploymentPath);
                    Files.delete(ongoingDir);
                } catch (IOException recreateError) {
                    // Leave ongoing in place. A durable terminal marker lets launch finish this transition safely.
                    logger.atError().kv(LINK_LOG_KEY, symlink).setCause(recreateError)
                            .log("Unable to preserve artifacts from the last deployment");
                }
            }
        }
    }

    private void cleanupPreviousDeploymentUnlessCurrent(Path link, Path currentDeployment) {
        if (Objects.equals(resolveLink(link), currentDeployment)) {
            try {
                Files.deleteIfExists(link);
            } catch (IOException e) {
                logger.atError().kv(LINK_LOG_KEY, link).setCause(e)
                        .log("Unable to remove duplicate deployment link");
            }
            return;
        }
        cleanupPreviousDeployments(link);
    }

    // Package-private so tests can force an ATOMIC_MOVE failure and verify the plain-move fallback.
    void moveOngoingToFinishedLink(Path finishedLink, boolean atomic) throws IOException {
        if (atomic) {
            Files.move(ongoingDir, finishedLink, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(ongoingDir, finishedLink, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void cleanupPointersIfExist(Path target) {
        try {
            if (Files.isSymbolicLink(previousFailureDir) && Files.readSymbolicLink(previousFailureDir).equals(target)) {
                Files.delete(previousFailureDir);
            }
        } catch (IOException ignore) {
        }

        try {
            if (Files.isSymbolicLink(previousSuccessDir) && Files.readSymbolicLink(previousSuccessDir).equals(target)) {
                Files.delete(previousSuccessDir);
            }
        } catch (IOException ignore) {
        }
    }

    private void cleanupPreviousDeployments(Path symlink) {
        if (!Files.isSymbolicLink(symlink)) {
            return;
        }
        logger.atInfo().kv(LINK_LOG_KEY, symlink).log("Clean up link to earlier deployment");
        try {
            Utils.deleteFileRecursively(Files.readSymbolicLink(symlink).toFile());
            Files.delete(symlink);
        } catch (IOException ioException) {
            logger.atError().kv(LINK_LOG_KEY, symlink).log("Unable to clean up previous deployments", ioException);
        }
    }

    /**
     * Write Deployment object to file.
     *
     * @param deployment Deployment object
     * @throws IOException on I/O error
     */
    public synchronized void writeDeploymentMetadata(Deployment deployment) throws IOException {
        if (!Files.isSymbolicLink(ongoingDir)) {
            throw new IOException("Deployment details can not be saved to directory " + ongoingDir);
        }
        Path filePath = getDeploymentMetadataFilePath();
        if (Files.exists(filePath)) {
            // A re-delivery of the same deployment keeps recovery state already recorded in this directory.
            try {
                Deployment recorded = readDeploymentMetadata();
                if (sameDeployment(recorded, deployment)) {
                    inheritRecoveryState(recorded, deployment);
                }
            } catch (IOException e) {
                logger.atWarn().kv(FILE_LOG_KEY, filePath).setCause(e)
                        .log("Unable to read the earlier record of this deployment; starting recovery state over");
            }
        }
        logger.atInfo().kv(FILE_LOG_KEY, filePath).kv(DEPLOYMENT_ID_LOG_KEY,
                deployment.getGreengrassDeploymentId()).kv("processingAttempts", deployment.getProcessingAttempts())
                .kv("rollbackSnapshotCarried", deployment.getRollbackSnapshotCarried())
                .kv(TERMINAL_OUTCOME_LOG_KEY, deployment.getTerminalOutcome())
                .log("Saving deployment metadata to file");
        writeDeploymentMetadata(filePath, deployment);
    }

    private void writeDeploymentMetadata(Path filePath, Deployment deployment) throws IOException {
        // CommitableWriter writes a sibling file and renames it into place, so a crash leaves either the previous
        // record or this one. Deleting the target first would widen that window to an absent record.
        try (CommitableWriter out = CommitableWriter.commitOnClose(filePath)) {
            SerializerFactory.getFailSafeJsonObjectMapper().writeValue(out, deployment);
        }
    }

    private static void inheritRecoveryState(Deployment recorded, Deployment deployment) {
        if (deployment.getProcessingAttempts() == null) {
            deployment.setProcessingAttempts(recorded.getProcessingAttempts());
        }
        if (deployment.getRollbackSnapshotCarried() == null) {
            deployment.setRollbackSnapshotCarried(recorded.getRollbackSnapshotCarried());
        }
        if (deployment.getRollbackOnFailure() == null) {
            deployment.setRollbackOnFailure(recorded.getRollbackOnFailure());
        }
        if (deployment.getRollbackBaselineBrokenServices() == null
                && recorded.getRollbackBaselineBrokenServices() != null) {
            deployment.setRollbackBaselineBrokenServices(
                    new HashSet<>(recorded.getRollbackBaselineBrokenServices()));
        }
        if (deployment.getTerminalOutcome() == null) {
            deployment.setTerminalOutcome(recorded.getTerminalOutcome());
        }
        if (deployment.getTerminalOutcomeReported() == null) {
            deployment.setTerminalOutcomeReported(recorded.getTerminalOutcomeReported());
        }
    }

    /**
     * Count an application of the ongoing deployment, right before its merge makes configuration durable.
     *
     * @param rollbackOnFailure effective rollback decision for this attempt
     * @return the number of times the deployment has now been applied
     * @throws IOException if the record cannot be read or written
     */
    public int recordProcessingAttempt(boolean rollbackOnFailure) throws IOException {
        return recordProcessingAttempt(rollbackOnFailure, Collections.emptySet());
    }

    /**
     * Count an application and preserve the services already broken in the verified baseline. Later attempts must not
     * replace that set with services broken by an earlier unverified attempt.
     *
     * @param rollbackOnFailure effective rollback decision for this attempt
     * @param baselineBrokenServices services broken before the first attempt merged configuration
     * @return the number of times this deployment has now been applied
     * @throws IOException if the record cannot be read or written
     */
    public synchronized int recordProcessingAttempt(boolean rollbackOnFailure, Set<String> baselineBrokenServices)
            throws IOException {
        if (!Files.exists(getDeploymentMetadataFilePath())) {
            // Nothing recorded this deployment, so nothing can recognise it at launch either: there is no record to
            // count against. DeploymentService writes the record before it submits a deployment.
            logger.atWarn().kv(FILE_LOG_KEY, getDeploymentMetadataFilePath())
                    .log("No record of the deployment to count its application in");
            return 0;
        }
        Deployment deployment = readDeploymentMetadata();
        int priorAttempts = attemptsOf(deployment);
        int attempts = priorAttempts + 1;
        deployment.setProcessingAttempts(attempts);
        deployment.setRollbackOnFailure(rollbackOnFailure);
        if (priorAttempts == 0 && deployment.getRollbackBaselineBrokenServices() == null
                && !Boolean.TRUE.equals(deployment.getRollbackSnapshotCarried())) {
            deployment.setRollbackBaselineBrokenServices(new HashSet<>(baselineBrokenServices));
        }
        writeDeploymentMetadata(getDeploymentMetadataFilePath(), deployment);
        logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId()).kv(ATTEMPTS_LOG_KEY, attempts)
                .kv("rollbackOnFailure", rollbackOnFailure)
                .kv("baselineBrokenServices", deployment.getRollbackBaselineBrokenServices())
                .log("Recorded an application of the deployment");
        return attempts;
    }

    private static int attemptsOf(Deployment deployment) {
        return deployment.getProcessingAttempts() == null ? 0 : deployment.getProcessingAttempts();
    }

    static int maxInterruptedDeploymentAttempts() {
        return DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS;
    }

    /**
     * Clear an earlier parseArgs decision before assessing this launch. Kernel may parse more than once in the same
     * process (for example, setup followed by launch), and an explicit config on the later parse must not consume a
     * stale requeue or failure decision.
     */
    public void resetLaunchRecoveryState() {
        terminalDeploymentAtLaunch.set(null);
        deploymentToRequeue.set(null);
    }

    /**
     * Decide at launch, before any configuration is loaded, whether an unfinished deployment that requires no
     * Nucleus restart has used up its attempts. Such a deployment was applied and interrupted on every attempt, so
     * the configuration on disk is what it merged and was never verified. When its failure policy would have rolled
     * it back, the launch boots from its rollback snapshot instead, which is the same config override the
     * kernel-rollback stage uses; DeploymentService then reports it failed and clears it.
     *
     * @return the rollback snapshot to boot from, or null to boot from the configuration on disk
     */
    public Path assessUnfinishedDeploymentAtLaunch() {
        Path unfinished = resolveOngoingDirectory();
        if (unfinished == null || !Files.exists(unfinished.resolve(DEPLOYMENT_METADATA_FILE))
                || Files.exists(unfinished.resolve(BOOTSTRAP_TASK_FILE))) {
            return null;
        }
        Deployment deployment;
        try {
            deployment = readDeploymentMetadata();
        } catch (IOException e) {
            logger.atError().kv(DIRECTORY_LOG_KEY, unfinished).setCause(e)
                    .log("An unfinished deployment's record cannot be read; booting from the configuration on disk");
            return null;
        }
        if (deployment.getTerminalOutcome() != null) {
            if (Boolean.TRUE.equals(deployment.getTerminalOutcomeReported())) {
                logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId())
                        .kv(TERMINAL_OUTCOME_LOG_KEY, deployment.getTerminalOutcome())
                        .log("Found an already reported terminal deployment record; keeping its rollback baseline");
                return null;
            }
            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId())
                    .kv(TERMINAL_OUTCOME_LOG_KEY, deployment.getTerminalOutcome())
                    .log("Found a terminal deployment record; not resuming it");
            terminalDeploymentAtLaunch.set(deployment);
            return null;
        }
        int attempts = attemptsOf(deployment);
        int limit = maxInterruptedDeploymentAttempts();
        if (attempts < limit) {
            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId())
                    .kv(ATTEMPTS_LOG_KEY, attempts).kv("limit", limit)
                    .log("Found an unfinished deployment; leaving it to be delivered again");
            if (Deployment.DeploymentType.LOCAL.equals(deployment.getDeploymentType())) {
                deploymentToRequeue.set(deployment);
            }
            return null;
        }
        boolean rollsBack;
        if (deployment.getRollbackOnFailure() == null) {
            rollsBack = deployment.getDeploymentDocumentObj() != null && FailureHandlingPolicy.ROLLBACK
                    .equals(deployment.getDeploymentDocumentObj().getFailureHandlingPolicy());
        } else {
            rollsBack = deployment.getRollbackOnFailure();
        }
        if (!rollsBack) {
            logger.atWarn().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId())
                    .kv(ATTEMPTS_LOG_KEY, attempts)
                    .log("An unfinished deployment used up its attempts but does not roll back on failure; keeping "
                            + "the configuration it applied");
            markTerminalOutcome(deployment, TerminalOutcome.INTERRUPTED_ROLLBACK_NOT_REQUESTED);
            return null;
        }
        Path snapshot = unfinished.resolve(ROLLBACK_SNAPSHOT_FILE);
        if (!snapshotIsValid(snapshot)) {
            logger.atError().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId())
                    .kv(FILE_LOG_KEY, snapshot).log("An unfinished deployment used up its attempts but its rollback "
                            + "snapshot is missing or invalid; booting from the configuration on disk");
            markTerminalOutcome(deployment, TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK);
            return null;
        }
        logger.atWarn().kv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId()).kv(ATTEMPTS_LOG_KEY, attempts)
                .kv(FILE_LOG_KEY, snapshot)
                .log("An unfinished deployment was interrupted on every allowed attempt; "
                        + "restoring the configuration from before it");
        return snapshot;
    }

    /**
     * Whether an ongoing deployment has a work directory to record its rollback snapshot and attempts in.
     *
     * @return true when the ongoing link names a directory
     */
    public boolean hasOngoingDeploymentDirectory() {
        return resolveOngoingDirectory() != null;
    }

    /**
     * Durably mark activation success only while this deployment still owns the ongoing directory. A superseding
     * deployment can replace the link while activation is finishing; in that case the old task must not write the
     * new deployment's metadata.
     *
     * @param expected deployment which finished activation
     * @return true when success was written, false when this deployment no longer owns ongoing
     * @throws IOException if matching metadata exists but cannot be read or written
     */
    public synchronized boolean markOngoingDeploymentSuccessfulIfCurrent(Deployment expected) throws IOException {
        return TerminalOutcome.SUCCESSFUL.equals(
                markOngoingDeploymentTerminalIfCurrent(expected, TerminalOutcome.SUCCESSFUL));
    }

    /**
     * Persist a terminal outcome only while the expected delivery still owns ongoing. An existing terminal outcome
     * wins so cancellation and activation completion cannot overwrite each other.
     *
     * @param expected deployment delivery expected to own ongoing
     * @param outcome requested terminal outcome
     * @return the durable outcome, or null when the expected delivery no longer owns ongoing
     * @throws IOException if matching metadata exists but cannot be read or written
     */
    public synchronized TerminalOutcome markOngoingDeploymentTerminalIfCurrent(Deployment expected,
                                                                                TerminalOutcome outcome)
            throws IOException {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return null;
        }
        Deployment deployment = readDeploymentMetadata(ongoing);
        if (!sameDelivery(deployment, expected)) {
            return null;
        }
        if (deployment.getTerminalOutcome() != null) {
            return deployment.getTerminalOutcome();
        }
        deployment.setTerminalOutcome(outcome);
        writeDeploymentMetadata(ongoing.resolve(DEPLOYMENT_METADATA_FILE), deployment);
        return outcome;
    }

    synchronized boolean markOngoingDeploymentTerminalReportedIfCurrent(Deployment expected,
                                                                         TerminalOutcome expectedOutcome)
            throws IOException {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return false;
        }
        Deployment deployment = readDeploymentMetadata(ongoing);
        if (!sameDelivery(deployment, expected) || !expectedOutcome.equals(deployment.getTerminalOutcome())) {
            return false;
        }
        if (!Boolean.TRUE.equals(deployment.getTerminalOutcomeReported())) {
            deployment.setTerminalOutcomeReported(true);
            writeDeploymentMetadata(ongoing.resolve(DEPLOYMENT_METADATA_FILE), deployment);
        }
        return true;
    }

    /**
     * A terminal deployment found or decided during parseArgs, exactly once, for DeploymentService to report.
     */
    Deployment takeDeploymentAbandonedAtLaunch() {
        return terminalDeploymentAtLaunch.getAndSet(null);
    }

    /**
     * The interrupted local deployment to requeue when launch starts, exactly once.
     */
    public Deployment takeDeploymentToRequeueAtLaunch() {
        return deploymentToRequeue.getAndSet(null);
    }

    /**
     * Record that the validated rollback snapshot loaded successfully. The terminal marker lands before status
     * publication so a crash causes the next launch to re-publish rather than re-apply the deployment.
     */
    public void recordLaunchRestoreSucceeded() {
        markOngoingTerminalOutcome(TerminalOutcome.INTERRUPTED_RESTORED);
    }

    /**
     * Record that restoring the validated snapshot was not attempted because the current config.tlog could not be
     * preserved first. Live configuration remains unverified, but the snapshot is still a valid baseline for the next
     * deployment.
     */
    public void recordLaunchRestoreNotAttempted() {
        markOngoingTerminalOutcome(TerminalOutcome.FAILED_UNVERIFIED);
    }

    /**
     * Record that loading a validated rollback snapshot still failed.
     */
    public void recordLaunchRestoreFailed() {
        markOngoingTerminalOutcome(TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK);
    }

    /**
     * Persist a terminal outcome while keeping the ongoing directory as a rollback baseline.
     *
     * @param deploymentId expected ongoing deployment ID
     * @param outcome terminal outcome to persist
     * @throws IOException if metadata cannot be read or written, or the ID does not match
     */
    public synchronized void markOngoingDeploymentTerminal(String deploymentId, TerminalOutcome outcome)
            throws IOException {
        Deployment deployment = readDeploymentMetadata();
        if (!sameDeployment(deployment, deploymentId)) {
            throw new IOException("Ongoing deployment does not match " + deploymentId);
        }
        if (deployment.getTerminalOutcome() != null) {
            return;
        }
        deployment.setTerminalOutcome(outcome);
        writeDeploymentMetadata(getDeploymentMetadataFilePath(), deployment);
    }

    /**
     * Find a terminal record for a re-delivered deployment on ongoing, previous-failure, or previous-success.
     *
     * @param expected incoming deployment to find
     * @return matching terminal deployment, or null
     */
    public synchronized Deployment findTerminalDeployment(Deployment expected) {
        for (Path link : Arrays.asList(ongoingDir, previousFailureDir, previousSuccessDir)) {
            Path directory = ongoingDir.equals(link) ? resolveOngoingDirectory() : resolveLink(link);
            if (directory == null || !Files.exists(directory.resolve(DEPLOYMENT_METADATA_FILE))) {
                continue;
            }
            try {
                Deployment deployment = readDeploymentMetadata(directory);
                if (!sameDelivery(deployment, expected)) {
                    continue;
                }
                if (previousSuccessDir.equals(link) && deployment.getTerminalOutcome() == null) {
                    // The finished link predates the durable activation marker or was moved immediately before a
                    // crash. It is itself durable proof that this deployment completed successfully.
                    deployment.setTerminalOutcome(TerminalOutcome.SUCCESSFUL);
                    try {
                        writeDeploymentMetadata(directory.resolve(DEPLOYMENT_METADATA_FILE), deployment);
                    } catch (IOException e) {
                        logger.atWarn().kv(DIRECTORY_LOG_KEY, directory).setCause(e)
                                .log("Unable to persist inferred successful deployment outcome");
                    }
                    return deployment;
                }
                if (deployment.getTerminalOutcome() != null) {
                    if (TerminalOutcome.CANCELED.equals(deployment.getTerminalOutcome())
                            && Deployment.DeploymentType.IOT_JOBS.equals(deployment.getDeploymentType())) {
                        // IoT Jobs does not redeliver a genuinely cancelled execution. Seeing this exact job again
                        // means the local cancellation inference was stale, so clear only the terminal marker and
                        // retry while preserving attempts and the rollback baseline.
                        Boolean cancellationReported = deployment.getTerminalOutcomeReported();
                        deployment.setTerminalOutcome(null);
                        deployment.setTerminalOutcomeReported(null);
                        try {
                            clearCanceledIotJobForRedelivery(directory, deployment);
                            return null;
                        } catch (IOException e) {
                            logger.atWarn().kv(DIRECTORY_LOG_KEY, directory).setCause(e)
                                    .log("Unable to clear stale IoT Jobs cancellation marker");
                            deployment.setTerminalOutcome(TerminalOutcome.CANCELED);
                            deployment.setTerminalOutcomeReported(cancellationReported);
                            return deployment;
                        }
                    }
                    return deployment;
                }
                Path snapshot = directory.resolve(ROLLBACK_SNAPSHOT_FILE);
                if (ongoingDir.equals(link) && Files.exists(snapshot) && !snapshotIsValid(snapshot)) {
                    return retireUnusableUnfinishedDeployment(directory);
                }
            } catch (IOException e) {
                logger.atWarn().kv(LINK_LOG_KEY, link).setCause(e)
                        .log("Unable to inspect a terminal deployment record");
            }
        }
        return null;
    }

    void clearCanceledIotJobForRedelivery(Path directory, Deployment deployment) throws IOException {
        writeDeploymentMetadata(directory.resolve(DEPLOYMENT_METADATA_FILE), deployment);
    }

    /**
     * Whether live configuration may contain changes which have not reached a successful terminal result. This is
     * true when the rollback snapshot came from an unfinished earlier deployment, or when this same deployment was
     * applied on an earlier attempt. A redelivery can fail before it reaches the activator, so the current attempt
     * count alone is not sufficient; the persisted count records the earlier durable merge.
     */
    public boolean ongoingDeploymentHasAppliedUnverifiedConfig() {
        try {
            Deployment deployment = readDeploymentMetadata();
            return Boolean.TRUE.equals(deployment.getRollbackSnapshotCarried()) || attemptsOf(deployment) > 0;
        } catch (IOException e) {
            logger.atWarn().setCause(e).log("Unable to inspect whether live configuration is verified");
            return false;
        }
    }

    /**
     * Whether the expected delivery starts from configuration changed by an earlier attempt or unfinished deployment.
     * Called before recording the current attempt so a positive count represents prior work only.
     *
     * @param expected deployment expected to own ongoing
     * @return true when the matching record has prior attempts or a carried snapshot
     */
    public boolean ongoingDeploymentHasAppliedUnverifiedConfig(Deployment expected) {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return false;
        }
        try {
            Deployment deployment = readDeploymentMetadata(ongoing);
            return sameDelivery(deployment, expected)
                    && (Boolean.TRUE.equals(deployment.getRollbackSnapshotCarried()) || attemptsOf(deployment) > 0);
        } catch (IOException e) {
            logger.atWarn().setCause(e).log("Unable to inspect whether live configuration is verified");
            return false;
        }
    }

    /**
     * Move an exhausted terminal record from ongoing to previous-failure if a crash left the transition incomplete.
     * Terminal records kept only as a carried baseline (cancelled or failed-unverified) intentionally stay ongoing.
     *
     * @param deployment terminal deployment to settle
     */
    public void settleTerminalDeployment(Deployment deployment) {
        TerminalOutcome outcome = deployment.getTerminalOutcome();
        if (outcome == null || TerminalOutcome.CANCELED.equals(outcome)
                || TerminalOutcome.FAILED_UNVERIFIED.equals(outcome)) {
            return;
        }
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null) {
            return;
        }
        try {
            if (sameDelivery(readDeploymentMetadata(ongoing), deployment)) {
                if (TerminalOutcome.SUCCESSFUL.equals(outcome)) {
                    persistLastSuccessfulDeployment();
                } else {
                    persistLastFailedDeployment();
                }
            }
        } catch (IOException e) {
            logger.atError().setCause(e).log("Unable to settle terminal deployment link");
        }
    }

    /**
     * Whether the expected delivery currently owns the ongoing deployment directory.
     *
     * @param expected deployment expected to own ongoing
     * @return true when both deployment identities match
     */
    public boolean ongoingDeploymentMatches(Deployment expected) {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return false;
        }
        try {
            return sameDelivery(readDeploymentMetadata(ongoing), expected);
        } catch (IOException e) {
            logger.atWarn().setCause(e).log("Unable to inspect ongoing deployment identity");
            return false;
        }
    }

    /**
     * Whether the matching ongoing deployment's effective attempt policy requires rollback.
     *
     * @param expected deployment expected to own ongoing
     * @return true when the matching deployment rolls back on failure
     */
    public boolean ongoingDeploymentRollsBackOnFailure(Deployment expected) {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return false;
        }
        try {
            Deployment deployment = readDeploymentMetadata(ongoing);
            if (!sameDelivery(deployment, expected)) {
                return false;
            }
            if (deployment.getRollbackOnFailure() != null) {
                return deployment.getRollbackOnFailure();
            }
            DeploymentDocument document = expected.getDeploymentDocumentObj();
            return document != null && FailureHandlingPolicy.ROLLBACK.equals(document.getFailureHandlingPolicy());
        } catch (IOException e) {
            logger.atWarn().setCause(e).log("Unable to inspect rollback policy");
            return false;
        }
    }

    /**
     * Whether the effective attempt policy requires rollback, including endpoint switches.
     */
    public boolean ongoingDeploymentRollsBackOnFailure() {
        try {
            Deployment deployment = readDeploymentMetadata();
            if (deployment.getRollbackOnFailure() != null) {
                return deployment.getRollbackOnFailure();
            }
            return deployment.getDeploymentDocumentObj() != null && FailureHandlingPolicy.ROLLBACK
                    .equals(deployment.getDeploymentDocumentObj().getFailureHandlingPolicy());
        } catch (IOException e) {
            logger.atWarn().setCause(e).log("Unable to inspect rollback policy");
            return false;
        }
    }

    /**
     * Services already broken in the verified rollback baseline for the matching delivery.
     *
     * @param expected deployment expected to own ongoing
     * @return the persisted set, or empty when older metadata did not record one or ownership changed
     * @throws IOException if matching metadata cannot be read
     */
    public Optional<Set<String>> rollbackBaselineBrokenServices(Deployment expected) throws IOException {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return Optional.empty();
        }
        Deployment deployment = readDeploymentMetadata(ongoing);
        if (!sameDelivery(deployment, expected) || deployment.getRollbackBaselineBrokenServices() == null) {
            return Optional.empty();
        }
        return Optional.of(new HashSet<>(deployment.getRollbackBaselineBrokenServices()));
    }

    /**
     * Make the next launch handle the ongoing deployment as exhausted.
     *
     * @throws IOException if metadata cannot be read or written
     */
    public synchronized void exhaustProcessingAttempts() throws IOException {
        Deployment deployment = readDeploymentMetadata();
        deployment.setProcessingAttempts(DEFAULT_MAX_INTERRUPTED_DEPLOYMENT_ATTEMPTS);
        writeDeploymentMetadata(getDeploymentMetadataFilePath(), deployment);
    }

    private void markOngoingTerminalOutcome(TerminalOutcome outcome) {
        try {
            Deployment deployment = readDeploymentMetadata();
            markTerminalOutcome(deployment, outcome);
        } catch (IOException e) {
            logger.atError().kv(TERMINAL_OUTCOME_LOG_KEY, outcome).setCause(e)
                    .log("Unable to persist terminal deployment outcome");
        }
    }

    private void markTerminalOutcome(Deployment deployment, TerminalOutcome outcome) {
        deployment.setTerminalOutcome(outcome);
        try {
            writeDeploymentMetadata(getDeploymentMetadataFilePath(), deployment);
            terminalDeploymentAtLaunch.set(deployment);
        } catch (IOException e) {
            logger.atError().kv(TERMINAL_OUTCOME_LOG_KEY, outcome).setCause(e)
                    .log("Unable to persist terminal deployment outcome");
            // Keep the in-memory decision so this launch can still report accurately.
            terminalDeploymentAtLaunch.set(deployment);
        }
    }

    private static boolean sameDeployment(Deployment first, Deployment second) {
        return sameDeployment(first, deploymentIdentity(second));
    }

    private static boolean sameDeployment(Deployment deployment, String deploymentId) {
        return Objects.equals(deploymentIdentity(deployment), deploymentId);
    }

    private static boolean sameDelivery(Deployment first, Deployment second) {
        return sameDeployment(first, second) && Objects.equals(first.getId(), second.getId());
    }

    private static String deploymentIdentity(Deployment deployment) {
        return deployment.getGreengrassDeploymentId() == null ? deployment.getId()
                : deployment.getGreengrassDeploymentId();
    }

    private Path resolveLink(Path link) {
        if (!Files.isSymbolicLink(link)) {
            return null;
        }
        try {
            return Files.readSymbolicLink(link).toAbsolutePath();
        } catch (IOException e) {
            logger.atError().kv(LINK_LOG_KEY, link).setCause(e).log("Unable to resolve deployment link");
            return null;
        }
    }

    private Path resolveOngoingDirectory() {
        Path ongoing = resolveLink(ongoingDir);
        if (ongoing == null) {
            return null;
        }
        if (Objects.equals(ongoing, resolveLink(previousSuccessDir))
                || Objects.equals(ongoing, resolveLink(previousFailureDir))) {
            // Older versions created the finished link and deleted ongoing in two operations. A crash between them
            // leaves a completed deployment looking unfinished. The finished link is authoritative.
            try {
                Files.deleteIfExists(ongoingDir);
            } catch (IOException e) {
                logger.atWarn().kv(LINK_LOG_KEY, ongoingDir).setCause(e)
                        .log("Unable to remove stale ongoing deployment link");
            }
            logger.atInfo().kv(DIRECTORY_LOG_KEY, ongoing)
                    .log("Ignoring stale ongoing link to an already finished deployment");
            return null;
        }
        return ongoing;
    }

    /**
     * The component versions the ongoing deployment's rollback snapshot names: each component's version and
     * previous version. A cleanup of stale versions must keep them while the device may still be returned to that
     * snapshot, even when live configuration no longer names them.
     *
     * @return the versions by component; empty when there is no snapshot or it does not validate
     * @throws IOException if the snapshot cannot be read
     */
    public Map<String, Set<String>> findRollbackBaselineVersions() throws IOException {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null) {
            return Collections.emptyMap();
        }
        Path snapshot = ongoing.resolve(ROLLBACK_SNAPSHOT_FILE);
        if (!snapshotIsValid(snapshot)) {
            return Collections.emptyMap();
        }
        Map<String, Set<String>> versions = new HashMap<>();
        try (Context readContext = new Context()) {
            Topics services = ConfigurationReader.createFromTLog(readContext, snapshot)
                    .findTopics(SERVICES_NAMESPACE_TOPIC);
            if (services == null) {
                return versions;
            }
            for (Node service : services) {
                if (!(service instanceof Topics)) {
                    continue;
                }
                Set<String> named = new HashSet<>();
                for (String key : Arrays.asList(VERSION_CONFIG_KEY, PREV_VERSION_CONFIG_KEY)) {
                    String version = Coerce.toString(((Topics) service).find(key));
                    if (version != null) {
                        named.add(version);
                    }
                }
                if (!named.isEmpty()) {
                    versions.put(service.getName(), named);
                }
            }
        }
        return versions;
    }

    /**
     * Read Deployment object from file.
     *
     * @return deployment object
     * @throws IOException on I/O error
     * @throws ClassNotFoundException when deserialization fails
     */
    @SuppressWarnings("PMD.PreserveStackTrace")
    public Deployment readDeploymentMetadata() throws IOException {
        Path ongoing = resolveOngoingDirectory();
        if (ongoing == null) {
            throw new IOException("Deployment details can not be loaded from file " + ongoingDir);
        }
        return readDeploymentMetadata(ongoing);
    }

    private Deployment readDeploymentMetadata(Path deploymentDirectory) throws IOException {
        Path filePath = deploymentDirectory.resolve(DEPLOYMENT_METADATA_FILE);
        logger.atInfo().kv(FILE_LOG_KEY, filePath).log("Load deployment metadata");
        AtomicReference<Deployment> deploymentAtomicReference = new AtomicReference<>();
        CommitableReader.of(filePath).read(in -> {
            Deployment deployment = SerializerFactory.getFailSafeJsonObjectMapper().readValue(in, Deployment.class);
            deploymentAtomicReference.set(deployment);
            return null;
        });
        return deploymentAtomicReference.get();
    }

    /**
     * Take a snapshot in a transaction log file before rollback if rollback is applicable for deployment.
     *
     * @param filepath File path to the config snapshot
     * @throws IOException if write fails
     */
    public void takeConfigSnapshot(Path filepath) throws IOException {
        logger.atInfo().kv(FILE_LOG_KEY, filepath).log("Persist configuration snapshot");
        kernel.writeEffectiveConfigAsTransactionLog(filepath);
    }

    /**
     * Record the rollback snapshot of the ongoing deployment, unless its directory already holds one. A snapshot
     * already there was carried forward from an unfinished deployment, or taken by an earlier attempt of this one;
     * either way it is the last verified configuration, while live configuration may hold changes that never were.
     *
     * @throws IOException if the snapshot cannot be written
     */
    public void takeRollbackSnapshotUnlessPresent() throws IOException {
        Path filepath = getSnapshotFilePath();
        if (Files.exists(filepath)) {
            if (snapshotIsValid(filepath)) {
                logger.atInfo().kv(FILE_LOG_KEY, filepath)
                        .log("Keeping the rollback snapshot already recorded for this deployment");
                return;
            }
            throw new IOException("Existing rollback snapshot does not validate: " + filepath);
        }
        takeConfigSnapshot(filepath);
    }

    /**
     * Resolve snapshot file path.
     *
     * @return Path to snapshot file
     * @throws IOException on I/O errors
     */
    public Path getSnapshotFilePath() throws IOException {
        return getDeploymentDirectoryPath().resolve(ROLLBACK_SNAPSHOT_FILE);
    }

    /**
     * Resolve target config file path.
     *
     * @return Path to target config file
     * @throws IOException on I/O errors
     */
    public Path getTargetConfigFilePath() throws IOException {
        return getDeploymentDirectoryPath().resolve(TARGET_CONFIG_FILE);
    }

    /**
     * Resolve file path to persisted bootstrap task list of an ongoing deployment.
     *
     * @return Path to file
     * @throws IOException on I/O errors
     */
    public Path getBootstrapTaskFilePath() throws IOException {
        return getDeploymentDirectoryPath().resolve(BOOTSTRAP_TASK_FILE);
    }

    /**
     * Resolve file path to persisted bootstrap task list of a rollback deployment.
     *
     * @return Path to file
     * @throws IOException on I/O errors
     */
    public Path getRollbackBootstrapTaskFilePath() throws IOException {
        return getDeploymentDirectoryPath().resolve(ROLLBACK_BOOTSTRAP_TASK_FILE);
    }

    /**
     * Resolve file path to persisted deployment metadata.
     *
     * @return Path to file
     * @throws IOException on I/O errors
     */
    private Path getDeploymentMetadataFilePath() throws IOException {
        return getDeploymentDirectoryPath().resolve(DEPLOYMENT_METADATA_FILE);
    }

    private Path getDeploymentDirectoryPath() throws IOException {
        return Files.readSymbolicLink(ongoingDir).toAbsolutePath();
    }

    private Path settleSuccessfulOngoing(Path ongoing) throws IOException {
        if (ongoing == null || !Files.exists(ongoing.resolve(DEPLOYMENT_METADATA_FILE))) {
            return ongoing;
        }
        Deployment deployment;
        try {
            deployment = readDeploymentMetadata(ongoing);
        } catch (IOException e) {
            logger.atDebug().kv(DIRECTORY_LOG_KEY, ongoing).setCause(e)
                    .log("Unable to inspect ongoing terminal outcome before directory reuse");
            return ongoing;
        }
        if (!TerminalOutcome.SUCCESSFUL.equals(deployment.getTerminalOutcome())) {
            return ongoing;
        }
        persistLastSuccessfulDeployment();
        if (resolveOngoingDirectory() != null) {
            throw new IOException("Unable to settle the successful deployment before starting another deployment");
        }
        return null;
    }

    private boolean recoverOrphanedCarriedDeployment(Path path, String deploymentId) {
        if (Objects.equals(path, resolveLink(previousSuccessDir))
                || Objects.equals(path, resolveLink(previousFailureDir))) {
            return false;
        }
        Path metadata = path.resolve(DEPLOYMENT_METADATA_FILE);
        Path snapshot = path.resolve(ROLLBACK_SNAPSHOT_FILE);
        if (!Files.exists(metadata) || !Files.exists(snapshot)) {
            return false;
        }
        try {
            Deployment deployment = readDeploymentMetadata(path);
            if (!sameDeployment(deployment, deploymentId)
                    || !Boolean.TRUE.equals(deployment.getRollbackSnapshotCarried())
                    || deployment.getTerminalOutcome() != null || !snapshotIsValid(snapshot)) {
                return false;
            }
            Files.deleteIfExists(deploymentsDir.resolve(ONGOING_DEPLOYMENT_LINK + ".new"));
            repointOngoingLink(path);
            logger.atWarn().kv(DIRECTORY_LOG_KEY, path)
                    .log("Recovered carried rollback snapshot from an orphaned deployment directory");
            return true;
        } catch (IOException e) {
            logger.atWarn().kv(DIRECTORY_LOG_KEY, path).setCause(e)
                    .log("Unable to inspect orphaned deployment directory");
            return false;
        }
    }

    /**
     * Create or return the directory for a given deployment.
     *
     * @param deploymentId Deployment id
     * @return Path to the deployment directory
     * @throws IOException on I/O errors
     */
    public Path createNewDeploymentDirectory(String deploymentId) throws IOException {
        Path path = deploymentsDir.resolve(getSafeFileName(deploymentId));
        Path unfinished = settleSuccessfulOngoing(resolveOngoingDirectory());

        if (unfinished == null && recoverOrphanedCarriedDeployment(path, deploymentId)) {
            return path;
        }
        if (path.equals(unfinished)) {
            Path snapshot = path.resolve(ROLLBACK_SNAPSHOT_FILE);
            if (Files.exists(snapshot) && !snapshotIsValid(snapshot)) {
                retireUnusableUnfinishedDeployment(unfinished);
                throw new IOException("The unfinished deployment's rollback snapshot does not validate: " + snapshot);
            }
            // The unfinished deployment delivered again: its directory already holds the rollback snapshot and the
            // record of how often it was applied, and both must survive this attempt.
            logger.atInfo().kv(DIRECTORY_LOG_KEY, path).kv(DEPLOYMENT_ID_LOG_KEY, deploymentId)
                    .log("Reusing the work directory of the unfinished deployment delivered again");
            return path;
        }

        final Optional<Path> carriedSnapshot = snapshotToCarryFrom(unfinished);
        if (Files.exists(path)) {
            logger.atWarn().kv(DIRECTORY_LOG_KEY, path)
                    .log("Deployment directory already exists. Clean up outdated artifacts and create new");
            try {
                Utils.deleteFileRecursively(path.toFile());
                cleanupPointersIfExist(path);
            } catch (IOException e) {
                logger.atError().log("Failed to clean up outdated deployment artifacts. Ignoring", e);
            }
        }

        logger.atInfo().kv(DIRECTORY_LOG_KEY, path).kv(DEPLOYMENT_ID_LOG_KEY, deploymentId).kv(LINK_LOG_KEY, ongoingDir)
                .log("Create work directory for new deployment");
        Utils.createPaths(path);
        if (carriedSnapshot.isPresent()) {
            // The unfinished deployment's snapshot is the last verified configuration, so it becomes this
            // deployment's rollback baseline. Commit a durable copy before anything of the unfinished deployment is
            // removed or the ongoing link is repointed.
            Path target = path.resolve(ROLLBACK_SNAPSHOT_FILE);
            copySnapshotCrashSafely(carriedSnapshot.get(), target);
            Deployment marker = new Deployment((String) null, null, deploymentId);
            marker.setRollbackSnapshotCarried(true);
            Path sourceMetadata = unfinished.resolve(DEPLOYMENT_METADATA_FILE);
            if (Files.exists(sourceMetadata)) {
                try {
                    Deployment source = readDeploymentMetadata(unfinished);
                    if (source.getRollbackBaselineBrokenServices() != null) {
                        marker.setRollbackBaselineBrokenServices(
                                new HashSet<>(source.getRollbackBaselineBrokenServices()));
                    }
                } catch (IOException e) {
                    logger.atWarn().kv(DIRECTORY_LOG_KEY, unfinished).setCause(e)
                            .log("Unable to carry the rollback baseline's broken-service set");
                }
            }
            writeDeploymentMetadata(path.resolve(DEPLOYMENT_METADATA_FILE), marker);
            logger.atInfo().kv(FILE_LOG_KEY, target).kv("from", carriedSnapshot.get())
                    .log("Carried the unfinished deployment's rollback snapshot forward as the rollback baseline");
        }
        repointOngoingLink(path);
        if (unfinished != null && !Objects.equals(resolveLink(previousFailureDir), unfinished)) {
            try {
                Utils.deleteFileRecursively(unfinished.toFile());
            } catch (IOException e) {
                logger.atError().kv(DIRECTORY_LOG_KEY, unfinished)
                        .log("Unable to clean up the superseded deployment", e);
            }
        }

        return path;
    }

    /**
     * The rollback snapshot of an unfinished deployment, when there is one worth carrying into the next deployment.
     */
    private Optional<Path> snapshotToCarryFrom(Path unfinished) throws IOException {
        if (unfinished == null) {
            return Optional.empty();
        }
        Path snapshot = unfinished.resolve(ROLLBACK_SNAPSHOT_FILE);
        if (!Files.exists(snapshot)) {
            return Optional.empty();
        }
        if (!snapshotIsValid(snapshot)) {
            logger.atError().kv(FILE_LOG_KEY, snapshot).log("The unfinished deployment's rollback snapshot does not "
                    + "validate; retiring it so it cannot block later deployments");
            Deployment retired = retireUnusableUnfinishedDeployment(unfinished);
            if (retired != null) {
                terminalDeploymentAtLaunch.set(retired);
            }
            return Optional.empty();
        }
        return Optional.of(snapshot);
    }

    private Deployment retireUnusableUnfinishedDeployment(Path unfinished) throws IOException {
        Deployment deployment = null;
        try {
            deployment = readDeploymentMetadata(unfinished);
            deployment.setTerminalOutcome(TerminalOutcome.INTERRUPTED_UNABLE_TO_ROLLBACK);
            writeDeploymentMetadata(unfinished.resolve(DEPLOYMENT_METADATA_FILE), deployment);
        } catch (IOException e) {
            logger.atWarn().kv(DIRECTORY_LOG_KEY, unfinished).setCause(e)
                    .log("Unable to mark the unusable unfinished deployment terminal");
        }
        cleanupPreviousDeployments(previousFailureDir);
        Files.deleteIfExists(previousFailureDir);
        Files.createSymbolicLink(previousFailureDir, unfinished);
        Files.deleteIfExists(ongoingDir);
        return deployment;
    }

    private void copySnapshotCrashSafely(Path source, Path target) throws IOException {
        Path staged = target.resolveSibling(target.getFileName() + ".new");
        Files.deleteIfExists(staged);
        try (InputStream in = Files.newInputStream(source);
             FileChannel out = FileChannel.open(staged, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                     StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC)) {
            byte[] bytes = new byte[8192];
            int read = in.read(bytes);
            while (read >= 0) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, read);
                while (buffer.hasRemaining()) {
                    out.write(buffer);
                }
                read = in.read(bytes);
            }
            out.force(true);
        }
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
        if (!snapshotIsValid(target)) {
            throw new IOException("Copied rollback snapshot does not validate: " + target);
        }
    }

    private void repointOngoingLink(Path path) throws IOException {
        if (!Files.isSymbolicLink(ongoingDir)) {
            Files.createSymbolicLink(ongoingDir, path);
            return;
        }
        // Switch the link in one rename so no moment exists in which the device appears to have no unfinished
        // deployment. Fall back to delete-and-create where the file system refuses to rename over a link.
        Path staged = deploymentsDir.resolve(ONGOING_DEPLOYMENT_LINK + ".new");
        Files.deleteIfExists(staged);
        Files.createSymbolicLink(staged, path);
        if (useAtomicOngoingLinkMove()) {
            try {
                moveOngoingLink(staged, true);
                return;
            } catch (IOException atomicMoveError) {
                logger.atWarn().kv(LINK_LOG_KEY, ongoingDir).setCause(atomicMoveError)
                        .log("Unable to switch the ongoing link atomically; retrying without an atomic move");
            }
        }
        try {
            moveOngoingLink(staged, false);
        } catch (IOException replaceError) {
            logger.atWarn().kv(LINK_LOG_KEY, ongoingDir).setCause(replaceError)
                    .log("Unable to replace the ongoing link in place; deleting and recreating it");
            Files.deleteIfExists(staged);
            Files.deleteIfExists(ongoingDir);
            Files.createSymbolicLink(ongoingDir, path);
        }
    }

    boolean useAtomicOngoingLinkMove() {
        return !PlatformResolver.isWindows;
    }

    // Package-private so tests can force the Windows-style ATOMIC_MOVE failure and exercise the safer plain-move
    // fallback without mocking java.nio.file.Files.
    void moveOngoingLink(Path staged, boolean atomic) throws IOException {
        if (atomic) {
            Files.move(staged, ongoingDir, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(staged, ongoingDir, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private static boolean snapshotIsValid(Path snapshot) {
        try {
            return ConfigurationReader.validateTlog(snapshot);
        } catch (RuntimeException e) {
            logger.atError().kv(FILE_LOG_KEY, snapshot).setCause(e)
                    .log("Unable to validate the rollback snapshot");
            return false;
        }
    }

    public static String getSafeFileName(String fleetConfigArn) {
        return fleetConfigArn.replace(':', '.').replace('/', '+');
    }
}
