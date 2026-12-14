/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment.activator;

import com.aws.greengrass.config.Configuration;
import com.aws.greengrass.config.ConfigurationReader;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.DeploymentConfigMerger;
import com.aws.greengrass.deployment.EndpointSwitchState;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCode;
import com.aws.greengrass.deployment.exceptions.DeploymentException;
import com.aws.greengrass.deployment.exceptions.ServiceUpdateException;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.KernelLifecycle;
import com.aws.greengrass.lifecyclemanager.exceptions.ServiceLoadException;
import com.aws.greengrass.mqttclient.MqttClient;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import javax.inject.Inject;

import static com.aws.greengrass.deployment.DeploymentConfigMerger.DEPLOYMENT_ID_LOG_KEY;
import static com.aws.greengrass.deployment.DeploymentConfigMerger.MERGE_CONFIG_EVENT_KEY;
import static com.aws.greengrass.deployment.DeploymentConfigMerger.MERGE_ERROR_LOG_EVENT_KEY;
import static com.aws.greengrass.deployment.DeploymentConfigMerger.waitForServicesToStart;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;

/**
 * Activation and rollback of default deployments.
 */
public class DefaultActivator extends DeploymentActivator {

    @Inject
    public DefaultActivator(Kernel kernel) {
        super(kernel);
    }

    @Override
    @SuppressWarnings({"PMD.PrematureDeclaration", "PMD.AvoidInstanceofChecksInCatchClause"})
    public void activate(Map<String, Object> newConfig, Deployment deployment, long configMergeTimestamp,
                         CompletableFuture<DeploymentResult> totallyCompleteFuture) {
        Map<String, Object> serviceConfig;
        if (newConfig.containsKey(SERVICES_NAMESPACE_TOPIC)) {
            serviceConfig = (Map<String, Object>) newConfig.get(SERVICES_NAMESPACE_TOPIC);
        } else {
            serviceConfig = new HashMap<>();
        }

        DeploymentDocument deploymentDocument = deployment.getDeploymentDocumentObj();
        String deploymentId = deployment.getId();
        boolean autoRollback = isAutoRollbackRequested(deploymentDocument);

        // Endpoint switch deployments force rollback regardless of FailureHandlingPolicy, so that we can restore
        // the original endpoint if the new one is unreachable after applying the change. Only check when
        // auto-rollback is not already requested to avoid redundant config store reads.
        boolean forceSnapshotForEndpointSwitch = !autoRollback && isEndpointSwitch(deploymentId);
        if (forceSnapshotForEndpointSwitch) {
            logger.atInfo(MERGE_CONFIG_EVENT_KEY)
                    .log("Endpoint switch deployment: forcing config snapshot and rollback support");
        }
        // The snapshot is taken for every failure policy: the merge below makes configuration durable before
        // anything verifies it, and the policy governs whether a failed deployment rolls back, not whether an
        // interrupted one can be recovered from. The application is counted once the snapshot is on disk, so a
        // deployment interrupted mid-activation on every allowed attempt can be recognised at the next launch.
        // Without a deployment directory there is nowhere to record either and nothing tracking the deployment that
        // could use them; a deployment that would roll back still fails there, as it always has, while one that
        // would not proceeds unrecorded.
        DeploymentConfigMerger.AggregateServicesChangeManager servicesChangeManager =
                new DeploymentConfigMerger.AggregateServicesChangeManager(kernel, serviceConfig);

        boolean hasDeploymentDirectory = deploymentDirectoryManager.hasOngoingDeploymentDirectory();
        boolean snapshotPredatesAttempt = hasDeploymentDirectory
                && deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig(deployment);
        boolean recordable = hasDeploymentDirectory || autoRollback || forceSnapshotForEndpointSwitch;
        if (recordable) {
            if (!takeConfigSnapshot(totallyCompleteFuture)
                    || !recordProcessingAttempt(autoRollback || forceSnapshotForEndpointSwitch,
                    servicesChangeManager.getAlreadyBrokenServices(), totallyCompleteFuture)) {
                return;
            }
        } else {
            logger.atWarn(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentId)
                    .log("No deployment directory; proceeding without a rollback snapshot or attempt record");
        }

        // Get the timestamp before updateMap(). It will be used to check whether services have started.
        long mergeTime = System.currentTimeMillis();

        updateConfiguration(configMergeTimestamp, newConfig);

        // wait until topic listeners finished processing mergeMap changes.
        Throwable setDesiredStateFailureCause = kernel.getContext().runOnPublishQueueAndWait(() -> {
            // polling to wait for all services to be started.
            servicesChangeManager.startNewServices();
            // Close unloadable service instances and initiate with new config
            servicesChangeManager.replaceUnloadableService();
            // Restart any services that may have been broken before this deployment
            // This is added to allow deployments to fix broken services
            servicesChangeManager.reinstallBrokenServices();
        });
        if (setDesiredStateFailureCause != null) {
            handleFailure(servicesChangeManager, deployment, totallyCompleteFuture,
                    setDesiredStateFailureCause, snapshotPredatesAttempt);
            return;
        }

        try {
            Set<GreengrassService> servicesToTrack = servicesChangeManager.servicesToTrack();
            // Exclude all non-autoStartable services and their dependers
            // Find the services which both changed and auto startable
            Set<String> autoStartableServiceNames = kernel.findAutoStartableServicesToTrack()
                    .stream()
                    .map(GreengrassService::getName)
                    .collect(Collectors.toSet());
            servicesToTrack = servicesToTrack
                    .stream()
                    .filter(service -> autoStartableServiceNames.contains(service.getName()))
                    .collect(Collectors.toSet());
            logger.atDebug(MERGE_CONFIG_EVENT_KEY).kv("serviceToTrack", servicesToTrack).kv("mergeTime", mergeTime)
                    .log("Applied new service config. Waiting for services to complete update");
            waitForServicesToStart(servicesToTrack, mergeTime, kernel, totallyCompleteFuture);
            boolean shutdownInitiated = kernel.getContext().get(KernelLifecycle.class)
                    .getIsShutdownInitiated().get();
            if (totallyCompleteFuture.isCancelled() || shutdownInitiated || Thread.currentThread().isInterrupted()) {
                logger.atInfo(MERGE_CONFIG_EVENT_KEY)
                        .kv(DEPLOYMENT_ID_LOG_KEY, deploymentDocument.getDeploymentId())
                        .kv("shutdownInitiated", shutdownInitiated)
                        .log("Deployment interrupted while waiting for services; not recording activation success");
                if (!totallyCompleteFuture.isCancelled()) {
                    totallyCompleteFuture.complete(null);
                }
                return;
            }
            logger.atDebug(MERGE_CONFIG_EVENT_KEY)
                    .log("new/updated services are running, will now remove old services");
            servicesChangeManager.removeObsoleteServices();
            logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentDocument.getDeploymentId())
                    .log("All services updated");
            try {
                // DeploymentService polls the result asynchronously. Persist success first so a shutdown after
                // activation, but before that poll, cannot make launch mistake the final attempt for another
                // interruption and restore the rollback snapshot. If a newer deployment already owns ongoing, this
                // task has nothing left to mark.
                Deployment.TerminalOutcome durableOutcome = deploymentDirectoryManager
                        .markOngoingDeploymentTerminalIfCurrent(deployment, Deployment.TerminalOutcome.SUCCESSFUL);
                if (durableOutcome != null && !Deployment.TerminalOutcome.SUCCESSFUL.equals(durableOutcome)) {
                    logger.atInfo(MERGE_CONFIG_EVENT_KEY)
                            .kv(DEPLOYMENT_ID_LOG_KEY, deploymentDocument.getDeploymentId())
                            .kv("terminalOutcome", durableOutcome)
                            .log("Deployment already has a terminal outcome; not completing activation as successful");
                    return;
                }
            } catch (IOException e) {
                if (e instanceof ClosedByInterruptException || Thread.currentThread().isInterrupted()) {
                    Thread.currentThread().interrupt();
                    logger.atInfo(MERGE_CONFIG_EVENT_KEY).setCause(e)
                            .log("Interrupted while recording deployment activation success");
                    totallyCompleteFuture.complete(null);
                    return;
                }
                logger.atError(MERGE_CONFIG_EVENT_KEY).setCause(e)
                        .log("Unable to persist deployment activation success before result polling; "
                                + "continuing with the verified successful result");
            }
            totallyCompleteFuture.complete(new DeploymentResult(DeploymentResult.DeploymentStatus.SUCCESSFUL, null));
        } catch (InterruptedException e) {
            // Treat interrupts distinctly: we don't want to start a rollback while the kernel is shutting down.
            // This applies even when our failure handling policy is configured to rollback.
            logger.atWarn(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentDocument.getDeploymentId())
                    .setCause(e).log("Deployment interrupted: will not attempt rollback, regardless of policy");
            totallyCompleteFuture.complete(null);
        } catch (ServiceUpdateException | ServiceLoadException e) {
            handleFailure(servicesChangeManager, deployment, totallyCompleteFuture, e, snapshotPredatesAttempt);
        }
    }

    private boolean recordProcessingAttempt(boolean rollbackOnFailure, Set<String> baselineBrokenServices,
                                            CompletableFuture<DeploymentResult> totallyCompleteFuture) {
        try {
            deploymentDirectoryManager.recordProcessingAttempt(rollbackOnFailure, baselineBrokenServices);
            return true;
        } catch (IOException e) {
            logger.atError().setEventType(MERGE_ERROR_LOG_EVENT_KEY).setCause(e)
                    .log("Failed to record the application of the deployment");
            totallyCompleteFuture.complete(new DeploymentResult(
                    DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE,
                    new DeploymentException("Failed to record the application of the deployment", e)
                            .withErrorContext(e, DeploymentErrorCode.IO_WRITE_ERROR)));
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    DeploymentConfigMerger.AggregateServicesChangeManager createRollbackManagerFromSnapshot(Deployment deployment)
            throws IOException {
        Map<String, Object> snapshotServices = new HashMap<>();
        try (Context snapshotContext = new Context()) {
            Configuration snapshot = ConfigurationReader.createFromTLog(snapshotContext,
                    deploymentDirectoryManager.getSnapshotFilePath());
            Topics services = snapshot.findTopics(SERVICES_NAMESPACE_TOPIC);
            if (services != null) {
                snapshotServices = (Map<String, Object>) services.toPOJO();
            }
        }
        DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager =
                new DeploymentConfigMerger.AggregateServicesChangeManager(kernel, snapshotServices);
        applyRollbackBaselineBrokenServices(rollbackManager, deployment);
        return rollbackManager;
    }

    void applyRollbackBaselineBrokenServices(
            DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager, Deployment deployment)
            throws IOException {
        // This manager is created after unverified changes may have broken services. Retain only the services known
        // to have been broken when the verified baseline was captured; older metadata has no such set, so preserve
        // the previous behavior of repairing every currently broken service.
        Set<String> alreadyBrokenServices = rollbackManager.getAlreadyBrokenServices();
        Optional<Set<String>> baselineBrokenServices =
                deploymentDirectoryManager.rollbackBaselineBrokenServices(deployment);
        if (baselineBrokenServices.isPresent()) {
            alreadyBrokenServices.clear();
            alreadyBrokenServices.addAll(baselineBrokenServices.get());
        } else {
            alreadyBrokenServices.clear();
        }
    }

    /**
     * Roll back live unverified configuration when a re-delivered deployment fails before activation. The normal
     * deployment task cannot reach the activator in that case, so reuse the same snapshot merge and service-settling
     * path explicitly rather than publishing a terminal failure over unverified state.
     *
     * @param deployment deployment whose carried baseline must be restored
     * @param failureCause failure that prevented the current attempt from activating
     * @return rollback result
     * @throws InterruptedException if rollback is interrupted
     */
    @SuppressWarnings({"PMD.AvoidCatchingGenericException", "PMD.PreserveStackTrace",
            "PMD.AvoidInstanceofChecksInCatchClause"})
    public DeploymentResult rollbackCarriedSnapshot(Deployment deployment, Throwable failureCause)
            throws InterruptedException {
        DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager;
        try {
            rollbackManager = createRollbackManagerFromSnapshot(deployment);
        } catch (IOException | RuntimeException e) {
            if (e instanceof ClosedByInterruptException || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                InterruptedException interrupted = new InterruptedException(
                        "Interrupted while reading the carried rollback snapshot");
                interrupted.initCause(e);
                throw interrupted;
            }
            logger.atError(MERGE_ERROR_LOG_EVENT_KEY).setCause(e)
                    .log("Unable to read the carried rollback snapshot");
            return new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK, failureCause);
        }

        CompletableFuture<DeploymentResult> rollbackFuture = new CompletableFuture<>();
        rollback(deployment.getDeploymentDocumentObj(), rollbackFuture, failureCause, rollbackManager);
        try {
            return rollbackFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                InterruptedException interrupted = new InterruptedException(e.getCause().getMessage());
                interrupted.initCause(e.getCause());
                throw interrupted;
            }
            logger.atError(MERGE_ERROR_LOG_EVENT_KEY).setCause(e)
                    .log("Carried snapshot rollback completed exceptionally");
            return new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK, failureCause);
        }
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void handleFailure(DeploymentConfigMerger.AggregateServicesChangeManager servicesChangeManager,
                               Deployment deployment, CompletableFuture totallyCompleteFuture,
                               Throwable failureCause, boolean snapshotPredatesAttempt) {
        DeploymentDocument deploymentDocument = deployment.getDeploymentDocumentObj();
        String deploymentId = deployment.getId();
        logger.atError(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentDocument.getDeploymentId())
                .setCause(failureCause).log("Deployment failed");
        if (isAutoRollbackRequested(deploymentDocument) || isEndpointSwitch(deploymentId)) {
            logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentDocument.getDeploymentId())
                    .log("Initiating rollback for failed deployment");
            DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager;
            try {
                rollbackManager = snapshotPredatesAttempt ? createRollbackManagerFromSnapshot(deployment)
                        : servicesChangeManager.createRollbackManager();
            } catch (IOException | RuntimeException e) {
                logger.atError(MERGE_ERROR_LOG_EVENT_KEY).setCause(e)
                        .log("Unable to build the rollback service set from the verified snapshot");
                totallyCompleteFuture.complete(new DeploymentResult(
                        DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK, failureCause));
                return;
            }
            rollback(deploymentDocument, totallyCompleteFuture, failureCause, rollbackManager);
        } else {
            totallyCompleteFuture.complete(
                    new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_NOT_REQUESTED,
                            failureCause));
        }
    }

    /**
     * Check if the current deployment is an endpoint switch by looking for persisted source endpoint
     * and matching deployment ID in EndpointSwitchState.
     */
    private boolean isEndpointSwitch(String deploymentId) {
        return kernel.getContext().get(EndpointSwitchState.class).isEndpointSwitchDeployment(deploymentId);
    }

    void rollback(DeploymentDocument deploymentDocument, CompletableFuture<DeploymentResult> totallyCompleteFuture,
                  Throwable failureCause, DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager) {
        String deploymentId = deploymentDocument.getDeploymentId();
        logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentId)
                .log("Rolling back failed deployment");

        // Get the timestamp before merging snapshot. It will be used to check whether services have started.
        long mergeTime = rollbackConfig(totallyCompleteFuture, failureCause);
        if (mergeTime == -1) {
            return;
        }
        // wait until topic listeners finished processing read changes.
        Throwable setDesiredStateFailureCause = kernel.getContext().runOnPublishQueueAndWait(() -> {
                rollbackManager.startNewServices();
                rollbackManager.replaceUnloadableService();
                rollbackManager.reinstallBrokenServices();
        });
        if (setDesiredStateFailureCause != null) {
            if (setDesiredStateFailureCause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                totallyCompleteFuture.completeExceptionally(setDesiredStateFailureCause);
            } else {
                handleFailureRollback(totallyCompleteFuture, failureCause, setDesiredStateFailureCause);
            }
            return;
        }

        try {
            // Don't track services if they were already broken before the rolled back deployment, because they'd
            // be expected to still be broken
            Set<GreengrassService> servicesToTrackForRollback = rollbackManager.servicesToTrack();

            // Convert broken services names from String to GreengrassService type
            Set<GreengrassService> brokenServices = servicesToTrackForRollback.stream()
                    .filter(service -> rollbackManager.getAlreadyBrokenServices().contains(service.getName()))
                    .collect(Collectors.toSet());

            // Also don't track services if they have (transitive) hard dependencies on already-broken services
            Set<GreengrassService> brokenServiceAndDependers = kernel.findDependers(brokenServices);
            servicesToTrackForRollback.removeAll(brokenServiceAndDependers);

            logger.atInfo(MERGE_CONFIG_EVENT_KEY)
                    .kv("previouslyBrokenServices", rollbackManager.getAlreadyBrokenServices())
                    .kv("brokenServiceAndDependers", brokenServiceAndDependers.stream().map(GreengrassService::getName)
                            .collect(Collectors.toSet()))
                    .kv("serviceToTrackForRollback", servicesToTrackForRollback)
                    .kv("mergeTime", mergeTime)
                    .log("Applied rollback service config. Waiting for services to complete update");
            waitForServicesToStart(servicesToTrackForRollback, mergeTime, kernel, totallyCompleteFuture);

            rollbackManager.removeObsoleteServices();
            logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv(DEPLOYMENT_ID_LOG_KEY, deploymentId)
                    .log("All services rolled back");

            // For endpoint-switch deployments, wait for the MQTT client's pending reconnect to
            // complete before signaling deployment completion. Rollback restores the original
            // endpoint config which triggers an async MQTT reconnect. If we complete the future
            // immediately, DeploymentService may publish FAILED status while the MQTT client is
            // still connected to the switched (wrong) endpoint. Waiting for the reconnect attempt
            // (success or failure) ensures the client is no longer on the wrong endpoint.
            if (isEndpointSwitch(deploymentId)) {
                logger.atDebug(MERGE_CONFIG_EVENT_KEY).log("Waiting for MQTT reconnect after endpoint-switch rollback");
                kernel.getContext().get(MqttClient.class).waitForPendingReconnect();
            }

            totallyCompleteFuture.complete(
                    new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_COMPLETE, failureCause));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            totallyCompleteFuture.completeExceptionally(e);
        } catch (ServiceUpdateException | ServiceLoadException e) {
            handleFailureRollback(totallyCompleteFuture, failureCause, e);
        }
    }

    private void handleFailureRollback(CompletableFuture totallyCompleteFuture, Throwable deploymentFailureCause,
                                       Throwable rollbackFailureCause) {
        // Rollback execution failed
        logger.atError().setEventType(MERGE_ERROR_LOG_EVENT_KEY).setCause(rollbackFailureCause)
                .log("Failed to rollback deployment");
        totallyCompleteFuture.complete(new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK,
                deploymentFailureCause));
    }
}
