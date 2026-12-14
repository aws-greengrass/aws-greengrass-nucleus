/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;


import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context.Value;
import com.aws.greengrass.dependency.State;
import com.aws.greengrass.deployment.activator.DefaultActivator;
import com.aws.greengrass.deployment.activator.DeploymentActivator;
import com.aws.greengrass.deployment.activator.DeploymentActivatorFactory;
import com.aws.greengrass.deployment.activator.KernelUpdateActivator;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCode;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCodeUtils;
import com.aws.greengrass.deployment.exceptions.ComponentConfigurationValidationException;
import com.aws.greengrass.deployment.exceptions.ServiceUpdateException;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.UnloadableService;
import com.aws.greengrass.lifecyclemanager.UpdateAction;
import com.aws.greengrass.lifecyclemanager.UpdateSystemPolicyService;
import com.aws.greengrass.lifecyclemanager.exceptions.ServiceLoadException;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.util.Coerce;
import com.aws.greengrass.util.Utils;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import software.amazon.awssdk.services.greengrassv2.model.DeploymentComponentUpdatePolicyAction;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import javax.inject.Inject;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.CONFIGURATION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEVICE_PARAM_AWS_REGION;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEVICE_PARAM_IOT_CRED_ENDPOINT;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEVICE_PARAM_IOT_DATA_ENDPOINT;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICE_NAME_KEY;

@AllArgsConstructor(onConstructor = @__(@Inject))
public class DeploymentConfigMerger {
    public static final String MERGE_CONFIG_EVENT_KEY = "merge-config";
    public static final String MERGE_ERROR_LOG_EVENT_KEY = "config-update-error";
    public static final String DEPLOYMENT_ID_LOG_KEY = "deploymentId";
    public static final String SERVICE_NAME_LOG_KEY = "serviceName";
    protected static final int WAIT_SVC_START_POLL_INTERVAL_MILLISEC = 1000;
    private static final String ENDPOINT_LOG_KEY = "endpoint";

    private static final Logger logger = LogManager.getLogger(DeploymentConfigMerger.class);

    private Kernel kernel;
    private DeviceConfiguration deviceConfiguration;
    private DynamicComponentConfigurationValidator validator;
    private ExecutorService executorService;

    /**
     * Merge in new configuration values and new services.
     *
     * @param deployment deployment object
     * @param newConfig  the map of new configuration
     * @param configMergeTimestamp the timestamp to use when merging new configuration
     * @return future which completes only once the config is merged and all the services in the config are running
     */
    public Future<DeploymentResult> mergeInNewConfig(Deployment deployment,
                                                     Map<String, Object> newConfig, long configMergeTimestamp) {
        CompletableFuture<DeploymentResult> totallyCompleteFuture = new CompletableFuture<>();
        DeploymentActivator activator;
        try {
            activator = kernel.getContext().get(DeploymentActivatorFactory.class).getDeploymentActivator(newConfig);
        } catch (ServiceUpdateException | ComponentConfigurationValidationException e) {
            // Failed to pre-process new config, no rollback needed
            logger.atError().setEventType(MERGE_ERROR_LOG_EVENT_KEY).setCause(e)
                    .log("Failed to process new configuration for activation");
            totallyCompleteFuture
                    .complete(new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, e));
            return totallyCompleteFuture;
        }

        boolean ggcRestart = false;
        if (activator instanceof KernelUpdateActivator) {
            ggcRestart = true;
        }

        DeploymentDocument deploymentDocument = deployment.getDeploymentDocumentObj();
        if (DeploymentComponentUpdatePolicyAction.NOTIFY_COMPONENTS
                .equals(deploymentDocument.getComponentUpdatePolicy().getComponentUpdatePolicyAction())) {
            kernel.getContext().get(UpdateSystemPolicyService.class)
                    .addUpdateAction(deploymentDocument.getDeploymentId(),
                            new UpdateAction(deploymentDocument.getDeploymentId(),
                                    ggcRestart, deploymentDocument.getComponentUpdatePolicy().getTimeout(),
                                    () -> updateActionForDeployment(newConfig, deployment, activator,
                                            configMergeTimestamp, totallyCompleteFuture)));
        } else {
            logger.atInfo().log("Deployment is configured to skip update policy check,"
                    + " not waiting for disruptable time to update");
            // use executor service to execute updateActionForDeployment
            // prevents default deployment cancellation from directly interrupting
            executorService.execute(() -> updateActionForDeployment(newConfig, deployment, activator,
                    configMergeTimestamp, totallyCompleteFuture));

        }

        return totallyCompleteFuture;
    }

    static final class CarriedRollbackFuture extends CompletableFuture<DeploymentResult> {
        private final AtomicBoolean claimed = new AtomicBoolean(false);

        boolean claimStart() {
            return claimed.compareAndSet(false, true);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (!claimed.compareAndSet(false, true)) {
                return false;
            }
            return super.cancel(false);
        }
    }

    /**
     * Restore a carried rollback baseline when a deployment fails before it reaches normal activation.
     *
     * @param deployment deployment whose carried baseline must be restored
     * @param failureCause failure that prevented activation
     * @return future completed after rollback runs through the deployment's component update policy
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    public Future<DeploymentResult> rollbackCarriedSnapshot(Deployment deployment, Throwable failureCause) {
        DeploymentDocument deploymentDocument = deployment.getDeploymentDocumentObj();
        CarriedRollbackFuture resultFuture = new CarriedRollbackFuture();
        Runnable rollbackAction = () -> {
            if (!resultFuture.claimStart()) {
                return;
            }
            try {
                resultFuture.complete(new DefaultActivator(kernel)
                        .rollbackCarriedSnapshot(deployment, failureCause));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                resultFuture.completeExceptionally(e);
            } catch (RuntimeException e) {
                resultFuture.completeExceptionally(e);
            } catch (Error e) {
                resultFuture.completeExceptionally(e);
                throw e;
            }
        };
        if (DeploymentComponentUpdatePolicyAction.NOTIFY_COMPONENTS
                .equals(deploymentDocument.getComponentUpdatePolicy().getComponentUpdatePolicyAction())) {
            kernel.getContext().get(UpdateSystemPolicyService.class)
                    .addUpdateAction(deploymentDocument.getDeploymentId(),
                            new UpdateAction(deploymentDocument.getDeploymentId(), false,
                                    deploymentDocument.getComponentUpdatePolicy().getTimeout(), rollbackAction::run));
        } else {
            logger.atInfo().log("Deployment rollback is configured to skip update policy check,"
                    + " not waiting for disruptable time to update");
            executorService.execute(rollbackAction);
        }
        return resultFuture;
    }

    private void updateActionForDeployment(Map<String, Object> newConfig, Deployment deployment,
                                           DeploymentActivator activator, long configMergeTimestamp,
                                           CompletableFuture<DeploymentResult> totallyCompleteFuture) {
        String deploymentId = deployment.getGreengrassDeploymentId();

        // if the update is cancelled, don't perform merge
        if (totallyCompleteFuture.isCancelled()) {
            logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv("deployment", deploymentId)
                    .log("Future was cancelled so no need to go through with the update");
            return;
        }
        Map<String, Object> serviceConfig;
        Map<String, Object> nucleusConfig = null;
        if (newConfig.containsKey(SERVICES_NAMESPACE_TOPIC)) {
            serviceConfig = (Map<String, Object>) newConfig.get(SERVICES_NAMESPACE_TOPIC);
            if (serviceConfig.containsKey(deviceConfiguration.getNucleusComponentName())) {
                Map<String, Object> nucleusNamespace = (Map<String, Object>) serviceConfig
                        .get(deviceConfiguration.getNucleusComponentName());
                nucleusConfig = (Map<String, Object>) nucleusNamespace.get(CONFIGURATION_CONFIG_KEY);
            }
        } else {
            serviceConfig = new HashMap<>();
        }

        // Ask all customer components who have signed up for dynamic component configuration changes
        // without restarting the component to validate their own proposed component configuration.
        if (!validator.validate(serviceConfig, deployment, totallyCompleteFuture)) {
            return;
        }

        // Validate the AWS region, IoT credentials endpoint as well as the IoT data endpoint.
        if (!validateNucleusConfig(totallyCompleteFuture, nucleusConfig)) {
            return;
        }

        // Endpoint-switch deployments: pre-flight connectivity check, then persist source endpoint.
        // Pre-flight runs BEFORE persisting so that on failure, no device state has changed.
        //
        // Before switching the IoT endpoint, save two values to runtime config:
        //
        // 1. sourceIotDataEndpoint — the current IoT data endpoint (where the device is connected
        //    now). After the switch, the status consumer uses this to publish the deployment result
        //    back to the originating account via a standalone MQTT connection.
        //
        // 2. sourceDeploymentId — this deployment's ID (job ID, config ARN, or UUID depending on
        //    type). The status consumer matches this against the persisted status entry to identify
        //    which entry belongs to the endpoint-switch deployment.
        //
        // Both are stored under services.DeploymentService.runtime (internal deployment state, not
        // customer config) and persisted to config.tlog (survives crashes). Removed by the status
        // consumer after it successfully publishes the deployment result to the source endpoint.
        EndpointSwitchPreflightValidator preflightValidator =
                kernel.getContext().get(EndpointSwitchPreflightValidator.class);
        if (isEndpointSwitchDeployment(nucleusConfig, deviceConfiguration)) {
            String currentDataEndpoint = Coerce.toString(deviceConfiguration.getIotDataEndpoint());
            String newDataEndpoint = Coerce.toString(nucleusConfig.get(DEVICE_PARAM_IOT_DATA_ENDPOINT));
            logger.atInfo().setEventType(MERGE_CONFIG_EVENT_KEY)
                    .kv("currentIotDataEndpoint", currentDataEndpoint)
                    .kv("newIotDataEndpoint", newDataEndpoint)
                    .log("Endpoint switch deployment detected");

            // Pre-flight MQTT connectivity check to new endpoint
            logger.atInfo().setEventType(MERGE_CONFIG_EVENT_KEY)
                    .kv(ENDPOINT_LOG_KEY, newDataEndpoint)
                    .log("Starting pre-flight MQTT connectivity check");
            long preflightTimeout = deviceConfiguration.getStandaloneMqttTimeout();
            if (!preflightValidator.verifyMqttConnectivity(totallyCompleteFuture, newDataEndpoint,
                    preflightTimeout)) {
                return;
            }
            logger.atInfo().setEventType(MERGE_CONFIG_EVENT_KEY)
                    .kv(ENDPOINT_LOG_KEY, newDataEndpoint)
                    .log("Pre-flight MQTT connectivity check passed");

            // Persist source endpoint only after pre-flight succeeds — no state change on failure
            kernel.getContext().get(EndpointSwitchState.class).persist(currentDataEndpoint, deployment.getId());
        }

        // Pre-flight credential endpoint check — uses the device certificate for mTLS authentication,
        // which must be registered in the destination account/region for this check to succeed.
        // Runs whenever iotCredEndpoint or iotRoleAlias changes.
        if (nucleusConfig != null) {
            String currentCredEndpoint = Coerce.toString(deviceConfiguration.getIotCredentialEndpoint());
            String newCredEndpoint = nucleusConfig.containsKey(DEVICE_PARAM_IOT_CRED_ENDPOINT)
                    ? Coerce.toString(nucleusConfig.get(DEVICE_PARAM_IOT_CRED_ENDPOINT)) : currentCredEndpoint;
            String currentRoleAlias = Coerce.toString(deviceConfiguration.getIotRoleAlias());
            String newRoleAlias = nucleusConfig.containsKey(DeviceConfiguration.IOT_ROLE_ALIAS_TOPIC)
                    ? Coerce.toString(nucleusConfig.get(DeviceConfiguration.IOT_ROLE_ALIAS_TOPIC))
                    : currentRoleAlias;
            if (effectivelyChanged(currentCredEndpoint, newCredEndpoint)
                    || effectivelyChanged(currentRoleAlias, newRoleAlias)) {
                long credTimeout = Coerce.toLong(deviceConfiguration.getCredentialEndpointTimeoutMs());
                if (credTimeout <= 0) {
                    credTimeout = DeviceConfiguration.DEFAULT_CREDENTIAL_ENDPOINT_TIMEOUT_MS;
                }
                if (!preflightValidator.verifyCredentialEndpoint(totallyCompleteFuture, newCredEndpoint,
                        newRoleAlias, credTimeout)) {
                    return;
                }
            }
        }

        logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv("deployment", deploymentId)
                .log("Applying deployment changes");
        activator.activate(newConfig, deployment, configMergeTimestamp, totallyCompleteFuture);
    }

    private boolean validateNucleusConfig(CompletableFuture<DeploymentResult> totallyCompleteFuture,
                                          Map<String, Object> nucleusConfig) {
        if (nucleusConfig != null) {
            String awsRegion = tryGetAwsRegionFromNewConfig(nucleusConfig);
            String iotCredEndpoint = tryGetIoTCredEndpointFromNewConfig(nucleusConfig);
            String iotDataEndpoint = tryGetIoTDataEndpointFromNewConfig(nucleusConfig);
            try {
                deviceConfiguration.validateEndpoints(awsRegion, iotCredEndpoint, iotDataEndpoint);
            } catch (ComponentConfigurationValidationException e) {
                logger.atError().cause(e).log("Error validating IoT endpoints");
                totallyCompleteFuture
                        .complete(new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, e));
                return false;
            }
        }
        return true;
    }

    /**
     * Completes the provided future when all the listed services are running.
     * Exits early if the future is cancelled
     *
     * @param servicesToTrack       services to track
     * @param mergeTime             time the merge was started, used to check if a service is broken due to the merge
     * @param kernel                kernel
     * @param totallyCompleteFuture used to check if a deployment is cancelled
     * @throws InterruptedException   if the thread is interrupted while waiting here
     * @throws ServiceUpdateException if a service could not be updated
     */
    public static void waitForServicesToStart(Collection<GreengrassService> servicesToTrack, long mergeTime,
                                              Kernel kernel, CompletableFuture<DeploymentResult> totallyCompleteFuture)
            throws InterruptedException, ServiceUpdateException {
        while (!areAllServiceInDesiredState(servicesToTrack, mergeTime, kernel)) {
            if (totallyCompleteFuture.isCancelled()) {
                logger.atWarn(MERGE_CONFIG_EVENT_KEY)
                        .log("deployment cancelled while waiting for services to start");
                return;
            }
            Thread.sleep(WAIT_SVC_START_POLL_INTERVAL_MILLISEC); // hardcoded
        }
    }

    private static boolean areAllServiceInDesiredState(Collection<GreengrassService> servicesToTrack, long mergeTime,
                                                       Kernel kernel) throws ServiceUpdateException {
        boolean allServicesRunning = true;
        for (GreengrassService service : servicesToTrack) {
            State state = service.getState();
            // If a service is previously BROKEN, its state might have not been updated yet when this check
            // executes. We must check the service broke after merge map occurs.
            if (service.getStateModTime() > mergeTime && State.BROKEN.equals(state)) {
                logger.atWarn(MERGE_CONFIG_EVENT_KEY).kv(SERVICE_NAME_LOG_KEY, service.getName())
                        .log("merge-config-service BROKEN");
                throw new ServiceUpdateException(
                        String.format("Service %s in broken state after deployment", service.getName()),
                        DeploymentErrorCode.COMPONENT_BROKEN,
                        DeploymentErrorCodeUtils.classifyComponentError(service, kernel));
            }
            if (!service.reachedDesiredState()) {
                allServicesRunning = false;
                continue;
            }
            if (State.RUNNING.equals(state) || State.FINISHED.equals(state) || !service.shouldAutoStart()
                    && service.reachedDesiredState()) {
                continue;
            }
            allServicesRunning = false;
        }
        return allServicesRunning;
    }

    private String tryGetAwsRegionFromNewConfig(Map<String, Object> kernelConfig) {
        String awsRegion = Coerce.toString(deviceConfiguration.getAWSRegion());
        if (kernelConfig.containsKey(DEVICE_PARAM_AWS_REGION)) {
            awsRegion = Coerce.toString(kernelConfig.get(DEVICE_PARAM_AWS_REGION));
        }
        return awsRegion;
    }

    private String tryGetIoTCredEndpointFromNewConfig(Map<String, Object> kernelConfig) {
        String iotCredEndpoint = Coerce.toString(deviceConfiguration.getIotCredentialEndpoint());
        if (kernelConfig.containsKey(DEVICE_PARAM_IOT_CRED_ENDPOINT)) {
            iotCredEndpoint = Coerce.toString(kernelConfig.get(DEVICE_PARAM_IOT_CRED_ENDPOINT));
        }
        return iotCredEndpoint;
    }

    private String tryGetIoTDataEndpointFromNewConfig(Map<String, Object> kernelConfig) {
        String iotDataEndpoint = Coerce.toString(deviceConfiguration.getIotDataEndpoint());
        if (kernelConfig.containsKey(DEVICE_PARAM_IOT_DATA_ENDPOINT)) {
            iotDataEndpoint = Coerce.toString(kernelConfig.get(DEVICE_PARAM_IOT_DATA_ENDPOINT));
        }
        return iotDataEndpoint;
    }

    private static boolean effectivelyChanged(String current, String incoming) {
        String normalizedCurrent = Utils.isEmpty(current) ? "" : current;
        String normalizedIncoming = Utils.isEmpty(incoming) ? "" : incoming;
        return !Objects.equals(normalizedCurrent, normalizedIncoming);
    }

    /**
     * Detect whether a deployment changes the IoT data endpoint.
     *
     * @param nucleusConfig       the incoming nucleus configuration map, may be null
     * @param deviceConfiguration the current device configuration
     * @return true if the deployment changes iotDataEndpoint
     */
    static boolean isEndpointSwitchDeployment(Map<String, Object> nucleusConfig,
                                              DeviceConfiguration deviceConfiguration) {
        if (nucleusConfig == null || !nucleusConfig.containsKey(DEVICE_PARAM_IOT_DATA_ENDPOINT)) {
            return false;
        }
        String current = Coerce.toString(deviceConfiguration.getIotDataEndpoint());
        String incoming = Coerce.toString(nucleusConfig.get(DEVICE_PARAM_IOT_DATA_ENDPOINT));
        return effectivelyChanged(current, incoming);
    }

    @Getter
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    public static class AggregateServicesChangeManager {
        private Kernel kernel;
        private Set<String> servicesToAdd;
        private Set<String> servicesToUpdate;
        private Set<String> servicesToRemove;
        private Set<String> alreadyBrokenServices;
        private Set<String> alreadyUnloadableServices;

        /**
         * Constructs an object based on the current Kernel state and the config to be merged.
         *
         * @param kernel           Greengrass kernel
         * @param newServiceConfig new config to be merged for deployment
         */
        public AggregateServicesChangeManager(Kernel kernel, Map<String, Object> newServiceConfig) {
            // No builtin services should be modified in any way by deployments outside of
            //  Nucleus component update
            Set<String> runningDeployableServices =
                    kernel.orderedDependencies().stream().filter(s -> !s.isBuiltin())
                            .map(GreengrassService::getServiceName)
                            .collect(Collectors.toSet());

            this.kernel = kernel;

            this.servicesToAdd = newServiceConfig.keySet().stream()
                    .filter(serviceName -> !runningDeployableServices.contains(serviceName))
                    .collect(Collectors.toSet());

            this.servicesToUpdate = newServiceConfig.keySet().stream().filter(runningDeployableServices::contains)
                    .collect(Collectors.toSet());

            this.servicesToRemove =
                    runningDeployableServices.stream().filter(serviceName -> !newServiceConfig.containsKey(serviceName))
                            .collect(Collectors.toSet());
            this.alreadyBrokenServices = runningDeployableServices.stream().filter(name -> {
                try {
                    return kernel.locate(name).currentOrReportedStateIs(State.BROKEN);
                } catch (ServiceLoadException e) {
                    return false;
                }
            }).collect(Collectors.toSet());
            this.alreadyUnloadableServices = runningDeployableServices.stream().filter(name -> {
                try {
                    return kernel.locate(name) instanceof UnloadableService;
                } catch (ServiceLoadException e) {
                    return false;
                }
            }).collect(Collectors.toSet());
        }

        /**
         * Get the service change manager that can be used for rolling back the current merge.
         *
         * @return An instance of service change manager to be used for rollback
         */
        public AggregateServicesChangeManager createRollbackManager() {
            // For rollback, services the deployment originally intended to add should be removed
            // and services it intended to remove should be added back
            return new AggregateServicesChangeManager(kernel, servicesToRemove, servicesToUpdate,
                    servicesToAdd, alreadyBrokenServices, alreadyUnloadableServices);
        }

        /**
         * Start the new services the merge intends to add.
         *
         */
        public void startNewServices() {
            for (String serviceName : servicesToAdd) {
                GreengrassService service = kernel.locateIgnoreError(serviceName);
                if (service.shouldAutoStart()) {
                    service.requestStart();
                }
            }
        }

        /**
         * Used during rollback, ensures any services that were broken during the update are able to restart.
         *
         * @throws ServiceLoadException when any service to be started could not be located
         */
        public void reinstallBrokenServices() throws ServiceLoadException {
            for (String serviceName : servicesToUpdate) {
                GreengrassService service = kernel.locate(serviceName);
                if (service.currentOrReportedStateIs(State.BROKEN)) {
                    service.requestReinstall();
                }
            }
        }

        /**
         * Close all unloadable service instances, initialize each service with updated config and add to context.
         *
         * @throws ServiceLoadException when any service to be replaced could not be located
         */
        public void replaceUnloadableService() throws ServiceLoadException {
            for (String serviceName : alreadyUnloadableServices) {
                try {
                    GreengrassService greengrassService = kernel.locate(serviceName);
                    greengrassService.close().get(30, TimeUnit.SECONDS);
                    kernel.getContext().remove(serviceName);
                    kernel.getContext().remove(greengrassService.getClass());
                    kernel.locateIgnoreError(serviceName).requestReinstall();
                } catch (InterruptedException | ExecutionException | TimeoutException e) {
                    logger.atError().kv(SERVICE_NAME_LOG_KEY, serviceName)
                            .log("Failed to close unloadable service", e);
                }
            }
        }

        /**
         * Clean up services that the merge intends to remove.
         *
         * @throws InterruptedException when the merge is interrupted
         * @throws ServiceUpdateException   when error is encountered while trying to close any service
         */
        public void removeObsoleteServices() throws InterruptedException, ServiceUpdateException {
            Set<GreengrassService> ggServicesToRemove = new HashSet<>();
            servicesToRemove = servicesToRemove.stream().filter(serviceName -> {
                try {
                    GreengrassService eg = kernel.locate(serviceName);
                    // If the service is builtin, then do not close it and do not
                    // remove it from the config
                    if (eg.isBuiltin()) {
                        return false;
                    }

                    ggServicesToRemove.add(eg);
                } catch (ServiceLoadException e) {
                    logger.atError(MERGE_ERROR_LOG_EVENT_KEY).setCause(e).addKeyValue(SERVICE_NAME_LOG_KEY, serviceName)
                            .log("Could not locate Greengrass service to close service");
                    // Even though we couldn't find it, we might still need to drop it from the context, so return true
                    return true;
                }
                return true;
            }).collect(Collectors.toSet());
            logger.atInfo(MERGE_CONFIG_EVENT_KEY).kv("service-to-remove", servicesToRemove).log("Removing services");

            // Request uninstall for each service before closing
            for (GreengrassService service : ggServicesToRemove) {
                service.requestUninstall();
            }
            // waiting for removed service to close before removing reference and config entry
            for (GreengrassService service : ggServicesToRemove) {
                try {
                    service.close().get();
                } catch (ExecutionException e) {
                    throw new ServiceUpdateException("Failed to remove obsolete services.", e,
                            DeploymentErrorCode.REMOVE_COMPONENT_ERROR,
                            DeploymentErrorCodeUtils.classifyComponentError(service, kernel));
                }
            }
            servicesToRemove.forEach(serviceName -> {
                Value removed = kernel.getContext().remove(serviceName);
                if (removed != null && !removed.isEmpty()) {
                    kernel.getContext().remove(removed.get().getClass());
                }

                Topics serviceTopic = kernel.findServiceTopic(serviceName);
                if (serviceTopic == null) {
                    logger.atWarn().kv(SERVICE_NAME_KEY, serviceName).log("Service topics node doesn't exist.");
                    return;
                }
                serviceTopic.remove();
            });
        }

        /**
         * Get the set of services whose state change needs to be tracked to assess the outcome of the merge.
         *
         * @return set of services to track state change for
         * @throws ServiceLoadException when any service whose state change needs to be tracked cannot be located
         */
        public Set<GreengrassService> servicesToTrack() throws ServiceLoadException {
            Set<String> serviceNames = new HashSet<>(servicesToAdd);
            serviceNames.addAll(servicesToUpdate);

            Set<GreengrassService> servicesToTrack = new HashSet<>();
            for (String serviceName : serviceNames) {
                GreengrassService eg = kernel.locate(serviceName);
                servicesToTrack.add(eg);
            }
            servicesToTrack.remove(kernel.getMain());
            return servicesToTrack;
        }
    }
}
