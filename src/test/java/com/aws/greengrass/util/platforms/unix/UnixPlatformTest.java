/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.FileSystemPermission;
import com.aws.greengrass.util.platforms.UserDecorator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayContaining;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@ExtendWith({GGExtension.class})
@DisabledOnOs(OS.WINDOWS)
class UnixPlatformTest   {

    private static String[] command = {"echo", "hello", "world"};

    @BeforeEach
    void pinClassicSudo() {
        // The argv assertions below are for classic sudo, whatever sudo the test host has
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.CLASSIC);
    }

    @AfterEach
    void resetSudoDetection() {
        SudoCapabilityDetector.pinCapabilityForTesting(null);
        System.clearProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY);
    }

    @Test
    void GIVEN_no_user_and_no_group_WHEN_decorate_THEN_do_not_generate_sudo_with_user_and_group() {
        assertThat(new UnixPlatform.SudoDecorator().decorate(command),
                is(arrayContaining(command)));
    }

    @Test
    void GIVEN_user_and_group_WHEN_decorate_THEN_generate_sudo_with_user_and_group() {
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withGroup("bar")
                        .decorate(command),
                is(arrayContaining("sudo", "-n",  "-E", "-H", "-u", "foo", "-g", "bar", "--", "echo", "hello",
                        "world")));
    }

    @Test
    void GIVEN_numeric_user_and_group_WHEN_decorate_THEN_generate_sudo_with_prefix() {
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("100")
                        .withGroup("200")
                        .decorate(command),

                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "#100", "-g", "#200", "--", "echo", "hello",
                        "world")));
    }

    @Test
    void GIVEN_user_WHEN_decorate_THEN_generate_sudo_without_group() {
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "--", "echo", "hello", "world")));
    }

    @Test
    void GIVEN_classic_sudo_and_env_names_WHEN_decorate_THEN_argv_is_unchanged() {
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withGroup("bar")
                        .withEnvironmentNames(() -> Arrays.asList("SVCUID", "ANSWER"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "-g", "bar", "--", "echo", "hello",
                        "world")));
    }

    @Test
    void GIVEN_unknown_or_unrecognized_sudo_WHEN_decorate_THEN_legacy_argv() {
        for (SudoCapabilityDetector.Capability capability : Arrays.asList(SudoCapabilityDetector.Capability.UNKNOWN,
                SudoCapabilityDetector.Capability.UNRECOGNIZED)) {
            SudoCapabilityDetector.pinCapabilityForTesting(capability);
            assertThat(capability.name(), new UnixPlatform.SudoDecorator()
                            .withUser("foo")
                            .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                            .decorate(command),
                    is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "--", "echo", "hello", "world")));
        }
    }

    @Test
    void GIVEN_sudo_rs_without_list_support_WHEN_decorate_THEN_legacy_argv() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITHOUT_LIST);
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "--", "echo", "hello", "world")));
    }

    @Test
    void GIVEN_sudo_rs_WHEN_decorate_with_user_and_group_THEN_preserve_env_list_and_no_E() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withGroup("bar")
                        .withEnvironmentNames(() -> Arrays.asList("B", "A"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-H", "--preserve-env=A,B", "-u", "foo", "-g", "bar", "--", "echo",
                        "hello", "world")));
    }

    @Test
    void GIVEN_sudo_rs_WHEN_decorate_with_user_only_THEN_no_group_args() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-H", "--preserve-env=SVCUID", "-u", "foo", "--", "echo", "hello",
                        "world")));
    }

    @Test
    void GIVEN_sudo_rs_and_numeric_ids_WHEN_decorate_THEN_hash_prefix() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("100")
                        .withGroup("200")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-H", "--preserve-env=SVCUID", "-u", "#100", "-g", "#200", "--",
                        "echo", "hello", "world")));
    }

    @Test
    void GIVEN_numeric_ids_WHEN_decorate_twice_THEN_same_argv_and_fields_unchanged() {
        UserDecorator decorator = new UnixPlatform.SudoDecorator().withUser("100").withGroup("200");
        decorator.decorate(command);
        assertThat(decorator.decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "#100", "-g", "#200", "--", "echo", "hello",
                        "world")));
        assertThat(decorator.getUser(), is("100"));
        assertThat(decorator.getGroup(), is("200"));
    }

    @Test
    void GIVEN_empty_group_WHEN_decorate_THEN_no_hash_prefix() {
        assertThat(new UnixPlatform.SudoDecorator().withUser("foo").withGroup("").decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "-g", "", "--", "echo", "hello",
                        "world")));
    }

    @Test
    void GIVEN_sudo_rs_and_no_env_names_WHEN_decorate_THEN_no_preserve_env_arg() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-H", "-u", "foo", "--", "echo", "hello", "world")));
    }

    @Test
    void GIVEN_sudo_rs_and_names_over_32KiB_WHEN_decorate_THEN_split_into_multiple_preserve_env_args() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            names.add(String.format("COMPONENT_VARIABLE_%05d", i));
        }
        String[] argv = new UnixPlatform.SudoDecorator().withUser("foo").withEnvironmentNames(() -> names)
                .decorate(command);

        List<String> preserveArgs = Arrays.stream(argv).filter(a -> a.startsWith("--preserve-env="))
                .collect(Collectors.toList());
        assertThat(preserveArgs.size(), is(greaterThan(1)));
        List<String> listed = new ArrayList<>();
        for (String arg : preserveArgs) {
            assertThat(arg.length(), is(lessThanOrEqualTo(32 * 1024)));
            listed.addAll(Arrays.asList(arg.substring("--preserve-env=".length()).split(",")));
        }
        assertThat(listed, is(names));
        assertThat(Arrays.asList(argv).subList(0, 3), contains("sudo", "-n", "-H"));
        assertThat(Arrays.asList(argv).subList(argv.length - 6, argv.length),
                contains("-u", "foo", "--", "echo", "hello", "world"));
    }

    @Test
    void GIVEN_override_all_on_sudo_rs_WHEN_decorate_THEN_legacy_argv() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "all");
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "--", "echo", "hello", "world")));
    }

    @Test
    void GIVEN_override_list_on_classic_WHEN_decorate_THEN_legacy_argv() {
        // classic sudo would write the value of every listed variable to its log
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "LIST");
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "--", "echo", "hello", "world")));
    }

    @Test
    void GIVEN_override_list_and_sudo_without_answer_WHEN_decorate_THEN_legacy_argv() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.UNKNOWN);
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "list");
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-E", "-H", "-u", "foo", "--", "echo", "hello", "world")));
    }

    @Test
    void GIVEN_override_list_on_unrecognized_sudo_WHEN_decorate_THEN_preserve_env_list() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.UNRECOGNIZED);
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "list");
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser("foo")
                        .withEnvironmentNames(() -> Collections.singletonList("SVCUID"))
                        .decorate(command),
                is(arrayContaining("sudo", "-n", "-H", "--preserve-env=SVCUID", "-u", "foo", "--", "echo", "hello",
                        "world")));
    }

    @Test
    void GIVEN_current_user_WHEN_decorate_THEN_command_unchanged_and_names_not_computed() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        AtomicInteger calls = new AtomicInteger();
        assertThat(new UnixPlatform.SudoDecorator()
                        .withUser(System.getProperty("user.name"))
                        .withEnvironmentNames(() -> {
                            calls.incrementAndGet();
                            return Collections.singletonList("SVCUID");
                        })
                        .decorate(command),
                is(arrayContaining(command)));
        assertThat(calls.get(), is(0));
    }

    @Test
    void GIVEN_command_line_without_name_list_WHEN_decorate_THEN_names_not_computed() {
        AtomicInteger calls = new AtomicInteger();
        Supplier<List<String>> nameSupplier = () -> {
            calls.incrementAndGet();
            return Collections.singletonList("SVCUID");
        };
        for (SudoCapabilityDetector.Capability capability : Arrays.asList(SudoCapabilityDetector.Capability.CLASSIC,
                SudoCapabilityDetector.Capability.UNKNOWN, SudoCapabilityDetector.Capability.UNRECOGNIZED,
                SudoCapabilityDetector.Capability.SUDO_RS_WITHOUT_LIST)) {
            SudoCapabilityDetector.pinCapabilityForTesting(capability);
            new UnixPlatform.SudoDecorator().withUser("foo").withEnvironmentNames(nameSupplier).decorate(command);
        }
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        System.setProperty(SudoCapabilityDetector.ENV_PRESERVATION_PROPERTY, "all");
        new UnixPlatform.SudoDecorator().withUser("foo").withEnvironmentNames(nameSupplier).decorate(command);
        assertThat(calls.get(), is(0));
    }

    @Test
    void GIVEN_sudo_rs_WHEN_decorate_THEN_names_computed_once() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
        AtomicInteger calls = new AtomicInteger();
        String[] argv = new UnixPlatform.SudoDecorator().withUser("foo").withEnvironmentNames(() -> {
            calls.incrementAndGet();
            return Collections.singletonList("SVCUID");
        }).decorate(command);
        assertThat(Arrays.asList(argv), hasItem("--preserve-env=SVCUID"));
        assertThat(calls.get(), is(1));
    }

    @Test
    void GIVEN_unix_platform_WHEN_get_privileged_user_THEN_returns_current_user() {
        UnixPlatform platform = new UnixPlatform();
        String privilegedUser = platform.getPrivilegedUser();

        assertThat(privilegedUser, is(notNullValue()));
        assertThat(privilegedUser, is(not(equalTo(""))));
        assertThat(privilegedUser, is(equalTo(System.getProperty("user.name"))));
    }

    @Test
    void GIVEN_file_system_permission_WHEN_convert_to_posix_THEN_succeed() {
        // Nothing
        Set<PosixFilePermission> permissions =
                UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder().build());
        assertThat(permissions, empty());

        // Owner
        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .ownerRead(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.OWNER_READ));

        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .ownerWrite(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.OWNER_WRITE));

        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .ownerExecute(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.OWNER_EXECUTE));

        // Group
        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .groupRead(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.GROUP_READ));

        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .groupWrite(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.GROUP_WRITE));

        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .groupExecute(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.GROUP_EXECUTE));

        // Other
        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .otherRead(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.OTHERS_READ));

        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .otherWrite(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.OTHERS_WRITE));

        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .otherExecute(true)
                .build());
        assertThat(permissions, contains(PosixFilePermission.OTHERS_EXECUTE));

        // Everything
        permissions = UnixPlatform.PosixFileSystemPermissionView.posixFilePermissions(FileSystemPermission.builder()
                .ownerRead(true)
                .ownerWrite(true)
                .ownerExecute(true)
                .groupRead(true)
                .groupWrite(true)
                .groupExecute(true)
                .otherRead(true)
                .otherWrite(true)
                .otherExecute(true)
                .build());
        assertThat(permissions, containsInAnyOrder(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_WRITE,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_WRITE,
                PosixFilePermission.OTHERS_EXECUTE));
    }
}
