/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;

import com.amazon.aws.iot.greengrass.configuration.common.DeploymentCapability;
import com.aws.greengrass.componentmanager.ComponentManager;
import com.aws.greengrass.componentmanager.DependencyResolver;
import com.aws.greengrass.componentmanager.KernelConfigResolver;
import com.aws.greengrass.componentmanager.exceptions.PackageLoadingException;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.componentmanager.models.ComponentRequirementIdentifier;
import com.aws.greengrass.config.Node;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.exceptions.DeploymentTaskFailureException;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentPackageConfiguration;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.deployment.model.DeploymentTask;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.util.Coerce;
import com.vdurmont.semver4j.Requirement;
import lombok.Getter;
import software.amazon.awssdk.http.HttpStatusCode;
import software.amazon.awssdk.services.greengrassv2data.model.GreengrassV2DataException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static com.aws.greengrass.deployment.DeploymentConfigMerger.DEPLOYMENT_ID_LOG_KEY;
import static com.aws.greengrass.deployment.DeploymentService.GROUP_TO_ROOT_COMPONENTS_VERSION_KEY;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEPLOYMENT_CONFIGURATION_TIME_SOURCE_DEPLOYMENT_PROCESSING_TIME;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEVICE_PARAM_DEPLOYMENT_CONFIGURATION_TIME_SOURCE;
import static com.aws.greengrass.deployment.converter.DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME;

/**
 * A task of deploying a configuration specified by a deployment document to a Greengrass device.
 */
public class DefaultDeploymentTask implements DeploymentTask {
    private static final int INFINITE_RETRY_COUNT = Integer.MAX_VALUE;

    private static final String DEPLOYMENT_TASK_EVENT_TYPE = "deployment-task-execution";
    public static final String DEVICE_DEPLOYMENT_GROUP_NAME_PREFIX = "thing/";

    private final DependencyResolver dependencyResolver;
    private final ComponentManager componentManager;
    private final KernelConfigResolver kernelConfigResolver;
    private final DeploymentConfigMerger deploymentConfigMerger;
    private final ExecutorService executorService;
    private final Logger logger;
    private final DeviceConfiguration deviceConfiguration;
    @Getter
    private final Deployment deployment;
    private final Topics deploymentServiceConfig;

    private final DeploymentDocumentDownloader deploymentDocumentDownloader;
    private final ThingGroupHelper thingGroupHelper;

    /**
     * Constructor for DefaultDeploymentTask.
     *
     * @param dependencyResolver           DependencyResolver instance
     * @param componentManager             PackageManager instance
     * @param kernelConfigResolver         KernelConfigResolver instance
     * @param deploymentConfigMerger       DeploymentConfigMerger instance
     * @param logger                       Logger instance
     * @param deployment                   Deployment instance
     * @param deploymentServiceConfig      Deployment service configuration Topics
     * @param executorService              Executor service
     * @param deploymentDocumentDownloader download large deployment document.
     * @param thingGroupHelper             Thing Group Helper / Retriever
     * @param deviceConfiguration          Device Configuration Information
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    public DefaultDeploymentTask(DependencyResolver dependencyResolver, ComponentManager componentManager,
                                 KernelConfigResolver kernelConfigResolver,
                                 DeploymentConfigMerger deploymentConfigMerger, Logger logger, Deployment deployment,
                                 Topics deploymentServiceConfig, ExecutorService executorService,
                                 DeploymentDocumentDownloader deploymentDocumentDownloader,
                                 ThingGroupHelper thingGroupHelper,
                                 DeviceConfiguration deviceConfiguration) {
        this.dependencyResolver = dependencyResolver;
        this.componentManager = componentManager;
        this.kernelConfigResolver = kernelConfigResolver;
        this.deploymentConfigMerger = deploymentConfigMerger;
        this.logger = logger.dfltKv(DEPLOYMENT_ID_LOG_KEY, deployment.getGreengrassDeploymentId());
        this.deployment = deployment;
        this.deploymentServiceConfig = deploymentServiceConfig;
        this.executorService = executorService;
        this.deploymentDocumentDownloader = deploymentDocumentDownloader;
        this.thingGroupHelper = thingGroupHelper;
        this.deviceConfiguration = deviceConfiguration;
    }

    @Override
    @SuppressWarnings({"PMD.PreserveStackTrace", "PMD.PrematureDeclaration", "PMD.AvoidCatchingGenericException"})
    public DeploymentResult call() throws InterruptedException {
        Future<List<ComponentIdentifier>> resolveDependenciesFuture = null;
        Future<Void> preparePackagesFuture = null;
        Future<DeploymentResult> deploymentMergeFuture = null;
        DeploymentResult deploymentResult = null;
        List<ComponentIdentifier> desiredPackages = null;
        DeploymentDocument deploymentDocument = deployment.getDeploymentDocumentObj();
        try {
            logger.atInfo().setEventType(DEPLOYMENT_TASK_EVENT_TYPE)
                    .kv("Deployment service config", deploymentServiceConfig.toPOJO().toString())
                    .log("Starting deployment task");

            Map<String, Set<ComponentRequirementIdentifier>> nonTargetGroupsToRootPackagesMap =
                    getNonTargetGroupToRootPackagesMap(deploymentDocument);

            // Root packages for the target group is taken from deployment document.
            Set<String> rootPackages = new HashSet<>(deploymentDocument.getRootPackages());
            // Add root components from non-target groups.
            nonTargetGroupsToRootPackagesMap.values().forEach(packages -> {
                packages.forEach(p -> rootPackages.add(p.getName()));
            });

            resolveDependenciesFuture = executorService.submit(() ->
                    dependencyResolver.resolveDependencies(deploymentDocument, nonTargetGroupsToRootPackagesMap));

            desiredPackages = resolveDependenciesFuture.get();

            // download configuration if large
            List<String> requiredCapabilities = deploymentDocument.getRequiredCapabilities();
            if (requiredCapabilities != null && requiredCapabilities
                    .contains(DeploymentCapability.LARGE_CONFIGURATION.toString())) {
                DeploymentDocument downloadedDeploymentDocument =
                        deploymentDocumentDownloader.download(deploymentDocument.getDeploymentId());

                deployment.getDeploymentDocumentObj().setDeploymentPackageConfigurationList(
                        downloadedDeploymentDocument.getDeploymentPackageConfigurationList());

            }

            // Check that all prerequisites for preparing components are met
            componentManager.checkPreparePackagesPrerequisites(desiredPackages);

            // Block this without timeout because a device can be offline and it can take quite a long time
            // to download a package.
            preparePackagesFuture = componentManager.preparePackages(desiredPackages);
            preparePackagesFuture.get();

            // Default to the deployment creation timestamp
            long timestamp = deploymentDocument.getTimestamp();

            // If the incoming deployment contains a requested deploymentConfigurationTimeSource,
            // use the incoming setting for processing the deployment itself.

            //   - First, get the name of the nucleus component, by searching through the component configs that were
            //   on the device before the deployment started, and finding one of type nucleus.
            Optional<DeploymentPackageConfiguration> incomingNucleusComponentConfiguration =
                    deploymentDocument.getDeploymentPackageConfigurationList() == null ? Optional.empty() :
                            deploymentDocument.getDeploymentPackageConfigurationList().stream()
                                    .filter(c -> c.getPackageName()
                                            .equals(deviceConfiguration.getNucleusComponentName()))
                                    .findAny();

            if (incomingNucleusComponentConfiguration.isPresent()
                    && incomingNucleusComponentConfiguration.get().getConfigurationUpdateOperation() != null
                    && incomingNucleusComponentConfiguration.get().getConfigurationUpdateOperation()
                        .getValueToMerge() != null
                    && incomingNucleusComponentConfiguration.get().getConfigurationUpdateOperation()
                        .getValueToMerge()
                        .containsKey(DEVICE_PARAM_DEPLOYMENT_CONFIGURATION_TIME_SOURCE)) {
                logger.atDebug(DEPLOYMENT_TASK_EVENT_TYPE).log(
                        "Incoming nucleus component configuration contains deployment configuration time source");
                String incomingDeploymentConfigurationTimeSource = Coerce.toString(
                        incomingNucleusComponentConfiguration
                                .get()
                                .getConfigurationUpdateOperation()
                                .getValueToMerge()
                                .get(DEVICE_PARAM_DEPLOYMENT_CONFIGURATION_TIME_SOURCE)
                );
                if (DEPLOYMENT_CONFIGURATION_TIME_SOURCE_DEPLOYMENT_PROCESSING_TIME
                        .equals(incomingDeploymentConfigurationTimeSource)) {
                    logger.atDebug(DEPLOYMENT_TASK_EVENT_TYPE).log(
                            "Incoming nucleus component configuration contains deployment configuration time "
                                    + "source set to deployment processing time");
                    timestamp = System.currentTimeMillis();
                }
            } else { // The incoming deployment does not specify deploymentConfigurationTimeSource
                logger.atDebug(DEPLOYMENT_TASK_EVENT_TYPE).log(
                        "Incoming nucleus component configuration does not contain deployment configuration time "
                                + "source");
                // Use it from the existing device configuration, if present
                if (DEPLOYMENT_CONFIGURATION_TIME_SOURCE_DEPLOYMENT_PROCESSING_TIME.equals(
                        Coerce.toString(deviceConfiguration.getDeploymentConfigurationTimeSource()))) {
                    logger.atDebug(DEPLOYMENT_TASK_EVENT_TYPE).log(
                            "Existing nucleus component configuration specifies deployment configuration time "
                                    + "source as deployment processing time");
                    timestamp = System.currentTimeMillis();
                }
            }
            logger.atDebug(DEPLOYMENT_TASK_EVENT_TYPE).log(
                    "Timestamp to be used for deployment configuration: " + timestamp);

            Map<String, Object> newConfig =
                    kernelConfigResolver.resolve(desiredPackages, deploymentDocument,
                            new ArrayList<>(rootPackages), timestamp);
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Deployment task is interrupted");
            }
            deploymentMergeFuture = deploymentConfigMerger.mergeInNewConfig(deployment, newConfig, timestamp);

            // Block this without timeout because it can take a long time for the device to update the config
            // (if it's not in a safe window).
            deploymentResult = deploymentMergeFuture.get();

            logger.atInfo(DEPLOYMENT_TASK_EVENT_TYPE).setEventType(DEPLOYMENT_TASK_EVENT_TYPE)
                    .log("Finished deployment task");

            return deploymentResult;
        } catch (PackageLoadingException | DeploymentTaskFailureException | IOException e) {
            logger.atError().setCause(e).log("Error occurred while processing deployment");
            deploymentResult = new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, e);
            return deploymentResult;
        } catch (ExecutionException e) {
            logger.atError().setCause(e).log("Error occurred while processing deployment");
            Throwable t = e.getCause();
            if (t instanceof InterruptedException) {
                throw (InterruptedException) t;
            } else {
                deploymentResult = new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, t);
                return deploymentResult;
            }
        } catch (InterruptedException e) {
            // DeploymentTask got interrupted while performing a blocking step.
            cancelDeploymentTask(resolveDependenciesFuture, preparePackagesFuture, deploymentMergeFuture);
            // Populate the exception up to the stack
            throw e;
        } finally {
            if (desiredPackages == null) {
                // Exited before resolving components, so the versions this deployment targets are unknown
                // here and the cleanup would delete them. A shutdown is one way to get here, and the
                // deployment resumes after restart still needing them.
                // A null result means an InterruptedException is propagating; a non-null one means a
                // deterministic failure (bad deployment document, unresolvable dependency) already produced
                // a result. The kv tells those apart in the logs without reading the surrounding lines.
                logger.atInfo(DEPLOYMENT_TASK_EVENT_TYPE)
                        .kv("exit", deploymentResult == null ? "interrupted" : "failed")
                        .kv("deploymentStatus", deploymentResult == null ? "none"
                                : deploymentResult.getDeploymentStatus().toString())
                        .log("Skipping stale artifact cleanup; deployment exited before resolving components");
            } else {
                try {
                    // Clean up stale artifacts from previous deployments. Passing the resolved versions keeps
                    // this deployment's own components, so an interrupted deployment that resumes still has
                    // what it downloaded.
                    Map<String, String> currentDeploymentComponentVersions = desiredPackages.stream()
                            .collect(Collectors.toMap(
                                    ComponentIdentifier::getName,
                                    ci -> ci.getVersion().getValue()));
                    logger.atDebug(DEPLOYMENT_TASK_EVENT_TYPE)
                            .kv("Current deployment map", currentDeploymentComponentVersions.toString())
                            .log("Found current deployment artifacts, will preserve.");
                    boolean isDeploymentAborted = deploymentResult == null
                            || deploymentResult.getDeploymentStatus() != DeploymentResult.DeploymentStatus.SUCCESSFUL;
                    // Clear the interrupt flag for the sweep and restore it after. Arriving here with the flag
                    // already set would otherwise make the sweep a no-op, and the resolved versions above
                    // already keep this deployment's components. An interrupt arriving during the sweep sets
                    // the flag again and stops it between deletions.
                    boolean wasInterrupted = Thread.interrupted();
                    try {
                        componentManager.cleanupStaleVersions(isDeploymentAborted,
                                currentDeploymentComponentVersions,
                                isDeploymentAborted ? rollbackBaselineVersions() : Collections.emptyMap());
                    } finally {
                        if (wasInterrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                } catch (RuntimeException e) {
                    // Best-effort cleanup; do not mask the propagating result or exception.
                    logger.atWarn(DEPLOYMENT_TASK_EVENT_TYPE).setCause(e)
                            .log("Failed to clean up stale component versions");
                }
            }
        }
    }

    /**
     * The versions the ongoing deployment's rollback snapshot names. While the deployment has not succeeded, the
     * device may still be returned to that snapshot, by its own rollback, by a launch that restores it, or as the
     * baseline the next deployment carries forward, so the stale-version sweep must keep them even when live
     * configuration no longer names them.
     */
    @SuppressWarnings("PMD.CloseResource") // the kernel's context is not ours to close
    private Map<String, Set<String>> rollbackBaselineVersions() {
        Context context = deploymentServiceConfig == null ? null : deploymentServiceConfig.getContext();
        if (context == null) {
            return Collections.emptyMap();
        }
        try {
            return context.get(DeploymentDirectoryManager.class).findRollbackBaselineVersions();
        } catch (IOException e) {
            logger.atWarn(DEPLOYMENT_TASK_EVENT_TYPE).setCause(e)
                    .log("Unable to read the versions the rollback snapshot names; keeping nothing extra");
            return Collections.emptyMap();
        }
    }

    @SuppressWarnings({"PMD.AvoidCatchingGenericException", "PMD.AvoidRethrowingException"})
    private Map<String, Set<ComponentRequirementIdentifier>> getNonTargetGroupToRootPackagesMap(
            DeploymentDocument deploymentDocument)
            throws DeploymentTaskFailureException, InterruptedException {

        // Don't block local deployments due to device being offline by using finite retries for getting the
        // hierarchy and fall back to hierarchy stored previously in worst case. For cloud deployment, use infinite
        // retries by default similar/to all other cloud interactions.
        boolean isLocalDeployment = Deployment.DeploymentType.LOCAL.equals(deployment.getDeploymentType());
        // SDK already retries with RetryMode.STANDARD. For local deployment we don't retry on top of that
        int maxAttemptCount = isLocalDeployment ? 1 : INFINITE_RETRY_COUNT;

        Optional<Set<String>> groupsForDeviceOpt;
        try {
            groupsForDeviceOpt = thingGroupHelper.listThingGroupsForDevice(maxAttemptCount);
        } catch (GreengrassV2DataException e) {
            if (e.statusCode() == HttpStatusCode.FORBIDDEN) {
                // Getting group hierarchy requires permission to call the ListThingGroupsForCoreDevice API which
                // may not be configured on existing IoT Thing policy in use for current device, log a warning in
                // that case and move on.
                logger.atWarn().setCause(e).log("Failed to get thing group hierarchy. Deployment will proceed. "
                        + "To automatically clean up unused components, please add "
                        + "greengrass:ListThingGroupsForCoreDevice permission to your IoT Thing policy.");
                groupsForDeviceOpt = getPersistedMembershipInfo();
            } else {
                throw new DeploymentTaskFailureException("Error fetching thing group information", e);
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            if (isLocalDeployment && ThingGroupHelper.RETRYABLE_EXCEPTIONS.contains(e.getClass())) {
                logger.atWarn().setCause(e).log("Failed to get thing group hierarchy, local deployment will proceed");
                groupsForDeviceOpt = getPersistedMembershipInfo();
            } else {
                throw new DeploymentTaskFailureException("Error fetching thing group information", e);
            }
        }
        Set<String> groupsForDevice =
                groupsForDeviceOpt.isPresent() ? groupsForDeviceOpt.get() : Collections.emptySet();

        Map<String, Set<ComponentRequirementIdentifier>> nonTargetGroupsToRootPackagesMap = new HashMap<>();
        Topics groupsToRootPackages =
                deploymentServiceConfig.lookupTopics(DeploymentService.GROUP_TO_ROOT_COMPONENTS_TOPICS);

        groupsToRootPackages.iterator().forEachRemaining(node -> {
            Topics groupTopics = (Topics) node;
            // skip group the deployment is targeting as the root packages for it are taken from the deployment document
            // skip root packages if device does not belong to that group anymore
            if (!groupTopics.getName().equals(deploymentDocument.getGroupName())
                    && (groupTopics.getName().startsWith(DEVICE_DEPLOYMENT_GROUP_NAME_PREFIX)
                    || groupTopics.getName().equals(LOCAL_DEPLOYMENT_GROUP_NAME)
                    || groupsForDevice.contains(groupTopics.getName()))) {
                groupTopics.forEach(pkgNode -> {
                    Topics pkgTopics = (Topics) pkgNode;
                    Requirement versionReq = Requirement.buildNPM(Coerce.toString(pkgTopics
                            .lookup(GROUP_TO_ROOT_COMPONENTS_VERSION_KEY)));
                    nonTargetGroupsToRootPackagesMap.putIfAbsent(groupTopics.getName(), new HashSet<>());
                    nonTargetGroupsToRootPackagesMap.get(groupTopics.getName())
                            .add(new ComponentRequirementIdentifier(pkgTopics.getName(), versionReq));
                });
            }
        });

        deploymentServiceConfig.lookupTopics(DeploymentService.GROUP_MEMBERSHIP_TOPICS).remove();
        Topics groupMembership =
                deploymentServiceConfig.lookupTopics(DeploymentService.GROUP_MEMBERSHIP_TOPICS);
        groupsForDevice.forEach(groupMembership::createLeafChild);

        return nonTargetGroupsToRootPackagesMap;
    }

    /*
     * Get device's thing group membership info stored in config as last obtained from cloud
     */
    private Optional<Set<String>> getPersistedMembershipInfo() {
        Topics groupsToRootPackages =
                deploymentServiceConfig.lookupTopics(DeploymentService.GROUP_TO_ROOT_COMPONENTS_TOPICS);
        return Optional.of(groupsToRootPackages.children.values().stream().map(Node::getName)
                .filter(g -> !LOCAL_DEPLOYMENT_GROUP_NAME.equals(g))
                .filter(g -> !g.startsWith(DEVICE_DEPLOYMENT_GROUP_NAME_PREFIX))
                .collect(Collectors.toSet()));
    }

    private void cancelDeploymentTask(Future<List<ComponentIdentifier>> resolveDependenciesFuture,
                                      Future<Void> preparePackagesFuture,
                                      Future<DeploymentResult> deploymentMergeFuture) {
        if (resolveDependenciesFuture != null && !resolveDependenciesFuture.isDone()) {
            resolveDependenciesFuture.cancel(true);
            logger.atInfo(DEPLOYMENT_TASK_EVENT_TYPE).log("Cancelled dependency resolution due to received interrupt");
            return;
        }
        // Stop downloading packages since the task was cancelled
        if (preparePackagesFuture != null && !preparePackagesFuture.isDone()) {
            preparePackagesFuture.cancel(true);
            logger.atInfo(DEPLOYMENT_TASK_EVENT_TYPE).log("Cancelled package download due to received interrupt");
            return;
        }
        // Cancel deployment config merge future
        if (deploymentMergeFuture != null && !deploymentMergeFuture.isDone()) {
            deploymentMergeFuture.cancel(false);
            logger.atInfo(DEPLOYMENT_TASK_EVENT_TYPE)
                    .log("Cancelled deployment merge future due to interrupt, update may not get cancelled if"
                            + " it is already being applied");
        }
    }
}
