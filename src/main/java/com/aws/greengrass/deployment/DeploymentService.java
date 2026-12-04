/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;


import com.amazon.aws.iot.greengrass.component.common.ComponentRecipe;
import com.amazon.aws.iot.greengrass.configuration.common.Configuration;
import com.aws.greengrass.componentmanager.ComponentManager;
import com.aws.greengrass.componentmanager.ComponentStore;
import com.aws.greengrass.componentmanager.DependencyResolver;
import com.aws.greengrass.componentmanager.KernelConfigResolver;
import com.aws.greengrass.componentmanager.exceptions.PackageLoadingException;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.config.Node;
import com.aws.greengrass.config.PlatformResolver;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.dependency.ImplementsService;
import com.aws.greengrass.dependency.State;
import com.aws.greengrass.deployment.converter.DeploymentDocumentConverter;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCode;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCodeUtils;
import com.aws.greengrass.deployment.exceptions.DeploymentException;
import com.aws.greengrass.deployment.exceptions.DeploymentRejectedException;
import com.aws.greengrass.deployment.exceptions.InvalidRequestException;
import com.aws.greengrass.deployment.exceptions.MissingRequiredCapabilitiesException;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.Deployment.TerminalOutcome;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.deployment.model.DeploymentResult.DeploymentStatus;
import com.aws.greengrass.deployment.model.DeploymentTask;
import com.aws.greengrass.deployment.model.DeploymentTaskMetadata;
import com.aws.greengrass.deployment.model.LocalOverrideRequest;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.KernelAlternatives;
import com.aws.greengrass.lifecyclemanager.UpdateSystemPolicyService;
import com.aws.greengrass.lifecyclemanager.exceptions.ServiceLoadException;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.util.Coerce;
import com.aws.greengrass.util.Pair;
import com.aws.greengrass.util.SerializerFactory;
import com.aws.greengrass.util.Utils;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.Getter;
import lombok.Setter;
import org.apache.commons.io.FileUtils;
import software.amazon.awssdk.iot.iotjobs.model.JobStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.inject.Inject;

import static com.amazon.aws.iot.greengrass.component.common.SerializerFactory.getRecipeSerializer;
import static com.amazon.aws.iot.greengrass.component.common.SerializerFactory.getRecipeSerializerJson;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DefaultDeploymentTask.DEVICE_DEPLOYMENT_GROUP_NAME_PREFIX;
import static com.aws.greengrass.deployment.converter.DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME;
import static com.aws.greengrass.deployment.converter.DeploymentDocumentConverter.THING_GROUP_RESOURCE_NAME_PREFIX;
import static com.aws.greengrass.deployment.model.Deployment.DeploymentStage.DEFAULT;
import static com.aws.greengrass.deployment.model.Deployment.DeploymentType;
import static com.aws.greengrass.deployment.model.DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE;
import static com.aws.greengrass.deployment.model.DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_COMPLETE;
import static com.aws.greengrass.deployment.model.DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_NOT_REQUESTED;
import static com.aws.greengrass.deployment.model.DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK;

@ImplementsService(name = DeploymentService.DEPLOYMENT_SERVICE_TOPICS, autostart = true)
@SuppressWarnings("PMD.ExcessiveClassLength")
public class DeploymentService extends GreengrassService {

    public static final String DEPLOYMENT_SERVICE_TOPICS = "DeploymentService";
    public static final String DEPLOYMENT_QUEUE_TOPIC = "DeploymentQueue";
    public static final String GROUP_TO_ROOT_COMPONENTS_TOPICS = "GroupToRootComponents";
    public static final String GROUP_TO_LAST_DEPLOYMENT_TOPICS = "GroupToLastDeployment";
    public static final String GROUP_MEMBERSHIP_TOPICS = "GroupMembership";
    public static final String COMPONENTS_TO_GROUPS_TOPICS = "ComponentToGroups";
    public static final String GROUP_TO_LAST_DEPLOYMENT_TIMESTAMP_KEY = "timestamp";
    public static final String GROUP_TO_LAST_DEPLOYMENT_CONFIG_ARN_KEY = "configArn";
    public static final String GROUP_TO_ROOT_COMPONENTS_VERSION_KEY = "version";
    public static final String GROUP_TO_ROOT_COMPONENTS_GROUP_CONFIG_ARN = "groupConfigArn";
    public static final String GROUP_TO_ROOT_COMPONENTS_GROUP_NAME = "groupConfigName";
    public static final String DEPLOYMENT_DETAILED_STATUS_KEY = "detailed-deployment-status";
    public static final String DEPLOYMENT_FAILURE_CAUSE_KEY = "deployment-failure-cause";
    public static final String DEPLOYMENT_ERROR_STACK_KEY = "deployment-error-stack";
    public static final String DEPLOYMENT_ERROR_TYPES_KEY = "deployment-error-types";

    private static final String DEPLOYMENT_ID_LOG_KEY_NAME = "DeploymentId";
    private static final String GG_DEPLOYMENT_ID_LOG_KEY_NAME = "GreengrassDeploymentId";
    private static final String TERMINAL_OUTCOME_LOG_KEY_NAME = "terminalOutcome";

    @Getter
    private final AtomicBoolean receivedShutdown = new AtomicBoolean(false);
    private final AtomicLong pollingFrequency = new AtomicLong();
    @Inject
    DeviceConfiguration deviceConfiguration;
    @Inject
    @Setter
    private ExecutorService executorService;
    @Inject
    private DependencyResolver dependencyResolver;
    @Inject
    private ComponentManager componentManager;
    @Inject
    private KernelConfigResolver kernelConfigResolver;
    @Inject
    private DeploymentConfigMerger deploymentConfigMerger;
    @Inject
    private DeploymentDirectoryManager deploymentDirectoryManager;
    @Inject
    private DeploymentStatusKeeper deploymentStatusKeeper;
    @Inject
    private Kernel kernel;
    private DeploymentTaskMetadata currentDeploymentTaskMetadata = null;

    /**
     * The deployment to execute next, i.e. when the current deployment has finished
     */
    private Deployment nextDeployment;

    @Inject
    private DeploymentQueue deploymentQueue;
    @Inject
    private ComponentStore componentStore;
    @Inject
    private DeploymentDocumentDownloader deploymentDocumentDownloader;
    @Inject
    private ThingGroupHelper thingGroupHelper;

    /**
     * Constructor.
     *
     * @param topics the configuration coming from kernel
     */
    public DeploymentService(Topics topics) {
        super(topics);
    }

    /**
     * Constructor for unit testing.
     *
     * @param topics                 The configuration coming from  kernel
     * @param executorService        Executor service coming from kernel
     * @param dependencyResolver     {@link DependencyResolver}
     * @param componentManager       {@link ComponentManager}
     * @param kernelConfigResolver   {@link KernelConfigResolver}
     * @param deploymentConfigMerger {@link DeploymentConfigMerger}
     * @param kernel                 {@link Kernel}
     * @param deviceConfiguration    {@link DeviceConfiguration}
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    DeploymentService(Topics topics, ExecutorService executorService, DependencyResolver dependencyResolver,
            ComponentManager componentManager, KernelConfigResolver kernelConfigResolver,
            DeploymentConfigMerger deploymentConfigMerger, DeploymentStatusKeeper deploymentStatusKeeper,
            DeploymentDirectoryManager deploymentDirectoryManager, Context context, Kernel kernel,
            DeviceConfiguration deviceConfiguration, ThingGroupHelper thingGroupHelper) {
        super(topics);
        this.executorService = executorService;
        this.dependencyResolver = dependencyResolver;
        this.componentManager = componentManager;
        this.kernelConfigResolver = kernelConfigResolver;
        this.deploymentConfigMerger = deploymentConfigMerger;
        this.deploymentStatusKeeper = deploymentStatusKeeper;
        this.deploymentDirectoryManager = deploymentDirectoryManager;
        this.context = context;
        this.kernel = kernel;
        this.deviceConfiguration = deviceConfiguration;
        this.pollingFrequency.set(getPollingFrequency(deviceConfiguration.getDeploymentPollingFrequencySeconds()));
        this.thingGroupHelper = thingGroupHelper;
    }

    @Override
    public void postInject() {
        super.postInject();
        deploymentStatusKeeper.setDeploymentService(this);
        // Informing kernel about IotJobsHelper and ShadowDeploymentListener,
        // so kernel can instantiate, inject dependencies and call post inject.
        // This is required because both the classes are independent and not Greengrass services
        context.get(IotJobsHelper.class);
        context.get(ShadowDeploymentListener.class);
        subscribeToPollingFrequencyAndGet();
    }

    @Override
    @SuppressWarnings({"PMD.AvoidDeeplyNestedIfStmts", "PMD.NullAssignment"})
    protected void startup() throws InterruptedException {
        // Reset shutdown signal since we're trying to startup here
        this.receivedShutdown.set(false);
        reportState(State.RUNNING);

        // Clear any queue persistence data (removed feature).
        final Topic deploymentQueueTopic = this.config.find(DEPLOYMENT_QUEUE_TOPIC);
        if (deploymentQueueTopic != null) {
            deploymentQueueTopic.remove();
        }

        reportDeploymentAbandonedAtLaunch();

        while (!receivedShutdown.get()) {
            if (currentDeploymentTaskMetadata != null && currentDeploymentTaskMetadata.getDeploymentResultFuture()
                    .isDone()) {
                finishCurrentDeployment();
            }
            //Cannot wait on queue because need to listen to queue as well as the currentProcessStatus future.
            //One thread cannot wait on both. If we want to make this completely event driven then we need to put
            // the waiting on currentProcessStatus in its own thread. I currently choose to not do this.
            if (nextDeployment == null) {
                nextDeployment = deploymentQueue.poll();
            }
            if (nextDeployment != null) {
                if (nextDeployment.isCancelled()) {
                    // Handle IoT Jobs cancellation

                    if (currentDeploymentTaskMetadata != null && currentDeploymentTaskMetadata.getDeploymentType()
                            .equals(nextDeployment.getDeploymentType())) {
                        // Cancel the current deployment if it's an IoT Jobs deployment
                        // that is in progress and still cancellable.
                        logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                        currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                                .log("Canceling current deployment");
                        // Send interrupt signal to the deployment task.
                        cancelCurrentDeployment();
                    } else if (currentDeploymentTaskMetadata != null) {
                        // Ignore the cancelling signal if the deployment is NOT cancellable any more.
                        logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                        currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                                .log("The current deployment cannot be cancelled");
                    }
                    nextDeployment = null;
                } else if (DeploymentType.SHADOW.equals(nextDeployment.getDeploymentType())) {
                    // The deployment type is shadow
                    if (currentDeploymentTaskMetadata != null && DeploymentType.SHADOW.equals(
                            currentDeploymentTaskMetadata.getDeploymentType())) {
                        if (currentDeploymentTaskMetadata.getDeploymentId().equals(nextDeployment.getId())) {
                            // The new deployment is duplicate of current in progress deployment. Ignore the new one.
                            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, nextDeployment.getId())
                                    .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                            currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                                    .log("Skip the duplicated SHADOW deployment");
                            nextDeployment = null;
                        } else {
                            // A new device deployment invalidates the previous deployment, cancel the ongoing device
                            // deployment and wait till the new device deployment can be picked up.
                            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME,
                                            currentDeploymentTaskMetadata.getDeploymentId())
                                    .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                            currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                                    .log("Canceling current device deployment");
                            cancelCurrentDeployment();
                        }
                    } else if (currentDeploymentTaskMetadata == null) {
                        // Since no in progress deployment, just create a deployment.
                        createNewDeployment(nextDeployment);
                        nextDeployment = null;
                    }
                } else if (DeploymentType.IOT_JOBS.equals(nextDeployment.getDeploymentType())) {
                    // The deployment type is IoT Jobs
                    if (currentDeploymentTaskMetadata != null && currentDeploymentTaskMetadata.getDeploymentId()
                            .equals(nextDeployment.getId()) && currentDeploymentTaskMetadata.getDeploymentType()
                            .equals(nextDeployment.getDeploymentType())) {
                        // The new deployment is duplicate of current in progress deployment. Ignore the new one.
                        logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, nextDeployment.getId())
                                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                        currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                                .log("Skip the duplicated IoT Jobs deployment");
                        nextDeployment = null;
                    } else if (currentDeploymentTaskMetadata == null) {
                        // Since no in progress deployment, just create a new deployment.
                        createNewDeployment(nextDeployment);
                        nextDeployment = null;
                    }
                } else if (DeploymentType.LOCAL.equals(nextDeployment.getDeploymentType())) {
                    // The deployment type is local
                    if (currentDeploymentTaskMetadata == null) {
                        // Since no in progress deployment, just create a new deployment.
                        createNewDeployment(nextDeployment);
                        nextDeployment = null;
                    }
                } else {
                    logger.atError().kv(DEPLOYMENT_ID_LOG_KEY_NAME, nextDeployment.getId())
                            .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                    currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                            .kv("DeploymentType", nextDeployment.getDeploymentType())
                            .log("Unknown deployment type");
                    nextDeployment = null;
                }
            }
            Thread.sleep(pollingFrequency.get());
        }
    }

    private void subscribeToPollingFrequencyAndGet() {
        deviceConfiguration.getDeploymentPollingFrequencySeconds()
                .subscribe((whatHappened, frequency) -> pollingFrequency.set(getPollingFrequency(frequency)));
    }

    private Long getPollingFrequency(Topic pollingFrequencyTopic) {
        return Duration.ofSeconds(Coerce.toLong(pollingFrequencyTopic)).toMillis();
    }

    @Override
    protected void shutdown() {
        receivedShutdown.set(true);
    }

    @SuppressWarnings("PMD.NullAssignment")
    private void finishCurrentDeployment() throws InterruptedException {
        logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                .log("Current deployment finished");
        String deploymentId = currentDeploymentTaskMetadata.getDeploymentId();
        String ggDeploymentId = currentDeploymentTaskMetadata.getGreengrassDeploymentId();
        String configurationArn = currentDeploymentTaskMetadata.getConfigurationArn();
        DeploymentType type = currentDeploymentTaskMetadata.getDeploymentType();
        List<String> rootPackages = currentDeploymentTaskMetadata.getRootPackages();
        Deployment currentDeployment = currentDeploymentTaskMetadata.getDeployment();
        try {
            // No timeout is set here. Detection of error is delegated to downstream components like
            // dependency resolver, package downloader, kernel which will have more visibility
            // if something is going wrong
            DeploymentResult result = currentDeploymentTaskMetadata.getDeploymentResultFuture().get();
            if (result != null) {
                DeploymentStatus deploymentStatus = result.getDeploymentStatus();
                Map<String, Object> statusDetails = new HashMap<>();
                statusDetails.put(DEPLOYMENT_DETAILED_STATUS_KEY, deploymentStatus.name());
                if (DeploymentStatus.SUCCESSFUL.equals(deploymentStatus)) {
                    //Add the root packages of successful deployment to the configuration
                    persistGroupToRootComponents(currentDeploymentTaskMetadata.getDeploymentDocument());

                    if (currentDeploymentTaskMetadata.getDeploymentTask() instanceof KernelUpdateDeploymentTask) {
                        try {
                            kernel.getContext().get(KernelAlternatives.class).activationSucceeds();
                        } catch (IOException e) {
                            logger.atError().log("Failed to reset Nucleus activate directory", e);
                        }
                    }
                    // The ongoing link is what marks live configuration as unverified, so it is cleared before the
                    // terminal status goes out: a crash in between leaves a deployment the cloud delivers again to
                    // a device whose configuration is verified, which is harmless, rather than a reported terminal
                    // status over configuration the next launch would still treat as unverified.
                    deploymentDirectoryManager.persistLastSuccessfulDeployment();
                    deploymentStatusKeeper.persistAndPublishDeploymentStatus(deploymentId, ggDeploymentId,
                            configurationArn, type, JobStatus.SUCCEEDED.toString(), statusDetails, rootPackages);
                } else if (DeploymentStatus.REJECTED.equals(deploymentStatus)) {
                    if (result.getFailureCause() != null) {
                        updateStatusDetailsFromException(statusDetails, result.getFailureCause(),
                                currentDeploymentTaskMetadata.getDeploymentType());
                        logger.atWarn().setCause(result.getFailureCause()).kv(DEPLOYMENT_ID_LOG_KEY_NAME, deploymentId)
                                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, ggDeploymentId)
                                .kv(DEPLOYMENT_DETAILED_STATUS_KEY, result.getDeploymentStatus())
                                .kv(DEPLOYMENT_ERROR_STACK_KEY, statusDetails.get(DEPLOYMENT_ERROR_STACK_KEY))
                                .kv(DEPLOYMENT_ERROR_TYPES_KEY, statusDetails.get(DEPLOYMENT_ERROR_TYPES_KEY))
                                .log("Deployment task rejected with following errors");
                    }
                    deploymentStatusKeeper.persistAndPublishDeploymentStatus(deploymentId, ggDeploymentId,
                            configurationArn, type, JobStatus.REJECTED.toString(), statusDetails, rootPackages);
                } else {
                    if (result.getFailureCause() != null) {
                        updateStatusDetailsFromException(statusDetails, result.getFailureCause(),
                                currentDeploymentTaskMetadata.getDeploymentType());
                        logger.atError().setCause(result.getFailureCause()).kv(DEPLOYMENT_ID_LOG_KEY_NAME, deploymentId)
                                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, ggDeploymentId)
                                .kv(DEPLOYMENT_DETAILED_STATUS_KEY, result.getDeploymentStatus())
                                .kv(DEPLOYMENT_ERROR_STACK_KEY, statusDetails.get(DEPLOYMENT_ERROR_STACK_KEY))
                                .kv(DEPLOYMENT_ERROR_TYPES_KEY, statusDetails.get(DEPLOYMENT_ERROR_TYPES_KEY))
                                .log("Deployment task failed with following errors");
                    }

                    if (FAILED_ROLLBACK_NOT_REQUESTED.equals(result.getDeploymentStatus())) {
                        // Update the groupToRootComponents mapping in config for the case where there is no rollback
                        // and now the components deployed for the current group are not the same as before deployment
                        persistGroupToRootComponents(currentDeploymentTaskMetadata.getDeploymentDocument());
                    }

                    if (currentDeploymentTaskMetadata.getDeploymentTask() instanceof KernelUpdateDeploymentTask) {
                        try {
                            kernel.getContext().get(KernelAlternatives.class).rollbackCompletes();
                        } catch (IOException e) {
                            logger.atError().log("Failed to reset Nucleus rollback directory", e);
                        }
                    }
                    boolean currentOwnsOngoing = deploymentDirectoryManager
                            .ongoingDeploymentMatches(currentDeployment);
                    boolean terminalBaselineKept = false;
                    boolean failedOverUnverifiedConfig = FAILED_NO_STATE_CHANGE.equals(result.getDeploymentStatus())
                            && deploymentDirectoryManager
                            .ongoingDeploymentHasAppliedUnverifiedConfig(currentDeployment);
                    if (failedOverUnverifiedConfig
                            && deploymentDirectoryManager.ongoingDeploymentRollsBackOnFailure(currentDeployment)) {
                        currentDeploymentTaskMetadata.setCarriedRollbackInProgress(true);
                        Future<DeploymentResult> rollbackFuture = deploymentConfigMerger
                                .rollbackCarriedSnapshot(currentDeployment, result.getFailureCause());
                        currentDeploymentTaskMetadata.setDeploymentResultFuture(rollbackFuture);
                        return;
                    } else if (failedOverUnverifiedConfig) {
                        // The previous attempt's changes remain live, but this deployment's effective policy does not
                        // request rollback. Keep the baseline for a correcting deployment and mark this record terminal
                        // so it is never requeued after the FAILED status is published.
                        statusDetails.put(DEPLOYMENT_DETAILED_STATUS_KEY, FAILED_UNABLE_TO_ROLLBACK.name());
                        markOngoingTerminalOutcome(ggDeploymentId, TerminalOutcome.FAILED_UNVERIFIED);
                        terminalBaselineKept = true;
                        logger.atWarn().kv(DEPLOYMENT_ID_LOG_KEY_NAME, deploymentId)
                                .log("Deployment failed before it could return the device to a verified "
                                        + "configuration; keeping the rollback baseline for the next deployment");
                    } else if (FAILED_UNABLE_TO_ROLLBACK.equals(result.getDeploymentStatus())
                            && currentOwnsOngoing && deploymentDirectoryManager
                            .ongoingDeploymentHasAppliedUnverifiedConfig(currentDeployment)) {
                        markOngoingTerminalOutcome(ggDeploymentId, TerminalOutcome.FAILED_UNVERIFIED);
                        terminalBaselineKept = true;
                    } else if (currentOwnsOngoing) {
                        deploymentDirectoryManager.persistLastFailedDeployment();
                    }
                    deploymentStatusKeeper.persistAndPublishDeploymentStatus(deploymentId, ggDeploymentId,
                            configurationArn, type, JobStatus.FAILED.toString(), statusDetails, rootPackages);
                    if (terminalBaselineKept) {
                        markOngoingTerminalOutcomeReported(currentDeployment, TerminalOutcome.FAILED_UNVERIFIED);
                    }
                }
            }
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof InterruptedException) {
                logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                        .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                        .log("Deployment task is interrupted");
            } else {
                // This code path can only occur when DeploymentTask throws unchecked exception.
                Map<String, Object> statusDetails = new HashMap<>();
                updateStatusDetailsFromException(statusDetails, t, currentDeploymentTaskMetadata.getDeploymentType());
                logger.atError().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                        .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, ggDeploymentId)
                        .kv(DEPLOYMENT_ERROR_STACK_KEY, statusDetails.get(DEPLOYMENT_ERROR_STACK_KEY))
                        .kv(DEPLOYMENT_ERROR_TYPES_KEY, statusDetails.get(DEPLOYMENT_ERROR_TYPES_KEY)).setCause(t)
                        .log("Deployment task throws unknown exception");
                deploymentDirectoryManager.persistLastFailedDeployment();
                deploymentStatusKeeper.persistAndPublishDeploymentStatus(deploymentId, ggDeploymentId, configurationArn,
                        type, JobStatus.FAILED.toString(), statusDetails, rootPackages);
            }
        } catch (CancellationException e) {
            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                    .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, ggDeploymentId).log("Deployment task is cancelled");
        }
        // Setting this to null to indicate there is no current deployment being processed
        // Did not use optionals over null due to performance
        currentDeploymentTaskMetadata = null;
    }

    private void persistGroupToRootComponents(DeploymentDocument deploymentDocument) {
        Topics deploymentGroupTopics = config.lookupTopics(GROUP_TO_ROOT_COMPONENTS_TOPICS);
        Topics groupLastDeploymentTopics = config.lookupTopics(GROUP_TO_LAST_DEPLOYMENT_TOPICS);

        // clean up group
        cleanupGroupData(deploymentGroupTopics, groupLastDeploymentTopics);

        // persist group to root components
        Map<String, Object> deploymentGroupToRootPackages = new HashMap<>();
        deploymentDocument.getDeploymentPackageConfigurationList().stream().forEach(pkgConfig -> {
            if (pkgConfig.isRootComponent()) {
                Map<String, Object> pkgDetails = new HashMap<>();
                pkgDetails.put(GROUP_TO_ROOT_COMPONENTS_VERSION_KEY, pkgConfig.getResolvedVersion());
                pkgDetails.put(GROUP_TO_ROOT_COMPONENTS_GROUP_NAME, deploymentDocument.getGroupName());
                String configurationArn =
                        Utils.isEmpty(deploymentDocument.getConfigurationArn()) ? deploymentDocument.getDeploymentId()
                                : deploymentDocument.getConfigurationArn();
                pkgDetails.put(GROUP_TO_ROOT_COMPONENTS_GROUP_CONFIG_ARN, configurationArn);
                deploymentGroupToRootPackages.put(pkgConfig.getPackageName(), pkgDetails);
            }
        });

        // persist last deployment details
        Map<String, Object> lastDeploymentDetails = new HashMap<>();
        lastDeploymentDetails.put(GROUP_TO_LAST_DEPLOYMENT_TIMESTAMP_KEY, deploymentDocument.getTimestamp());
        lastDeploymentDetails.put(GROUP_TO_LAST_DEPLOYMENT_CONFIG_ARN_KEY, deploymentDocument.getConfigurationArn());
        groupLastDeploymentTopics.lookupTopics(deploymentDocument.getGroupName())
                .replaceAndWait(lastDeploymentDetails);

        // persist group to root packages mapping
        deploymentGroupTopics.lookupTopics(deploymentDocument.getGroupName())
                .replaceAndWait(deploymentGroupToRootPackages);
        setComponentsToGroupsMapping(deploymentGroupTopics);
    }

    /**
     * Group memberships for a device can change. If the device is no longer part of a group, then perform cleanup.
     */
    private void cleanupGroupData(Topics deploymentGroupTopics, Topics groupLastDeploymentTopics) {
        Topics groupMembershipTopics = config.lookupTopics(GROUP_MEMBERSHIP_TOPICS);
        deploymentGroupTopics.forEach(node -> {
            if (node instanceof Topics) {
                Topics groupTopics = (Topics) node;
                if (groupMembershipTopics.find(groupTopics.getName()) == null && !groupTopics.getName()
                        .startsWith(DEVICE_DEPLOYMENT_GROUP_NAME_PREFIX) && !groupTopics.getName()
                        .equals(LOCAL_DEPLOYMENT_GROUP_NAME)) {
                    logger.debug("Removing mapping for thing group " + groupTopics.getName());
                    groupTopics.remove();
                }
            }
        });

        groupLastDeploymentTopics.forEach(node -> {
            if (node instanceof Topics) {
                Topics groupTopics = (Topics) node;
                if (groupMembershipTopics.find(groupTopics.getName()) == null && !groupTopics.getName()
                        .startsWith(DEVICE_DEPLOYMENT_GROUP_NAME_PREFIX) && !groupTopics.getName()
                        .equals(LOCAL_DEPLOYMENT_GROUP_NAME)) {
                    logger.debug("Removing last deployment information for thing group " + groupTopics.getName());
                    groupTopics.remove();
                }
            }
        });
        groupMembershipTopics.remove();
    }

    /*
     * When a cancellation is received, there are following possibilities -
     *  - No task has yet been created for current deployment so result future is null, we do nothing for this
     *  - If the result future is already cancelled, nothing to do.
     *  - If the result future has already completed then we cannot cancel it, we do nothing for this
     *  - The deployment is not yet running the update, i.e. it may be in any one of dependency resolution stage/
     *    package download stage/ config resolution stage/ waiting for safe time to update as part of the merge stage,
     *    in that case we cancel that update and the DeploymentResult future
     *  - The deployment is already executing the update, so we let it finish
     * For cases when deployment cannot be cancelled customers can figure out what happened through logs
     * because in the case of IoT jobs, a cancelled job does not accept status update
     */
    @SuppressWarnings("PMD.NullAssignment")
    private void cancelCurrentDeployment() {
        if (currentDeploymentTaskMetadata.getDeploymentResultFuture() != null && !currentDeploymentTaskMetadata
                .getDeploymentResultFuture().isCancelled()) {
            if (currentDeploymentTaskMetadata.getDeploymentResultFuture().isDone()) {
                logger.atInfo().log("Deployment already finished processing or cannot be cancelled");
            } else {
                DeploymentTask deploymentTask = currentDeploymentTaskMetadata.getDeploymentTask();
                Deployment canceledDeployment = null;
                if (deploymentTask instanceof DefaultDeploymentTask) {
                    DefaultDeploymentTask defaultDeploymentTask = (DefaultDeploymentTask) deploymentTask;
                    context.get(UpdateSystemPolicyService.class)
                            .discardPendingUpdateAction(defaultDeploymentTask.getDeployment()
                                    .getGreengrassDeploymentId());
                    boolean carriedRollbackCanceled = false;
                    if (currentDeploymentTaskMetadata.isCarriedRollbackInProgress()) {
                        carriedRollbackCanceled = currentDeploymentTaskMetadata.getDeploymentResultFuture()
                                .cancel(false);
                        if (!carriedRollbackCanceled) {
                            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME,
                                            currentDeploymentTaskMetadata.getDeploymentId())
                                    .log("Carried rollback is already running; ignoring cancellation");
                            return;
                        }
                    }
                    try {
                        TerminalOutcome durableOutcome = deploymentDirectoryManager
                                .markOngoingDeploymentTerminalIfCurrent(defaultDeploymentTask.getDeployment(),
                                        TerminalOutcome.CANCELED);
                        if (TerminalOutcome.SUCCESSFUL.equals(durableOutcome)) {
                            logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME,
                                            currentDeploymentTaskMetadata.getDeploymentId())
                                    .log("Deployment activation already succeeded; ignoring cancellation");
                            return;
                        }
                        if (TerminalOutcome.CANCELED.equals(durableOutcome)) {
                            canceledDeployment = defaultDeploymentTask.getDeployment();
                        }
                    } catch (IOException e) {
                        logger.atError().setCause(e).log("Unable to record deployment cancellation");
                    }
                }
                logger.atWarn().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                        .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME,
                                currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                        .log("Cancelling deployment, changes may already have been applied. "
                                + "Make a new deployment to revert the update");

                if (!currentDeploymentTaskMetadata.isCarriedRollbackInProgress()) {
                    currentDeploymentTaskMetadata.cancel(true);
                }
                DeploymentType deploymentType = currentDeploymentTaskMetadata.getDeploymentType();
                if (DeploymentType.SHADOW.equals(deploymentType) || DeploymentType.LOCAL.equals(deploymentType)) {
                    deploymentStatusKeeper.persistAndPublishDeploymentStatus(
                            currentDeploymentTaskMetadata.getDeploymentId(),
                            currentDeploymentTaskMetadata.getGreengrassDeploymentId(),
                            currentDeploymentTaskMetadata.getConfigurationArn(),
                            currentDeploymentTaskMetadata.getDeploymentType(), JobStatus.CANCELED.toString(),
                            new HashMap<>(), currentDeploymentTaskMetadata.getRootPackages());
                }
                if (canceledDeployment != null) {
                    markOngoingTerminalOutcomeReported(canceledDeployment, TerminalOutcome.CANCELED);
                }
                logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getDeploymentId())
                        .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, currentDeploymentTaskMetadata.getGreengrassDeploymentId())
                        .log("Deployment was cancelled");
            }
        }
    }

    void createNewDeployment(Deployment deployment) {
        logger.atInfo().kv(DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getId())
                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getGreengrassDeploymentId())
                .kv("DeploymentType", deployment.getDeploymentType().toString())
                .log("Received deployment in the queue");

        DeploymentTask deploymentTask;
        if (DEFAULT.equals(deployment.getDeploymentStage())) {
            deploymentTask = createDefaultNewDeployment(deployment);
        } else {
            deploymentTask = createKernelUpdateDeployment(deployment);
            if (DeploymentType.IOT_JOBS.equals(deployment.getDeploymentType())) {
                // Keep track of IoT jobs for de-duplication
                IotJobsHelper.getLatestQueuedJobs().addProcessedJob(deployment.getId());
            } else if (DeploymentType.SHADOW.equals(deployment.getDeploymentType())) {
                // Track this Shadow deployment for de-duplication
                context.get(ShadowDeploymentListener.class).setLastConfigurationArn(deployment.getId());
            }
        }
        if (deploymentTask == null) {
            return;
        }

        if (shouldCheckTerminalDeployment(deployment)) {
            Deployment terminalDeployment = deploymentDirectoryManager.findTerminalDeployment(deployment);
            if (terminalDeployment != null) {
                logger.atInfo().kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getGreengrassDeploymentId())
                        .kv(TERMINAL_OUTCOME_LOG_KEY_NAME, terminalDeployment.getTerminalOutcome())
                        .log("Re-publishing terminal deployment instead of applying it again");
                reportTerminalDeployment(terminalDeployment);
                return;
            }
        }

        /*
         * Enforce deployments are received for a given deployment target (thing or thingGroup) in sequence such
         * that old deployments for that target does not override a new deployment.
         */
        if (checkIfDeploymentReceivedIsStale(deployment.getDeploymentDocumentObj(), deployment.getDeploymentType())) {
            logger.atInfo().log("Nucleus has a newer deployment for '{}' target. Rejecting the deployment",
                    deployment.getDeploymentDocumentObj().getGroupName());
            Topics lastDeployment = config.lookupTopics(DeploymentService.GROUP_TO_LAST_DEPLOYMENT_TOPICS,
                    deployment.getDeploymentDocumentObj().getGroupName());

            String lastDeploymentConfigArn =
                    Coerce.toString(lastDeployment.find(GROUP_TO_LAST_DEPLOYMENT_CONFIG_ARN_KEY));

            updateDeploymentResultAsRejected(deployment, deploymentTask, new DeploymentRejectedException(String.format(
                    "Nucleus has a newer deployment for '%s' target deployed by '%s'. Rejecting the "
                            + "deployment from '%s'", deployment.getDeploymentDocumentObj().getGroupName(),
                    lastDeploymentConfigArn, deployment.getDeploymentDocumentObj().getConfigurationArn()),
                    DeploymentErrorCode.REJECTED_STALE_DEPLOYMENT));
            return;
        }

        // Assign currentDeploymentTaskMetadata before persisting IN_PROGRESS and before submitting
        // the task to the executor. This ensures that any concurrent reader (e.g. ShadowDeploymentListener,
        // IotJobsHelper) that observes a side-effect of deployment processing will also observe
        // currentDeploymentTaskMetadata != null. The deploymentResultFuture is set after submit().
        // This is safe because the only code that reads the future is the poll loop in startDeploymentTask(),
        // which runs on the same thread as this method, and cancelCurrentDeployment(), which null-checks it.
        currentDeploymentTaskMetadata =
                new DeploymentTaskMetadata(deployment, deploymentTask, new AtomicInteger(1));

        deploymentStatusKeeper.persistAndPublishDeploymentStatus(deployment.getId(),
                deployment.getGreengrassDeploymentId(), deployment.getConfigurationArn(),
                deployment.getDeploymentType(), JobStatus.IN_PROGRESS.toString(), new HashMap<>(),
                deployment.getDeploymentDocumentObj().getRootPackages());

        if (DEFAULT.equals(deployment.getDeploymentStage())) {
            try {
                context.get(KernelAlternatives.class).cleanupLaunchDirectoryLinks();
                deploymentDirectoryManager.createNewDeploymentDirectory(deployment.getGreengrassDeploymentId());
                reportTerminalDeployment(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
                deploymentDirectoryManager.writeDeploymentMetadata(deployment);
            } catch (IOException ioException) {
                logger.atError().log("Unable to create deployment directory", ioException);
                updateDeploymentResultAsFailed(deployment, deploymentTask, false,
                        new DeploymentException("Unable to create deployment directory", ioException)
                                .withErrorContext(ioException, DeploymentErrorCode.IO_WRITE_ERROR));
                return;
            }

            List<String> requiredCapabilities = deployment.getDeploymentDocumentObj().getRequiredCapabilities();
            if (requiredCapabilities != null && !requiredCapabilities.isEmpty()) {
                List<String> missingCapabilities = requiredCapabilities.stream()
                        .filter(reqCapabilities -> !kernel.getSupportedCapabilities().contains(reqCapabilities))
                        .collect(Collectors.toList());
                if (!missingCapabilities.isEmpty()) {
                    updateDeploymentResultAsFailed(deployment, deploymentTask, false,
                            new MissingRequiredCapabilitiesException("The current nucleus version doesn't support one "
                                    + "or more capabilities that are required by this deployment: "
                                    + String.join(", ", missingCapabilities)));
                    return;
                }
            }

            if (DeploymentType.LOCAL.equals(deployment.getDeploymentType())) {
                try {
                    copyRecipesAndArtifacts(deployment);
                } catch (InvalidRequestException e) {
                    logger.atError().log("Error copying recipes and artifacts. "
                            + "Unable to parse the local deployment request", e);
                    updateDeploymentResultAsFailed(deployment, deploymentTask, false, e);
                    return;
                } catch (IOException e) {
                    logger.atError().log("Error copying recipes and artifacts", e);
                    updateDeploymentResultAsFailed(deployment, deploymentTask, false,
                            new DeploymentException("Error copying recipes and artifacts", e)
                                    .withErrorContext(e, DeploymentErrorCode.IO_WRITE_ERROR));
                    return;
                }
            }
        }


        Future<DeploymentResult> process = executorService.submit(deploymentTask);
        currentDeploymentTaskMetadata.setDeploymentResultFuture(process);
        logger.atInfo().kv("deployment", deployment.getId()).log("Started deployment execution");
    }

    boolean shouldCheckTerminalDeployment(Deployment deployment) {
        return DEFAULT.equals(deployment.getDeploymentStage());
    }

    /*
     * Enforce deployments are received for a given deployment target (thing or thingGroup) in sequence such
     * that old deployments for that target does not override a new deployment.
     *
     * For thing deployments, we don't consider them here as they are always in sequence and always for only
     * one target.
     *
     * For thingGroup deployments sent to different targets (thingGroup A & B), nucleus allows components from
     * both groups to be deployment as long as they don't have a conflicting component versions. This
     * behavior is not changed.
     *
     * For thingGroup deployments sent to the same target (thingGroup A) are always in sequence, however if
     * receive a bad/stale deployment due to cloud error we don't want that stale deployment to override a
     * new deployment already performed on device.
     *
     * For a subgroup deployments targeted for a parent fleet group (subgroup A1, A2 & A3 targeted for
     * thingGroup A), as there could be multiple subgroup deployments each of these sent as different jobs to
     * the device could be received in any order yielding an unpredictable behavior. To resolve this, nucleus
     * enforces processing these subgroup deployment in-order of their creation irrespective of when these
     * signals are received. For example:
     *
     * Order of deployment creation is: A1, A2, A3
     * So these, have to be processed in this order.
     *
     * Order of deployments received: A2, A1, A3
     * then A2 and A3 deployment will succeed, but A1 would be rejected as nucleus has already processed
     * newer deployment A2.
     *
     * @return true if deployment is considered stale, false otherwise
     */
    private boolean checkIfDeploymentReceivedIsStale(DeploymentDocument deploymentDocument,
                                                     DeploymentType deploymentType) {
        // Check if group deployment
        boolean isGroupDeployment = Deployment.DeploymentType.IOT_JOBS.equals(deploymentType)
                && deploymentDocument.getGroupName() != null;

        // if not a group deployment, then not stale
        if (!isGroupDeployment) {
            return false;
        }

        // Get timestamp for the root target group
        Topics lastDeployment = config
                .lookupTopics(DeploymentService.GROUP_TO_LAST_DEPLOYMENT_TOPICS, deploymentDocument.getGroupName());

        long timestamp = Coerce.toLong(lastDeployment.find(GROUP_TO_LAST_DEPLOYMENT_TIMESTAMP_KEY));

        // if don't have last deployment detail, then its a new deployment
        if (timestamp == 0 || deploymentDocument.getTimestamp() == null) {
            return false;
        }

        // if the new deployment creation timestamp is smaller than last deployment creation timestamp then its stale
        return deploymentDocument.getTimestamp() < timestamp;
    }

    private void updateDeploymentResultAsRejected(Deployment deployment, DeploymentTask deploymentTask,
                                                  Throwable rejectionCause) {

        DeploymentResult result = new DeploymentResult(DeploymentResult.DeploymentStatus.REJECTED, rejectionCause);

        CompletableFuture<DeploymentResult> process = CompletableFuture.completedFuture(result);

        currentDeploymentTaskMetadata =
                new DeploymentTaskMetadata(deployment, deploymentTask, process, new AtomicInteger(1));
    }

    private void updateDeploymentResultAsFailed(Deployment deployment, DeploymentTask deploymentTask,
                                                boolean completeExceptionally, Throwable e) {
        DeploymentResult result = new DeploymentResult(FAILED_NO_STATE_CHANGE, e);
        CompletableFuture<DeploymentResult> process;
        if (completeExceptionally) {
            process = new CompletableFuture<>();
            process.completeExceptionally(e);
        } else {
            process = CompletableFuture.completedFuture(result);
        }
        currentDeploymentTaskMetadata =
                new DeploymentTaskMetadata(deployment, deploymentTask, process, new AtomicInteger(1));
    }

    /**
     * Report a durable terminal deployment found at launch. The same method handles a cloud re-delivery that races
     * the original terminal update, making terminal reporting idempotent without reapplying the deployment.
     */
    private void reportDeploymentAbandonedAtLaunch() {
        reportTerminalDeployment(deploymentDirectoryManager.takeDeploymentAbandonedAtLaunch());
    }

    private void reportTerminalDeployment(Deployment deployment) {
        if (deployment == null || deployment.getTerminalOutcome() == null) {
            return;
        }
        TerminalOutcome outcome = deployment.getTerminalOutcome();
        if (TerminalOutcome.SUCCESSFUL.equals(outcome)) {
            Map<String, Object> statusDetails = new HashMap<>();
            statusDetails.put(DEPLOYMENT_DETAILED_STATUS_KEY, DeploymentStatus.SUCCESSFUL.name());
            if (deployment.getDeploymentDocumentObj() != null) {
                persistGroupToRootComponents(deployment.getDeploymentDocumentObj());
            }
            deploymentDirectoryManager.settleTerminalDeployment(deployment);
            deploymentStatusKeeper.persistAndPublishDeploymentStatus(deployment.getId(),
                    deployment.getGreengrassDeploymentId(), deployment.getConfigurationArn(),
                    deployment.getDeploymentType(), JobStatus.SUCCEEDED.toString(), statusDetails,
                    deployment.getDeploymentDocumentObj() == null ? Collections.emptyList()
                            : deployment.getDeploymentDocumentObj().getRootPackages());
            return;
        }
        if (TerminalOutcome.CANCELED.equals(outcome)) {
            if (DeploymentType.SHADOW.equals(deployment.getDeploymentType())
                    || DeploymentType.LOCAL.equals(deployment.getDeploymentType())) {
                deploymentStatusKeeper.persistAndPublishDeploymentStatus(deployment.getId(),
                        deployment.getGreengrassDeploymentId(), deployment.getConfigurationArn(),
                        deployment.getDeploymentType(), JobStatus.CANCELED.toString(), new HashMap<>(),
                        deployment.getDeploymentDocumentObj() == null ? Collections.emptyList()
                                : deployment.getDeploymentDocumentObj().getRootPackages());
            }
            markOngoingTerminalOutcomeReported(deployment, TerminalOutcome.CANCELED);
            return;
        }

        String message;
        DeploymentStatus detailedStatus;
        switch (outcome) {
            case INTERRUPTED_RESTORED:
                message = "The deployment was interrupted on every allowed attempt. The device has been restored "
                        + "to the configuration from before the deployment";
                detailedStatus = FAILED_ROLLBACK_COMPLETE;
                break;
            case INTERRUPTED_ROLLBACK_NOT_REQUESTED:
                message = "The deployment was interrupted on every allowed attempt and does not roll back on "
                        + "failure. The device keeps the configuration it applied";
                detailedStatus = FAILED_ROLLBACK_NOT_REQUESTED;
                break;
            case FAILED_UNVERIFIED:
                message = "The deployment failed before it could return the device to verified configuration. The "
                        + "rollback baseline is being kept for a correcting deployment";
                detailedStatus = FAILED_UNABLE_TO_ROLLBACK;
                break;
            case INTERRUPTED_UNABLE_TO_ROLLBACK:
            default:
                message = "The deployment was interrupted on every allowed attempt, but the device could not be "
                        + "restored to the configuration from before the deployment";
                detailedStatus = FAILED_UNABLE_TO_ROLLBACK;
                break;
        }

        DeploymentException cause = new DeploymentException(message, DeploymentErrorCode.DEPLOYMENT_INTERRUPTED);
        Map<String, Object> statusDetails = new HashMap<>();
        statusDetails.put(DEPLOYMENT_DETAILED_STATUS_KEY, detailedStatus.name());
        updateStatusDetailsFromException(statusDetails, cause, deployment.getDeploymentType());
        logger.atWarn().kv(DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getId())
                .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getGreengrassDeploymentId())
                .kv("attempts", deployment.getProcessingAttempts()).kv(TERMINAL_OUTCOME_LOG_KEY_NAME, outcome)
                .log("Reporting durable terminal deployment outcome");
        if (TerminalOutcome.INTERRUPTED_ROLLBACK_NOT_REQUESTED.equals(outcome)
                && deployment.getDeploymentDocumentObj() != null) {
            persistGroupToRootComponents(deployment.getDeploymentDocumentObj());
        }
        deploymentDirectoryManager.settleTerminalDeployment(deployment);
        deploymentStatusKeeper.persistAndPublishDeploymentStatus(deployment.getId(),
                deployment.getGreengrassDeploymentId(), deployment.getConfigurationArn(),
                deployment.getDeploymentType(), JobStatus.FAILED.toString(), statusDetails,
                deployment.getDeploymentDocumentObj() == null ? Collections.emptyList()
                        : deployment.getDeploymentDocumentObj().getRootPackages());
        if (TerminalOutcome.FAILED_UNVERIFIED.equals(outcome)) {
            markOngoingTerminalOutcomeReported(deployment, TerminalOutcome.FAILED_UNVERIFIED);
        }
    }

    private void markOngoingTerminalOutcome(String deploymentId, TerminalOutcome outcome) {
        try {
            deploymentDirectoryManager.markOngoingDeploymentTerminal(deploymentId, outcome);
        } catch (IOException e) {
            logger.atError().kv(TERMINAL_OUTCOME_LOG_KEY_NAME, outcome).setCause(e)
                    .log("Unable to record terminal deployment outcome");
        }
    }

    private void markOngoingTerminalOutcomeReported(Deployment deployment, TerminalOutcome outcome) {
        try {
            deploymentDirectoryManager.markOngoingDeploymentTerminalReportedIfCurrent(deployment, outcome);
        } catch (IOException e) {
            logger.atError().kv(TERMINAL_OUTCOME_LOG_KEY_NAME, outcome).setCause(e)
                    .log("Unable to record that terminal deployment outcome was reported");
        }
    }

    private void updateStatusDetailsFromException(Map<String, Object> statusDetails, Throwable failureCause,
                                                  DeploymentType deploymentType) {
        Pair<List<String>, List<String>> errorReport =
                DeploymentErrorCodeUtils.generateErrorReportFromExceptionStack(failureCause, deploymentType);
        statusDetails.put(DEPLOYMENT_ERROR_STACK_KEY, errorReport.getLeft());
        statusDetails.put(DEPLOYMENT_ERROR_TYPES_KEY, errorReport.getRight());
        statusDetails.put(DEPLOYMENT_FAILURE_CAUSE_KEY, Utils.generateFailureMessage(failureCause));
    }

    @SuppressWarnings("PMD.ExceptionAsFlowControl")
    private void copyRecipesAndArtifacts(Deployment deployment) throws InvalidRequestException, IOException {
        try {
            LocalOverrideRequest localOverrideRequest = SerializerFactory.getFailSafeJsonObjectMapper()
                    .readValue(deployment.getDeploymentDocument(), LocalOverrideRequest.class);
            if (!Utils.isEmpty(localOverrideRequest.getRecipeDirectoryPath())) {
                Path recipeDirectoryPath = Paths.get(localOverrideRequest.getRecipeDirectoryPath());
                copyRecipesToComponentStore(recipeDirectoryPath);

            }

            if (!Utils.isEmpty(localOverrideRequest.getArtifactsDirectoryPath())) {
                Path kernelArtifactsDirectoryPath = kernel.getNucleusPaths().componentStorePath()
                        .resolve(ComponentStore.ARTIFACT_DIRECTORY);
                Path artifactsDirectoryPath = Paths.get(localOverrideRequest.getArtifactsDirectoryPath());
                try {
                    Utils.copyFolderRecursively(artifactsDirectoryPath, kernelArtifactsDirectoryPath,
                            (Path src, Path dst) -> {
                                // On Windows we are unable to copy a file to a destination if the destination is
                                // already open in a component. Therefore, we check to see if the destination exists
                                // and if the contents are equal in which case we don't need to copy at all.
                                // If the destination doesn't exist, or the contents aren't equal, only then will we
                                // attempt to do the copy. The copy may still fail, but we're not able to do anything
                                // about it at this point in the code.
                                // The customer would need to first stop the
                                // existing component and then do the deployment to make it work.
                                if (PlatformResolver.isWindows) {
                                    try {
                                        if (Files.exists(dst) && FileUtils.contentEquals(src.toFile(), dst.toFile())) {
                                            return false;
                                        }
                                    } catch (IOException e) {
                                        logger.atError().log("Unable to determine if files are equal", e);
                                        return true;
                                    }
                                }
                                return true;
                            }, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new IOException(
                            String.format("Unable to copy artifacts from  %s due to: %s", artifactsDirectoryPath,
                                    e.getMessage()), e);
                }
            }
        } catch (JsonProcessingException e) {
            throw new InvalidRequestException("Unable to parse the local deployment request - Invalid JSON",
                    e, DeploymentType.LOCAL).withErrorContext(e, DeploymentErrorCode.DEPLOYMENT_DOCUMENT_PARSE_ERROR);
        }
    }

    private void copyRecipesToComponentStore(Path from) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path r : files.collect(Collectors.toList())) {
                if (!r.toFile().isDirectory()) {
                    copyRecipeFileToComponentStore(componentStore, r, logger);
                }
            }
        }
    }

    /**
     * Copy the given recipe file to local component store.
     *
     * @param componentStore ComponentStore instance
     * @param recipePath path to the recipe file
     * @param logger Logger instance
     * @return ComponentRecipe file content
     * @throws IOException on I/O error
     */
    @SuppressWarnings("PMD.ExceptionAsFlowControl")
    public static ComponentRecipe copyRecipeFileToComponentStore(ComponentStore componentStore,
                                                                 Path recipePath, Logger logger) throws IOException {
        String ext = Utils.extension(recipePath.toString());
        ComponentRecipe recipe = null;

        //reading it in as a recipe, so that will fail if it is malformed with a good error.
        //The second reason to do this is to parse the name and version so that we can properly name
        //the file when writing it into the local recipe store.
        try {
            if (recipePath.toFile().length() > 0) {
                switch (ext.toLowerCase()) {
                    case "yaml":
                    case "yml":
                        recipe = getRecipeSerializer().readValue(recipePath.toFile(), ComponentRecipe.class);
                        break;
                    case "json":
                        recipe = getRecipeSerializerJson().readValue(recipePath.toFile(), ComponentRecipe.class);
                        break;
                    default:
                        break;
                }
            }
        } catch (IOException e) {
            // Throw on error so that the user will receive this message and we will stop the deployment.
            // This is to fail fast while providing actionable feedback.
            throw new IOException(
                    String.format("Unable to parse %s as a recipe due to: %s", recipePath.toString(), e.getMessage()),
                    e);
        }
        if (recipe == null) {
            logger.atError().log("Skipping file {} because it was not recognized as a recipe", recipePath);
            return null;
        }

        // Write the recipe as YAML with the proper filename into the store
        ComponentIdentifier componentIdentifier =
                new ComponentIdentifier(recipe.getComponentName(), recipe.getComponentVersion());

        try {
            componentStore
                    .savePackageRecipe(componentIdentifier, getRecipeSerializer().writeValueAsString(recipe));
        } catch (PackageLoadingException e) {
            // Throw on error so that the user will receive this message and we will stop the deployment.
            // This is to fail fast while providing actionable feedback.
            throw new IOException(String.format("Unable to copy recipe for '%s' to component store due to: %s",
                    componentIdentifier.toString(), e.getMessage()), e);
        }
        return recipe;
    }

    private KernelUpdateDeploymentTask createKernelUpdateDeployment(Deployment deployment) {
        return new KernelUpdateDeploymentTask(kernel, logger.createChild(), deployment, componentManager);
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    //Catching generic exception here to make sure any exception while parsing deployment document will not cause
    //deployment service to move to errored state.
    private DefaultDeploymentTask createDefaultNewDeployment(Deployment deployment) {
        try {
            logger.atInfo().kv("document", deployment.getDeploymentDocument())
                    .log("Received deployment document in queue");
            parseAndValidateJobDocument(deployment);
        } catch (Exception e) {
            Map<String, Object> statusDetails = new HashMap<>();
            updateStatusDetailsFromException(statusDetails, e, deployment.getDeploymentType());
            logger.atError().cause(e).kv(DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getId())
                    .kv(GG_DEPLOYMENT_ID_LOG_KEY_NAME, deployment.getGreengrassDeploymentId())
                    .kv("DeploymentType", deployment.getDeploymentType().toString())
                    .kv(DEPLOYMENT_ERROR_STACK_KEY, statusDetails.get(DEPLOYMENT_ERROR_STACK_KEY))
                    .kv(DEPLOYMENT_ERROR_TYPES_KEY, statusDetails.get(DEPLOYMENT_ERROR_TYPES_KEY))
                    .log("Invalid document for deployment");
            deploymentStatusKeeper.persistAndPublishDeploymentStatus(deployment.getId(),
                    deployment.getGreengrassDeploymentId(), deployment.getConfigurationArn(),
                    deployment.getDeploymentType(), JobStatus.FAILED.toString(), statusDetails,
                    deployment.getDeploymentDocumentObj().getRootPackages());
            return null;
        }
        return new DefaultDeploymentTask(dependencyResolver, componentManager, kernelConfigResolver,
                deploymentConfigMerger, logger.createChild(), deployment, config, executorService,
                deploymentDocumentDownloader, thingGroupHelper, deviceConfiguration);
    }

    private DeploymentDocument parseAndValidateJobDocument(Deployment deployment) throws InvalidRequestException {
        String jobDocumentString = deployment.getDeploymentDocument();
        if (Utils.isEmpty(jobDocumentString)) {
            throw new InvalidRequestException("deployment document cannot be empty",
                    DeploymentErrorCode.EMPTY_DEPLOYMENT_REQUEST, deployment.getDeploymentType());
        }
        DeploymentDocument document;
        try {
            switch (deployment.getDeploymentType()) {
                case LOCAL:
                    LocalOverrideRequest localOverrideRequest = SerializerFactory.getFailSafeJsonObjectMapper()
                            .readValue(jobDocumentString, LocalOverrideRequest.class);
                    Map<String, String> rootComponents = new HashMap<>();
                    Set<String> rootComponentsInRequestedGroup = new HashSet<>();
                    config.lookupTopics(GROUP_TO_ROOT_COMPONENTS_TOPICS,
                            localOverrideRequest.getGroupName() == null ? LOCAL_DEPLOYMENT_GROUP_NAME
                                    : THING_GROUP_RESOURCE_NAME_PREFIX + localOverrideRequest.getGroupName())
                            .forEach(t -> rootComponentsInRequestedGroup.add(t.getName()));
                    if (!Utils.isEmpty(rootComponentsInRequestedGroup)) {
                        rootComponentsInRequestedGroup.forEach(c -> {
                            Topics serviceTopic = kernel.findServiceTopic(c);
                            if (serviceTopic != null) {
                                String version = Coerce.toString(serviceTopic.find(VERSION_CONFIG_KEY));
                                rootComponents.put(c, version);
                            }
                        });
                    }
                    document = DeploymentDocumentConverter
                            .convertFromLocalOverrideRequestAndRoot(localOverrideRequest, rootComponents);
                    break;
                case IOT_JOBS:
                case SHADOW:

                    // Note: This is the data contract that gets sending down from FCS::CreateDeployment
                    // Configuration is really a bad name choice as it is too generic but we can change it later
                    // since it is only a internal model
                    Configuration configuration = SerializerFactory.getFailSafeJsonObjectMapper()
                            .readValue(jobDocumentString, Configuration.class);
                    document = DeploymentDocumentConverter.convertFromDeploymentConfiguration(configuration);

                    break;
                default:
                    throw new IllegalArgumentException("Invalid deployment type: " + deployment.getDeploymentType());
            }
        } catch (JsonProcessingException e) {
            throw new InvalidRequestException("Unable to parse the deployment document", e,
                    deployment.getDeploymentType())
                    .withErrorContext(e, DeploymentErrorCode.DEPLOYMENT_DOCUMENT_PARSE_ERROR);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("Unable to parse the deployment document", e)
                    .withErrorContext(e, DeploymentErrorCode.DEPLOYMENT_TYPE_NOT_VALID);
        }
        deployment.setDeploymentDocumentObj(document);
        return document;
    }

    void setDeploymentsQueue(DeploymentQueue deploymentQueue) {
        this.deploymentQueue = deploymentQueue;
    }

    public DeploymentTaskMetadata getCurrentDeploymentTaskMetadata() {
        return currentDeploymentTaskMetadata;
    }

    void setComponentsToGroupsMapping(Topics groupsToRootComponents) {
        Set<String> pendingComponents = new HashSet<>();
        Map<String, Object> componentsToGroupsMappingCache = new ConcurrentHashMap<>();
        Topics componentsToGroupsTopics = getConfig().lookupTopics(COMPONENTS_TO_GROUPS_TOPICS);
        /*
         * Structure of COMPONENTS_TO_GROUPS_TOPICS is:
         * COMPONENTS_TO_GROUPS_TOPICS :
         * |_ <componentName> :
         *     |_ <deploymentID> : <GroupName>
         * This stores all the components with the list of deployment IDs associated to it along with the thing group
         * (if available) to be associated to the deployment.
         */
        // Get all the groups associated to the root components.
        groupsToRootComponents.forEach(groupNode -> ((Topics) groupNode).forEach(componentNode -> {
            Topics componentTopics = (Topics) componentNode;

            Topic groupConfigTopic = componentTopics.lookup(GROUP_TO_ROOT_COMPONENTS_GROUP_CONFIG_ARN);
            String groupConfig = Coerce.toString(groupConfigTopic);

            Topic groupNameTopic = componentTopics.lookup(GROUP_TO_ROOT_COMPONENTS_GROUP_NAME);
            String groupName = Coerce.toString(groupNameTopic);

            Map<String, Object> groupDeploymentIdSet = (Map<String, Object>) componentsToGroupsMappingCache
                    .getOrDefault(componentTopics.getName(), new HashMap<>());
            groupDeploymentIdSet.putIfAbsent(groupConfig, groupName);
            componentsToGroupsMappingCache.put(componentTopics.getName(), groupDeploymentIdSet);
            pendingComponents.add(componentTopics.getName());
        }));

        // Associate the groups to the dependant services based on the services it is depending on.
        while (!pendingComponents.isEmpty()) {
            String componentName = pendingComponents.iterator().next();
            try {
                GreengrassService greengrassService = kernel.locate(componentName);
                Map<String, Object> groupNamesForComponent = (Map<String, Object>) componentsToGroupsMappingCache
                        .getOrDefault(greengrassService.getName(), new HashMap<>());

                greengrassService.getDependencies().forEach((greengrassService1, dependencyType) -> {
                    pendingComponents.add(greengrassService1.getName());
                    Map<String, Object> groupNamesForDependentComponent =
                            (Map<String, Object>) componentsToGroupsMappingCache
                                    .getOrDefault(greengrassService1.getName(), new HashMap<>());
                    groupNamesForDependentComponent.putAll(groupNamesForComponent);
                    componentsToGroupsMappingCache.put(greengrassService1.getName(), groupNamesForDependentComponent);
                });
            } catch (ServiceLoadException ex) {
                logger.atError().cause(ex).log("Unable to get status for {}.", componentName);
            }
            pendingComponents.remove(componentName);
        }

        if (componentsToGroupsTopics != null) {
            componentsToGroupsTopics.replaceAndWait(componentsToGroupsMappingCache);
        }
    }

    /**
     * Gets the list of all the groups that the component is a part of. This method is used by log manager.
     *
     * @param componentName The name of the component.
     * @return The list of groups the component is a part of.
     */
    public Set<String> getGroupNamesForUserComponent(String componentName) {
        Topics componentsToGroupsTopics = config.lookupTopics(COMPONENTS_TO_GROUPS_TOPICS);

        Set<String> componentGroups = new HashSet<>();
        if (componentsToGroupsTopics != null) {
            Topics groupsTopics = componentsToGroupsTopics.lookupTopics(componentName);
            groupsTopics.children.values().stream().map(n -> (Topic) n).forEach(topic -> {
                String groupName = Coerce.toString(topic);
                if (!Utils.isEmpty(groupName)) {
                    componentGroups.add(groupName);
                }
            });
        }
        return componentGroups;
    }

    /**
     * Gets the list of all the groups that the thing is a part of. This method is used by log manager.
     *
     * @return All the group configs.
     */
    public Set<String> getAllGroupNames() {
        Topics componentsToGroupsTopics = config.lookupTopics(COMPONENTS_TO_GROUPS_TOPICS);

        Set<String> allGroupNames = new HashSet<>();
        if (componentsToGroupsTopics != null) {
            componentsToGroupsTopics.iterator().forEachRemaining(node -> {
                Topics groupsTopics = (Topics) node;
                groupsTopics.children.values().stream().map(n -> (Topic) n).forEach(topic -> {
                    String groupName = Coerce.toString(topic);
                    if (!Utils.isEmpty(groupName)) {
                        allGroupNames.add(groupName);
                    }
                });

            });
        }
        return allGroupNames;
    }

    /**
     * Checks whether a component is a root component or not.
     *
     * @param componentName The name of the component.
     * @return a boolean indicating whether a component is a root component or not.
     */
    public boolean isComponentRoot(String componentName) {
        Topics groupToRootComponentsTopics = config.lookupTopics(GROUP_TO_ROOT_COMPONENTS_TOPICS);
        if (groupToRootComponentsTopics != null) {
            for (Node node : groupToRootComponentsTopics.children.values()) {
                if (node instanceof Topics) {
                    Topics groupTopics = (Topics) node;
                    for (Node componentNode: groupTopics.children.values()) {
                        if (componentNode instanceof Topics) {
                            Topics componentTopics = (Topics) componentNode;
                            if (componentName.equals(componentTopics.getName())) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }
}
