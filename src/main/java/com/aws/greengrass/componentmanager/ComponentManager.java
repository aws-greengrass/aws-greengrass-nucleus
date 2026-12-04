/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.componentmanager;

import com.amazon.aws.iot.greengrass.component.common.ComponentType;
import com.amazon.aws.iot.greengrass.component.common.Unarchive;
import com.aws.greengrass.componentmanager.builtins.ArtifactDownloader;
import com.aws.greengrass.componentmanager.builtins.ArtifactDownloaderFactory;
import com.aws.greengrass.componentmanager.converter.RecipeLoader;
import com.aws.greengrass.componentmanager.exceptions.HashingAlgorithmUnavailableException;
import com.aws.greengrass.componentmanager.exceptions.InvalidArtifactUriException;
import com.aws.greengrass.componentmanager.exceptions.MissingRequiredComponentsException;
import com.aws.greengrass.componentmanager.exceptions.NoAvailableComponentVersionException;
import com.aws.greengrass.componentmanager.exceptions.PackageLoadingException;
import com.aws.greengrass.componentmanager.exceptions.PackagingException;
import com.aws.greengrass.componentmanager.models.ComponentArtifact;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.componentmanager.models.ComponentMetadata;
import com.aws.greengrass.componentmanager.models.ComponentRecipe;
import com.aws.greengrass.componentmanager.models.RecipeMetadata;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.dependency.InjectionActions;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.deployment.converter.DeploymentDocumentConverter;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCode;
import com.aws.greengrass.deployment.exceptions.RetryableServerErrorException;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.exceptions.ServiceLoadException;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.util.Coerce;
import com.aws.greengrass.util.Digest;
import com.aws.greengrass.util.NucleusPaths;
import com.aws.greengrass.util.RetryUtils;
import com.aws.greengrass.util.Utils;
import com.vdurmont.semver4j.Requirement;
import com.vdurmont.semver4j.Semver;
import com.vdurmont.semver4j.SemverException;
import lombok.AccessLevel;
import lombok.Setter;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.HttpStatusCode;
import software.amazon.awssdk.services.greengrassv2data.model.GreengrassV2DataException;
import software.amazon.awssdk.services.greengrassv2data.model.ResolvedComponentVersion;
import software.amazon.awssdk.services.greengrassv2data.model.VendorGuidance;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import javax.inject.Inject;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.PREV_VERSION_CONFIG_KEY;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEFAULT_NUCLEUS_COMPONENT_NAME;
import static com.aws.greengrass.deployment.converter.DeploymentDocumentConverter.ANY_VERSION;

public class ComponentManager implements InjectionActions {
    private static final Logger logger = LogManager.getLogger(ComponentManager.class);
    private static final String PACKAGE_NAME_KEY = "packageName";
    private static final String PACKAGE_IDENTIFIER = "packageIdentifier";
    private static final String COMPONENT_STR = "component";

    protected static final String COMPONENT_NAME = "componentName";

    public static final String VERSION_NOT_FOUND_FAILURE_MESSAGE =
            "No local or cloud component version satisfies the requirements";

    private final ArtifactDownloaderFactory artifactDownloaderFactory;
    private final ArtifactDownloadManager artifactDownloadManager;
    private final ComponentServiceHelper componentServiceHelper;
    private final ExecutorService executorService;
    private final ComponentStore componentStore;
    private final Kernel kernel;
    private final Unarchiver unarchiver;
    private final NucleusPaths nucleusPaths;
    // Setter for unit tests
    @Setter(AccessLevel.PACKAGE)
    private RetryUtils.RetryConfig clientExceptionRetryConfig =
            RetryUtils.RetryConfig.builder().initialRetryInterval(Duration.ofMinutes(1))
                    .maxRetryInterval(Duration.ofMinutes(1)).maxAttempt(Integer.MAX_VALUE)
                    .retryableExceptions(Arrays.asList(SdkClientException.class,
                            RetryableServerErrorException.class)).build();

    @Inject
    @Setter
    private DeviceConfiguration deviceConfiguration;

    /**
     * PackageManager constructor.
     *
     * @param artifactDownloaderFactory artifactDownloaderFactory
     * @param artifactDownloadManager   artifactDownloadManager
     * @param componentServiceHelper    greengrassPackageServiceHelper
     * @param executorService           executorService
     * @param componentStore            componentStore
     * @param kernel                    kernel
     * @param unarchiver                unarchiver
     * @param deviceConfiguration       deviceConfiguration
     * @param nucleusPaths              path library
     */
    @Inject
    public ComponentManager(ArtifactDownloaderFactory artifactDownloaderFactory,
                            ArtifactDownloadManager artifactDownloadManager,
                            ComponentServiceHelper componentServiceHelper, ExecutorService executorService,
                            ComponentStore componentStore, Kernel kernel, Unarchiver unarchiver,
                            DeviceConfiguration deviceConfiguration, NucleusPaths nucleusPaths) {
        this.artifactDownloaderFactory = artifactDownloaderFactory;
        this.artifactDownloadManager = artifactDownloadManager;
        this.componentServiceHelper = componentServiceHelper;
        this.executorService = executorService;
        this.componentStore = componentStore;
        this.kernel = kernel;
        this.unarchiver = unarchiver;
        this.deviceConfiguration = deviceConfiguration;
        this.nucleusPaths = nucleusPaths;
    }

    ComponentMetadata resolveComponentVersion(String componentName, Map<String, Requirement> versionRequirements)
            throws InterruptedException, PackagingException {
        logger.atDebug().setEventType("resolve-component-version-start").kv(COMPONENT_STR, componentName)
                .kv("versionRequirements", versionRequirements).log("Resolving component version starts");

        // Find best local candidate
        Optional<ComponentIdentifier> localCandidateOptional =
                findBestCandidateLocally(componentName, versionRequirements);

        if (localCandidateOptional.isPresent()) {
            logger.atInfo().kv("LocalCandidateId", localCandidateOptional.get())
                    .log("Found the best local candidate that satisfies the requirement.");
        } else {
            logger.atInfo().log("Can't find a local candidate that satisfies the requirement.");
        }
        ComponentIdentifier resolvedComponentId;

        if (versionRequirements.containsKey(DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME)
                && localCandidateOptional.isPresent() && componentStore.componentMetadataRegionCheck(
                localCandidateOptional.get(), Coerce.toString(deviceConfiguration.getAWSRegion()))) {
            // If local group has a requirement and a satisfying local version presents, use it and don't negotiate with
            // cloud.
            logger.atInfo().log("Local group has a requirement and found satisfying local candidate. Using the local"
                    + " candidate as the resolved version without negotiating with cloud.");
            resolvedComponentId = localCandidateOptional.get();
        } else {
            // Otherwise try to negotiate with cloud
            if (deviceConfiguration.isDeviceConfiguredToTalkToCloud()) {
                logger.atDebug().setEventType("negotiate-version-with-cloud-start")
                        .log("Negotiating version with cloud");
                resolvedComponentId = negotiateVersionWithCloud(componentName, versionRequirements,
                        localCandidateOptional.orElse(null));
                logger.atDebug().setEventType("negotiate-version-with-cloud-end").log("Negotiated version with cloud");
            } else {
                // Device running offline. Use the local candidate if present, otherwise fails
                if (localCandidateOptional.isPresent()) {
                    logger.atInfo().log("Device is running offline and found satisfying local candidate. Using the "
                            + "local candidate as the resolved version without negotiating with cloud.");
                    resolvedComponentId = localCandidateOptional.get();
                } else {
                    throw new NoAvailableComponentVersionException(
                            "Device is configured to run offline and no local component version satisfies the "
                                    + "requirements.", componentName, versionRequirements);
                }
            }
        }

        logger.atInfo().setEventType("resolve-component-version-end").kv("ResolvedComponent", resolvedComponentId)
                .log("Resolved component version.");

        return getComponentMetadata(resolvedComponentId);
    }

    private void removeRecipeDigestIfExists(ComponentIdentifier componentIdentifier) {
        // clean up digest from store
        Topic digestTopic = kernel.getMain().getRuntimeConfig()
                .find(Kernel.SERVICE_DIGEST_TOPIC_KEY, componentIdentifier.toString());
        if (digestTopic != null) {
            digestTopic.remove();
            logger.atDebug().kv(COMPONENT_STR, componentIdentifier).log("Remove digest from store");
        }
    }

    @SuppressWarnings({"PMD.AvoidCatchingGenericException", "PMD.AvoidRethrowingException", "PMD.NullAssignment",
            "PMD.AvoidInstanceofChecksInCatchClause", "PMD.PreserveStackTrace"})
    private ComponentIdentifier negotiateVersionWithCloud(String componentName,
            Map<String, Requirement> versionRequirements,
            ComponentIdentifier localCandidate)
            throws PackagingException, InterruptedException {

        // Special handling for Nucleus component - skip download if same version
        if (DEFAULT_NUCLEUS_COMPONENT_NAME.equals(componentName) && localCandidate != null) {
            String currentNucleusVersion = deviceConfiguration.getNucleusVersion();
            if (localCandidate.getVersion().toString().equals(currentNucleusVersion)) {
                logger.atInfo().kv(COMPONENT_NAME, componentName)
                        .kv("version", currentNucleusVersion)
                        .log("Skipping Nucleus download as the same version is already installed");
                return localCandidate;
            }
        }

        ResolvedComponentVersion resolvedComponentVersion;
        if (localCandidate == null) {
            try {
                resolvedComponentVersion = RetryUtils.runWithRetry(clientExceptionRetryConfig,
                        () -> componentServiceHelper.resolveComponentVersion(componentName, null, versionRequirements),
                        "resolve-component-version", logger);

                VendorGuidance vendorGuidance = resolvedComponentVersion.vendorGuidance();
                if (VendorGuidance.DISCONTINUED.equals(vendorGuidance)) {
                    logger.atWarn().kv(COMPONENT_NAME, componentName)
                            .kv("componentVersion", resolvedComponentVersion.componentVersion())
                            .kv("versionRequirements", versionRequirements).log("This component version has been"
                            + " discontinued by its publisher. You can deploy this component version, but we"
                            + " recommend that you use a different version of this component");
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (NoAvailableComponentVersionException e) {
                // Don't bother logging the full stacktrace when it is NoAvailableComponentVersionException since we
                // know the reason for that error
                logger.atError().kv(COMPONENT_NAME, componentName).kv("versionRequirement", versionRequirements)
                        .log("Failed to negotiate version with cloud and no local version to fall back to");

                // If it is NoAvailableComponentVersionException then we do not need to set the cause, because we
                // know what the cause is.
                throw new NoAvailableComponentVersionException(VERSION_NOT_FOUND_FAILURE_MESSAGE, componentName,
                        versionRequirements);
            } catch (GreengrassV2DataException e) {
                if (e.statusCode() == HttpStatusCode.FORBIDDEN) {
                    throw new PackagingException("Access denied when calling ResolveComponentCandidates. Ensure "
                            + "certificate policy grants greengrass:ResolveComponentCandidates", e)
                            .withErrorContext(e, DeploymentErrorCode.RESOLVE_COMPONENT_CANDIDATES_ACCESS_DENIED);
                }
                throw e;
            } catch (Exception e) {
                throw new PackagingException("An error occurred while negotiating component version with cloud", e);
            }
        } else {
            try {
                resolvedComponentVersion = componentServiceHelper
                        .resolveComponentVersion(componentName, localCandidate.getVersion(), versionRequirements);
            } catch (Exception e) {
                // Don't bother logging the full stacktrace when it is NoAvailableComponentVersionException since we
                // know the reason for that error
                logger.atInfo().setCause(e instanceof NoAvailableComponentVersionException ? null : e)
                        .kv(COMPONENT_NAME, componentName)
                        .kv("versionRequirement", versionRequirements).kv("localVersion", localCandidate)
                        .log("Failed to negotiate version with cloud and fall back to use the local version");
                return localCandidate;
            }
        }

        ComponentIdentifier resolvedComponentId = new ComponentIdentifier(resolvedComponentVersion.componentName(),
                new Semver(resolvedComponentVersion.componentVersion()));
        String downloadedRecipeContent =
                StandardCharsets.UTF_8.decode(resolvedComponentVersion.recipe().asByteBuffer()).toString();
        com.amazon.aws.iot.greengrass.component.common.ComponentRecipe cloudResolvedRecipe =
                RecipeLoader.parseRecipe(downloadedRecipeContent, RecipeLoader.RecipeFormat.JSON); // cloud sends JSON

        // Persist the recipe
        String savedRecipeContent = componentStore.saveComponentRecipe(cloudResolvedRecipe);

        // Since plugin runs in the same JVM as Nucleus does, we need to calculate the digest for its recipe and
        // persist it, so that we can use it to detect and prevent a tampered plugin (recipe) gets loaded
        storeRecipeDigestInConfigStoreForPlugin(cloudResolvedRecipe, savedRecipeContent);

        // Save the arn to the recipe meta data file
        componentStore.saveRecipeMetadata(resolvedComponentId, new RecipeMetadata(resolvedComponentVersion.arn()));

        return resolvedComponentId;
    }


    private void storeRecipeDigestInConfigStoreForPlugin(
            com.amazon.aws.iot.greengrass.component.common.ComponentRecipe componentRecipe, String recipeContent)
            throws HashingAlgorithmUnavailableException {
        ComponentIdentifier componentIdentifier =
                new ComponentIdentifier(componentRecipe.getComponentName(), componentRecipe.getComponentVersion());
        if (componentRecipe.getComponentType() != ComponentType.PLUGIN) {
            logger.atDebug().kv(COMPONENT_STR, componentIdentifier)
                    .log("Skip storing digest as component is not plugin");
            return;
        }
        try {
            String digest = Digest.calculate(recipeContent);
            kernel.getMain().getRuntimeConfig().lookup(Kernel.SERVICE_DIGEST_TOPIC_KEY, componentIdentifier.toString())
                    .withValue(digest);
            logger.atDebug().kv(COMPONENT_STR, componentIdentifier).kv("digest", digest).log("Saved plugin digest");
        } catch (NoSuchAlgorithmException e) {
            // This should never happen as SHA-256 is mandatory for every default JVM provider
            throw new HashingAlgorithmUnavailableException("No security provider found for message digest", e);
        }
    }

    /**
     * Un-archives the artifacts for the current Nucleus version package.
     *
     * @return list of un-archived paths
     * @throws PackageLoadingException when unable to load current Nucleus
     */
    public List<Path> unArchiveCurrentNucleusVersionArtifacts() throws PackageLoadingException {
        String currentNucleusVersion = deviceConfiguration.getNucleusVersion();
        ComponentIdentifier nucleusComponentIdentifier =
                new ComponentIdentifier(DEFAULT_NUCLEUS_COMPONENT_NAME, new Semver(currentNucleusVersion));
        List<File> nucleusArtifactFileNames =
                componentStore.getArtifactFiles(nucleusComponentIdentifier, artifactDownloaderFactory);
        return nucleusArtifactFileNames.stream()
                .map(file -> {
                    try {
                        Path unarchivePath =
                                nucleusPaths.unarchiveArtifactPath(nucleusComponentIdentifier, getFileName(file));
                        /*
                        Using a hard-coded ZIP un-archiver as today this code path is only used to un-archive a Nucleus
                        .zip artifact.
                         */
                        unarchiver.unarchive(Unarchive.ZIP, file, unarchivePath);
                        return unarchivePath;
                    } catch (IOException e) {
                        logger.atDebug().setCause(e).kv("comp-id", nucleusComponentIdentifier)
                                .log("Could not un-archive Nucleus artifact");
                        return null;
                    }
                }).filter(Objects::nonNull).collect(Collectors.toList());
    }

    private Optional<ComponentIdentifier> findBestCandidateLocally(String componentName,
                                                                   Map<String, Requirement> versionRequirements)
            throws PackagingException {
        logger.atDebug().kv("ComponentName", componentName).kv("VersionRequirements", versionRequirements)
                .log("Searching for best candidate locally on the device.");

        Requirement req = mergeVersionRequirements(versionRequirements);

        Optional<ComponentIdentifier> optionalActiveComponentId = findActiveAndSatisfiedComponent(componentName, req);

        // use active one if compatible, otherwise check local available ones
        if (optionalActiveComponentId.isPresent()) {
            logger.atInfo().kv("ComponentIdentifier", optionalActiveComponentId.get())
                    .log("Found running component which meets the requirement and use it.");
            return optionalActiveComponentId;

        } else {
            logger.atInfo()
                    .log("No running component satisfies the requirement. Searching in the local component store.");
            return componentStore.findBestMatchAvailableComponent(componentName, req);
        }
    }

    private Requirement mergeVersionRequirements(Map<String, Requirement> versionRequirements) {
        return Requirement.buildNPM(
                versionRequirements.values().stream().map(Requirement::toString).collect(Collectors.joining(" ")));
    }

    private ComponentMetadata getComponentMetadata(ComponentIdentifier componentIdentifier) throws PackagingException {
        // If the component is builtin, then we won't be able to get the metadata from the filesystem,
        // so in that case we will try getting it from builtin. If that fails too, then we just rethrow.
        try {
            return componentStore.getPackageMetadata(componentIdentifier);
        } catch (PackagingException e) {
            ComponentMetadata md =
                    getBuiltinComponentMetadata(componentIdentifier.getName(), componentIdentifier.getVersion());
            if (md != null) {
                return md;
            }
            throw e;
        }
    }

    /**
     * Make sure all the specified packages exist in the package cache. Download them from remote repository if they
     * don't exist.
     *
     * @param pkgIds a list of packages.
     * @return a future to notify once this is finished.
     */
    public Future<Void> preparePackages(List<ComponentIdentifier> pkgIds) {
        return executorService.submit(() -> {
            List<ArtifactDownloadManager.ArtifactDownloadTask> downloadTasks = new ArrayList<>();
            for (ComponentIdentifier componentIdentifier : pkgIds) {
                downloadTasks.addAll(buildDownloadTasksForComponent(componentIdentifier));
            }
            try {
                artifactDownloadManager.invokeDownloadTasks(downloadTasks);
            } catch (ExecutionException e) {
                // invokeDownloadTasks surfaces a failed download wrapped in an ExecutionException (from its
                // internal download pool's Future.get()). Unwrap it once so this task's own Future wraps the
                // original exception a single time -- otherwise the caller (DefaultDeploymentTask), which
                // unwraps exactly one level, would see a nested ExecutionException and report a doubled,
                // class-name-leaking failureCause to the customer. The cause can be an Error (FutureTask captures any
                // Throwable), which must not be lost to a ClassCastException.
                Throwable cause = e.getCause();
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw (Exception) cause;
            }
            return null;
        });
    }

    /**
     * Build the download tasks for a single component: one task per artifact, with the component's artifact
     * directory resolved once, sequentially, before any of its artifacts are handed off for download.
     *
     * @param componentIdentifier the component whose artifacts should be prepared for download
     * @return the list of download tasks for this component's artifacts (empty if the component has none)
     * @throws PackageLoadingException     when unable to access the package store
     * @throws InvalidArtifactUriException when an artifact's URI cannot be resolved to a downloader
     */
    private List<ArtifactDownloadManager.ArtifactDownloadTask> buildDownloadTasksForComponent(
            ComponentIdentifier componentIdentifier)
            throws PackageLoadingException, InvalidArtifactUriException {
        ComponentRecipe pkg = componentStore.getPackageRecipe(componentIdentifier);
        List<ComponentArtifact> artifacts = pkg.getArtifacts();
        if (Utils.isEmpty(artifacts)) {
            if (DEFAULT_NUCLEUS_COMPONENT_NAME.equals(componentIdentifier.getName())) {
                logger.atDebug().kv(PACKAGE_IDENTIFIER, componentIdentifier).log("Skipping Nucleus artifact"
                        + " download as version to be deployed is already running");
            } else {
                logger.atWarn().kv(PACKAGE_IDENTIFIER, componentIdentifier)
                        .log("Artifact list was null, expected non-null and non-empty");
            }
            return Collections.emptyList();
        }
        Path packageArtifactDirectory = componentStore.resolveArtifactDirectoryPath(componentIdentifier);

        logger.atDebug().setEventType("downloading-package-artifacts")
                .addKeyValue(PACKAGE_IDENTIFIER, componentIdentifier).log();

        List<ArtifactDownloadManager.ArtifactDownloadTask> downloadTasks = new ArrayList<>();
        for (ComponentArtifact artifact : artifacts) {
            ArtifactDownloader downloader = artifactDownloaderFactory
                    .getArtifactDownloader(componentIdentifier, artifact, packageArtifactDirectory);
            downloadTasks.add(
                    new ArtifactDownloadManager.ArtifactDownloadTask(componentIdentifier, downloader, artifact));
        }
        return downloadTasks;
    }

    /**
     * Check if all plugins that are required to execute pre-merge steps for other components are included
     * in the deployment.
     *
     * @param componentIds deployment dependency closure
     * @throws MissingRequiredComponentsException when any required plugins are not included
     * @throws PackageLoadingException            when other errors occur
     */
    public void checkPreparePackagesPrerequisites(List<ComponentIdentifier> componentIds)
            throws MissingRequiredComponentsException, PackageLoadingException {
        for (ComponentIdentifier componentId : componentIds) {
            Optional<ComponentRecipe> recipeOption = componentStore.findPackageRecipe(componentId);
            if (!recipeOption.isPresent()) {
                throw new PackageLoadingException(
                        String.format("Unexpected error - cannot find recipe for a component to be prepared - %s",
                                componentId), DeploymentErrorCode.LOCAL_RECIPE_NOT_FOUND);
            }
            artifactDownloaderFactory
                    .checkDownloadPrerequisites(recipeOption.get().getArtifacts(), componentId, componentIds);
        }
    }

    /**
     * Delete stale versions from local store. It's best effort and all the errors are logged.
     */
    public void cleanupStaleVersions() {
        cleanupStaleVersions(true, null);
    }


    /**
     * Delete stale versions from local store with deployment context. It's best
     * effort and all the errors are logged.
     *
     * @param isDeploymentAborted the result of the deployment, true of deployment is abnormal and aborted
     * @param currentDeploymentVersions map of component names to their versions in the last tried deployment
     */
    public void cleanupStaleVersions(final boolean isDeploymentAborted, Map<String, String> currentDeploymentVersions) {
        cleanupStaleVersions(isDeploymentAborted, currentDeploymentVersions, Collections.emptyMap());
    }

    /**
     * Delete stale versions from local store with deployment context, keeping the versions the deployment's rollback
     * snapshot names while the deployment has not succeeded. It's best effort and all the errors are logged.
     *
     * @param isDeploymentAborted       the result of the deployment, true of deployment is abnormal and aborted
     * @param currentDeploymentVersions map of component names to their versions in the last tried deployment
     * @param rollbackBaselineVersions  versions, by component, that the device may still be returned to
     */
    public void cleanupStaleVersions(final boolean isDeploymentAborted, Map<String, String> currentDeploymentVersions,
                                     Map<String, Set<String>> rollbackBaselineVersions) {
        logger.atDebug("cleanup-stale-versions-start").log();
        Map<String, Set<String>> versionsToKeep = getVersionsToKeep(isDeploymentAborted, currentDeploymentVersions,
                rollbackBaselineVersions);
        Map<String, Set<String>> versionsToRemove = componentStore.listAvailableComponentVersions();
        boolean interrupted = false;
        // remove all local versions that does not exist in versionsToKeep
        sweep:
        for (Map.Entry<String, Set<String>> localVersions : versionsToRemove.entrySet()) {
            String compName = localVersions.getKey();
            Set<String> removeVersions = new HashSet<>(localVersions.getValue());
            if (versionsToKeep.containsKey(compName)) {
                removeVersions.removeAll(versionsToKeep.get(compName));
            }
            for (String compVersion : removeVersions) {
                if (Thread.currentThread().isInterrupted()) {
                    // An interrupt arriving mid-sweep stops it between deletions, so nothing further is
                    // removed. It does not cover a cancel delivered through a blocking call, which clears
                    // the flag before the caller reaches cleanup.
                    logger.atInfo("cleanup-stale-versions-interrupted")
                            .log("Stopping stale version cleanup; thread was interrupted");
                    interrupted = true;
                    break sweep;
                }
                try {
                    ComponentIdentifier identifier = new ComponentIdentifier(compName, new Semver(compVersion));
                    removeRecipeDigestIfExists(identifier);
                    componentStore.deleteComponent(identifier, artifactDownloaderFactory);
                } catch (SemverException | PackageLoadingException | InvalidArtifactUriException e) {
                    // Log a warn here. This shouldn't cause a deployment to fail.
                    logger.atWarn().kv(COMPONENT_NAME, compName).kv("version", compVersion).setCause(e)
                            .log("Failed to clean up component");
                }
            }
        }
        // Break out rather than return, so the sweep always logs a finish to pair with the start above.
        logger.atDebug("cleanup-stale-versions-finish").kv("interrupted", interrupted).log();
    }

    /**
     * Query service config to obtain non-stale versions of components which should not be cleaned up.
     *
     * @return mapping from component name string to collection of non-stale version strings
     */
    public Map<String, Set<String>> getVersionsToKeep() {
        return getVersionsToKeep(true, null);
    }


    /**
     * Query service config to obtain non-stale versions of components which should
     * not be cleaned up.
     *
     * @param isDeploymentAborted the result of the deployment, true of deployment is abnormal and aborted
     * @param currentDeploymentVersions map of component names to their versions in the last tried deployment
     * @return mapping from component name string to collection of non-stale version
     *         strings
     */
    public Map<String, Set<String>> getVersionsToKeep(final boolean isDeploymentAborted,
                                                      Map<String, String> currentDeploymentVersions) {
        return getVersionsToKeep(isDeploymentAborted, currentDeploymentVersions, Collections.emptyMap());
    }

    /**
     * Query service config to obtain non-stale versions of components which should not be cleaned up, plus the
     * versions a not-yet-successful deployment's rollback snapshot names.
     *
     * @param isDeploymentAborted       the result of the deployment, true of deployment is abnormal and aborted
     * @param currentDeploymentVersions map of component names to their versions in the last tried deployment
     * @param rollbackBaselineVersions  versions, by component, that the device may still be returned to
     * @return mapping from component name string to collection of non-stale version strings
     */
    public Map<String, Set<String>> getVersionsToKeep(final boolean isDeploymentAborted,
                                                      Map<String, String> currentDeploymentVersions,
                                                      Map<String, Set<String>> rollbackBaselineVersions) {
        Map<String, Set<String>> result = new HashMap<>();
        for (GreengrassService service : kernel.orderedDependencies()) {
            Set<String> nonStaleVersions = new HashSet<>();
            Topic versionTopic = service.getServiceConfig().find(VERSION_CONFIG_KEY);
            Topic prevVersionTopic = service.getServiceConfig().find(PREV_VERSION_CONFIG_KEY);

            // always keep last 2 successful deployment
            if (versionTopic != null) {
                String version = (String) versionTopic.getOnce();
                nonStaleVersions.add(version);
            }
            if (prevVersionTopic != null) {
                String version = (String) prevVersionTopic.getOnce();
                nonStaleVersions.add(version);
            }
            result.put(service.getName(), nonStaleVersions);
        }

        //if not successful or we got a null deployment result, and we have reference to the previous versions.
        if (isDeploymentAborted && currentDeploymentVersions != null) {
            for (Map.Entry<String, String> entry : currentDeploymentVersions.entrySet()) {
                String componentName = entry.getKey();
                String currentVersion = entry.getValue();
                result.computeIfAbsent(componentName, k -> new HashSet<>()).add(currentVersion);
                logger.atDebug()
                        .kv("ComponentName", componentName)
                        .kv("CurrentVersions", currentVersion)
                        .log("Current component version: ", componentName, currentVersion);
            }
        }
        // Until a deployment succeeds, what its rollback snapshot names is what the device may be returned to, even
        // when live configuration no longer names those versions.
        if (isDeploymentAborted && rollbackBaselineVersions != null) {
            rollbackBaselineVersions.forEach((componentName, versions) -> {
                result.computeIfAbsent(componentName, k -> new HashSet<>()).addAll(versions);
                logger.atDebug().kv("ComponentName", componentName).kv("RollbackBaselineVersions", versions)
                        .log("Keeping the versions the rollback snapshot names");
            });
        }
        return result;
    }

    /**
     * Find the active version for a package.
     *
     * @param packageName the package name
     * @return Optional of version; Empty if no active version for this package found.
     */
    private Optional<Semver> findActiveVersion(final String packageName) {
        if (kernel.findServiceTopic(packageName) == null) {
            return Optional.empty();
        }

        try {
            GreengrassService service = kernel.locate(packageName);
            return Optional.ofNullable(getPackageVersionFromService(service));
        } catch (ServiceLoadException e) {
            logger.atDebug().addKeyValue(PACKAGE_NAME_KEY, packageName)
                    .log("Didn't find an active service for this package running in the Nucleus.");
            return Optional.empty();
        }
    }

    /**
     * Get the package version from the active Greengrass service.
     *
     * @param service the active Greengrass service
     * @return the package version from the active Greengrass service
     */
    Semver getPackageVersionFromService(final GreengrassService service) {
        Topic versionTopic = service.getServiceConfig().findLeafChild(VERSION_CONFIG_KEY);

        if (versionTopic == null) {
            return null;
        }

        return new Semver(Coerce.toString(versionTopic));
    }

    private Optional<ComponentIdentifier> findActiveAndSatisfiedComponent(String componentName,
                                                                          Requirement requirement) {
        Optional<Semver> activeVersionOptional = findActiveVersion(componentName);

        return activeVersionOptional.filter(requirement::isSatisfiedBy)
                .map(version -> new ComponentIdentifier(componentName, version));
    }

    @Nullable
    private ComponentMetadata getBuiltinComponentMetadata(String packageName, Semver activeVersion) {
        try {
            GreengrassService service = kernel.locate(packageName);
            if (!service.isBuiltin()) {
                return null;
            }

            Map<String, String> deps = new HashMap<>();
            service.forAllDependencies(d -> deps.put(d.getServiceName(), ANY_VERSION));

            return new ComponentMetadata(new ComponentIdentifier(packageName, activeVersion), deps);
        } catch (ServiceLoadException e) {
            return null;
        }
    }

    private String getFileName(File f) {
        String fileName = f.getName();
        if (fileName.indexOf('.') > 0) {
            return fileName.substring(0, fileName.lastIndexOf('.'));
        } else {
            return fileName;
        }
    }
}
