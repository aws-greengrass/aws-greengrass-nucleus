/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment;

import com.aws.greengrass.componentmanager.ComponentManager;
import com.aws.greengrass.config.Configuration;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.exceptions.DeploymentException;
import com.aws.greengrass.deployment.exceptions.ServiceUpdateException;
import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.KernelAlternatives;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.NucleusPaths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static com.aws.greengrass.dependency.State.BROKEN;
import static com.aws.greengrass.dependency.State.FINISHED;
import static com.aws.greengrass.dependency.State.RUNNING;
import static com.aws.greengrass.dependency.State.STARTING;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEFAULT_NUCLEUS_COMPONENT_NAME;
import static com.aws.greengrass.deployment.KernelUpdateDeploymentTask.RESTART_PANIC_FILE_NAME;
import static com.aws.greengrass.deployment.bootstrap.BootstrapSuccessCode.REQUEST_RESTART;
import static com.aws.greengrass.deployment.errorcode.DeploymentErrorCode.IO_WRITE_ERROR;
import static com.aws.greengrass.deployment.errorcode.DeploymentErrorCode.NUCLEUS_RESTART_FAILURE;
import static com.aws.greengrass.deployment.model.Deployment.DeploymentStage.KERNEL_ACTIVATION;
import static com.aws.greengrass.deployment.model.Deployment.DeploymentStage.KERNEL_ROLLBACK;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionOfType;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.isA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@ExtendWith({GGExtension.class, MockitoExtension.class})
class KernelUpdateDeploymentTaskTest {
    private static final Logger logger = LogManager.getLogger(KernelUpdateDeploymentTaskTest.class);

    @Mock
    Kernel kernel;
    @Mock
    Context context;
    @Mock
    KernelAlternatives kernelAlternatives;
    @Mock
    DeploymentDirectoryManager deploymentDirectoryManager;
    @Mock
    Deployment deployment;
    @Mock
    GreengrassService greengrassService;
    @Mock
    GreengrassService mainService;
    @Mock
    ComponentManager componentManager;
    @Mock
    NucleusPaths nucleusPaths;
    ExecutorService executorService;

    KernelUpdateDeploymentTask task;

    @BeforeEach
    void beforeEach() throws Exception {
        lenient().doReturn(kernelAlternatives).when(context).get(KernelAlternatives.class);
        lenient().doReturn(deploymentDirectoryManager).when(context).get(DeploymentDirectoryManager.class);
        lenient().doReturn(context).when(kernel).getContext();
        lenient().doReturn(nucleusPaths).when(kernel).getNucleusPaths();
        lenient().doReturn(Paths.get("").resolve("dummy.loader.logs").toAbsolutePath()).when(nucleusPaths).loaderLogsPath();
        lenient().doReturn("A").when(greengrassService).getName();
        lenient().doReturn(mainService).when(kernel).getMain();
        lenient().doReturn(true).when(greengrassService).shouldAutoStart();
        lenient().doReturn(Arrays.asList(greengrassService).stream().collect(Collectors.toSet())).when(kernel).findAutoStartableServicesToTrack();
        lenient().doNothing().when(componentManager).cleanupStaleVersions();
        lenient().doReturn(Collections.emptyMap()).when(deploymentDirectoryManager).findRollbackBaselineVersions();
        lenient().doReturn(nucleusPaths).when(kernel).getNucleusPaths();

        Topic topic = mock(Topic.class);
        lenient().doReturn(1L).when(topic).getModtime();
        Configuration configuration = mock(Configuration.class);
        lenient().doReturn(topic).when(configuration).lookup(any());
        lenient().doReturn(configuration).when(kernel).getConfig();

        executorService = Executors.newSingleThreadExecutor();
        doReturn(executorService).when(context).get(ExecutorService.class);

        task = new KernelUpdateDeploymentTask(kernel, logger, deployment, componentManager);
    }

    @AfterEach
    public void close() {
        executorService.shutdownNow();
    }

    @Test
    void GIVEN_deployment_activation_WHEN_service_broken_THEN_prepare_rollback(ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, ServiceUpdateException.class);

        doReturn(KERNEL_ACTIVATION).when(deployment).getDeploymentStage();
        doReturn(BROKEN).when(greengrassService).getState();
        doReturn(2L).when(greengrassService).getStateModTime();

        task.call();
        verify(deployment).setStageDetails(matches("Service A in broken state after deployment"));
        verify(kernelAlternatives).prepareRollback();
        verify(kernel).shutdown(eq(30), eq(REQUEST_RESTART));
    }

    @Test
    void GIVEN_deployment_activation_WHEN_service_broken_and_rollback_ioe_THEN_unable_to_rollback(ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, ServiceUpdateException.class);
        ignoreExceptionOfType(context, IOException.class);

        doReturn(KERNEL_ACTIVATION).when(deployment).getDeploymentStage();
        doReturn(BROKEN).when(greengrassService).getState();
        doReturn(2L).when(greengrassService).getStateModTime();
        doThrow(new IOException("mock io error")).when(kernelAlternatives).prepareRollback();

        DeploymentResult result = task.call();
        verify(deployment).setStageDetails(matches("Service A in broken state after deployment"));
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK, result.getDeploymentStatus());
        assertThat(result.getFailureCause(), isA(ServiceUpdateException.class));
    }

    @Test
    void GIVEN_deployment_activation_WHEN_service_healthy_THEN_succeed() throws Exception{
        doReturn(KERNEL_ACTIVATION).when(deployment).getDeploymentStage();
        doReturn(STARTING, RUNNING).when(greengrassService).getState();
        doReturn(true).when(greengrassService).reachedDesiredState();

        assertEquals(new DeploymentResult(DeploymentResult.DeploymentStatus.SUCCESSFUL, null), task.call());
    }

    @Test
    void GIVEN_deployment_rollback_WHEN_service_broken_THEN_rollback_fails(ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, ServiceUpdateException.class);

        doReturn(KERNEL_ROLLBACK).when(deployment).getDeploymentStage();
        doReturn("mock activate error").when(deployment).getStageDetails();
        doReturn(BROKEN).when(greengrassService).getState();
        doReturn(0L, 2L).when(greengrassService).getStateModTime();
        DeploymentResult result = task.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_UNABLE_TO_ROLLBACK, result.getDeploymentStatus());
        assertThat(result.getFailureCause(), isA(DeploymentException.class));
        assertEquals("mock activate error", result.getFailureCause().getMessage());
    }

    @Test
    void Given_deployment_rollback_WHEN_stage_details_absent_THEN_rollback_succeeds_with_io_error() throws IOException {
        doReturn(KERNEL_ROLLBACK).when(deployment).getDeploymentStage();
        doReturn(FINISHED).when(greengrassService).getState();
        doReturn(true).when(greengrassService).reachedDesiredState();
        doReturn(null).when(deployment).getStageDetails();
        doReturn(Paths.get("")).when(nucleusPaths).workPath(eq(DEFAULT_NUCLEUS_COMPONENT_NAME));

        DeploymentResult result = task.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_COMPLETE, result.getDeploymentStatus());
        assertThat(result.getFailureCause(), isA(DeploymentException.class));
        assertEquals("Nucleus update workflow failed to restart Nucleus due to an unexpected device IO error",
                result.getFailureCause().getMessage());
        assertEquals(IO_WRITE_ERROR, ((DeploymentException) result.getFailureCause()).getErrorCodes().get(0));
    }

    @Test
    void Given_deployment_rollback_WHEN_panic_file_detected_THEN_rollback_succeeds_with_nucleus_restart_failure(ExtensionContext ctx) throws IOException {
        ignoreExceptionOfType(ctx, NoSuchFileException.class);   // ignore exception error log

        doReturn(KERNEL_ROLLBACK).when(deployment).getDeploymentStage();
        doReturn(FINISHED).when(greengrassService).getState();
        doReturn(true).when(greengrassService).reachedDesiredState();
        doReturn(null).when(deployment).getStageDetails();
        Path panicScriptPath = Paths.get("").resolve(RESTART_PANIC_FILE_NAME);
        Files.createFile(panicScriptPath.toAbsolutePath());
        doReturn(Paths.get("")).when(nucleusPaths).workPath(eq(DEFAULT_NUCLEUS_COMPONENT_NAME));

        DeploymentResult result = task.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_COMPLETE, result.getDeploymentStatus());
        assertThat(result.getFailureCause(), isA(DeploymentException.class));
        assertEquals("Nucleus update workflow failed to restart Nucleus. Please look at the device and loader logs for more info.",
                result.getFailureCause().getMessage());
        assertEquals(NUCLEUS_RESTART_FAILURE, ((DeploymentException) result.getFailureCause()).getErrorCodes().get(0));
        Files.deleteIfExists(panicScriptPath);
    }

    @Test
    void Given_deployment_rollback_WHEN_io_exception_when_resolving_path_THEN_rollback_succeeds_with_io_error() throws IOException {
        doReturn(KERNEL_ROLLBACK).when(deployment).getDeploymentStage();
        doReturn(FINISHED).when(greengrassService).getState();
        doReturn(true).when(greengrassService).reachedDesiredState();
        doReturn(null).when(deployment).getStageDetails();
        doThrow(new IOException("mock io exception")).when(nucleusPaths).workPath(DEFAULT_NUCLEUS_COMPONENT_NAME);

        DeploymentResult result = task.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_COMPLETE, result.getDeploymentStatus());
        assertThat(result.getFailureCause(), isA(DeploymentException.class));
        assertEquals("Nucleus update workflow failed to restart Nucleus due to an unexpected device IO error. See loader logs for more details",
                result.getFailureCause().getMessage());
        assertEquals(IO_WRITE_ERROR, ((DeploymentException) result.getFailureCause()).getErrorCodes().get(0));
        assertEquals("mock io exception", result.getFailureCause().getCause().getMessage());
    }

    @Test
    void GIVEN_deployment_rollback_WHEN_service_healthy_THEN_rollback_succeeds() throws Exception {
        doReturn(KERNEL_ROLLBACK).when(deployment).getDeploymentStage();
        doReturn(FINISHED).when(greengrassService).getState();
        doReturn(true).when(greengrassService).reachedDesiredState();
        doReturn("mock message").when(deployment).getStageDetails();

        DeploymentResult result = task.call();
        assertEquals(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_COMPLETE, result.getDeploymentStatus());
        assertThat(result.getFailureCause(), isA(DeploymentException.class));
        assertEquals("mock message", result.getFailureCause().getMessage());
    }

    @Test
    void GIVEN_deployment_activation_WHEN_deployment_cancelled_THEN_null_result() throws Exception {
        Future<DeploymentResult> result = executorService.submit(task);
        task.cancel();

        assertNull(result.get());
    }

    /**
     * A cancelled kernel-update deployment still reclaims stale versions. At kernel activation the merged config
     * already lists this deployment's target versions as running, so they are protected without passing a
     * version map.
     */
    @Test
    void GIVEN_deployment_activation_WHEN_deployment_cancelled_THEN_stale_versions_cleaned_up() throws Exception {
        Future<DeploymentResult> result = executorService.submit(task);
        task.cancel();

        assertNull(result.get());
        verify(componentManager).cleanupStaleVersions(true, null, Collections.emptyMap());
    }

    @Test
    void GIVEN_kernel_update_cancelled_with_carried_baseline_WHEN_sweeping_THEN_keep_baseline_versions()
            throws Exception {
        Map<String, Set<String>> baseline = Collections.singletonMap("component",
                Collections.singleton("1.0.0"));
        doReturn(baseline).when(deploymentDirectoryManager).findRollbackBaselineVersions();
        Future<DeploymentResult> result = executorService.submit(task);
        task.cancel();

        assertNull(result.get());
        verify(componentManager).cleanupStaleVersions(true, null, baseline);
    }

    /**
     * The cancel above does not interrupt, so it does not reach the state that matters here.
     * {@code DeploymentTaskMetadata.cancel(true)} cancels the future and then interrupts the thread, and a
     * {@code get()} on an already-cancelled future neither checks nor clears the flag. The sweep can
     * therefore start with the interrupt set, which would make the per-deletion guard in
     * {@code ComponentManager} stop it on the first iteration and silently drop the cleanup #1731 added on
     * cancel. The state is forced rather than raced, so this pins the outcome for that state, not how often
     * it occurs.
     */
    @Test
    void GIVEN_cancelled_deployment_WHEN_interrupt_set_outside_get_THEN_sweep_runs_and_interrupt_restored()
            throws Exception {
        AtomicBoolean interruptedDuringSweep = new AtomicBoolean(true);
        doAnswer(invocation -> {
            interruptedDuringSweep.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(componentManager).cleanupStaleVersions(true, null, Collections.emptyMap());

        // Cancel first, so get() throws CancellationException without touching the flag, then interrupt, the
        // way cancel(true) does. Run call() on this thread so the flag is the one under assertion.
        task.cancel();
        Thread.currentThread().interrupt();

        try {
            assertNull(task.call());

            verify(componentManager).cleanupStaleVersions(true, null, Collections.emptyMap());
            assertFalse(interruptedDuringSweep.get(), "sweep must not observe the interrupt flag");
            // Reads and clears, so the assertion also keeps the flag off the next test.
            assertTrue(Thread.interrupted(), "interrupt must be restored after the sweep");
        } finally {
            Thread.interrupted();
        }
    }
}
