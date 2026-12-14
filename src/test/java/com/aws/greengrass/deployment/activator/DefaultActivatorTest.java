/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment.activator;

import com.aws.greengrass.config.Configuration;
import com.aws.greengrass.config.ConfigurationReader;
import com.aws.greengrass.config.UpdateBehaviorTree;
import com.aws.greengrass.dependency.Crashable;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.dependency.State;
import com.aws.greengrass.deployment.DeploymentConfigMerger;
import com.aws.greengrass.deployment.DeploymentDirectoryManager;
import com.aws.greengrass.deployment.EndpointSwitchState;
import com.aws.greengrass.deployment.exceptions.ServiceUpdateException;

import com.aws.greengrass.deployment.model.Deployment;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentResult;
import com.aws.greengrass.deployment.model.FailureHandlingPolicy;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.KernelLifecycle;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({GGExtension.class, MockitoExtension.class})
class DefaultActivatorTest {

    @Mock
    Kernel kernel;
    @Mock
    Context context;
    @Mock
    Configuration config;
    @Mock
    DeploymentDirectoryManager deploymentDirectoryManager;
    @Mock
    EndpointSwitchState endpointSwitchState;
    @Mock
    KernelLifecycle kernelLifecycle;

    DefaultActivator defaultActivator;

    @BeforeEach
    void beforeEach() {
        doReturn(deploymentDirectoryManager).when(context).get(DeploymentDirectoryManager.class);
        lenient().doReturn(endpointSwitchState).when(context).get(EndpointSwitchState.class);
        lenient().doReturn(kernelLifecycle).when(context).get(KernelLifecycle.class);
        lenient().doReturn(new AtomicBoolean(false)).when(kernelLifecycle).getIsShutdownInitiated();
        doReturn(context).when(kernel).getContext();
        lenient().doReturn(config).when(kernel).getConfig();
        lenient().doReturn(Collections.emptyList()).when(kernel).orderedDependencies();
        defaultActivator = spy(new DefaultActivator(kernel));
    }

    @Test
    void GIVEN_endpoint_switch_with_DO_NOTHING_WHEN_activate_THEN_snapshot_taken() throws Exception {
        when(endpointSwitchState.isEndpointSwitchDeployment("testId")).thenReturn(true);

        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();

        defaultActivator.activate(createNewConfig(), createDeployment(FailureHandlingPolicy.DO_NOTHING),
                System.currentTimeMillis(), future);

        verify(deploymentDirectoryManager).takeRollbackSnapshotUnlessPresent();
        verify(deploymentDirectoryManager).recordProcessingAttempt(true, Collections.emptySet());
        InOrder order = inOrder(deploymentDirectoryManager);
        order.verify(deploymentDirectoryManager).takeRollbackSnapshotUnlessPresent();
        order.verify(deploymentDirectoryManager).recordProcessingAttempt(true, Collections.emptySet());
    }

    @Test
    void GIVEN_recorded_deployment_WHEN_activation_succeeds_THEN_mark_success_before_completing_future()
            throws Exception {
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        doAnswer(invocation -> {
            assertFalse(future.isDone(), "success must be durable before the task result is visible");
            return Deployment.TerminalOutcome.SUCCESSFUL;
        }).when(deploymentDirectoryManager).markOngoingDeploymentTerminalIfCurrent(
                deployment, Deployment.TerminalOutcome.SUCCESSFUL);

        defaultActivator.activate(createNewConfig(), deployment,
                System.currentTimeMillis(), future);

        assertEquals(DeploymentResult.DeploymentStatus.SUCCESSFUL, future.get().getDeploymentStatus());
        verify(deploymentDirectoryManager).markOngoingDeploymentTerminalIfCurrent(
                deployment, Deployment.TerminalOutcome.SUCCESSFUL);
    }

    @Test
    void GIVEN_deployment_cancelled_during_activation_WHEN_wait_returns_THEN_do_not_mark_success() throws Exception {
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        AtomicInteger publishCalls = new AtomicInteger();
        doAnswer(invocation -> {
            ((Crashable) invocation.getArgument(0)).run();
            if (publishCalls.getAndIncrement() == 1) {
                future.cancel(false);
            }
            return null;
        }).when(context).runOnPublishQueueAndWait(any(Crashable.class));

        defaultActivator.activate(createNewConfig(), deployment, System.currentTimeMillis(), future);

        assertTrue(future.isCancelled());
        verify(deploymentDirectoryManager, never()).markOngoingDeploymentTerminalIfCurrent(
                any(), eq(Deployment.TerminalOutcome.SUCCESSFUL));
    }

    @Test
    void GIVEN_shutdown_started_WHEN_services_finish_THEN_do_not_record_activation_success() throws Exception {
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        when(kernelLifecycle.getIsShutdownInitiated()).thenReturn(new AtomicBoolean(true));
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);

        defaultActivator.activate(createNewConfig(), deployment, System.currentTimeMillis(), future);

        assertNull(future.get());
        verify(deploymentDirectoryManager, never()).markOngoingDeploymentTerminalIfCurrent(
                any(), eq(Deployment.TerminalOutcome.SUCCESSFUL));
    }

    @Test
    void GIVEN_success_marker_write_interrupted_WHEN_activation_finished_THEN_leave_result_recoverable()
            throws Exception {
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        doThrow(new ClosedByInterruptException()).when(deploymentDirectoryManager)
                .markOngoingDeploymentTerminalIfCurrent(deployment, Deployment.TerminalOutcome.SUCCESSFUL);

        try {
            defaultActivator.activate(createNewConfig(), deployment, System.currentTimeMillis(), future);

            assertNull(future.get());
            assertTrue(Thread.interrupted(), "interrupt status must be restored");
            verify(defaultActivator, never()).rollbackConfig(any(), any());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_success_marker_write_fails_WHEN_activation_verified_THEN_keep_success(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, IOException.class);
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        doThrow(new IOException("disk full")).when(deploymentDirectoryManager)
                .markOngoingDeploymentTerminalIfCurrent(deployment, Deployment.TerminalOutcome.SUCCESSFUL);

        defaultActivator.activate(createNewConfig(), deployment, System.currentTimeMillis(), future);

        assertEquals(DeploymentResult.DeploymentStatus.SUCCESSFUL, future.get().getDeploymentStatus());
        verify(defaultActivator, never()).rollbackConfig(any(), any());
    }

    @Test
    void GIVEN_cancellation_is_durable_WHEN_activation_records_success_THEN_do_not_complete_success()
            throws Exception {
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        when(deploymentDirectoryManager.markOngoingDeploymentTerminalIfCurrent(
                deployment, Deployment.TerminalOutcome.SUCCESSFUL))
                .thenReturn(Deployment.TerminalOutcome.CANCELED);

        defaultActivator.activate(createNewConfig(), deployment, System.currentTimeMillis(), future);

        assertFalse(future.isDone());
        verify(deploymentDirectoryManager).markOngoingDeploymentTerminalIfCurrent(
                deployment, Deployment.TerminalOutcome.SUCCESSFUL);
    }

    @Test
    void GIVEN_attempt_record_write_fails_WHEN_activating_THEN_fail_without_merging(ExtensionContext context)
            throws Exception {
        ignoreExceptionOfType(context, IOException.class);
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        doThrow(new IOException("disk full")).when(deploymentDirectoryManager).recordProcessingAttempt(true, Collections.emptySet());
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();

        defaultActivator.activate(createNewConfig(), createDeployment(FailureHandlingPolicy.ROLLBACK),
                System.currentTimeMillis(), future);

        assertEquals(DeploymentResult.DeploymentStatus.FAILED_NO_STATE_CHANGE,
                future.get().getDeploymentStatus());
        verify(defaultActivator, never()).updateConfiguration(anyLong(), any());
    }

    @Test
    void GIVEN_service_broken_before_deployment_WHEN_activating_THEN_record_it_as_baseline_broken(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, IOException.class);
        GreengrassService brokenService = mockDeployedService("BrokenBeforeDeployment", true);
        GreengrassService healthyService = mockDeployedService("HealthyBeforeDeployment", false);
        doReturn(Arrays.asList(brokenService, healthyService)).when(kernel).orderedDependencies();
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        // Stop the activation right after the attempt is recorded: only the recorded baseline is under test here.
        doThrow(new IOException("stop after recording")).when(deploymentDirectoryManager)
                .recordProcessingAttempt(anyBoolean(), anySet());
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();

        defaultActivator.activate(createNewConfig(), createDeployment(FailureHandlingPolicy.ROLLBACK),
                System.currentTimeMillis(), future);

        // Snapshot rollback excludes exactly these services from verification, so the set recorded with the
        // baseline must be the services that were broken before this deployment merged anything.
        verify(deploymentDirectoryManager).recordProcessingAttempt(true,
                Collections.singleton("BrokenBeforeDeployment"));
        verify(defaultActivator, never()).updateConfiguration(anyLong(), any());
    }

    @Test
    void GIVEN_no_directory_and_DO_NOTHING_WHEN_activating_THEN_proceed_without_recovery_record() throws Exception {
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(false);
        when(endpointSwitchState.isEndpointSwitchDeployment("testId")).thenReturn(false);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();

        defaultActivator.activate(createNewConfig(), createDeployment(FailureHandlingPolicy.DO_NOTHING),
                System.currentTimeMillis(), future);

        assertEquals(DeploymentResult.DeploymentStatus.SUCCESSFUL, future.get().getDeploymentStatus());
        verify(deploymentDirectoryManager, never()).takeRollbackSnapshotUnlessPresent();
        verify(deploymentDirectoryManager, never()).recordProcessingAttempt(anyBoolean(), anySet());
    }

    @Test
    void GIVEN_snapshot_manager_sees_old_and_new_broken_services_WHEN_baseline_loaded_THEN_keep_only_old()
            throws Exception {
        Deployment deployment = mock(Deployment.class);
        DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager =
                mock(DeploymentConfigMerger.AggregateServicesChangeManager.class);
        Set<String> brokenAtRollback = new HashSet<>();
        brokenAtRollback.add("broken-by-attempt");
        when(rollbackManager.getAlreadyBrokenServices()).thenReturn(brokenAtRollback);
        when(deploymentDirectoryManager.rollbackBaselineBrokenServices(deployment))
                .thenReturn(Optional.of(Collections.singleton("baseline-broken")));

        defaultActivator.applyRollbackBaselineBrokenServices(rollbackManager, deployment);

        assertEquals(Collections.singleton("baseline-broken"), brokenAtRollback);
    }

    @Test
    void GIVEN_snapshot_from_prior_attempt_WHEN_activation_fails_THEN_build_rollback_manager_from_snapshot(
            ExtensionContext extContext) throws Exception {
        ignoreExceptionOfType(extContext, ServiceUpdateException.class);
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        when(deploymentDirectoryManager.ongoingDeploymentHasAppliedUnverifiedConfig(deployment)).thenReturn(true);
        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();
        AtomicInteger callCount = new AtomicInteger();
        doAnswer(invocation -> {
            if (callCount.getAndIncrement() == 0) {
                ((Crashable) invocation.getArgument(0)).run();
                return null;
            }
            return new ServiceUpdateException("test failure");
        }).when(context).runOnPublishQueueAndWait(any(Crashable.class));
        DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager =
                mock(DeploymentConfigMerger.AggregateServicesChangeManager.class);
        doReturn(rollbackManager).when(defaultActivator).createRollbackManagerFromSnapshot(any(Deployment.class));
        doReturn(-1L).when(defaultActivator).rollbackConfig(any(), any());

        defaultActivator.activate(createNewConfig(), deployment, System.currentTimeMillis(), future);

        verify(defaultActivator).createRollbackManagerFromSnapshot(any(Deployment.class));
        verify(defaultActivator).rollback(any(), eq(future), any(), eq(rollbackManager));
    }

    @Test
    void GIVEN_snapshot_read_interrupted_WHEN_starting_carried_rollback_THEN_propagate_interruption()
            throws Exception {
        Deployment deployment = mock(Deployment.class);
        doThrow(new ClosedByInterruptException()).when(defaultActivator).createRollbackManagerFromSnapshot(any(Deployment.class));

        try {
            assertThrows(InterruptedException.class,
                    () -> defaultActivator.rollbackCarriedSnapshot(deployment, new IOException("deployment")));
            assertTrue(Thread.interrupted(), "interrupt status must be restored for the caller");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_publish_queue_interrupted_WHEN_carried_rollback_runs_THEN_propagate_interruption()
            throws Exception {
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager =
                mock(DeploymentConfigMerger.AggregateServicesChangeManager.class);
        doReturn(rollbackManager).when(defaultActivator).createRollbackManagerFromSnapshot(any(Deployment.class));
        doReturn(1L).when(defaultActivator).rollbackConfig(any(), any());
        when(context.runOnPublishQueueAndWait(any(Crashable.class)))
                .thenReturn(new InterruptedException("shutdown"));

        try {
            assertThrows(InterruptedException.class,
                    () -> defaultActivator.rollbackCarriedSnapshot(deployment, new IOException("deployment")));
            assertTrue(Thread.interrupted(), "interrupt status must be restored for the caller");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_carried_rollback_interrupted_WHEN_waiting_THEN_propagate_interruption() throws Exception {
        Deployment deployment = createDeployment(FailureHandlingPolicy.ROLLBACK);
        DeploymentConfigMerger.AggregateServicesChangeManager rollbackManager =
                mock(DeploymentConfigMerger.AggregateServicesChangeManager.class);
        doReturn(rollbackManager).when(defaultActivator).createRollbackManagerFromSnapshot(any(Deployment.class));
        doAnswer(invocation -> {
            CompletableFuture<DeploymentResult> rollbackFuture = invocation.getArgument(1);
            rollbackFuture.completeExceptionally(new InterruptedException("shutdown"));
            return null;
        }).when(defaultActivator).rollback(any(), any(), any(), eq(rollbackManager));

        try {
            assertThrows(InterruptedException.class,
                    () -> defaultActivator.rollbackCarriedSnapshot(deployment, new IOException("deployment")));
            assertTrue(Thread.interrupted(), "interrupt status must be restored for the caller");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_endpoint_switch_with_DO_NOTHING_WHEN_failure_THEN_rollback_performed(
            ExtensionContext extContext) throws Exception {
        ignoreExceptionOfType(extContext, ServiceUpdateException.class);
        when(endpointSwitchState.isEndpointSwitchDeployment("testId")).thenReturn(true);

        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();

        // First call: updateConfiguration. Second call: setDesiredState returns failure.
        AtomicInteger callCount = new AtomicInteger();
        doAnswer(i -> {
            if (callCount.getAndIncrement() == 0) {
                ((Crashable) i.getArgument(0)).run();
                return null;
            }
            return new ServiceUpdateException("test failure");
        }).when(context).runOnPublishQueueAndWait(any(Crashable.class));

        doReturn(-1L).when(defaultActivator).rollbackConfig(any(), any());

        defaultActivator.activate(createNewConfig(), createDeployment(FailureHandlingPolicy.DO_NOTHING),
                System.currentTimeMillis(), future);

        verify(defaultActivator).rollbackConfig(any(), any());
    }

    @Test
    void GIVEN_non_endpoint_switch_with_DO_NOTHING_WHEN_failure_THEN_no_rollback(
            ExtensionContext extContext) throws Exception {
        ignoreExceptionOfType(extContext, ServiceUpdateException.class);
        // DeploymentService creates the deployment directory before submitting any deployment.
        when(deploymentDirectoryManager.hasOngoingDeploymentDirectory()).thenReturn(true);
        when(endpointSwitchState.isEndpointSwitchDeployment("testId")).thenReturn(false);

        CompletableFuture<DeploymentResult> future = new CompletableFuture<>();

        AtomicInteger callCount = new AtomicInteger();
        doAnswer(i -> {
            if (callCount.getAndIncrement() == 0) {
                ((Crashable) i.getArgument(0)).run();
                return null;
            }
            return new ServiceUpdateException("test failure");
        }).when(context).runOnPublishQueueAndWait(any(Crashable.class));

        defaultActivator.activate(createNewConfig(), createDeployment(FailureHandlingPolicy.DO_NOTHING),
                System.currentTimeMillis(), future);

        assertEquals(DeploymentResult.DeploymentStatus.FAILED_ROLLBACK_NOT_REQUESTED,
                future.get().getDeploymentStatus());
        // The snapshot is now taken for every failure policy: an interrupted deployment must be recoverable
        // whether or not a failed one would roll back.
        verify(deploymentDirectoryManager).takeRollbackSnapshotUnlessPresent();
    }

    private Deployment createDeployment(FailureHandlingPolicy policy) {
        DeploymentDocument doc = DeploymentDocument.builder()
                .deploymentId("testId")
                .failureHandlingPolicy(policy)
                .timestamp(0L)
                .build();
        Deployment deployment = mock(Deployment.class);
        when(deployment.getDeploymentDocumentObj()).thenReturn(doc);
        lenient().when(deployment.getId()).thenReturn("testId");
        return deployment;
    }

    private GreengrassService mockDeployedService(String name, boolean broken) throws Exception {
        GreengrassService service = mock(GreengrassService.class);
        when(service.isBuiltin()).thenReturn(false);
        when(service.getServiceName()).thenReturn(name);
        when(service.currentOrReportedStateIs(State.BROKEN)).thenReturn(broken);
        when(kernel.locate(name)).thenReturn(service);
        return service;
    }

    private Map<String, Object> createNewConfig() {
        Map<String, Object> newConfig = new HashMap<>();
        newConfig.put(SERVICES_NAMESPACE_TOPIC, new HashMap<>());
        return newConfig;
    }

    @Test
    void GIVEN_builtins_missing_from_dependency_graph_WHEN_deployment_merge_runs_THEN_builtin_config_is_retained()
            throws Exception {
        // The dependency graph is damaged: orderedDependencies() contains no builtin services
        // (beforeEach stubs it to an empty list) even though the builtin services are running.
        UpdateBehaviorTree behavior = defaultActivator.createDeploymentMergeBehavior(
                System.currentTimeMillis(), createNewConfig());

        // Builtin merge protection must be present regardless of the dependency graph state
        Map<String, UpdateBehaviorTree> servicesOverrides =
                behavior.getChildOverride().get(SERVICES_NAMESPACE_TOPIC).getChildOverride();
        for (String builtinName : KernelLifecycle.AUTOSTART_BUILTIN_SERVICE_NAMES) {
            UpdateBehaviorTree override = servicesOverrides.get(builtinName);
            assertNotNull(override, builtinName + " must have a merge behavior override");
            assertEquals(UpdateBehaviorTree.UpdateBehavior.MERGE, override.getBehavior(),
                    builtinName + " must have a MERGE override");
        }

        // Applying a deployment merge which does not contain the builtin must retain its config subtree
        try (Context realContext = new Context()) {
            Configuration realConfig = new Configuration(realContext);
            realConfig.lookup(SERVICES_NAMESPACE_TOPIC, "DeploymentService", "GroupToRootComponents",
                    "thinggroup/testGroup", "testComponent", "version").withValue("1.0.0");
            realConfig.lookup(SERVICES_NAMESPACE_TOPIC, "removedService", "version").withValue("1.0.0");
            realContext.waitForPublishQueueToClear();

            realConfig.updateMap(createNewConfig(), behavior);
            realContext.waitForPublishQueueToClear();

            assertNotNull(realConfig.findTopics(SERVICES_NAMESPACE_TOPIC, "DeploymentService",
                            "GroupToRootComponents"),
                    "builtin service config must survive a merge while missing from the dependency graph");
            assertNull(realConfig.findTopics(SERVICES_NAMESPACE_TOPIC, "removedService"),
                    "non-builtin service absent from the deployment must still be removed");
        }
    }

    @Test
    void GIVEN_builtin_config_missing_from_snapshot_WHEN_rollback_replays_THEN_builtin_config_is_retained()
            throws Exception {
        UpdateBehaviorTree behavior = defaultActivator.createRollbackMergeBehavior();

        try (Context realContext = new Context()) {
            Configuration realConfig = new Configuration(realContext);
            realConfig.lookup(SERVICES_NAMESPACE_TOPIC, "FleetStatusService", "sequenceNumber").withValue(34);
            realConfig.lookup(SERVICES_NAMESPACE_TOPIC, "removedService", "version").withValue("1.0.0");
            realContext.waitForPublishQueueToClear();

            // Snapshot tlog which contains neither the builtin nor the non-builtin service, as produced
            // when the snapshot was dumped while the builtin's config subtree was detached from the tree
            Path snapshot = Files.createTempFile("rollback_snapshot", ".tlog");
            try {
                Files.write(snapshot, Collections.singletonList(
                        "{\"TS\":1,\"TP\":[\"system\",\"thingName\"],\"W\":\"changed\",\"V\":\"testThing\"}"),
                        StandardCharsets.UTF_8);

                ConfigurationReader.updateFromTLog(realConfig, snapshot, true, null, behavior);
                realContext.waitForPublishQueueToClear();

                assertNotNull(realConfig.find(SERVICES_NAMESPACE_TOPIC, "FleetStatusService", "sequenceNumber"),
                        "builtin service config must survive a rollback whose snapshot lacks it");
                assertNull(realConfig.findTopics(SERVICES_NAMESPACE_TOPIC, "removedService"),
                        "non-builtin service absent from the snapshot must still be discarded");
            } finally {
                Files.deleteIfExists(snapshot);
            }
        }
    }
}
