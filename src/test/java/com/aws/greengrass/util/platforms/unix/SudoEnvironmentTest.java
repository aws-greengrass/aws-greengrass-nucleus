/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.GreengrassLogMessage;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.logging.impl.Slf4jLogAdapter;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

@ExtendWith({GGExtension.class})
@DisabledOnOs(OS.WINDOWS)
class SudoEnvironmentTest {
    private static final Set<String> NONE = Collections.emptySet();
    private final Logger logger = LogManager.getLogger(SudoEnvironmentTest.class).createChild();

    private static Map<String, String> env(String... namesAndValues) {
        Map<String, String> env = new HashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            env.put(namesAndValues[i], namesAndValues[i + 1]);
        }
        return env;
    }

    private static Set<String> names(String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    @Test
    void GIVEN_inherited_HOME_USER_LOGNAME_SHELL_MAIL_PATH_WHEN_filter_THEN_excluded() {
        Map<String, String> env = env("HOME", "/root", "USER", "root", "LOGNAME", "root", "SHELL", "/bin/bash",
                "MAIL", "/var/mail/root", "PATH", "/opt/x/bin:/usr/bin", "ANSWER", "42");
        assertThat(SudoEnvironment.namesToPreserve(env, NONE, logger), contains("ANSWER"));
    }

    @Test
    void GIVEN_SUDO_USER_and_SUDO_UID_WHEN_filter_THEN_excluded() {
        Map<String, String> env = env("SUDO_USER", "admin", "SUDO_UID", "1000", "SUDO_COMMAND", "/bin/sh", "X", "1");
        assertThat(SudoEnvironment.namesToPreserve(env, NONE, logger), contains("X"));
    }

    @Test
    void GIVEN_explicit_HOME_or_SUDO_USER_WHEN_filter_THEN_still_excluded() {
        Map<String, String> env = env("HOME", "/somewhere", "SUDO_USER", "x", "X", "1");
        assertThat(SudoEnvironment.namesToPreserve(env, names("HOME", "SUDO_USER", "X"), logger), contains("X"));
    }

    @Test
    void GIVEN_inherited_names_classic_sudo_removes_WHEN_filter_THEN_excluded() {
        Map<String, String> env = env("LD_PRELOAD", "/tmp/x.so", "LD_LIBRARY_PATH", "/opt/x/lib", "_RLD_ROOT", "/x",
                "IFS", " ", "BASH_ENV", "/tmp/rc", "ENV", "/tmp/rc", "PS4", "+", "PYTHONPATH", "/opt/x/py",
                "PYTHONHOME", "/opt/py", "JAVA_TOOL_OPTIONS", "-Xmx64m", "PERL5LIB", "/opt/x/perl", "RUBYLIB",
                "/opt/x/rb", "TERMINFO", "/x", "BASH_FUNC_f%%", "() { echo hi; }", "ANSWER", "42");
        assertThat(SudoEnvironment.namesToPreserve(env, NONE, logger), contains("ANSWER"));
    }

    @Test
    void GIVEN_inherited_names_classic_sudo_keeps_WHEN_filter_THEN_kept() {
        Map<String, String> env = env("NODE_PATH", "/opt/x/node", "NODE_OPTIONS", "--max-old-space-size=64",
                "CLASSPATH", "/opt/x/cp", "JAVA_HOME", "/usr/lib/jvm/java", "_JAVA_OPTIONS", "-Xmx64m",
                "INVOCATION_ID", "abc");
        assertThat(SudoEnvironment.namesToPreserve(env, NONE, logger),
                contains("CLASSPATH", "INVOCATION_ID", "JAVA_HOME", "NODE_OPTIONS", "NODE_PATH", "_JAVA_OPTIONS"));
    }

    @Test
    void GIVEN_inherited_locale_and_terminal_values_WHEN_filter_THEN_values_with_slash_or_percent_excluded() {
        Map<String, String> env = env("LANG", "C.UTF-8", "LC_ALL", "en_US.UTF-8", "LC_CTYPE", "../../tmp/x",
                "LANGUAGE", "en", "LINGUAS", "a%b", "TERM", "xterm-256color", "COLORTERM", "/tmp/x");
        assertThat(SudoEnvironment.namesToPreserve(env, NONE, logger),
                contains("LANG", "LANGUAGE", "LC_ALL", "TERM"));
    }

    @Test
    void GIVEN_inherited_TZ_WHEN_filter_THEN_kept_only_when_classic_sudo_would_keep_it() {
        for (String safe : Arrays.asList("UTC", "America/Los_Angeles", ":America/New_York",
                "/usr/share/zoneinfo/Europe/Paris", "EST5EDT")) {
            assertThat(safe, SudoEnvironment.namesToPreserve(env("TZ", safe), NONE, logger), contains("TZ"));
        }
        for (String unsafe : Arrays.asList(":/etc/localtime", "/tmp/zone", "../../etc/passwd", "Europe/../x",
                "Bad Zone", "/usr/share/zoneinfoX/UTC")) {
            assertThat(unsafe, SudoEnvironment.namesToPreserve(env("TZ", unsafe), NONE, logger), is(empty()));
        }
    }

    @Test
    void GIVEN_explicit_names_classic_sudo_removes_WHEN_filter_THEN_kept() {
        Map<String, String> env = env("PYTHONPATH", "/opt/rt49/py", "LD_LIBRARY_PATH", "/opt/x/lib",
                "JAVA_TOOL_OPTIONS", "-Xmx64m", "PATH", "/opt/x/bin:/usr/bin", "TZ", ":/etc/localtime");
        assertThat(SudoEnvironment.namesToPreserve(env, env.keySet(), logger),
                contains("JAVA_TOOL_OPTIONS", "LD_LIBRARY_PATH", "PATH", "PYTHONPATH", "TZ"));
    }

    @Test
    void GIVEN_inherited_name_overridden_by_setenv_WHEN_filter_THEN_treated_as_explicit() {
        Map<String, String> env = env("PYTHONPATH", "/opt/rt49/py", "LD_PRELOAD", "/tmp/x.so");
        assertThat(SudoEnvironment.namesToPreserve(env, names("PYTHONPATH"), logger), contains("PYTHONPATH"));
    }

    @Test
    void GIVEN_SVCUID_TES_token_socket_and_setenv_keys_WHEN_filter_THEN_kept_and_sorted() {
        Map<String, String> env = env("SVCUID", "secret", "AWS_CONTAINER_AUTHORIZATION_TOKEN", "secret",
                "AWS_GG_NUCLEUS_DOMAIN_SOCKET_FILEPATH_FOR_COMPONENT", "/greengrass/v2/ipc.socket",
                "AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://localhost:1234/2016-11-01/credentialprovider/",
                "ANSWER", "42", "HTTPS_PROXY", "http://proxy:3128", "no_proxy", "localhost");
        assertThat(SudoEnvironment.namesToPreserve(env, env.keySet(), logger),
                contains("ANSWER", "AWS_CONTAINER_AUTHORIZATION_TOKEN", "AWS_CONTAINER_CREDENTIALS_FULL_URI",
                        "AWS_GG_NUCLEUS_DOMAIN_SOCKET_FILEPATH_FOR_COMPONENT", "HTTPS_PROXY", "SVCUID",
                        "no_proxy"));
    }

    @Test
    void GIVEN_names_with_dot_dash_lowercase_leading_underscore_WHEN_filter_THEN_kept() {
        Map<String, String> env = env("my.var", "dot", "MY-VAR", "dash", "lower", "l", "_X", "u", "X1", "d");
        assertThat(SudoEnvironment.namesToPreserve(env, env.keySet(), logger),
                containsInAnyOrder("my.var", "MY-VAR", "lower", "_X", "X1"));
    }

    @Test
    void GIVEN_names_that_cannot_be_listed_WHEN_filter_twice_THEN_skipped_and_warned_once_per_name() {
        Map<String, String> env = env("HAS,COMMA", "1", "HAS=EQUALS", "2", "HAS\u0000NUL", "3", "", "4",
                "CAF\u00c9", "5", "TAB\tNAME", "6", "GOOD", "7");
        List<GreengrassLogMessage> warnings = new CopyOnWriteArrayList<>();
        Consumer<GreengrassLogMessage> listener = m -> {
            if ("sudo-env-name-skipped".equals(m.getEventType())) {
                warnings.add(m);
            }
        };
        Slf4jLogAdapter.addGlobalListener(listener);
        try {
            assertThat(SudoEnvironment.namesToPreserve(env, env.keySet(), logger), contains("GOOD"));
            assertThat(SudoEnvironment.namesToPreserve(env, env.keySet(), logger), contains("GOOD"));
        } finally {
            Slf4jLogAdapter.removeGlobalListener(listener);
        }
        List<String> warned = new ArrayList<>();
        for (GreengrassLogMessage m : warnings) {
            assertThat(m.getLevel(), is("WARN"));
            warned.add(m.getContexts().get("name"));
        }
        assertThat(warned, containsInAnyOrder("HAS,COMMA", "HAS=EQUALS", "HAS?NUL", "", "CAF?", "TAB?NAME"));
    }

    @Test
    void GIVEN_no_names_WHEN_preserveEnvArguments_THEN_no_arguments() {
        assertThat(SudoEnvironment.preserveEnvArguments(Collections.emptyList()), is(empty()));
    }

    @Test
    void GIVEN_names_WHEN_preserveEnvArguments_THEN_one_comma_separated_argument() {
        assertThat(SudoEnvironment.preserveEnvArguments(Arrays.asList("A", "B", "C")),
                contains("--preserve-env=A,B,C"));
    }

    @Test
    void GIVEN_names_filling_an_argument_exactly_WHEN_preserveEnvArguments_THEN_split_at_the_limit() {
        int room = SudoEnvironment.MAX_PRESERVE_ENV_ARGUMENT_LENGTH - "--preserve-env=".length();
        String first = repeat('A', room - 2);
        // first + "," + "B" is exactly at the limit; the next name must start a new argument
        List<String> arguments = SudoEnvironment.preserveEnvArguments(Arrays.asList(first, "B", "C"));
        assertThat(arguments, contains("--preserve-env=" + first + ",B", "--preserve-env=C"));
        for (String argument : arguments) {
            assertThat(argument.length(), lessThanOrEqualTo(SudoEnvironment.MAX_PRESERVE_ENV_ARGUMENT_LENGTH));
        }
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }
}
