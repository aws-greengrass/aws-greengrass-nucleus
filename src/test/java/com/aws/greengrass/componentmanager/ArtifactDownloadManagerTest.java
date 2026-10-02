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
import com.aws.greengrass.componentmanager.models.Permission;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.NucleusPaths;
import com.vdurmont.semver4j.Semver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.aws.greengrass.deployment.DeviceConfiguration.COMPONENT_STORE_MAX_SIZE_BYTES;
import static com.aws.greengrass.deployment.DeviceConfiguration.COMPONENT_STORE_MAX_SIZE_DEFAULT_BYTES;
import static com.aws.greengrass.deployment.DeviceConfiguration.MAX_PARALLEL_DOWNLOADS_TOPIC;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionOfType;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionUltimateCauseOfType;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith({GGExtension.class, MockitoExtension.class})
class ArtifactDownloadManagerTest {

    @Mock
    private ComponentStore componentStore;
    @Mock
    private DeviceConfiguration deviceConfiguration;
    @Mock
    private NucleusPaths nucleusPaths;
    @Mock
    private Unarchiver unarchiver;
    @Mock
    private ArtifactDownloader artifactDownloader;
    @Mock
    private Context context;

    @TempDir
    Path tempDir;

    private ArtifactDownloadManager artifactDownloadManager;
    private ComponentIdentifier componentIdentifier;

    @BeforeEach
    void beforeEach() throws Exception {
        Topic maxParallelDownloadsTopic = Topic.of(context, MAX_PARALLEL_DOWNLOADS_TOPIC, 1L);
        lenient().when(deviceConfiguration.getMaxParallelDownloads()).thenReturn(maxParallelDownloadsTopic);
        Topic maxSizeTopic = Topic.of(context, COMPONENT_STORE_MAX_SIZE_BYTES, COMPONENT_STORE_MAX_SIZE_DEFAULT_BYTES);
        lenient().when(deviceConfiguration.getComponentStoreMaxSizeBytes()).thenReturn(maxSizeTopic);

        lenient().when(artifactDownloader.downloadRequired()).thenReturn(true);
        lenient().when(artifactDownloader.checkDownloadable()).thenReturn(Optional.empty());
        lenient().when(artifactDownloader.checkComponentStoreSize()).thenReturn(true);
        lenient().when(artifactDownloader.canSetFilePermissions()).thenReturn(true);
        lenient().when(artifactDownloader.canUnarchiveArtifact()).thenReturn(true);
        lenient().when(componentStore.isDiskSpaceCritical()).thenReturn(false);

        componentIdentifier = new ComponentIdentifier("CoolService", new Semver("1.0.0"));
        artifactDownloadManager =
                new ArtifactDownloadManager(componentStore, deviceConfiguration, nucleusPaths, unarchiver);
    }

    private ArtifactDownloadManager.ArtifactDownloadTask newTask(ComponentArtifact artifact) {
        return new ArtifactDownloadManager.ArtifactDownloadTask(componentIdentifier, artifactDownloader, artifact);
    }

    @Test
    void GIVEN_empty_task_list_WHEN_invoke_download_tasks_THEN_do_nothing() throws Exception {
        artifactDownloadManager.invokeDownloadTasks(Collections.emptyList());

        verify(artifactDownloader, never()).download();
        // Returns before the size check and before reading the pool size, so no thread pool is created
        verifyNoInteractions(componentStore, deviceConfiguration);
    }

    @Test
    void GIVEN_artifact_already_downloaded_WHEN_invoke_download_tasks_THEN_do_not_download() throws Exception {
        when(artifactDownloader.downloadRequired()).thenReturn(false);
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        artifactDownloadManager.invokeDownloadTasks(Collections.singletonList(newTask(artifact)));

        verify(artifactDownloader, never()).download();
    }

    @Test
    void GIVEN_artifact_needing_size_check_and_download_WHEN_invoke_download_tasks_THEN_download_required_checked_once()
            throws Exception {
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        artifactDownloadManager.invokeDownloadTasks(Collections.singletonList(newTask(artifact)));

        // downloadRequired() hashes an existing file, so the size check and the download must share one call
        verify(artifactDownloader, times(1)).downloadRequired();
        verify(artifactDownloader, times(1)).download();
    }

    @Test
    void GIVEN_unarchived_size_exceeds_remaining_store_space_WHEN_invoke_download_tasks_THEN_fail_before_unarchive(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, SizeLimitException.class);
        // Max 1000 bytes, 900 in the store and a 50-byte download leave 50 bytes; unarchiving needs 200
        Topic maxSizeTopic = Topic.of(this.context, COMPONENT_STORE_MAX_SIZE_BYTES, 1000L);
        when(deviceConfiguration.getComponentStoreMaxSizeBytes()).thenReturn(maxSizeTopic);
        when(componentStore.getContentSize()).thenReturn(900L);
        when(artifactDownloader.getDownloadSize()).thenReturn(50L);
        when(artifactDownloader.getArtifactFile()).thenReturn(new File("binary1"));
        when(nucleusPaths.unarchiveArtifactPath(any(), any())).thenReturn(tempDir);
        when(unarchiver.getBytesToUnarchive(Unarchive.ZIP, new File("binary1"), tempDir)).thenReturn(200L);
        ComponentArtifact artifact = ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1"))
                .unarchive(Unarchive.ZIP).permission(Permission.builder().build()).build();

        ExecutionException e = assertThrows(ExecutionException.class, () -> artifactDownloadManager
                .invokeDownloadTasks(Collections.singletonList(newTask(artifact))));
        assertThat(e.getCause(), instanceOf(SizeLimitException.class));
        verify(unarchiver, never()).unarchive(any(), any(), any());
    }

    @Test
    void GIVEN_artifact_already_downloaded_WHEN_unarchive_needs_more_than_left_THEN_throws_size_limit_exception(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, SizeLimitException.class);
        // Nothing is downloaded, but unarchiving still writes to the store: 1000 max, 900 used, 200 needed
        when(artifactDownloader.downloadRequired()).thenReturn(false);
        Topic maxSizeTopic = Topic.of(this.context, COMPONENT_STORE_MAX_SIZE_BYTES, 1000L);
        when(deviceConfiguration.getComponentStoreMaxSizeBytes()).thenReturn(maxSizeTopic);
        when(componentStore.getContentSize()).thenReturn(900L);
        when(artifactDownloader.getArtifactFile()).thenReturn(new File("binary1"));
        when(nucleusPaths.unarchiveArtifactPath(any(), any())).thenReturn(tempDir);
        when(unarchiver.getBytesToUnarchive(any(), any(), any())).thenReturn(200L);
        ComponentArtifact artifact = ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1"))
                .unarchive(Unarchive.ZIP).permission(Permission.builder().build()).build();

        ExecutionException e = assertThrows(ExecutionException.class, () -> artifactDownloadManager
                .invokeDownloadTasks(Collections.singletonList(newTask(artifact))));
        assertThat(e.getCause(), instanceOf(SizeLimitException.class));
        verify(artifactDownloader, never()).download();
        verify(unarchiver, never()).unarchive(any(), any(), any());
    }

    @Test
    void GIVEN_artifact_already_downloaded_and_not_archived_WHEN_invoke_download_tasks_THEN_store_not_walked()
            throws Exception {
        when(artifactDownloader.downloadRequired()).thenReturn(false);
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        artifactDownloadManager.invokeDownloadTasks(Collections.singletonList(newTask(artifact)));

        verify(componentStore, never()).getContentSize();
    }

    @Test
    void GIVEN_concurrent_unarchives_exceeding_remaining_store_space_WHEN_invoke_download_tasks_THEN_only_ones_that_fit_unarchive(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, SizeLimitException.class);
        // 1000 bytes left after downloads; three artifacts each need 400 to unarchive, so at most two fit
        Topic maxParallelDownloadsTopic = Topic.of(this.context, MAX_PARALLEL_DOWNLOADS_TOPIC, 3L);
        when(deviceConfiguration.getMaxParallelDownloads()).thenReturn(maxParallelDownloadsTopic);
        Topic maxSizeTopic = Topic.of(this.context, COMPONENT_STORE_MAX_SIZE_BYTES, 1000L);
        when(deviceConfiguration.getComponentStoreMaxSizeBytes()).thenReturn(maxSizeTopic);
        when(componentStore.getContentSize()).thenReturn(0L);
        when(artifactDownloader.getDownloadSize()).thenReturn(0L);
        when(artifactDownloader.getArtifactFile()).thenReturn(new File("binary1"));
        when(nucleusPaths.unarchiveArtifactPath(any(), any())).thenReturn(tempDir);
        when(unarchiver.getBytesToUnarchive(any(), any(), any())).thenReturn(400L);
        List<ArtifactDownloadManager.ArtifactDownloadTask> tasks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            tasks.add(newTask(ComponentArtifact.builder().artifactUri(new URI("greengrass:binary" + i))
                    .unarchive(Unarchive.ZIP).permission(Permission.builder().build()).build()));
        }

        ExecutionException e =
                assertThrows(ExecutionException.class, () -> artifactDownloadManager.invokeDownloadTasks(tasks));
        assertThat(e.getCause(), instanceOf(SizeLimitException.class));
        verify(unarchiver, atMost(2)).unarchive(any(), any(), any());
    }

    @Test
    void GIVEN_artifact_from_gg_repo_WHEN_invoke_download_tasks_with_unarchive_THEN_calls_unarchiver()
            throws Exception {
        when(artifactDownloader.download()).thenReturn(new File("binary1"));
        when(artifactDownloader.getArtifactFile()).thenReturn(new File("binary1"));
        when(nucleusPaths.unarchiveArtifactPath(any(), any())).thenReturn(tempDir);

        ComponentArtifact artifact = ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1"))
                .unarchive(Unarchive.ZIP).permission(Permission.builder().build()).build();

        artifactDownloadManager.invokeDownloadTasks(Collections.singletonList(newTask(artifact)));

        verify(unarchiver).unarchive(Unarchive.ZIP, new File("binary1"), tempDir);
    }

    @Test
    void GIVEN_disk_space_critical_WHEN_invoke_download_tasks_THEN_throws_execution_exception(
            ExtensionContext context) throws Exception {
        when(componentStore.isDiskSpaceCritical()).thenReturn(true);
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        ignoreExceptionUltimateCauseOfType(context, SizeLimitException.class);
        ExecutionException e = assertThrows(ExecutionException.class, () -> artifactDownloadManager
                .invokeDownloadTasks(Collections.singletonList(newTask(artifact))));
        assertEquals(SizeLimitException.class, e.getCause().getClass());
        verify(artifactDownloader, never()).download();
    }

    @Test
    void GIVEN_download_size_exceeds_remaining_store_space_WHEN_invoke_download_tasks_THEN_throws_size_limit_exception()
            throws Exception {
        // Configured max 1000 bytes; store already holds 900, leaving 100 free. A 200-byte download does not fit,
        // so the aggregate check must fail on the new download size pushing the total (1100) over the max (1000) --
        // not merely because existing content already exceeds the max.
        Topic maxSizeTopic = Topic.of(context, COMPONENT_STORE_MAX_SIZE_BYTES, 1000L);
        when(deviceConfiguration.getComponentStoreMaxSizeBytes()).thenReturn(maxSizeTopic);
        when(componentStore.getContentSize()).thenReturn(900L);
        when(artifactDownloader.getDownloadSize()).thenReturn(200L);
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        assertThrows(SizeLimitException.class, () -> artifactDownloadManager
                .invokeDownloadTasks(Collections.singletonList(newTask(artifact))));
        verify(artifactDownloader, never()).download();
    }

    @Test
    void GIVEN_one_download_fails_WHEN_invoke_download_tasks_THEN_other_tasks_are_cancelled(
            ExtensionContext extensionContext) throws Exception {
        CountDownLatch slowDownloadStarted = new CountDownLatch(1);
        ArtifactDownloader failingDownloader = mock(ArtifactDownloader.class);
        lenient().when(failingDownloader.downloadRequired()).thenReturn(true);
        lenient().when(failingDownloader.checkDownloadable()).thenReturn(Optional.empty());
        lenient().when(failingDownloader.checkComponentStoreSize()).thenReturn(true);
        // Wait for the slow download to actually start before failing, so the fail-fast cancellation has a
        // real in-flight task to cancel rather than racing against it on wall-clock time.
        when(failingDownloader.download()).thenAnswer(invocation -> {
            slowDownloadStarted.await();
            throw new PackageDownloadException("boom");
        });

        ArtifactDownloader slowDownloader = mock(ArtifactDownloader.class);
        lenient().when(slowDownloader.downloadRequired()).thenReturn(true);
        lenient().when(slowDownloader.checkDownloadable()).thenReturn(Optional.empty());
        lenient().when(slowDownloader.checkComponentStoreSize()).thenReturn(true);
        when(slowDownloader.download()).thenAnswer(invocation -> {
            slowDownloadStarted.countDown();
            Thread.sleep(30_000);
            return new File("binary2");
        });

        List<ArtifactDownloadManager.ArtifactDownloadTask> tasks = new ArrayList<>();
        tasks.add(new ArtifactDownloadManager.ArtifactDownloadTask(componentIdentifier, failingDownloader,
                ComponentArtifact.builder().artifactUri(new URI("greengrass:failing")).build()));
        tasks.add(new ArtifactDownloadManager.ArtifactDownloadTask(componentIdentifier, slowDownloader,
                ComponentArtifact.builder().artifactUri(new URI("greengrass:slow")).build()));

        Topic maxParallelDownloadsTopic = Topic.of(context, MAX_PARALLEL_DOWNLOADS_TOPIC, 2L);
        lenient().when(deviceConfiguration.getMaxParallelDownloads()).thenReturn(maxParallelDownloadsTopic);
        artifactDownloadManager =
                new ArtifactDownloadManager(componentStore, deviceConfiguration, nucleusPaths, unarchiver);

        ignoreExceptionUltimateCauseOfType(extensionContext, PackageDownloadException.class);
        assertThrows(ExecutionException.class, () -> artifactDownloadManager.invokeDownloadTasks(tasks));
    }

    @Test
    void GIVEN_calling_thread_interrupted_mid_download_WHEN_invoke_download_tasks_THEN_propagates_interrupted_exception(
            ExtensionContext extensionContext) throws Exception {
        // invokeDownloadTasks logs the interrupt before propagating it; register it as expected so
        // GGExtension's log protector doesn't fail the test on that logged exception.
        ignoreExceptionOfType(extensionContext, InterruptedException.class);
        // A download that blocks until interrupted, modeling an external deployment cancellation/shutdown
        // arriving mid-download.
        CountDownLatch downloadStarted = new CountDownLatch(1);
        when(artifactDownloader.download()).thenAnswer(invocation -> {
            downloadStarted.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                // The pool worker running this mock download is interrupted by the fail-fast/cancel path;
                // restore the flag and return rather than letting the InterruptedException die uncaught on
                // the pool thread (which the test runner would otherwise report as a spurious error).
                Thread.currentThread().interrupt();
            }
            return new File("binary1");
        });
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        // Run invokeDownloadTasks on a dedicated worker thread (rather than interrupting the JUnit test
        // thread itself) and capture what it throws, so we can assert the interrupt is surfaced as an
        // InterruptedException rather than swallowed into a normal return.
        AtomicReference<InterruptedException> interrupted = new AtomicReference<>();
        AtomicBoolean returnedNormally = new AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            try {
                artifactDownloadManager.invokeDownloadTasks(Collections.singletonList(newTask(artifact)));
                returnedNormally.set(true);
            } catch (InterruptedException e) {
                interrupted.set(e);
            } catch (PackageLoadingException | PackageDownloadException | ExecutionException e) {
                // Any other outcome leaves both flags unset, failing the assertions below.
            }
        });
        worker.start();

        assertTrue(downloadStarted.await(10, TimeUnit.SECONDS), "download should have started");
        worker.interrupt();
        worker.join(10_000);

        assertFalse(returnedNormally.get(),
                "invokeDownloadTasks must not return normally when interrupted mid-download");
        assertNotNull(interrupted.get(), "interrupt should surface as InterruptedException");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void GIVEN_invalid_maxParallelDownloads_WHEN_invoke_download_tasks_THEN_falls_back_to_sequential_without_error(
            String configuredValue) throws Exception {
        // Coerce.toInt yields 0 for non-numeric values and passes negatives through. A value <= 0 would make
        // Executors.newFixedThreadPool throw IllegalArgumentException and, since this runs on every deployment,
        // would brick all subsequent deployments. Verify we clamp to 1 and the download still runs.
        Topic badTopic = Topic.of(context, MAX_PARALLEL_DOWNLOADS_TOPIC, configuredValue);
        when(deviceConfiguration.getMaxParallelDownloads()).thenReturn(badTopic);
        when(artifactDownloader.download()).thenReturn(new File("binary1"));
        lenient().when(artifactDownloader.getArtifactFile()).thenReturn(new File("binary1"));
        ComponentArtifact artifact = ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1"))
                .permission(Permission.builder().build()).build();

        artifactDownloadManager.invokeDownloadTasks(Collections.singletonList(newTask(artifact)));

        verify(artifactDownloader).download();
    }

    @Test
    void GIVEN_download_fails_WHEN_invoke_download_tasks_THEN_cause_is_not_double_wrapped(ExtensionContext context)
            throws Exception {
        // A download failure surfaces from the internal pool as ExecutionException(PackageDownloadException).
        // invokeDownloadTasks must expose that ExecutionException with the real exception as its direct cause
        // (one level), so ComponentManager.preparePackages can unwrap it once and avoid a nested
        // ExecutionException reaching the deployment's customer-visible failureCause.
        ignoreExceptionUltimateCauseOfType(context, PackageDownloadException.class);
        PackageDownloadException original = new PackageDownloadException("download failed");
        when(artifactDownloader.download()).thenThrow(original);
        ComponentArtifact artifact =
                ComponentArtifact.builder().artifactUri(new URI("greengrass:binary1")).build();

        ExecutionException thrown = assertThrows(ExecutionException.class, () -> artifactDownloadManager
                .invokeDownloadTasks(Collections.singletonList(newTask(artifact))));
        assertSame(original, thrown.getCause(),
                "the ExecutionException's direct cause should be the original download exception, not a "
                        + "nested ExecutionException");
    }
}
