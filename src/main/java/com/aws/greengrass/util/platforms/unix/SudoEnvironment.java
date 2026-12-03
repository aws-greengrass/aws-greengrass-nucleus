/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.logging.api.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Chooses the environment variable names that a sudo-rs command line lists with {@code --preserve-env=}.
 *
 * <p>sudo-rs ignores {@code -E}, so Nucleus names every variable the component must keep. Only names go on the
 * command line; sudo-rs reads the values from its own environment. Names that Nucleus set on the command (recipe and
 * global Setenv, SVCUID, TES, proxy) are kept as asked. Names only inherited from the Nucleus process are kept only
 * when classic {@code sudo -E} would keep them too, so both implementations hand a component the same inherited
 * environment.</p>
 */
final class SudoEnvironment {
    static final String PRESERVE_ENV_PREFIX = "--preserve-env=";
    // Linux limits a single argument to 128 KiB (MAX_ARG_STRLEN). Longer lists are split over several arguments.
    static final int MAX_PRESERVE_ENV_ARGUMENT_LENGTH = 32 * 1024;

    // sudo sets these for the target user. A preserved HOME would give a ggc_user component HOME=/root.
    private static final Set<String> SET_BY_SUDO =
            new HashSet<>(Arrays.asList("HOME", "USER", "LOGNAME", "SHELL", "MAIL"));
    private static final String SET_BY_SUDO_PREFIX = "SUDO_";
    // Both implementations set PATH from secure_path, so the Nucleus PATH is not passed on.
    private static final String PATH = "PATH";

    // "Environment variables to remove" printed by classic sudo 1.9.17p2 (Ubuntu 26.04 sudo.ws) for sudo -V as root.
    private static final Set<String> REMOVED_BY_CLASSIC_SUDO = new HashSet<>(Arrays.asList("RUBYOPT", "RUBYLIB",
            "PYTHONUSERBASE", "PYTHONINSPECT", "PYTHONPATH", "PYTHONHOME", "TMPPREFIX", "ZDOTDIR", "READNULLCMD",
            "NULLCMD", "FPATH", "PERL5DB", "PERL5OPT", "PERL5LIB", "PERLLIB", "PERLIO_DEBUG", "JAVA_TOOL_OPTIONS",
            "SHELLOPTS", "BASHOPTS", "GLOBIGNORE", "PS4", "BASH_ENV", "ENV", "TERMCAP", "TERMPATH", "TERMINFO_DIRS",
            "TERMINFO", "PATH_LOCALE", "NLSPATH", "HOSTALIASES", "RES_OPTIONS", "LOCALDOMAIN", "CDPATH", "IFS"));
    private static final List<String> REMOVED_BY_CLASSIC_SUDO_PREFIXES = Arrays.asList("LD_", "_RLD");
    // The same table removes any variable whose value is a shell function ("*=()*").
    private static final String FUNCTION_VALUE_PREFIX = "()";
    // "Environment variables to check for safety": kept only when the value holds no '/' or '%'.
    private static final Set<String> CHECKED_BY_CLASSIC_SUDO =
            new HashSet<>(Arrays.asList("TERM", "LINGUAS", "LANGUAGE", "LANG", "COLORTERM"));
    private static final String CHECKED_BY_CLASSIC_SUDO_PREFIX = "LC_";
    // TZ is checked with its own rule, see isSafeTimeZone.
    private static final String TZ = "TZ";
    private static final String ZONEINFO_DIR = "/usr/share/zoneinfo/";
    private static final int PATH_MAX = 4096;

    // One warning per component logger and name, for the life of the Nucleus process.
    private static final Map<Logger, Set<String>> WARNED_NAMES = Collections.synchronizedMap(new WeakHashMap<>());

    private SudoEnvironment() {
    }

    /**
     * Names of the variables a sudo-rs command line must list so the command gets its environment.
     *
     * @param environment   the environment the sudo process receives: the Nucleus process environment overlaid with
     *                      the variables set on the command
     * @param explicitNames names set on the command with setenv
     * @param logger        the component's logger, used to warn once about a name that cannot be listed
     * @return the names, sorted so the command line is stable
     */
    static SortedSet<String> namesToPreserve(Map<String, String> environment, Set<String> explicitNames,
                                             Logger logger) {
        SortedSet<String> names = new TreeSet<>();
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            String name = entry.getKey();
            if (name == null || isSetBySudo(name)) {
                continue;
            }
            if (!explicitNames.contains(name) && isDroppedByClassicSudo(name, entry.getValue())) {
                continue;
            }
            if (canBeListed(name)) {
                names.add(name);
            } else {
                warnOnce(logger, name);
            }
        }
        return names;
    }

    /**
     * Turn names into {@code --preserve-env=} arguments, splitting the list so no argument is longer than
     * {@link #MAX_PRESERVE_ENV_ARGUMENT_LENGTH}. sudo-rs adds up repeated {@code --preserve-env=} arguments.
     *
     * @param names names to list, in the order they should appear
     * @return the arguments; empty when there are no names
     */
    static List<String> preserveEnvArguments(Collection<String> names) {
        List<String> arguments = new ArrayList<>();
        StringBuilder current = new StringBuilder(PRESERVE_ENV_PREFIX);
        for (String name : names) {
            boolean empty = current.length() == PRESERVE_ENV_PREFIX.length();
            if (!empty && current.length() + 1 + name.length() > MAX_PRESERVE_ENV_ARGUMENT_LENGTH) {
                arguments.add(current.toString());
                current = new StringBuilder(PRESERVE_ENV_PREFIX);
                empty = true;
            }
            if (!empty) {
                current.append(',');
            }
            current.append(name);
        }
        if (current.length() > PRESERVE_ENV_PREFIX.length()) {
            arguments.add(current.toString());
        }
        return arguments;
    }

    private static boolean isSetBySudo(String name) {
        return SET_BY_SUDO.contains(name) || name.startsWith(SET_BY_SUDO_PREFIX);
    }

    private static boolean isDroppedByClassicSudo(String name, String value) {
        if (PATH.equals(name) || REMOVED_BY_CLASSIC_SUDO.contains(name)) {
            return true;
        }
        for (String prefix : REMOVED_BY_CLASSIC_SUDO_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        String safeValue = value == null ? "" : value;
        if (safeValue.startsWith(FUNCTION_VALUE_PREFIX)) {
            return true;
        }
        if (TZ.equals(name)) {
            return !isSafeTimeZone(safeValue);
        }
        if (CHECKED_BY_CLASSIC_SUDO.contains(name) || name.startsWith(CHECKED_BY_CLASSIC_SUDO_PREFIX)) {
            return safeValue.indexOf('/') >= 0 || safeValue.indexOf('%') >= 0;
        }
        return false;
    }

    // Classic sudo keeps TZ only when it names no path outside the zoneinfo directory, holds only printable
    // characters without spaces, and has no ".." path element.
    private static boolean isSafeTimeZone(String value) {
        String zone = value.startsWith(":") ? value.substring(1) : value;
        if (zone.startsWith("/") && !zone.startsWith(ZONEINFO_DIR)) {
            return false;
        }
        char previous = '/';
        for (int i = 0; i < zone.length(); i++) {
            char c = zone.charAt(i);
            if (c <= ' ' || c > '~') {
                return false;
            }
            if (previous == '/' && zone.startsWith("..", i) && (i + 2 == zone.length() || zone.charAt(i + 2) == '/')) {
                return false;
            }
            previous = c;
        }
        return zone.length() < PATH_MAX;
    }

    // sudo-rs splits the list on ',' and looks each name up in its environment; '=' and control characters cannot
    // be part of a variable name.
    private static boolean canBeListed(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < ' ' || c > '~' || c == ',' || c == '=') {
                return false;
            }
        }
        return true;
    }

    private static void warnOnce(Logger logger, String name) {
        Set<String> warned = WARNED_NAMES.computeIfAbsent(logger, key -> ConcurrentHashMap.newKeySet());
        if (warned.add(name)) {
            logger.atWarn("sudo-env-name-skipped").kv("name", name.replaceAll("[^\\x20-\\x7E]", "?"))
                    .log("Not passing this environment variable to the component, because a sudo --preserve-env "
                            + "list cannot carry a name that is empty or contains a comma, an equals sign or a "
                            + "non-printable character");
        }
    }
}
