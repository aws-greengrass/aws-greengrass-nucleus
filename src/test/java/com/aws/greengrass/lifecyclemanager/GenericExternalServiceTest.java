/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.lifecyclemanager;

import com.aws.greengrass.config.Topic;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.ComponentStatusCode;
import com.aws.greengrass.dependency.State;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.lifecyclemanager.exceptions.ServiceException;
import com.aws.greengrass.testcommons.testutilities.GGServiceTestUtil;
import com.aws.greengrass.util.Exec;
import com.aws.greengrass.util.platforms.Platform;
import com.aws.greengrass.util.platforms.StubResourceController;
import com.aws.greengrass.util.platforms.unix.SudoCapabilityTestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockito.Mock;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICE_LIFECYCLE_NAMESPACE_TOPIC;
import static com.aws.greengrass.lifecyclemanager.LogManagerHelper.SERVICE_CONFIG_LOGGING_TOPICS;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionOfType;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionWithMessage;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GenericExternalServiceTest extends GGServiceTestUtil {
    private GenericExternalService ges;

    @Mock
    private Platform platform;

    @Mock
    private StubResourceController resourceController;

    @BeforeEach
    void beforeEach() {
        lenient().doReturn(Topics.of(context, SERVICE_CONFIG_LOGGING_TOPICS, null))
                .when(config).lookupTopics(eq(SERVICE_CONFIG_LOGGING_TOPICS));
        lenient().doReturn(Topic.of(context, VERSION_CONFIG_KEY, "1.0.0")).when(config).find(eq(VERSION_CONFIG_KEY));
        lenient().when(platform.getSystemResourceController()).thenReturn(resourceController);
        ges = spy(new GenericExternalService(initializeMockedConfig(), platform));
        ges.deviceConfiguration = mock(DeviceConfiguration.class);
    }

    @Test
    void GIVEN_new_config_without_bootstrap_WHEN_isBootstrapRequired_THEN_return_false() {
        assertFalse(ges.isBootstrapRequired(Collections.emptyMap()));
        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_INSTALL_NAMESPACE_TOPIC, "echo done");
            }});
        }}));
        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
            }});
        }}));
        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", null);
            }});
        }}));
    }

    @Test
    void GIVEN_new_config_with_new_version_WHEN_isBootstrapRequired_THEN_return_true() {
        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.1");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, "echo done");
            }});
        }}));

        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.1");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", "echo done");
            }});
        }}));
    }

    @Test
    void GIVEN_new_config_with_new_bootstrap_definition_WHEN_isBootstrapRequired_THEN_return_true() {
        doReturn(Topic.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, "echo complete")).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, "echo done");
            }});
        }}));
        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", "echo done");
            }});
        }}));
    }

    @Test
    void GIVEN_nested_bootstrap_definition_WHEN_isBootstrapRequired_THEN_return_false() {
        Topics bootstrap = Topics.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
        bootstrap.createLeafChild("script").withValue("\necho complete\n");
        doReturn(bootstrap).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                }});
            }});
        }}));
        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                }});
            }});
        }}));
    }

    @Test
    void GIVEN_bootstrap_definition_WHEN_isBootstrapRequired_THEN_key_case_insensitive_value_type_insensitive() {
        Topics bootstrap = Topics.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
        bootstrap.createLeafChild("script").withValue("\necho complete\n");
        bootstrap.createLeafChild("RequiresPrivilege").withValue("true");
        bootstrap.createLeafChild("Timeout").withValue("120");
        doReturn(bootstrap).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("requiresPrivilege", true);
                    put("Timeout", 120);
                }});
            }});
        }}));
        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("RequiresPrivilege", true);
                    put("timeout", 120);
                }});
            }});
        }}));
        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("RequiresPrivilege", true);
                    put("timeout", 100);
                }});
            }});
        }}));
        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put("Bootstrap", new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("RequiresPrivilege", true);
                    put("timeout", 120);
                    put("Setenv", "");
                }});
            }});
        }}));
    }

    // Regression test: a Bootstrap step with a multi-key Setenv map must not be reported as changed
    // on an unchanged redeployment. The stored config is a case-insensitive TreeMap (Topics.toPOJO)
    // while the incoming config is a HashMap (KernelConfigResolver.interpolate); their nested Setenv
    // maps iterate in different key order, so comparing toString() falsely reported a change,
    // rerunning Bootstrap and restarting the core device on every deployment.
    @Test
    void GIVEN_bootstrap_setenv_map_same_content_different_order_WHEN_isBootstrapRequired_THEN_return_false() {
        String[] setenvKeys = {"ARTIFACTS_PATH", "CA_CHAIN", "COMPONENT_CERT",
                "COMPONENT_KEY", "LOCAL_ISSUING_CA", "LOCAL_ISSUING_CA_KEY", "LOCAL_ROOT_CA"};

        Topics bootstrap = Topics.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
        bootstrap.createLeafChild("script").withValue("\necho complete\n");
        Topics storedSetenv = bootstrap.createInteriorChild("Setenv");
        for (String k : setenvKeys) {
            storedSetenv.createLeafChild(k).withValue("/greengrass/v2/work/" + k);
        }
        doReturn(bootstrap).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        // Build the incoming Setenv in reverse-sorted key order (a LinkedHashMap) so its iteration order is
        // guaranteed to differ from the stored side, whose toPOJO() is a sorted case-insensitive TreeMap.
        // This forces the ordering mismatch the old toString()-based comparison broke on, regardless of the
        // specific key names, so the test stays a true regression guard if the keys are ever changed.
        String[] reverseSortedKeys = setenvKeys.clone();
        Arrays.sort(reverseSortedKeys, Comparator.reverseOrder());
        Map<String, Object> incomingSetenv = new LinkedHashMap<>();
        for (String k : reverseSortedKeys) {
            incomingSetenv.put(k, "/greengrass/v2/work/" + k);
        }

        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("Setenv", incomingSetenv);
                }});
            }});
        }}));
    }

    // Control for the fix above: a genuine change to a nested Setenv value must still be detected.
    @Test
    void GIVEN_bootstrap_setenv_value_changed_WHEN_isBootstrapRequired_THEN_return_true() {
        String[] setenvKeys = {"ARTIFACTS_PATH", "CA_CHAIN", "COMPONENT_CERT",
                "COMPONENT_KEY", "LOCAL_ISSUING_CA", "LOCAL_ISSUING_CA_KEY", "LOCAL_ROOT_CA"};

        Topics bootstrap = Topics.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
        bootstrap.createLeafChild("script").withValue("\necho complete\n");
        Topics storedSetenv = bootstrap.createInteriorChild("Setenv");
        for (String k : setenvKeys) {
            storedSetenv.createLeafChild(k).withValue("/greengrass/v2/work/" + k);
        }
        doReturn(bootstrap).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("Setenv", new HashMap<String, Object>() {{
                        for (String k : setenvKeys) {
                            put(k, "/greengrass/v2/work/" + k);
                        }
                        put("LOCAL_ROOT_CA", "/greengrass/v2/work/CHANGED");
                    }});
                }});
            }});
        }}));
    }

    // Edge case now handled correctly by normalization: a key present on both sides with a null value is
    // not a change. (The previous comparison reported it as changed because a null value never matched.)
    @Test
    void GIVEN_bootstrap_key_with_null_value_on_both_sides_WHEN_isBootstrapRequired_THEN_return_false() {
        Topics bootstrap = Topics.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
        bootstrap.createLeafChild("script").withValue("\necho complete\n");
        bootstrap.createLeafChild("RequiresPrivilege");   // null value on the stored side
        doReturn(bootstrap).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        Map<String, Object> incomingBootstrap = new HashMap<>();
        incomingBootstrap.put("script", "\necho complete\n");
        incomingBootstrap.put("RequiresPrivilege", null);

        assertFalse(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, incomingBootstrap);
            }});
        }}));
    }

    // Edge case now handled correctly by normalization: a field that is a map on one side must not be
    // treated as equal to a string that merely prints the same, so it is reported as a change.
    @Test
    void GIVEN_bootstrap_field_map_vs_equivalent_string_WHEN_isBootstrapRequired_THEN_return_true() {
        Topics bootstrap = Topics.of(context, Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, null);
        bootstrap.createLeafChild("script").withValue("\necho complete\n");
        Topics storedSetenv = bootstrap.createInteriorChild("Setenv");
        storedSetenv.createLeafChild("A").withValue("1");
        doReturn(bootstrap).when(config)
                .findNode(eq(SERVICE_LIFECYCLE_NAMESPACE_TOPIC), eq(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC));

        assertTrue(ges.isBootstrapRequired(new HashMap<String, Object>() {{
            put(VERSION_CONFIG_KEY, "1.0.0");
            put(SERVICE_LIFECYCLE_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                put(Lifecycle.LIFECYCLE_BOOTSTRAP_NAMESPACE_TOPIC, new HashMap<String, Object>() {{
                    put("script", "\necho complete\n");
                    put("Setenv", "{A=1}");   // a string that prints like the stored Setenv map
                }});
            }});
        }}));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void GIVEN_runwith_info_WHEN_exec_add_group_THEN_use_runwith() throws Exception {
        ges.runWith = RunWith.builder().user("foo").group("bar").build();

        // classic sudo command line, whatever sudo the test host has
        System.setProperty("aws.greengrass.sudo.envPreservation", "all");
        try (Exec exec = ges.addUserGroup(Platform.getInstance().createNewProcessRunner().withExec("echo", "hello"))) {
            assertThat(exec.getCommand(), arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "-g", "bar",
                    "--", "echo", "hello"));
        } finally {
            System.clearProperty("aws.greengrass.sudo.envPreservation");
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void GIVEN_runwith_info_on_sudo_rs_WHEN_exec_add_group_THEN_preserve_env_list() throws Exception {
        ges.runWith = RunWith.builder().user("foo").group("bar").build();

        // sudo-rs command line, whatever sudo the test host has
        SudoCapabilityTestUtils.pinSudoRs();
        try (Exec exec = ges.addUserGroup(Platform.getInstance().createNewProcessRunner().withExec("echo", "hello"))) {
            exec.setenv("SVCUID", "svcuid-secret-value");
            String[] command = exec.getCommand();
            assertThat(Arrays.asList(command).subList(0, 3), contains("sudo", "-n", "-H"));
            assertThat(command[3], startsWith("--preserve-env="));
            assertThat(Arrays.asList(command[3].substring("--preserve-env=".length()).split(",")),
                    hasItem("SVCUID"));
            assertThat(Arrays.asList(command).subList(command.length - 7, command.length),
                    contains("-u", "foo", "-g", "bar", "--", "echo", "hello"));
            assertThat(String.join(" ", command), not(containsString("svcuid-secret-value")));
        } finally {
            SudoCapabilityTestUtils.resetSudoDetection();
        }
    }

    @Test
    void GIVEN_service_running_WHEN_pause_requested_THEN_pause() throws Exception {
        ges.install();
        ges.startup();
        ges.pause();
        verify(resourceController).pauseComponentProcesses(any(), any());
        assertTrue(ges.isPaused());

        ges.shutdown();
        // On shutdown, expect resume and remove to be invoked.
        verify(resourceController).resumeComponentProcesses(ges);
        verify(resourceController).removeResourceController(ges);
    }

    @Test
    void GIVEN_service_paused_WHEN_pause_fails_THEN_service_exception_thrown(ExtensionContext context)
            throws Exception {
        ignoreExceptionWithMessage(context, "Could not pause");
        doThrow(new IOException("Could not pause")).when(resourceController).pauseComponentProcesses(any(), any());
        ges.install();
        ges.startup();

        assertThrows(ServiceException.class, () -> ges.pause());
        verify(resourceController).pauseComponentProcesses(any(), any());
        assertFalse(ges.isPaused());

        ges.shutdown();

        // On shutdown, expect remove to be invoked. As the component could not be paused, resume should not be invoked
        verify(resourceController, never()).resumeComponentProcesses(ges);
        verify(resourceController).removeResourceController(ges);
    }

    @Test
    void GIVEN_service_paused_WHEN_resume_requested_THEN_resume() throws Exception {
        ges.install();
        ges.startup();
        ges.pause();
        verify(resourceController).pauseComponentProcesses(any(), any());
        assertTrue(ges.isPaused());

        ges.resume();
        verify(resourceController).resumeComponentProcesses(ges);
        assertFalse(ges.isPaused());

        ges.shutdown();
        // On shutdown, expect remove to be invoked. As the component was already resumed, resume should
        // not be invoked again
        verify(resourceController).resumeComponentProcesses(ges);
        verify(resourceController).removeResourceController(ges);
    }

    @Test
    void GIVEN_service_paused_WHEN_resume_fails_THEN_retry_and_succeed(ExtensionContext context) throws Exception {
        ignoreExceptionWithMessage(context, "Could not resume");
        doThrow(new IOException("Could not resume")).doThrow(new IOException("Could not resume")).doNothing()
                .when(resourceController).resumeComponentProcesses(ges);
        ges.install();
        ges.startup();
        ges.pause();
        verify(resourceController).pauseComponentProcesses(any(), any());
        assertTrue(ges.isPaused());

        ges.resume();
        // Should be retried 3 times
        verify(resourceController, times(3)).resumeComponentProcesses(ges);
        assertFalse(ges.isPaused());

        ges.shutdown();
        // On shutdown, expect remove to be invoked. As the component was already resumed paused, resume should
        // not be invoked again
        verify(resourceController, times(3)).resumeComponentProcesses(ges);
        verify(resourceController).removeResourceController(ges);
    }

    @Test
    void GIVEN_service_paused_WHEN_resume_fails_all_attempts_THEN_service_exception_thrown_service_restarted(
            ExtensionContext context) throws Exception {
        ignoreExceptionWithMessage(context, "Could not resume");
        doThrow(new IOException("Could not resume")).doThrow(new IOException("Could not resume"))
                .doThrow(new IOException("Could not resume")).when(resourceController).resumeComponentProcesses(ges);
        ges.install();
        ges.startup();
        ges.pause();
        verify(resourceController).pauseComponentProcesses(any(), any());
        assertTrue(ges.isPaused());

        assertThrows(ServiceException.class, () -> ges.resume());
        // Should be retried 3 times
        verify(resourceController, times(3)).resumeComponentProcesses(ges);
        verify(ges).requestRestart();
        // Tracking flag should still be reset
        assertFalse(ges.isPaused());
    }

    @Test
    void GIVEN_service_paused_WHEN_shutdown_requested_and_resume_fails_THEN_service_force_stopped(
            ExtensionContext context) throws Exception {
        ignoreExceptionOfType(context, ServiceException.class);
        ignoreExceptionWithMessage(context, "Could not resume");
        doThrow(new IOException("Could not resume")).when(resourceController).resumeComponentProcesses(ges);

        ges.install();
        ges.startup();
        ges.pause();
        verify(resourceController).pauseComponentProcesses(any(), any());
        assertTrue(ges.isPaused());

        ges.shutdown();
        // On shutdown, expect resume (without retry) and remove to be invoked.
        verify(resourceController).resumeComponentProcesses(ges);
        verify(resourceController).removeResourceController(ges);
        // Tracking flag should still be reset
        assertFalse(ges.isPaused());
    }

    @Test
    void GIVEN_startup_callback_WHEN_generation_changed_and_state_is_running_THEN_non_zero_exit_ignored() throws Exception {
        AtomicReference<IntConsumer> capturedCallback = new AtomicReference<>();
        AtomicLong stateGeneration = new AtomicLong(1);

        lenient().doReturn(stateGeneration.get()).when(ges).getStateGeneration();
        lenient().doReturn(State.STARTING).when(ges).getState();
        doNothing().when(ges).cacheShutdownExec();
        doNothing().when(ges).stopAllLifecycleProcesses();

        // Create RunResult using reflection since it's a private class
        Class<?> runResultClass = Class.forName(
                "com.aws.greengrass.lifecyclemanager.GenericExternalService$RunResult");
        Constructor<?> constructor = runResultClass.getDeclaredConstructor(
                GreengrassService.RunStatus.class, Exec.class, ComponentStatusCode.class);
        constructor.setAccessible(true);
        Object runResult = constructor.newInstance(GreengrassService.RunStatus.NothingDone, null, null);

        doAnswer(invocation -> {
            capturedCallback.set(invocation.getArgument(1));
            // Simulate generation change and state transition to RUNNING before callback executes
            stateGeneration.incrementAndGet();
            doReturn(stateGeneration.get()).when(ges).getStateGeneration();
            doReturn(State.RUNNING).when(ges).getState();
            return runResult;
        }).when(ges).run(eq(Lifecycle.LIFECYCLE_STARTUP_NAMESPACE_TOPIC), any(IntConsumer.class), any());

        ges.startup();

        // Execute callback with non-zero exit code - should NOT call serviceErrored since generation differs
        capturedCallback.get().accept(1);

        verify(ges, never()).serviceErrored(any(ComponentStatusCode.class), any(Integer.class), any(String.class));
    }

    // AC1 & AC3: Uninstall script runs with environment variables
    @Test
    @SuppressWarnings("PMD.CloseResource")
    void GIVEN_service_with_uninstall_script_WHEN_uninstall_THEN_script_executes_with_environment_variables() throws Exception {
        Class<?> runResultClass = Class.forName(
                "com.aws.greengrass.lifecyclemanager.GenericExternalService$RunResult");
        Constructor<?> constructor = runResultClass.getDeclaredConstructor(
                GreengrassService.RunStatus.class, Exec.class, ComponentStatusCode.class);
        constructor.setAccessible(true);
        
        Exec mockExec = mock(Exec.class);
        when(mockExec.setenv(any(), any())).thenReturn(mockExec);
        Object runResult = constructor.newInstance(GreengrassService.RunStatus.OK, mockExec, ComponentStatusCode.NONE);

        doReturn(runResult).when(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));

        ges.uninstall();

        verify(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        verify(mockExec).setenv(eq("GREENGRASS_COMPONENT_VERSION"), eq("1.0.0"));
    }

    // AC2: Uninstall script failure will not fail deployment
    @Test
    void GIVEN_service_with_uninstall_script_WHEN_uninstall_fails_THEN_exception_caught_and_logged() throws Exception {
        doThrow(new InterruptedException("Uninstall script failed")).when(ges)
                .run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));

        // Uninstall should complete without throwing exception
        ges.uninstall();
        
        verify(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        // Verify thread interrupt flag is set
        assertTrue(Thread.interrupted(), "Thread interrupt status should be set after InterruptedException");
    }

    // AC7: Component lifecycle state transitions - this should be tested in integration tests
    // Unit tests cannot properly verify state transitions without full lifecycle context
    @Test
    void GIVEN_service_WHEN_uninstall_called_THEN_run_method_invoked() throws Exception {
        Class<?> runResultClass = Class.forName(
                "com.aws.greengrass.lifecyclemanager.GenericExternalService$RunResult");
        Constructor<?> constructor = runResultClass.getDeclaredConstructor(
                GreengrassService.RunStatus.class, Exec.class, ComponentStatusCode.class);
        constructor.setAccessible(true);
        Object runResult = constructor.newInstance(GreengrassService.RunStatus.NothingDone, null, null);

        doReturn(runResult).when(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        
        ges.uninstall();
        
        verify(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
    }

    // AC4 & AC5: Timeout behavior - should be tested in integration tests with real timeout configuration
    // Unit tests with mocked uninstall() don't actually test timeout behavior
    @Test
    void GIVEN_service_with_uninstall_script_WHEN_interrupted_during_execution_THEN_handles_gracefully() throws Exception {
        doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            throw new InterruptedException("Interrupted");
        }).when(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        
        ges.uninstall();
        
        verify(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        assertTrue(Thread.interrupted(), "Thread interrupt status should be preserved");
    }

    // AC6: Skip-if functionality - should be tested in integration tests with real configuration
    // This unit test verifies uninstall completes when no script is defined (NothingDone status)
    @Test
    void GIVEN_service_with_no_uninstall_script_WHEN_uninstall_THEN_completes_without_execution() throws Exception {
        Class<?> runResultClass = Class.forName(
                "com.aws.greengrass.lifecyclemanager.GenericExternalService$RunResult");
        Constructor<?> constructor = runResultClass.getDeclaredConstructor(
                GreengrassService.RunStatus.class, Exec.class, ComponentStatusCode.class);
        constructor.setAccessible(true);
        Object runResult = constructor.newInstance(GreengrassService.RunStatus.NothingDone, null, null);

        doReturn(runResult).when(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        
        ges.uninstall();
        
        verify(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
    }

    // AC8: Privilege support - verify doExec is called when present
    @Test
    @SuppressWarnings("PMD.CloseResource")
    void GIVEN_service_with_uninstall_script_WHEN_uninstall_THEN_doExec_invoked() throws Exception {
        Class<?> runResultClass = Class.forName(
                "com.aws.greengrass.lifecyclemanager.GenericExternalService$RunResult");
        Constructor<?> constructor = runResultClass.getDeclaredConstructor(
                GreengrassService.RunStatus.class, Exec.class, ComponentStatusCode.class);
        constructor.setAccessible(true);

        Exec mockExec = mock(Exec.class);
        when(mockExec.setenv(any(), any())).thenReturn(mockExec);
        
        AtomicReference<Boolean> doExecCalled = new AtomicReference<>(false);
        
        Object runResult = constructor.newInstance(GreengrassService.RunStatus.OK, mockExec, ComponentStatusCode.NONE);
        
        // Use reflection to set doExec field with a CrashableSupplier
        java.lang.reflect.Field doExecField = runResultClass.getDeclaredField("doExec");
        doExecField.setAccessible(true);
        com.aws.greengrass.util.CrashableSupplier<Void, InterruptedException> doExec = () -> {
            doExecCalled.set(true);
            return null;
        };
        doExecField.set(runResult, doExec);

        doReturn(runResult).when(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));

        ges.uninstall();

        assertTrue(doExecCalled.get(), "doExec should be invoked when present");
        verify(mockExec).setenv(eq("GREENGRASS_COMPONENT_VERSION"), eq("1.0.0"));
    }

    // Edge Case: Uninstall with no script defined
    @Test
    void GIVEN_service_with_no_uninstall_script_WHEN_uninstall_THEN_completes_successfully() throws Exception {
        Class<?> runResultClass = Class.forName(
                "com.aws.greengrass.lifecyclemanager.GenericExternalService$RunResult");
        Constructor<?> constructor = runResultClass.getDeclaredConstructor(
                GreengrassService.RunStatus.class, Exec.class, ComponentStatusCode.class);
        constructor.setAccessible(true);
        Object runResult = constructor.newInstance(GreengrassService.RunStatus.NothingDone, null, null);

        doReturn(runResult).when(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));

        ges.uninstall();

        verify(ges).run(eq(Lifecycle.LIFECYCLE_UNINSTALL_NAMESPACE_TOPIC), eq(null), any(), eq(false));
        // Verify no exception thrown when no script is defined
    }
}
