/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

import com.aws.greengrass.util.Exec;
import com.aws.greengrass.util.LockFactory;
import com.aws.greengrass.util.LockScope;
import com.aws.greengrass.util.platforms.Platform;
import org.zeroturnaround.process.PidProcess;
import org.zeroturnaround.process.Processes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.stream.Collectors;
import javax.annotation.Nullable;

@SuppressWarnings("PMD.AvoidCatchingThrowable")
public class UnixExec extends Exec {
    private int pid;

    static {
        // Ensure some level of sanity in the PATH
        ensurePresent("/bin", "/usr/bin", "/sbin", "/usr/sbin");
        computeDefaultPathString();
    }

    private final Lock lock = LockFactory.newReentrantLock(this);
    // Names set on this command with setenv, as opposed to names inherited from the Nucleus process
    private final Set<String> explicitEnvironmentNames = new HashSet<>();

    UnixExec() {
        super();
        environment = new HashMap<>(defaultEnvironment);
    }

    @Override
    public Exec setenv(String key, CharSequence value) {
        explicitEnvironmentNames.add(key);
        return super.setenv(key, value);
    }

    private static void ensurePresent(String... fns) {
        for (String fn : fns) {
            Path ulb = Paths.get(fn);
            if (Files.isDirectory(ulb) && !paths.contains(ulb)) {
                paths.add(ulb);
            }
        }
    }

    @Nullable
    @Override
    public Path which(String fn) {
        fn = deTilde(fn);
        if (fn.startsWith("/")) {
            Path f = Paths.get(fn);
            return Files.isExecutable(f) ? f : null;
        }
        for (Path d : paths) {
            Path f = d.resolve(fn);
            if (Files.isExecutable(f)) {
                return f;
            }
        }
        return null;
    }

    @Override
    protected Process createProcess() throws IOException {
        String[] command = getCommand();
        logger.atTrace().kv("decorated command", String.join(" ", command)).log();
        ProcessBuilder pb = new ProcessBuilder();
        pb.environment().putAll(environment);
        process = pb.directory(dir).command(command).start();
        pid = Processes.newPidProcess(process).getPid();
        return process;
    }

    @Override
    public int getPid() {
        return pid;
    }

    @Override
    public String[] getCommand() {
        String[] decorated = cmds;
        if (shellDecorator != null) {
            decorated = shellDecorator.decorate(decorated);
        }
        if (userDecorator != null) {
            // The decorator asks for the names only when its command line lists them, so a command that keeps the
            // environment with -E, or that runs without sudo, neither computes them nor warns about a name that a
            // list cannot carry
            userDecorator.withEnvironmentNames(
                    () -> SudoEnvironment.namesToPreserve(processEnvironment(), explicitEnvironmentNames, logger));
            decorated = userDecorator.decorate(decorated);
        }
        return decorated;
    }

    // The environment createProcess() gives the process: the Nucleus process environment overlaid with this command's
    private Map<String, String> processEnvironment() {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.putAll(environment);
        return env;
    }

    @Override
    public void close() throws IOException {
        try (LockScope ls = LockScope.lock(lock)) {
            if (isClosed.get()) {
                return;
            }
            Process p = process;
            if (p == null || !p.isAlive()) {
                return;
            }

            Platform platformInstance = Platform.getInstance();

            Set<Integer> pids = Collections.emptySet();
            try {
                pids = platformInstance.killProcessAndChildren(p, false, pids, userDecorator);
                // TODO: [P41214162] configurable timeout
                // Wait for it to die, but ignore the outcome and just forcefully kill it and all its
                // children anyway. This way, any misbehaving children or grandchildren will be killed
                // whether or not the parent behaved appropriately.

                // Wait up to 5 seconds for each child process to stop
                List<PidProcess> pidProcesses =
                        pids.stream().map(Processes::newPidProcess).collect(Collectors.toList());
                for (PidProcess pp : pidProcesses) {
                    pp.waitFor(gracefulShutdownTimeout.getSeconds(), TimeUnit.SECONDS);
                }
                boolean isAnyProcessAlive = pidProcesses.stream().anyMatch(pidProcess -> {
                    try {
                        return pidProcess.isAlive();
                    } catch (IOException e) {
                        logger.atWarn().cause(e).log("Unable to determine if process is alive, "
                                + "assuming it is to allow further cleanup attempts");
                        return true;
                    } catch (InterruptedException e) {
                        logger.atWarn().cause(e).log("Unable to determine if process is alive, "
                                + "assuming it is to allow further cleanup attempts");
                        Thread.currentThread().interrupt();
                        return true;
                    }
                });
                if (isAnyProcessAlive) {
                    logger.atWarn()
                            .log("Command {} did not respond to interruption within timeout. Going to kill it now",
                                    this);
                    platformInstance.killProcessAndChildren(p, true, pids, userDecorator);
                }
                if (!p.waitFor(5, TimeUnit.SECONDS) && !isClosed.get()) {
                    throw new IOException("Could not stop " + this);
                }
            } catch (InterruptedException e) {
                // If we're interrupted make sure to kill the process before returning
                try {
                    platformInstance.killProcessAndChildren(p, true, pids, userDecorator);
                } catch (InterruptedException ignore) {
                }
            }
        }
    }
}
