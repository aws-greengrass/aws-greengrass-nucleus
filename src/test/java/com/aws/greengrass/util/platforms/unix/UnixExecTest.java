/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.logging.impl.GreengrassLogMessage;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.logging.impl.Slf4jLogAdapter;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

@ExtendWith({GGExtension.class})
@DisabledOnOs(OS.WINDOWS)
class UnixExecTest {

    @AfterEach
    void resetSudoDetection() {
        SudoCapabilityDetector.pinCapabilityForTesting(null);
    }

    private static List<String> listedNames(String... argv) {
        List<String> preserve = Arrays.stream(argv).filter(a -> a.startsWith("--preserve-env="))
                .collect(Collectors.toList());
        assertThat(preserve, hasSize(1));
        return Arrays.asList(preserve.get(0).substring("--preserve-env=".length()).split(","));
    }

    @Test
    void GIVEN_setenv_and_jvm_env_WHEN_getCommand_on_sudo_rs_THEN_names_listed_and_values_not() throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        try (UnixExec exec = new UnixExec()) {
            exec.withExec("echo", "hello").withUser("foo").withGroup("bar");
            exec.setenv("ANSWER", "42").setenv("SVCUID", "svcuid-secret-value");

            String[] argv = exec.getCommand();
            List<String> names = listedNames(argv);
            assertThat(names, hasItems("ANSWER", "SVCUID"));
            // HOME comes from the default environment and PATH is inherited: sudo sets both for the target user
            assertThat(names, not(hasItem("HOME")));
            assertThat(names, not(hasItem("PATH")));
            assertThat(Arrays.asList(argv), not(hasItem("-E")));
            for (String arg : argv) {
                assertThat(arg.contains("svcuid-secret-value"), is(false));
            }
            assertThat(Arrays.asList(argv).subList(0, 3), is(Arrays.asList("sudo", "-n", "-H")));
            assertThat(Arrays.asList(argv).subList(argv.length - 7, argv.length),
                    is(Arrays.asList("-u", "foo", "-g", "bar", "--", "echo", "hello")));
        }
    }

    @Test
    void GIVEN_setenv_of_names_classic_sudo_removes_WHEN_getCommand_on_sudo_rs_THEN_not_listed() throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        try (UnixExec exec = new UnixExec()) {
            exec.withExec("echo", "hello").withUser("foo");
            // Classic sudo removes these even with -E, so a recipe Setenv of them never reaches the component there
            exec.setenv("PYTHONPATH", "/opt/x/py").setenv("LD_LIBRARY_PATH", "/opt/x/lib")
                    .setenv("JAVA_TOOL_OPTIONS", "-Xmx64m").setenv("PATH", "/opt/x/bin:/usr/bin")
                    .setenv("ANSWER", "42");

            List<String> names = listedNames(exec.getCommand());
            assertThat(names, hasItem("ANSWER"));
            for (String removed : Arrays.asList("PYTHONPATH", "LD_LIBRARY_PATH", "JAVA_TOOL_OPTIONS", "PATH")) {
                assertThat(names, not(hasItem(removed)));
            }
        }
    }

    @Test
    void GIVEN_setenv_after_user_is_set_WHEN_getCommand_THEN_late_name_included() throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        try (UnixExec exec = new UnixExec()) {
            exec.withExec("echo", "hello").withUser("foo");
            assertThat(listedNames(exec.getCommand()), not(hasItem("GREENGRASS_COMPONENT_VERSION")));
            exec.setenv("GREENGRASS_COMPONENT_VERSION", "1.0.0");
            assertThat(listedNames(exec.getCommand()), hasItem("GREENGRASS_COMPONENT_VERSION"));
        }
    }

    @Test
    void GIVEN_classic_sudo_WHEN_getCommand_THEN_legacy_argv() throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.CLASSIC);
        try (UnixExec exec = new UnixExec()) {
            exec.withExec("echo", "hello").withUser("foo").withGroup("bar");
            exec.setenv("SVCUID", "svcuid-secret-value");
            assertThat(exec.getCommand(),
                    arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "-g", "bar", "--", "echo", "hello"));
        }
    }

    @Test
    void GIVEN_no_user_WHEN_getCommand_THEN_no_sudo() throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        try (UnixExec exec = new UnixExec()) {
            exec.withExec("echo", "hello");
            exec.setenv("SVCUID", "svcuid-secret-value");
            assertThat(exec.getCommand(), arrayContaining("echo", "hello"));
        }
    }

    // Names of the sudo-env-name-skipped warnings logged while the action runs
    private static List<String> skippedNames(Runnable action) {
        List<String> names = new CopyOnWriteArrayList<>();
        Consumer<GreengrassLogMessage> listener = m -> {
            if ("sudo-env-name-skipped".equals(m.getEventType())) {
                names.add(m.getContexts().get("name"));
            }
        };
        Slf4jLogAdapter.addGlobalListener(listener);
        try {
            action.run();
        } finally {
            Slf4jLogAdapter.removeGlobalListener(listener);
        }
        return names;
    }

    @Test
    void GIVEN_classic_sudo_and_name_a_list_cannot_carry_WHEN_getCommand_THEN_no_skipped_name_warning()
            throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.CLASSIC);
        try (UnixExec exec = new UnixExec()) {
            exec.logger(LogManager.getLogger(UnixExecTest.class).createChild());
            exec.withExec("echo", "hello").withUser("foo");
            exec.setenv("HAS,COMMA", "comma");
            assertThat(skippedNames(exec::getCommand), is(empty()));
        }
    }

    @Test
    void GIVEN_current_user_on_sudo_rs_and_name_a_list_cannot_carry_WHEN_getCommand_THEN_no_sudo_and_no_warning()
            throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        try (UnixExec exec = new UnixExec()) {
            exec.logger(LogManager.getLogger(UnixExecTest.class).createChild());
            exec.withExec("echo", "hello").withUser(System.getProperty("user.name"));
            exec.setenv("HAS,COMMA", "comma");
            assertThat(skippedNames(exec::getCommand), is(empty()));
            assertThat(exec.getCommand(), arrayContaining("echo", "hello"));
        }
    }

    @Test
    void GIVEN_sudo_rs_and_name_a_list_cannot_carry_WHEN_getCommand_twice_THEN_warned_once() throws IOException {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        try (UnixExec exec = new UnixExec()) {
            exec.logger(LogManager.getLogger(UnixExecTest.class).createChild());
            exec.withExec("echo", "hello").withUser("foo");
            exec.setenv("HAS,COMMA", "comma").setenv("ANSWER", "42");
            List<String> warned = skippedNames(() -> {
                exec.getCommand();
                exec.getCommand();
            });
            assertThat(warned, contains("HAS,COMMA"));
            assertThat(listedNames(exec.getCommand()), hasItem("ANSWER"));
            assertThat(listedNames(exec.getCommand()), not(hasItem("HAS")));
        }
    }
}
