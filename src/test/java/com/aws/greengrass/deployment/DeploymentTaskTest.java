/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;

import com.aws.greengrass.componentmanager.ComponentManager;
import com.aws.greengrass.componentmanager.DependencyResolver;
import com.aws.greengrass.componentmanager.KernelConfigResolver;
import com.aws.greengrass.componentmanager.exceptions.PackageLoadingException;
import com.aws.greengrass.componentmanager.exceptions.PackagingException;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.converter.DeploymentDocumentConverter;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.Utils;
import com.aws.greengrass.util.exceptions.TLSAuthException;
import com.vdurmont.semver4j.Semver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.http.HttpStatusCode;
import software.amazon.awssdk.services.greengrassv2data.model.GreengrassV2DataException;
import software.amazon.awssdk.utils.ImmutableMap;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.aws.greengrass.deployment.model.Deployment.DeploymentStage.DEFAULT;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionUltimateCauseOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({GGExtension.class, MockitoExtension.class})
class DeploymentTaskTest {

    private static final String COMPONENT_2_ROOT_PACKAGE_NAME = "component2";
    private static Context context;
    private final DeploymentDocument deploymentDocument =
            DeploymentDocument.builder().deploymentId("TestDeployment").timestamp(System.currentTimeMillis())
                    .groupName(DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME).build();
    private final Logger logger = LogManager.getLogger("unit test");
    @Mock
    private DependencyResolver mockDependencyResolver;
    @Mock
    private ComponentManager mockComponentManager;
    @Mock
    private KernelConfigResolver mockKernelConfigResolver;
    @Mock
    private DeploymentConfigMerger mockDeploymentConfigMerger;
    @Mock
    private Future<List<ComponentIdentifier>> mockResolveDependencyFuture;
    @Mock
    private Future<Void> mockPreparePackagesFuture;
    @Mock
    private Future<DeploymentResult> mockMergeConfigFuture;
    @Mock
    private Topics mockDeploymentServiceConfig;
    @Mock
    private ExecutorService mockExecutorService;
    @Mock
    private DeploymentDocumentDownloader deploymentDocumentDownloader;

    private Topics mockGroupToRootConfig;
    private Topics mockGroupMembership;
    private DefaultDeploymentTask deploymentTask;

    @Mock
    private ThingGroupHelper mockThingGroupHelper;
    @Mock
    private DeviceConfiguration mockDeviceConfiguration;

    @BeforeAll
    static void setupContext() {
        context = new Context();
    }

    @AfterAll
    static void cleanContext() throws IOException {
        context.close();
    }

    @BeforeEach
    void setup() {
        mockGroupToRootConfig = Topics.of(context, DeploymentService.GROUP_TO_ROOT_COMPONENTS_TOPICS, null);
        mockGroupToRootConfig.lookupTopics("group1", COMPONENT_2_ROOT_PACKAGE_NAME)
                .replaceAndWait(ImmutableMap.of(DeploymentService.GROUP_TO_ROOT_COMPONENTS_VERSION_KEY, "1.0.0"));

        mockGroupMembership = Topics.of(context, DeploymentService.GROUP_MEMBERSHIP_TOPICS, null);
        lenient().when(mockDeploymentServiceConfig.lookupTopics(eq(DeploymentService.GROUP_MEMBERSHIP_TOPICS)))
                .thenReturn(mockGroupMembership);
        lenient().when(mockDeploymentServiceConfig.lookupTopics(eq(DeploymentService.GROUP_TO_ROOT_COMPONENTS_TOPICS)))
                .thenReturn(mockGroupToRootConfig);
        deploymentTask =
                new DefaultDeploymentTask(mockDependencyResolver, mockComponentManager, mockKernelConfigResolver,
                        mockDeploymentConfigMerger, logger,
                        new Deployment(deploymentDocument, Deployment.DeploymentType.IOT_JOBS, "jobId", DEFAULT),
                        mockDeploymentServiceConfig, mockExecutorService, deploymentDocumentDownloader, mockThingGroupHelper, mockDeviceConfiguration);
    }

    private List<ComponentIdentifier> resolvedComponent() {
        return Collections.singletonList(
                new ComponentIdentifier(COMPONENT_2_ROOT_PACKAGE_NAME, new Semver("1.0.0")));
    }

    /**
     * An aborted deployment hands its resolved versions to the cleanup, and that is what keeps the components
     * it had already downloaded. Asserting the map, not just the call, is what makes this meaningful.
     */
    private void verifyCleanupKeptResolvedVersions() {
        verify(mockComponentManager).cleanupStaleVersions(eq(true), argThat(
                versions -> versions != null
                        && "1.0.0".equals(versions.get(COMPONENT_2_ROOT_PACKAGE_NAME))), any());
    }

    private void assertInterrupted(FutureTask<DeploymentResult> futureTask) {
        ExecutionException thrown = assertThrows(ExecutionException.class, futureTask::get);
        assertTrue(thrown.getCause() instanceof InterruptedException,
                "task must end on the interrupt path, but ended with " + thrown.getCause());
    }

    @Test
    void GIVEN_deploymentDocument_WHEN_start_deploymentTask_THEN_succeeds() throws Exception {
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        deploymentTask.call();
        verify(mockComponentManager).preparePackages(anyList());
        verify(mockKernelConfigResolver).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger).mergeInNewConfig(any(), any(), any(Long.class));
    }

    @Test
    void GIVEN_deploymentDocument_WHEN_thingGroupHelper_return_forbidden_THEN_succeeds(ExtensionContext context) throws Exception {
        ignoreExceptionUltimateCauseOfType(context, GreengrassV2DataException.class);
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(mockThingGroupHelper.listThingGroupsForDevice(anyInt()))
                .thenThrow(GreengrassV2DataException.builder().statusCode(HttpStatusCode.FORBIDDEN).build());

        deploymentTask.call();

        verify(mockComponentManager).preparePackages(anyList());
        verify(mockKernelConfigResolver).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger).mergeInNewConfig(any(), any(), any(Long.class));
    }

    @Test
    void GIVEN_deploymentDocument_WHEN_thingGroupHelper_throws_error_THEN_deployment_result_has_chain_of_error_messages(ExtensionContext context)
            throws Exception {
        ignoreExceptionUltimateCauseOfType(context, GreengrassV2DataException.class);

        when(mockThingGroupHelper.listThingGroupsForDevice(anyInt()))
                .thenThrow(GreengrassV2DataException.builder().message("Original error message").build());

        DeploymentResult result = deploymentTask.call();
        Throwable failureCause = result.getFailureCause();
        String failureMessage = Utils.generateFailureMessage(failureCause);
        assertEquals("Error fetching thing group information. Original error message", failureMessage);
    }

    @Test
    void GIVEN_deploymentDocument_WHEN_thingGroupHelper_interrupted_THEN_deployment_task_interrupted() throws Exception {
        when(mockThingGroupHelper.listThingGroupsForDevice(anyInt())).thenThrow(InterruptedException.class);
        assertThrows(InterruptedException.class, deploymentTask::call);
        // exited before resolution, so the targets are unknown and the cleanup must not run
        verify(mockComponentManager, never()).cleanupStaleVersions(anyBoolean(), any(), any());
    }

    @Test
    void GIVEN_deploymentDocument_WHEN_resolveDependencies_errored_THEN_deploymentTask_aborted(ExtensionContext context)
            throws Exception {
        ignoreExceptionUltimateCauseOfType(context, PackagingException.class);

        when(mockExecutorService.submit(any(Callable.class))).thenReturn(mockResolveDependencyFuture);
        when(mockResolveDependencyFuture.get())
                .thenThrow(new ExecutionException(new PackagingException("unknown package")));
        DeploymentResult result = deploymentTask.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, result.getDeploymentStatus());
        assertTrue(result.getFailureCause() instanceof PackagingException);

        verify(mockComponentManager, times(0)).preparePackages(anyList());
        verify(mockKernelConfigResolver, times(0)).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger, times(0)).mergeInNewConfig(any(), any(), any(Long.class));
        // exited before resolution, so the targets are unknown and the cleanup must not run
        verify(mockComponentManager, never()).cleanupStaleVersions(anyBoolean(), any(), any());
    }

    @Test
    void GIVEN_deploymentDocument_WHEN_resolve_kernel_config_throws_PackageLoadingException_THEN_deploymentTask_aborted(
            ExtensionContext context) throws Exception {
        ignoreExceptionUltimateCauseOfType(context, PackageLoadingException.class);

        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockKernelConfigResolver.resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class)))
                .thenThrow(new PackageLoadingException("failed to load package"));

        DeploymentResult result = deploymentTask.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, result.getDeploymentStatus());
        assertTrue(result.getFailureCause() instanceof PackageLoadingException);
        verify(mockComponentManager).preparePackages(anyList());
        verify(mockKernelConfigResolver).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger, times(0)).mergeInNewConfig(any(), any(), any(Long.class));
    }

    @Test
    void GIVEN_deployment_task_interrupted_WHEN_preparePackages_not_started_THEN_do_nothing(ExtensionContext context)
            throws Exception {
        ignoreExceptionUltimateCauseOfType(context, InterruptedException.class);

        when(mockExecutorService.submit(any(Callable.class))).thenReturn(mockResolveDependencyFuture);
        when(mockResolveDependencyFuture.get()).thenThrow(new ExecutionException(new InterruptedException()));

        assertThrows(InterruptedException.class, () -> deploymentTask.call());
        verify(mockComponentManager, times(0)).preparePackages(anyList());
        verify(mockKernelConfigResolver, times(0)).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger, times(0)).mergeInNewConfig(any(), any(), any(Long.class));
        // exited before resolution, so the targets are unknown and the cleanup must not run
        verify(mockComponentManager, never()).cleanupStaleVersions(anyBoolean(), any(), any());
    }

    @Test
    void GIVEN_deployment_task_interrupted_WHEN_preparePackages_in_progress_THEN_cancel_prepare_packages() throws Exception {
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolvedComponent()));
        CountDownLatch preparePackagesInvoked = new CountDownLatch(1);
        when(mockComponentManager.preparePackages(anyList())).thenAnswer(invocationOnMock -> {
            preparePackagesInvoked.countDown();
            return mockPreparePackagesFuture;
        });
        when(mockPreparePackagesFuture.get()).thenAnswer(invocationOnMock -> {
            Thread.sleep(1000);
            return null;
        });
        FutureTask<DeploymentResult> futureTask = new FutureTask<>(deploymentTask);
        Thread t = new Thread(futureTask);
        t.start();
        assertTrue(preparePackagesInvoked.await(3, TimeUnit.SECONDS));
        t.interrupt();

        t.join(5000);
        assertFalse(t.isAlive());
        assertInterrupted(futureTask);

        verify(mockComponentManager).preparePackages(anyList());
        verify(mockPreparePackagesFuture, timeout(5000)).cancel(true);
        verify(mockKernelConfigResolver, times(0)).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger, times(0)).mergeInNewConfig(any(), any(), any(Long.class));
        // interrupted mid-download, so the targets are known and the cleanup keeps what was downloaded
        verifyCleanupKeptResolvedVersions();
    }

    @Test
    void GIVEN_deployment_task_interrupted_WHEN_preparePackages_done_merge_not_started_THEN_do_nothing() throws Exception {
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolvedComponent()));
        CountDownLatch resolveConfigInvoked = new CountDownLatch(1);
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockKernelConfigResolver.resolve(any(), any(), any(), any(Long.class))).thenAnswer(invocationOnMock -> {
            resolveConfigInvoked.countDown();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                // resolve does not declare InterruptedException, so in production an interrupt here leaves
                // the flag set and the check after resolution is what turns it into one
                Thread.currentThread().interrupt();
            }
            return Collections.emptyMap();
        });

        FutureTask<DeploymentResult> futureTask = new FutureTask<>(deploymentTask);
        Thread t = new Thread(futureTask);
        Thread.sleep(1000);
        t.start();
        resolveConfigInvoked.await(3, TimeUnit.SECONDS);
        t.interrupt();

        t.join(5000);
        assertFalse(t.isAlive());
        assertInterrupted(futureTask);

        verify(mockComponentManager).preparePackages(anyList());
        verify(mockKernelConfigResolver).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger, times(0)).mergeInNewConfig(any(), any(), any(Long.class));
        // downloads already completed, so the cleanup must keep them
        verifyCleanupKeptResolvedVersions();
    }

    @Test
    void GIVEN_deployment_task_interrupted_WHEN_merge_in_progress_THEN_cancel_merge() throws Exception {
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolvedComponent()));
        CountDownLatch mergeConfigInvoked = new CountDownLatch(1);
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class))).thenAnswer(invocationOnMock -> {
            mergeConfigInvoked.countDown();
            return mockMergeConfigFuture;
        });
        when(mockMergeConfigFuture.get()).thenAnswer(invocationOnMock -> {
            Thread.sleep(1000);
            return null;
        });

        FutureTask<DeploymentResult> futureTask = new FutureTask<>(deploymentTask);
        Thread t = new Thread(futureTask);
        t.start();
        assertTrue(mergeConfigInvoked.await(3, TimeUnit.SECONDS));
        t.interrupt();

        t.join(5000);
        assertFalse(t.isAlive());
        assertInterrupted(futureTask);

        verify(mockComponentManager).preparePackages(anyList());
        verify(mockKernelConfigResolver).resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class));
        verify(mockDeploymentConfigMerger, timeout(4000)).mergeInNewConfig(any(), any(), any(Long.class));
        verify(mockMergeConfigFuture, timeout(5000)).cancel(false);
        // interrupted after the downloads and before the merge landed, so the cleanup keeps them
        verifyCleanupKeptResolvedVersions();
    }

    @Test
    void GIVEN_successful_deployment_WHEN_completed_THEN_cleanup_called_with_result() throws Exception {
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        
        DeploymentResult successResult = new DeploymentResult(DeploymentResult.DeploymentStatus.SUCCESSFUL, null);
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class)))
                .thenReturn(CompletableFuture.completedFuture(successResult));
        
        DeploymentResult result = deploymentTask.call();
        
        verify(mockComponentManager).cleanupStaleVersions(eq(false), any(), any());
        assertEquals(DeploymentResult.DeploymentStatus.SUCCESSFUL, result.getDeploymentStatus());
    }

    @Test
    void GIVEN_unsuccessful_deployment_WHEN_completed_THEN_cleanup_called_with_unsuccessful_result() throws Exception {
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        
        DeploymentResult failedResult = new DeploymentResult(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, null);
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class)))
                .thenReturn(CompletableFuture.completedFuture(failedResult));
        
        DeploymentResult result = deploymentTask.call();
        
        verify(mockComponentManager).cleanupStaleVersions(eq(true), any(), any());
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, result.getDeploymentStatus());
    }

    @Test
    void GIVEN_deployment_exception_WHEN_cleanup_called_THEN_cleanup_still_executed() throws Exception {
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class)))
                .thenThrow(new RuntimeException("Test exception"));
        
        assertThrows(RuntimeException.class, () -> deploymentTask.call());
        
        verify(mockComponentManager).cleanupStaleVersions(eq(true), any(), any());
    }

    /**
     * The reported failure: a shutdown during the thing-group fetch surfaces as TLSAuthException wrapping
     * InterruptedException. The task exits before resolution, so the cleanup has no way to know which versions
     * this deployment targets and must not run, or it deletes a locally preloaded target the resumed
     * deployment needs.
     */
    @Test
    void GIVEN_deployment_WHEN_thing_group_fetch_wrapped_interrupt_THEN_cleanup_skipped(ExtensionContext context)
            throws Exception {
        ignoreExceptionUltimateCauseOfType(context, InterruptedException.class);
        when(mockThingGroupHelper.listThingGroupsForDevice(anyInt())).thenThrow(
                new TLSAuthException("Get key managers interrupted", new InterruptedException()));

        DeploymentResult result = deploymentTask.call();

        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, result.getDeploymentStatus());
        verify(mockComponentManager, never()).cleanupStaleVersions(anyBoolean(), any(), any());
    }

    /**
     * The rule is about whether the targets are known, not about interrupts. A thing-group fetch that fails with
     * a server error also exits before resolution, so the cleanup must not run there either.
     */
    @Test
    void GIVEN_deployment_WHEN_thing_group_fetch_server_error_THEN_cleanup_skipped(ExtensionContext context)
            throws Exception {
        ignoreExceptionUltimateCauseOfType(context, GreengrassV2DataException.class);
        when(mockThingGroupHelper.listThingGroupsForDevice(anyInt())).thenThrow(
                GreengrassV2DataException.builder().statusCode(HttpStatusCode.INTERNAL_SERVER_ERROR).build());

        DeploymentResult result = deploymentTask.call();

        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, result.getDeploymentStatus());
        verify(mockComponentManager, never()).cleanupStaleVersions(anyBoolean(), any(), any());
    }

    /**
     * A cancel reaches the task the same way a shutdown does, through an interrupt on the task thread. When it
     * lands before resolution the targets are unknown, so the cleanup must not run even though a cancelled
     * deployment is otherwise expected to clean up.
     */
    @Test
    void GIVEN_deployment_cancelled_before_resolving_WHEN_call_THEN_cleanup_skipped() throws Exception {
        CountDownLatch fetchStarted = new CountDownLatch(1);
        when(mockThingGroupHelper.listThingGroupsForDevice(anyInt())).thenAnswer(invocation -> {
            fetchStarted.countDown();
            Thread.sleep(10_000);
            return Optional.empty();
        });

        FutureTask<DeploymentResult> futureTask = new FutureTask<>(deploymentTask);
        Thread t = new Thread(futureTask);
        t.start();
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));
        // the same mechanism DeploymentService uses to cancel a deployment
        futureTask.cancel(true);

        t.join(5000);
        assertFalse(t.isAlive());
        verify(mockComponentManager, never()).cleanupStaleVersions(anyBoolean(), any(), any());
    }

    /**
     * An interrupt after resolution does not skip the cleanup, because the resolved versions are passed to it and
     * keep this deployment's own components. That is what lets a resumable deployment keep what it downloaded
     * while a cancelled deployment still reclaims stale versions.
     */
    @Test
    void GIVEN_interrupted_deployment_WHEN_components_resolved_THEN_cleanup_keeps_this_deployments_versions(
            ExtensionContext context) throws Exception {
        ignoreExceptionUltimateCauseOfType(context, InterruptedException.class);
        List<ComponentIdentifier> resolved = Collections.singletonList(
                new ComponentIdentifier(COMPONENT_2_ROOT_PACKAGE_NAME, new Semver("1.0.0")));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolved));
        when(mockComponentManager.preparePackages(anyList())).thenReturn(mockPreparePackagesFuture);
        when(mockPreparePackagesFuture.get()).thenThrow(new ExecutionException(new InterruptedException()));

        assertThrows(InterruptedException.class, deploymentTask::call);

        verifyCleanupKeptResolvedVersions();
    }

    /**
     * An interrupt that lands outside a blocking call reaches the cleanup with the flag still set, because
     * the check after config resolution reads it without clearing it. The sweep aborts on a set flag, so the
     * flag is cleared for its duration and restored afterwards; otherwise the sweep would be a no-op here.
     */
    @Test
    void GIVEN_interrupt_set_outside_blocking_call_WHEN_cleanup_THEN_sweep_runs_and_interrupt_restored(
            ExtensionContext context) throws Exception {
        ignoreExceptionUltimateCauseOfType(context, InterruptedException.class);
        List<ComponentIdentifier> resolved = Collections.singletonList(
                new ComponentIdentifier(COMPONENT_2_ROOT_PACKAGE_NAME, new Semver("1.0.0")));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolved));
        when(mockComponentManager.preparePackages(anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));
        // Interrupt without unblocking anything, so the flag is still set at the check after config resolution
        when(mockKernelConfigResolver.resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class)))
                .thenAnswer(invocation -> {
                    Thread.currentThread().interrupt();
                    return Collections.emptyMap();
                });
        AtomicBoolean interruptedDuringSweep = new AtomicBoolean(true);
        doAnswer(invocation -> {
            interruptedDuringSweep.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(mockComponentManager).cleanupStaleVersions(anyBoolean(), any(), any());

        assertThrows(InterruptedException.class, deploymentTask::call);

        verifyCleanupKeptResolvedVersions();
        assertFalse(interruptedDuringSweep.get(), "sweep must not observe the interrupt flag");
        // reads and clears, so the assertion also keeps the flag off the next test
        assertTrue(Thread.interrupted(), "interrupt must be restored after the sweep");
    }

    @Test
    void GIVEN_deployment_WHEN_cleanup_throws_THEN_result_still_returned(ExtensionContext context) throws Exception {
        ignoreExceptionUltimateCauseOfType(context, RuntimeException.class);
        when(mockComponentManager.preparePackages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(mockDeploymentConfigMerger.mergeInNewConfig(any(), any(), any(Long.class)))
                .thenReturn(CompletableFuture.completedFuture(
                        new DeploymentResult(DeploymentResult.DeploymentStatus.SUCCESSFUL, null)));
        doThrow(new RuntimeException("cleanup blew up"))
                .when(mockComponentManager).cleanupStaleVersions(anyBoolean(), any(), any());

        DeploymentResult result = deploymentTask.call();

        assertEquals(DeploymentResult.DeploymentStatus.SUCCESSFUL, result.getDeploymentStatus());
    }

    @Test
    void GIVEN_cleanup_throws_WHEN_interrupt_propagating_THEN_interrupt_still_escapes(ExtensionContext context)
            throws Exception {
        // The worst case for masking: cleanup blows up in finally while an InterruptedException is on its way
        // up. Swallowing it would tell DeploymentService the deployment ended for some other reason, so the
        // RuntimeException must stay contained and the InterruptedException must be what escapes.
        ignoreExceptionUltimateCauseOfType(context, InterruptedException.class);
        ignoreExceptionUltimateCauseOfType(context, RuntimeException.class);
        List<ComponentIdentifier> resolved = Collections.singletonList(
                new ComponentIdentifier(COMPONENT_2_ROOT_PACKAGE_NAME, new Semver("1.0.0")));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolved));
        when(mockComponentManager.preparePackages(anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));
        // Interrupt without unblocking anything, so the flag is still set when finally is reached. The
        // isInterrupted() check after config resolution throws without clearing it.
        when(mockKernelConfigResolver.resolve(anyList(), eq(deploymentDocument), anyList(), any(Long.class)))
                .thenAnswer(invocation -> {
                    Thread.currentThread().interrupt();
                    return Collections.emptyMap();
                });
        doThrow(new RuntimeException("cleanup blew up"))
                .when(mockComponentManager).cleanupStaleVersions(anyBoolean(), any(), any());

        assertThrows(InterruptedException.class, deploymentTask::call);

        verifyCleanupKeptResolvedVersions();
        // The inner finally restores the flag before the catch(RuntimeException) logs, so a throwing sweep
        // still leaves the interrupt visible to the caller. Reads and clears, keeping it off the next test.
        assertTrue(Thread.interrupted(), "interrupt must be restored even when the sweep throws");
    }

    @Test
    void GIVEN_cleanup_throws_WHEN_deployment_failed_THEN_failed_result_still_returned(ExtensionContext context)
            throws Exception {
        // Same containment on the non-success return path: the caller must still get FAILED_NO_STATE_CHANGE
        // rather than the cleanup's RuntimeException.
        ignoreExceptionUltimateCauseOfType(context, PackageLoadingException.class);
        ignoreExceptionUltimateCauseOfType(context, RuntimeException.class);
        List<ComponentIdentifier> resolved = Collections.singletonList(
                new ComponentIdentifier(COMPONENT_2_ROOT_PACKAGE_NAME, new Semver("1.0.0")));
        when(mockExecutorService.submit(any(Callable.class)))
                .thenReturn(CompletableFuture.completedFuture(resolved));
        when(mockComponentManager.preparePackages(anyList())).thenReturn(mockPreparePackagesFuture);
        when(mockPreparePackagesFuture.get())
                .thenThrow(new ExecutionException(new PackageLoadingException("cannot load recipe")));
        doThrow(new RuntimeException("cleanup blew up"))
                .when(mockComponentManager).cleanupStaleVersions(anyBoolean(), any(), any());

        DeploymentResult result = deploymentTask.call();

        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE, result.getDeploymentStatus());
        verifyCleanupKeptResolvedVersions();
    }
}
