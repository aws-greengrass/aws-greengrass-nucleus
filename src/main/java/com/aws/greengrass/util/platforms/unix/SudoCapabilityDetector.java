/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Works out which sudo implementation starts component processes, so {@link UnixPlatform.SudoDecorator} can pass the
 * component environment in the form that implementation honors.
 *
 * <p>Classic sudo keeps the environment with {@code -E}. sudo-rs, the default sudo on Ubuntu 25.10 and later,
 * ignores {@code -E} and keeps only the variables named with {@code --preserve-env=}, which it accepts from 0.2.7.
 * The answer comes from the first line of {@code sudo -V}. It is cached for the sudo binary the JVM resolves from
 * PATH, keyed on that binary's real path, modification time and size, so switching sudo with update-alternatives is
 * picked up at the next command without a restart.</p>
 */
final class SudoCapabilityDetector {
    /**
     * JVM system property that overrides detection: {@code auto} (default), {@code all} (always {@code -E}) or
     * {@code list} (always {@code --preserve-env=}).
     */
    static final String ENV_PRESERVATION_PROPERTY = "aws.greengrass.sudo.envPreservation";
    static final String MODE_AUTO = "auto";
    static final String MODE_ALL = "all";
    static final String MODE_LIST = "list";
    static final long PROBE_TIMEOUT_SECONDS = 5;
    static final long RETRY_AFTER_FAILURE_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private static final Logger logger = LogManager.getLogger(SudoCapabilityDetector.class);
    private static final String SUDO = "sudo";
    private static final String DEFAULT_PATH = "/bin:/usr/bin";
    private static final String CLASSIC_PREFIX = "Sudo version ";
    private static final String SUDO_RS_PREFIX = "sudo-rs ";
    private static final Pattern VERSION = Pattern.compile("^(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})");
    private static final String FLAVOR_CLASSIC = "classic";
    private static final String FLAVOR_SUDO_RS = "sudo-rs";
    private static final String EVENT_DETECTED = "sudo-capability-detected";

    private static volatile Capability pinnedCapability;

    private final Resolver resolver;
    private final Prober prober;
    private final LongSupplier clock;
    private final Set<String> loggedOverrides = ConcurrentHashMap.newKeySet();

    private BinaryKey cachedKey;
    private Result cachedResult;
    private long retryAtMillis;
    private Result loggedResult;
    private BinaryKey warnedKey;

    /**
     * What the sudo implementation can do with the component environment.
     */
    enum Capability {
        /** Classic sudo: -E keeps the environment. */
        CLASSIC,
        /** sudo-rs 0.2.7 or later: -E is ignored, --preserve-env=NAME,... works. */
        SUDO_RS_WITH_LIST,
        /** sudo-rs older than 0.2.7: neither form passes the environment. */
        SUDO_RS_WITHOUT_LIST,
        /** Not identified: keep the existing -E command line. */
        UNKNOWN
    }

    /**
     * Finds the sudo binary the JVM would start.
     */
    interface Resolver {
        @Nullable
        BinaryKey resolve();
    }

    /**
     * Runs {@code sudo -V} and returns the first line of its output.
     */
    interface Prober {
        String firstLine(Path sudo) throws IOException, InterruptedException;
    }

    /**
     * Identifies one sudo binary: the path the JVM starts, plus the real file's path, modification time and size.
     */
    @Value
    static class BinaryKey {
        Path invocationPath;
        Path realPath;
        long lastModifiedMillis;
        long size;
    }

    @Value
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    static class Result {
        Capability capability;
        String flavor;
        String version;
        String detail;
        boolean retryable;

        static Result parsed(Capability capability, String flavor, String version) {
            return new Result(capability, flavor, version, "", false);
        }

        static Result unrecognized(String firstLine) {
            return new Result(Capability.UNKNOWN, "unknown", "", firstLine, false);
        }

        static Result failed(String reason) {
            return new Result(Capability.UNKNOWN, "unknown", "", reason, true);
        }
    }

    SudoCapabilityDetector(Resolver resolver, Prober prober, LongSupplier clock) {
        super();
        this.resolver = resolver;
        this.prober = prober;
        this.clock = clock;
    }

    static SudoCapabilityDetector createDefault() {
        return new SudoCapabilityDetector(SudoCapabilityDetector::resolveSudoOnPath,
                SudoCapabilityDetector::readVersionLine, System::currentTimeMillis);
    }

    /**
     * Make every detector report this capability without probing. For unit tests that assert exact command lines.
     *
     * @param capability capability to report, or null to detect again
     */
    static void pinCapabilityForTesting(@Nullable Capability capability) {
        pinnedCapability = capability;
    }

    /**
     * Whether the sudo command line names the variables with {@code --preserve-env=} instead of using {@code -E}.
     *
     * @return true for sudo-rs 0.2.7 or later, or when the override property is {@code list}
     */
    boolean useEnvironmentNameList() {
        String mode = System.getProperty(ENV_PRESERVATION_PROPERTY, "").trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty()) {
            mode = MODE_AUTO;
        }
        if (MODE_ALL.equals(mode) || MODE_LIST.equals(mode)) {
            if (loggedOverrides.add(mode)) {
                logger.atInfo(EVENT_DETECTED).kv("override", mode).kv("envMode", mode)
                        .log("sudo environment handling set by the " + ENV_PRESERVATION_PROPERTY + " property");
            }
            return MODE_LIST.equals(mode);
        }
        if (!MODE_AUTO.equals(mode) && loggedOverrides.add(mode)) {
            logger.atWarn(EVENT_DETECTED).kv("override", mode)
                    .log("Ignoring unknown value of " + ENV_PRESERVATION_PROPERTY + "; expected auto, all or list");
        }
        return detect() == Capability.SUDO_RS_WITH_LIST;
    }

    /**
     * Identify the sudo implementation, probing only when the binary changed or a failed probe is due for a retry.
     *
     * @return the capability of the sudo binary the JVM resolves from PATH
     */
    synchronized Capability detect() {
        Capability pinned = pinnedCapability;
        if (pinned != null) {
            return pinned;
        }
        BinaryKey key = resolver.resolve();
        if (key == null) {
            // Starting "sudo" fails the same way it does today
            return Capability.UNKNOWN;
        }
        long now = clock.getAsLong();
        if (key.equals(cachedKey) && (!cachedResult.isRetryable() || now < retryAtMillis)) {
            return cachedResult.getCapability();
        }
        Result result;
        try {
            result = parse(prober.firstLine(key.getInvocationPath()));
        } catch (IOException e) {
            result = Result.failed(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Capability.UNKNOWN;
        }
        cachedKey = key;
        cachedResult = result;
        retryAtMillis = now + RETRY_AFTER_FAILURE_MILLIS;
        logResult(key, result);
        return result.getCapability();
    }

    static Result parse(@Nullable String firstLine) {
        String line = firstLine == null ? "" : firstLine.trim();
        if (line.startsWith(CLASSIC_PREFIX)) {
            String version = line.substring(CLASSIC_PREFIX.length());
            if (VERSION.matcher(version).find()) {
                return Result.parsed(Capability.CLASSIC, FLAVOR_CLASSIC, version);
            }
        } else if (line.startsWith(SUDO_RS_PREFIX)) {
            String version = line.substring(SUDO_RS_PREFIX.length());
            Matcher matcher = VERSION.matcher(version);
            if (matcher.find()) {
                Capability capability = isAtLeast(matcher, 0, 2, 7)
                        ? Capability.SUDO_RS_WITH_LIST : Capability.SUDO_RS_WITHOUT_LIST;
                return Result.parsed(capability, FLAVOR_SUDO_RS, version);
            }
        }
        return Result.unrecognized(line);
    }

    private static boolean isAtLeast(Matcher version, int major, int minor, int patch) {
        int[] actual = {Integer.parseInt(version.group(1)), Integer.parseInt(version.group(2)),
                Integer.parseInt(version.group(3))};
        int[] wanted = {major, minor, patch};
        for (int i = 0; i < actual.length; i++) {
            if (actual[i] != wanted[i]) {
                return actual[i] > wanted[i];
            }
        }
        return true;
    }

    private void logResult(BinaryKey key, Result result) {
        if (result.getCapability() == Capability.UNKNOWN) {
            if (!key.equals(warnedKey)) {
                warnedKey = key;
                logger.atWarn(EVENT_DETECTED).kv("path", key.getRealPath()).kv("detail", result.getDetail())
                        .kv("envMode", MODE_ALL)
                        .log("Could not identify the sudo implementation. Components that run as another user keep "
                                + "the sudo -E command line");
            }
            return;
        }
        if (result.equals(loggedResult)) {
            return;
        }
        loggedResult = result;
        String envMode = result.getCapability() == Capability.SUDO_RS_WITH_LIST ? MODE_LIST : MODE_ALL;
        logger.atInfo(EVENT_DETECTED).kv("flavor", result.getFlavor()).kv("version", result.getVersion())
                .kv("path", key.getRealPath()).kv("envMode", envMode)
                .kv("override", System.getProperty(ENV_PRESERVATION_PROPERTY, MODE_AUTO))
                .log("Detected the sudo implementation that starts component processes");
        if (result.getCapability() == Capability.SUDO_RS_WITHOUT_LIST) {
            logger.atError(EVENT_DETECTED).kv("version", result.getVersion()).kv("path", key.getRealPath())
                    .log("sudo-rs " + result.getVersion() + " cannot pass the component environment to components "
                            + "that run as another user. Components that use IPC, TES or Setenv will fail. Upgrade "
                            + "sudo-rs to 0.2.7 or later, or switch to classic sudo with "
                            + "`update-alternatives --set sudo /usr/bin/sudo.ws`.");
        }
    }

    /**
     * Find sudo the way process creation does: the first executable "sudo" on the JVM's own PATH.
     *
     * @return the binary, or null when PATH has no usable sudo
     */
    @Nullable
    static BinaryKey resolveSudoOnPath() {
        String path = System.getenv("PATH");
        for (String dir : (path == null ? DEFAULT_PATH : path).split(File.pathSeparator)) {
            if (dir.isEmpty()) {
                continue;
            }
            try {
                Path candidate = Paths.get(dir, SUDO);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    Path real = candidate.toRealPath();
                    BasicFileAttributes attributes = Files.readAttributes(real, BasicFileAttributes.class);
                    return new BinaryKey(candidate, real, attributes.lastModifiedTime().toMillis(),
                            attributes.size());
                }
            } catch (IOException | InvalidPathException e) {
                // Try the next PATH entry, as process creation does
            }
        }
        return null;
    }

    /**
     * Run {@code <sudo> -V} with {@code LC_ALL=C} and stdin closed, and return the first line of its output.
     *
     * @param sudo sudo binary to run
     * @return the first output line
     * @throws IOException when sudo cannot start, exits non-zero or does not finish within the timeout
     * @throws InterruptedException if interrupted while waiting
     */
    static String readVersionLine(Path sudo) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(sudo.toString(), "-V").redirectErrorStream(true);
        builder.environment().put("LC_ALL", "C");
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            // sudo -V prints a few KiB at most, well under the pipe buffer, so waiting before reading cannot block it
            if (!process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("sudo -V did not finish within " + PROBE_TIMEOUT_SECONDS + " seconds");
            }
            String firstLine;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                firstLine = reader.readLine();
            }
            if (process.exitValue() != 0) {
                throw new IOException("sudo -V exited with " + process.exitValue() + ": " + firstLine);
            }
            return firstLine == null ? "" : firstLine;
        } finally {
            process.destroyForcibly();
        }
    }
}
