/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.logging.impl.GreengrassLogMessage;
import com.aws.greengrass.logging.impl.Slf4jLogAdapter;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.platforms.unix.SudoCapabilityDetector.BinaryKey;
import com.aws.greengrass.util.platforms.unix.SudoCapabilityDetector.Capability;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ExtendWith({GGExtension.class})
@DisabledOnOs(OS.WINDOWS)
class SudoCapabilityDetectorTest {
    private static final Path SUDO = Paths.get("/usr/bin/sudo");
    private static final BinaryKey SUDO_RS =
            new BinaryKey(SUDO, Paths.get("/usr/lib/cargo/bin/sudo"), 1_000L, 2_000L);
    private static final BinaryKey CLASSIC = new BinaryKey(SUDO, Paths.get("/usr/bin/sudo.ws"), 3_000L, 4_000L);

    private final AtomicReference<BinaryKey> binary = new AtomicReference<>(SUDO_RS);
    private final AtomicReference<String> versionLine = new AtomicReference<>("sudo-rs 0.2.13-0ubuntu1.2");
    private final AtomicReference<IOException> probeFailure = new AtomicReference<>();
    private final AtomicInteger probes = new AtomicInteger();
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final List<GreengrassLogMessage> logs = new CopyOnWriteArrayList<>();
    private final Consumer<GreengrassLogMessage> listener = m -> {
        if ("sudo-capability-detected".equals(m.getEventType())) {
            logs.add(m);
        }
    };
    private SudoCapabilityDetector detector;

    @BeforeEach
    void setUp() {
        detector = new SudoCapabilityDetector(binary::get, sudo -> {
            probes.incrementAndGet();
            IOException failure = probeFailure.get();
            if (failure != null) {
                throw failure;
            }
            return versionLine.get();
        }, now::get);
        Slf4jLogAdapter.addGlobalListener(listener);
    }

    @AfterEach
    void tearDown() {
        Slf4jLogAdapter.removeGlobalListener(listener);
        System.clearProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY);
    }

    private List<GreengrassLogMessage> logsAt(String level) {
        return logs.stream().filter(m -> level.equals(m.getLevel())).collect(Collectors.toList());
    }

    // Warnings that the list override was ignored
    private List<GreengrassLogMessage> ignoredListWarnings() {
        return logsAt("WARN").stream().filter(m -> "list".equals(m.getContexts().get("override")))
                .collect(Collectors.toList());
    }

    // A stand-in for sudo: a shell script with these lines
    private static Path fakeSudo(Path dir, String... scriptLines) throws IOException {
        Path sudo = dir.resolve("sudo");
        Files.write(sudo, ("#!/bin/sh\n" + String.join("\n", scriptLines) + "\n").getBytes(StandardCharsets.UTF_8));
        assertThat(sudo.toFile().setExecutable(true), is(true));
        return sudo;
    }

    @Test
    void GIVEN_classic_version_lines_WHEN_parse_THEN_classic() {
        for (String line : new String[]{"Sudo version 1.9.17p2", "Sudo version 1.8.20p2", "Sudo version 1.9.15p5"}) {
            assertThat(line, SudoCapabilityDetector.parse(line).getCapability(), is(Capability.CLASSIC));
        }
        assertThat(SudoCapabilityDetector.parse("Sudo version 1.9.17p2").getVersion(), is("1.9.17p2"));
    }

    @Test
    void GIVEN_sudo_rs_0_2_7_or_later_WHEN_parse_THEN_list_supported() {
        for (String line : new String[]{"sudo-rs 0.2.13", "sudo-rs 0.2.7", "sudo-rs 0.2.8", "sudo-rs 0.2.15",
                "sudo-rs 1.0.0", "sudo-rs 0.3.0", "sudo-rs 0.2.13-0ubuntu1.2"}) {
            assertThat(line, SudoCapabilityDetector.parse(line).getCapability(), is(Capability.SUDO_RS_WITH_LIST));
        }
    }

    @Test
    void GIVEN_sudo_rs_older_than_0_2_7_WHEN_parse_THEN_list_not_supported() {
        for (String line : new String[]{"sudo-rs 0.2.6", "sudo-rs 0.2.5", "sudo-rs 0.1.9"}) {
            assertThat(line, SudoCapabilityDetector.parse(line).getCapability(),
                    is(Capability.SUDO_RS_WITHOUT_LIST));
        }
    }

    @Test
    void GIVEN_unrecognized_output_WHEN_parse_THEN_unrecognized() {
        for (String line : new String[]{"garbage", "Sudo version x.y", "sudo-rs", "sudo-rs abc", "doas 6.8",
                "sudo-rs 99999999999.0.0", "sudo-rs version 2.0"}) {
            assertThat(line, SudoCapabilityDetector.parse(line).getCapability(), is(Capability.UNRECOGNIZED));
        }
    }

    @Test
    void GIVEN_no_output_WHEN_parse_THEN_unknown_and_retried() {
        for (String line : new String[]{null, "", "   "}) {
            assertThat(line, SudoCapabilityDetector.parse(line).getCapability(), is(Capability.UNKNOWN));
            assertThat(line, SudoCapabilityDetector.parse(line).isRetryable(), is(true));
        }
    }

    @Test
    void GIVEN_sudo_not_on_PATH_WHEN_detect_THEN_unknown_without_probe() {
        binary.set(null);
        assertThat(detector.detect(), is(Capability.UNKNOWN));
        assertThat(probes.get(), is(0));
    }

    @Test
    void GIVEN_same_binary_WHEN_detect_twice_THEN_probe_runs_once_and_info_logged_once() {
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        assertThat(probes.get(), is(1));
        List<GreengrassLogMessage> info = logsAt("INFO");
        assertThat(info, hasSize(1));
        assertThat(info.get(0).getContexts().get("flavor"), is("sudo-rs"));
        assertThat(info.get(0).getContexts().get("version"), is("0.2.13-0ubuntu1.2"));
        assertThat(info.get(0).getContexts().get("envMode"), is("list"));
        assertThat(info.get(0).getContexts().get("path"), is("/usr/lib/cargo/bin/sudo"));
    }

    @Test
    void GIVEN_binary_switched_WHEN_detect_THEN_probe_reruns_and_new_result_logged() {
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        binary.set(CLASSIC);
        versionLine.set("Sudo version 1.9.17p2");
        assertThat(detector.detect(), is(Capability.CLASSIC));
        binary.set(SUDO_RS);
        versionLine.set("sudo-rs 0.2.13-0ubuntu1.2");
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        assertThat(probes.get(), is(3));
        List<String> flavors = logsAt("INFO").stream().map(m -> m.getContexts().get("flavor"))
                .collect(Collectors.toList());
        assertThat(flavors.toString(), is("[sudo-rs, classic, sudo-rs]"));
    }

    @Test
    void GIVEN_binary_modified_in_place_WHEN_detect_THEN_probe_reruns() {
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        binary.set(new BinaryKey(SUDO, SUDO_RS.getRealPath(), SUDO_RS.getLastModifiedMillis() + 1,
                SUDO_RS.getSize()));
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        assertThat(probes.get(), is(2));
    }

    @Test
    void GIVEN_probe_failure_WHEN_detect_THEN_unknown_retried_only_after_5_minutes_and_warned_once() {
        probeFailure.set(new IOException("sudo -V did not finish within 5 seconds"));
        assertThat(detector.detect(), is(Capability.UNKNOWN));
        now.addAndGet(TimeUnit.MINUTES.toMillis(4));
        assertThat(detector.detect(), is(Capability.UNKNOWN));
        assertThat(probes.get(), is(1));

        now.addAndGet(TimeUnit.MINUTES.toMillis(2));
        assertThat(detector.detect(), is(Capability.UNKNOWN));
        assertThat(probes.get(), is(2));
        List<GreengrassLogMessage> warn = logsAt("WARN");
        assertThat(warn, hasSize(1));
        assertThat(warn.get(0).getContexts().get("detail"), containsString("did not finish"));

        probeFailure.set(null);
        now.addAndGet(TimeUnit.MINUTES.toMillis(6));
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITH_LIST));
        assertThat(probes.get(), is(3));
    }

    @Test
    void GIVEN_unrecognized_output_WHEN_detect_THEN_unrecognized_kept_for_that_binary_and_warned_once() {
        versionLine.set("something else 1.0");
        assertThat(detector.detect(), is(Capability.UNRECOGNIZED));
        now.addAndGet(TimeUnit.MINUTES.toMillis(10));
        assertThat(detector.detect(), is(Capability.UNRECOGNIZED));
        assertThat(probes.get(), is(1));
        assertThat(logsAt("WARN"), hasSize(1));
        assertThat(logsAt("WARN").get(0).getContexts().get("detail"), is("something else 1.0"));
    }

    @Test
    void GIVEN_sudo_rs_older_than_0_2_7_WHEN_detect_twice_THEN_one_error_naming_the_fix() {
        versionLine.set("sudo-rs 0.2.5");
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITHOUT_LIST));
        assertThat(detector.detect(), is(Capability.SUDO_RS_WITHOUT_LIST));
        List<GreengrassLogMessage> errors = logsAt("ERROR");
        assertThat(errors, hasSize(1));
        assertThat(errors.get(0).getMessage(), containsString("0.2.7"));
        assertThat(errors.get(0).getMessage(), containsString("first sudo on the PATH of the Greengrass service"));
        assertThat(errors.get(0).getContexts().get("invocationPath"), is("/usr/bin/sudo"));
        assertThat(detector.useEnvironmentNameList(), is(false));
    }

    @Test
    void GIVEN_concurrent_callers_WHEN_detect_THEN_single_probe() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<Capability>> results = new CopyOnWriteArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return detector.detect();
                }));
            }
            start.countDown();
            for (Future<Capability> result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS), is(Capability.SUDO_RS_WITH_LIST));
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(probes.get(), is(1));
    }

    @Test
    void GIVEN_override_all_WHEN_useEnvironmentNameList_THEN_E_without_probe() {
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "all");
        assertThat(detector.useEnvironmentNameList(), is(false));
        assertThat(probes.get(), is(0));
    }

    @Test
    void GIVEN_override_list_and_sudo_that_is_not_classic_WHEN_useEnvironmentNameList_THEN_name_list() {
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, " List ");
        assertThat(detector.useEnvironmentNameList(), is(true));
        // the case the override is for: a sudo that ignores -E, with a version line this class does not know
        binary.set(new BinaryKey(SUDO, Paths.get("/opt/other/sudo"), 5_000L, 6_000L));
        versionLine.set("sudo-rs version 2.0");
        assertThat(detector.useEnvironmentNameList(), is(true));
        binary.set(new BinaryKey(SUDO, Paths.get("/opt/old/sudo"), 7_000L, 8_000L));
        versionLine.set("sudo-rs 0.2.5");
        assertThat(detector.useEnvironmentNameList(), is(true));
        assertThat(ignoredListWarnings(), hasSize(0));
    }

    @Test
    void GIVEN_override_list_on_classic_sudo_WHEN_useEnvironmentNameList_THEN_E_and_one_warning() {
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "list");
        binary.set(CLASSIC);
        versionLine.set("Sudo version 1.9.15p5");
        assertThat(detector.useEnvironmentNameList(), is(false));
        assertThat(detector.useEnvironmentNameList(), is(false));
        List<GreengrassLogMessage> warnings = ignoredListWarnings();
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).getContexts().get("capability"), is("CLASSIC"));
        assertThat(warnings.get(0).getMessage(), containsString("classic sudo writes the value"));
        assertThat(logsAt("INFO").get(0).getContexts().get("envMode"), is("all"));
    }

    @Test
    void GIVEN_override_list_and_no_answer_from_sudo_WHEN_useEnvironmentNameList_THEN_E_until_sudo_answers() {
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "list");
        probeFailure.set(new IOException("sudo -V did not finish within 5 seconds"));
        assertThat(detector.useEnvironmentNameList(), is(false));
        binary.set(null);
        assertThat(detector.useEnvironmentNameList(), is(false));
        assertThat(ignoredListWarnings(), hasSize(1));
        assertThat(ignoredListWarnings().get(0).getContexts().get("capability"), is("UNKNOWN"));

        binary.set(SUDO_RS);
        probeFailure.set(null);
        now.addAndGet(TimeUnit.MINUTES.toMillis(6));
        assertThat(detector.useEnvironmentNameList(), is(true));
    }

    @Test
    void GIVEN_auto_or_empty_or_invalid_override_WHEN_useEnvironmentNameList_THEN_detection_decides() {
        assertThat(detector.useEnvironmentNameList(), is(true));
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "auto");
        assertThat(detector.useEnvironmentNameList(), is(true));
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "");
        assertThat(detector.useEnvironmentNameList(), is(true));
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "sometimes");
        assertThat(detector.useEnvironmentNameList(), is(true));
        assertThat(detector.useEnvironmentNameList(), is(true));
        assertThat(logsAt("WARN"), hasSize(1));
        assertThat(logsAt("WARN").get(0).getContexts().get("override"), is("sometimes"));

        binary.set(CLASSIC);
        versionLine.set("Sudo version 1.9.17p2");
        assertThat(detector.useEnvironmentNameList(), is(false));
    }

    @Test
    void GIVEN_sudo_prints_a_warning_before_its_version_WHEN_readVersionLine_THEN_version_line(@TempDir Path dir)
            throws Exception {
        Path sudo = fakeSudo(dir, "echo 'sudo: unable to resolve host box: Name or service not known' >&2",
                "echo 'Sudo version 1.9.15p5'", "echo 'Sudoers policy plugin version 1.9.15p5'");
        String line = SudoCapabilityDetector.readVersionLine(sudo);
        assertThat(line, is("Sudo version 1.9.15p5"));
        assertThat(SudoCapabilityDetector.parse(line).getCapability(), is(Capability.CLASSIC));
    }

    @Test
    void GIVEN_sudo_rs_that_prints_its_version_to_stderr_WHEN_readVersionLine_THEN_version_line(@TempDir Path dir)
            throws Exception {
        // sudo-rs 0.2.8 (Ubuntu 25.10) and 0.2.5 (Debian 13) print the sudo -V line to stderr; 0.2.13 uses stdout
        Path sudo = fakeSudo(dir, "echo 'sudo-rs 0.2.8' >&2");
        String line = SudoCapabilityDetector.readVersionLine(sudo);
        assertThat(line, is("sudo-rs 0.2.8"));
        assertThat(SudoCapabilityDetector.parse(line).getCapability(), is(Capability.SUDO_RS_WITH_LIST));
    }

    @Test
    void GIVEN_output_without_a_version_line_WHEN_readVersionLine_THEN_first_line(@TempDir Path dir)
            throws Exception {
        Path sudo = fakeSudo(dir, "echo 'doas 6.8'", "echo 'more output'");
        assertThat(SudoCapabilityDetector.readVersionLine(sudo), is("doas 6.8"));
    }

    @Test
    void GIVEN_long_output_WHEN_readVersionLine_THEN_only_the_first_lines_are_read(@TempDir Path dir)
            throws Exception {
        int limit = SudoCapabilityDetector.MAX_VERSION_OUTPUT_LINES;
        String noise = "i=0; while [ $i -lt %d ]; do echo noise; i=$((i + 1)); done";
        String version = "echo 'Sudo version 1.9.15p5'";
        // The version line is the last line read
        Path atLimit = fakeSudo(Files.createDirectories(dir.resolve("at")), String.format(noise, limit - 1), version);
        assertThat(SudoCapabilityDetector.readVersionLine(atLimit), is("Sudo version 1.9.15p5"));
        // The version line comes after the limit, so the first line is returned
        Path pastLimit = fakeSudo(Files.createDirectories(dir.resolve("past")), String.format(noise, limit), version);
        assertThat(SudoCapabilityDetector.readVersionLine(pastLimit), is("noise"));
    }

    @Test
    void GIVEN_sudo_that_does_not_finish_WHEN_readVersionLine_THEN_failure_after_the_timeout(@TempDir Path dir)
            throws Exception {
        Path sudo = fakeSudo(dir, "exec sleep 30");
        IOException e = assertThrows(IOException.class, () -> SudoCapabilityDetector.readVersionLine(sudo, 1));
        assertThat(e.getMessage(), containsString("did not finish within 1 seconds"));
    }

    @Test
    void GIVEN_sudo_that_exits_non_zero_WHEN_readVersionLine_THEN_failure(@TempDir Path dir) throws Exception {
        Path sudo = fakeSudo(dir, "echo 'sudo: /etc/sudo.conf is world writable' >&2", "exit 1");
        IOException e = assertThrows(IOException.class, () -> SudoCapabilityDetector.readVersionLine(sudo));
        assertThat(e.getMessage(), containsString("exited with 1"));
    }

    @Test
    void GIVEN_real_sudo_on_this_host_WHEN_resolve_and_probe_THEN_no_exception() throws Exception {
        // Exercises the real resolver and prober; the answer depends on the host, so only the shape is checked
        BinaryKey key = SudoCapabilityDetector.resolveSudoOnPath();
        if (key != null) {
            assertThat(key.getRealPath().isAbsolute(), is(true));
            try {
                SudoCapabilityDetector.parse(SudoCapabilityDetector.readVersionLine(key.getInvocationPath()));
            } catch (IOException e) {
                // a sudo that cannot run here is reported as a probe failure, which is also fine
            }
        }
    }
}
