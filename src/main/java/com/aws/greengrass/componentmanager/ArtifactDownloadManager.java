/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.componentmanager;

import com.amazon.aws.iot.greengrass.component.common.Unarchive;
import com.aws.greengrass.componentmanager.builtins.ArtifactDownloader;
import com.aws.greengrass.componentmanager.exceptions.PackageDownloadException;
import com.aws.greengrass.componentmanager.exceptions.PackageLoadingException;
import com.aws.greengrass.componentmanager.exceptions.SizeLimitException;
import com.aws.greengrass.componentmanager.models.ComponentArtifact;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.deployment.errorcode.DeploymentErrorCode;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.util.Coerce;
import com.aws.greengrass.util.NucleusPaths;
import com.aws.greengrass.util.Permissions;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import javax.inject.Inject;

import static com.aws.greengrass.componentmanager.builtins.ArtifactDownloader.ARTIFACT_URI_LOG_KEY;
import static com.aws.greengrass.componentmanager.builtins.ArtifactDownloader.COMPONENT_IDENTIFIER_LOG_KEY;

/**
 * Downloads artifacts for a batch of components, honoring the configured parallelism
 * (device configuration key {@code maxParallelDownloads}, default 1). All download tasks are
 * invoked against a shared, global pool -- concurrency is not scoped per-component. If any one
 * download task fails, every other in-flight or queued download task is cancelled immediately,
 * preserving today's all-or-nothing deployment failure semantics.
 */
public class ArtifactDownloadManager {
    private static final Logger logger = LogManager.getLogger(ArtifactDownloadManager.class);

    private final ComponentStore componentStore;
    private final DeviceConfiguration deviceConfiguration;
    private final NucleusPaths nucleusPaths;
    private final Unarchiver unarchiver;

    /**
     * Constructor.
     *
     * @param componentStore      component store used for disk-space checks and artifact directory resolution
     * @param deviceConfiguration device configuration, providing the configured download parallelism
     * @param nucleusPaths        nucleus paths, used to resolve unarchive destination paths
     * @param unarchiver          unarchiver used to expand downloaded artifacts that require it
     */
    @Inject
    public ArtifactDownloadManager(ComponentStore componentStore, DeviceConfiguration deviceConfiguration,
                                    NucleusPaths nucleusPaths, Unarchiver unarchiver) {
        this.componentStore = componentStore;
        this.deviceConfiguration = deviceConfiguration;
        this.nucleusPaths = nucleusPaths;
        this.unarchiver = unarchiver;
    }

    private int getMaxParallelDownloads() {
        Topic topic = deviceConfiguration.getMaxParallelDownloads();
        // A mocked DeviceConfiguration in tests can return null here; fall back to today's sequential default.
        int maxParallelDownloads = topic == null ? 1 : Coerce.toInt(topic);
        // Coerce.toInt yields 0 for non-numeric/false values and passes negatives through; a value <= 0 would
        // make newFixedThreadPool throw, so fall back to the sequential default of 1.
        if (maxParallelDownloads < 1) {
            logger.atDebug().kv("configuredMaxParallelDownloads", maxParallelDownloads)
                    .log("maxParallelDownloads must be >= 1; using 1");
            maxParallelDownloads = 1;
        }
        return maxParallelDownloads;
    }

    /**
     * Invoke every given download task, honoring the configured parallelism, cancelling every other
     * in-flight/queued task as soon as any one fails. If interrupted, cancels everything, restores the
     * thread's interrupt status, and returns -- the caller is always the origin of an interrupt here,
     * so nothing new needs to be reported back via an exception.
     *
     * @param downloadTasks each unit of work: which component, which downloader, which artifact metadata
     * @throws SizeLimitException        if the aggregate download would exceed the configured component store size,
     *                                    or if usable disk space is critically low
     * @throws ExecutionException        wrapping whatever a failed download task threw; caller decides how to
     *                                    handle it
     * @throws PackageLoadingException   if unable to access the package store while checking its size
     * @throws PackageDownloadException  if unable to determine an artifact's download size while checking the
     *                                   aggregate download size
     * @throws InterruptedException      if interrupted (e.g. deployment cancellation/shutdown) while checking the
     *                                   aggregate download size or waiting for downloads; propagated so the caller
     *                                   treats the deployment as cancelled rather than as successfully prepared
     */
    public void invokeDownloadTasks(List<ArtifactDownloadTask> downloadTasks)
            throws SizeLimitException, ExecutionException, PackageLoadingException, PackageDownloadException,
            InterruptedException {
        if (downloadTasks.isEmpty()) {
            logger.atDebug().log("No artifacts to download");
            return;
        }
        AtomicLong remainingStoreBytes = new AtomicLong(getRemainingStoreBytesAfterDownloads(downloadTasks));

        int poolSize = getMaxParallelDownloads();
        logger.atInfo().kv("numberOfArtifacts", downloadTasks.size()).kv("maxParallelDownloads", poolSize)
                .kv("artifactUris", downloadTasks.stream().map(t -> t.artifact.getArtifactUri().toString())
                        .collect(Collectors.toList()))
                .log("Starting artifact downloads");
        ExecutorService downloadPool = Executors.newFixedThreadPool(poolSize);
        try {
            CompletionService<Void> completionService = new ExecutorCompletionService<>(downloadPool);
            Map<Future<Void>, ArtifactDownloadTask> submittedFutures = new HashMap<>();
            for (ArtifactDownloadTask downloadTask : downloadTasks) {
                submittedFutures.put(
                        completionService.submit(() -> invokeDownloadTask(downloadTask, remainingStoreBytes)),
                        downloadTask);
            }

            try {
                int downloadsNotFinished = downloadTasks.size();
                while (downloadsNotFinished > 0) {
                    Future<Void> finishedDownload = completionService.take();
                    try {
                        finishedDownload.get();
                    } catch (ExecutionException e) {
                        ArtifactDownloadTask failedTask = submittedFutures.get(finishedDownload);
                        logger.atInfo().kv(ARTIFACT_URI_LOG_KEY, failedTask.artifact.getArtifactUri())
                                .kv(COMPONENT_IDENTIFIER_LOG_KEY, failedTask.componentIdentifier.getName())
                                .log("An artifact download failed; cancelling all other in-flight and queued "
                                        + "downloads");
                        throw e;
                    }
                    downloadsNotFinished--;
                }
            } catch (ExecutionException | InterruptedException e) {
                // Either a download failed (ExecutionException) or an external interrupt (deployment
                // cancellation/shutdown) reached us mid-download. Cancel every in-flight/queued download and
                // rethrow so the caller's Future completes exceptionally and the deployment is treated as
                // failed/cancelled -- rather than returning normally and letting the deployment proceed as if
                // artifacts were successfully prepared. The caller (DefaultDeploymentTask) logs the cause, so
                // no log here.
                submittedFutures.keySet().forEach(download -> download.cancel(true));
                throw e;
            }
        } finally {
            downloadPool.shutdownNow();
        }
        logger.atInfo().log("Finished artifact downloads");
    }

    private List<ArtifactDownloader> collectDownloadersNeedingSizeCheck(List<ArtifactDownloadTask> downloadTasks)
            throws PackageDownloadException {
        List<ArtifactDownloader> downloadersNeedingSizeCheck = new ArrayList<>();
        for (ArtifactDownloadTask downloadTask : downloadTasks) {
            ArtifactDownloader downloader = downloadTask.downloader;
            if (!downloader.checkComponentStoreSize() || isAlreadyDownloaded(downloadTask)) {
                continue;
            }
            Optional<String> errorMsg = downloader.checkDownloadable();
            if (errorMsg.isPresent()) {
                throw new PackageDownloadException(
                        String.format("Download required for artifact %s but device configs are invalid: %s",
                                downloadTask.artifact.getArtifactUri(), errorMsg.get()),
                        DeploymentErrorCode.DEVICE_CONFIG_NOT_VALID_FOR_ARTIFACT_DOWNLOAD);
            }
            downloadersNeedingSizeCheck.add(downloader);
        }
        return downloadersNeedingSizeCheck;
    }

    private boolean isAlreadyDownloaded(ArtifactDownloadTask downloadTask) throws PackageDownloadException {
        if (downloadTask.alreadyDownloaded == null) {
            downloadTask.alreadyDownloaded = !downloadTask.downloader.downloadRequired();
        }
        return downloadTask.alreadyDownloaded;
    }

    // Checks that all downloads fit in the component store and returns the bytes left after them, which unarchiving
    // may then use. Walking the store is skipped when nothing will be downloaded or unarchived into it.
    private long getRemainingStoreBytesAfterDownloads(List<ArtifactDownloadTask> downloadTasks)
            throws PackageDownloadException, InterruptedException, PackageLoadingException {
        List<ArtifactDownloader> downloadersNeedingSizeCheck = collectDownloadersNeedingSizeCheck(downloadTasks);
        long remainingStoreBytes = Long.MAX_VALUE;
        if (!downloadersNeedingSizeCheck.isEmpty()
                || downloadTasks.stream().anyMatch(ArtifactDownloadManager::needsUnarchive)) {
            long totalDownloadSize = 0;
            for (ArtifactDownloader downloader : downloadersNeedingSizeCheck) {
                totalDownloadSize += downloader.getDownloadSize();
            }
            long storeContentSize = componentStore.getContentSize();
            long configuredMaxSize = Coerce.toLong(deviceConfiguration.getComponentStoreMaxSizeBytes());
            if (storeContentSize + totalDownloadSize > configuredMaxSize) {
                throw new SizeLimitException(String.format(
                        "Component store size limit reached: %d bytes existing, %d bytes needed"
                                + ", %d bytes maximum allowed total", storeContentSize, totalDownloadSize,
                        configuredMaxSize));
            }
            remainingStoreBytes = configuredMaxSize - storeContentSize - totalDownloadSize;
        }
        return remainingStoreBytes;
    }

    private static boolean needsUnarchive(ArtifactDownloadTask downloadTask) {
        Unarchive unarchive = downloadTask.artifact.getUnarchive();
        return downloadTask.downloader.canUnarchiveArtifact() && unarchive != null && unarchive != Unarchive.NONE;
    }

    // Atomically takes bytes from the component store space shared by all download tasks of this invocation, so
    // concurrent unarchives can never together use more than what is left in the component store
    private static boolean tryReserveStoreBytes(AtomicLong remainingStoreBytes, long bytesNeeded) {
        long bytesLeft = remainingStoreBytes.get();
        while (bytesLeft >= bytesNeeded && !remainingStoreBytes.compareAndSet(bytesLeft, bytesLeft - bytesNeeded)) {
            bytesLeft = remainingStoreBytes.get();
        }
        return bytesLeft >= bytesNeeded;
    }

    private Void invokeDownloadTask(ArtifactDownloadTask downloadTask, AtomicLong remainingStoreBytes)
            throws PackageDownloadException, InterruptedException, PackageLoadingException {
        ArtifactDownloader downloader = downloadTask.downloader;
        ComponentArtifact artifact = downloadTask.artifact;
        ComponentIdentifier componentIdentifier = downloadTask.componentIdentifier;
        logger.atDebug().kv(ARTIFACT_URI_LOG_KEY, artifact.getArtifactUri())
                .kv(COMPONENT_IDENTIFIER_LOG_KEY, componentIdentifier.getName())
                .log("Invoking download task for artifact");

        if (!isAlreadyDownloaded(downloadTask)) {
            Optional<String> errorMsg = downloader.checkDownloadable();
            if (errorMsg.isPresent()) {
                throw new PackageDownloadException(
                        String.format("Download required for artifact %s but device configs are invalid: %s",
                                artifact.getArtifactUri(), errorMsg.get()),
                        DeploymentErrorCode.DEVICE_CONFIG_NOT_VALID_FOR_ARTIFACT_DOWNLOAD);
            }
            if (componentStore.isDiskSpaceCritical()) {
                throw new SizeLimitException("Disk space critical, minimum allowed not met");
            }
            try {
                downloader.download();
            } catch (IOException e) {
                throw new PackageDownloadException(
                        String.format("Failed to download component %s artifact %s", componentIdentifier, artifact),
                        e);
            }
        }
        setArtifactPermissionsIfNeeded(downloadTask);
        unarchiveIfNeeded(downloadTask, remainingStoreBytes);
        logger.atDebug().kv(ARTIFACT_URI_LOG_KEY, artifact.getArtifactUri())
                .kv(COMPONENT_IDENTIFIER_LOG_KEY, componentIdentifier.getName())
                .log("Finished download task for artifact");
        return null;
    }

    private void setArtifactPermissionsIfNeeded(ArtifactDownloadTask downloadTask) throws PackageDownloadException {
        ArtifactDownloader downloader = downloadTask.downloader;
        ComponentArtifact artifact = downloadTask.artifact;
        if (downloader.canSetFilePermissions()) {
            File artifactFile = downloader.getArtifactFile();
            if (artifactFile != null) {
                logger.atDebug().kv(ARTIFACT_URI_LOG_KEY, artifact.getArtifactUri())
                        .log("Setting artifact file permissions");
                try {
                    Permissions.setArtifactPermission(artifactFile.toPath(),
                            artifact.getPermission().toFileSystemPermission());
                } catch (IOException e) {
                    throw new PackageDownloadException(
                            String.format("Failed to change permissions of component %s artifact %s",
                                    downloadTask.componentIdentifier, artifact), e)
                            .withErrorContext(e, DeploymentErrorCode.SET_PERMISSION_ERROR);
                }
            }
        }
    }

    private void unarchiveIfNeeded(ArtifactDownloadTask downloadTask, AtomicLong remainingStoreBytes)
            throws PackageDownloadException {
        ArtifactDownloader downloader = downloadTask.downloader;
        if (!downloader.canUnarchiveArtifact()) {
            return;
        }
        ComponentArtifact artifact = downloadTask.artifact;
        Unarchive unarchive = artifact.getUnarchive();
        if (unarchive == null) {
            unarchive = Unarchive.NONE;
        }
        File artifactFile = downloader.getArtifactFile();
        if (artifactFile == null || unarchive.equals(Unarchive.NONE)) {
            return;
        }
        ComponentIdentifier componentIdentifier = downloadTask.componentIdentifier;
        try {
            Path unarchivePath = nucleusPaths.unarchiveArtifactPath(componentIdentifier, getFileName(artifactFile));
            long unarchivedBytesNeeded = unarchiver.getBytesToUnarchive(unarchive, artifactFile, unarchivePath);
            if (!tryReserveStoreBytes(remainingStoreBytes, unarchivedBytesNeeded)) {
                throw new SizeLimitException(String.format(
                        "Component store size limit reached: unarchiving artifact %s needs %d bytes, %d bytes left",
                        artifact.getArtifactUri(), unarchivedBytesNeeded, remainingStoreBytes.get()));
            }
            logger.atDebug().kv(ARTIFACT_URI_LOG_KEY, artifact.getArtifactUri()).kv("unarchiveType", unarchive)
                    .log("Unarchiving artifact");
            unarchiver.unarchive(unarchive, artifactFile, unarchivePath);
            if (downloader.canSetFilePermissions()) {
                try {
                    Permissions.setArtifactPermission(unarchivePath,
                            artifact.getPermission().toFileSystemPermission());
                } catch (IOException e) {
                    throw new PackageDownloadException(
                            String.format("Failed to change permissions of component %s artifact %s",
                                    componentIdentifier, artifact), e)
                            .withErrorContext(e, DeploymentErrorCode.SET_PERMISSION_ERROR);
                }
            }
        } catch (IOException e) {
            throw new PackageDownloadException(
                    String.format("Failed to unarchive component %s artifact %s", componentIdentifier, artifact), e)
                    .withErrorContext(e, DeploymentErrorCode.IO_UNZIP_ERROR);
        }
    }

    private static String getFileName(File f) {
        String fileName = f.getName();
        return fileName.indexOf('.') > 0 ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
    }

    /**
     * One unit of download work: which component the artifact belongs to, the downloader responsible for
     * fetching it, and the artifact's own metadata (permissions, unarchive setting, URI).
     */
    public static final class ArtifactDownloadTask {
        private final ComponentIdentifier componentIdentifier;
        private final ArtifactDownloader downloader;
        private final ComponentArtifact artifact;
        // true if a valid copy of the artifact is already on disk; null until checked
        private Boolean alreadyDownloaded;

        /**
         * Constructor.
         *
         * @param componentIdentifier the component this artifact belongs to
         * @param downloader          the downloader responsible for fetching this artifact
         * @param artifact            this artifact's metadata (URI, permissions, unarchive setting)
         */
        public ArtifactDownloadTask(ComponentIdentifier componentIdentifier, ArtifactDownloader downloader,
                                     ComponentArtifact artifact) {
            this.componentIdentifier = componentIdentifier;
            this.downloader = downloader;
            this.artifact = artifact;
        }
    }
}
