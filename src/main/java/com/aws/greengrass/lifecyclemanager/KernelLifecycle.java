/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.lifecyclemanager;

import com.amazon.aws.iot.greengrass.component.common.DependencyType;
import com.aws.greengrass.componentmanager.plugins.docker.DockerApplicationManagerService;
import com.aws.greengrass.config.ConfigurationReader;
import com.aws.greengrass.config.ConfigurationWriter;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.config.UpdateBehaviorTree;
import com.aws.greengrass.dependency.EZPlugins;
import com.aws.greengrass.dependency.ImplementsService;
import com.aws.greengrass.dependency.State;
import com.aws.greengrass.deployment.DeploymentService;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.ipc.IPCEventStreamService;
import com.aws.greengrass.ipc.Startable;
import com.aws.greengrass.ipc.modules.AuthorizationService;
import com.aws.greengrass.ipc.modules.ComponentMetricIPCService;
import com.aws.greengrass.ipc.modules.ConfigStoreIPCService;
import com.aws.greengrass.ipc.modules.LifecycleIPCService;
import com.aws.greengrass.ipc.modules.MqttProxyIPCService;
import com.aws.greengrass.ipc.modules.PubSubIPCService;
import com.aws.greengrass.lifecyclemanager.exceptions.InputValidationException;
import com.aws.greengrass.lifecyclemanager.exceptions.ServiceLoadException;
import com.aws.greengrass.logging.api.Logger;
import com.aws.greengrass.logging.impl.LogManager;
import com.aws.greengrass.logging.impl.config.LogConfig;
import com.aws.greengrass.provisioning.DeviceIdentityInterface;
import com.aws.greengrass.provisioning.ProvisionConfiguration;
import com.aws.greengrass.provisioning.ProvisionContext;
import com.aws.greengrass.provisioning.ProvisioningConfigUpdateHelper;
import com.aws.greengrass.provisioning.ProvisioningPluginFactory;
import com.aws.greengrass.provisioning.exceptions.RetryableProvisioningException;
import com.aws.greengrass.status.FleetStatusService;
import com.aws.greengrass.telemetry.TelemetryAgent;
import com.aws.greengrass.telemetry.impl.config.TelemetryConfig;
import com.aws.greengrass.tes.TokenExchangeService;
import com.aws.greengrass.util.Coerce;
import com.aws.greengrass.util.CommitableFile;
import com.aws.greengrass.util.NucleusPaths;
import com.aws.greengrass.util.RetryUtils;
import com.aws.greengrass.util.Utils;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.CONFIGURATION_CONFIG_KEY;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;
import static com.aws.greengrass.util.Utils.close;
import static com.aws.greengrass.util.Utils.deepToString;

@SuppressWarnings("PMD.CouplingBetweenObjects")
public class KernelLifecycle {
    private static final Logger logger = LogManager.getLogger(KernelLifecycle.class);
    private static final int EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS = 30;
    private static final int EXECUTOR_SERVICE_SHUTDOWN_TIMEOUT_SECONDS = 5;
    // Enum for provision policy will exist in common library package
    // This will be done as part of re-provisioning
    // TODO:  Use the enum from common library when available
    private static final String DEFAULT_PROVISIONING_POLICY = "PROVISION_IF_NOT_PROVISIONED";
    private static final String SYSTEM_SHUTDOWN_EVENT = "system-shutdown";
    private static final String PATH_LOG_KEY = "path";
    private static final int MAX_PROVISIONING_PLUGIN_RETRY_ATTEMPTS = 3;

    public static final String MULTIPLE_PROVISIONING_PLUGINS_FOUND_EXCEPTION = "Multiple provisioning plugins found "
            + "[%s]. Greengrass expects only one provisioning plugin";
    public static final String UPDATED_PROVISIONING_MESSAGE = "Updated provisioning configuration";
    private static final List<Class<? extends GreengrassService>> BUILTIN_SERVICES =
            Arrays.asList(DockerApplicationManagerService.class, UpdateSystemPolicyService.class,
                    DeploymentService.class, FleetStatusService.class, TelemetryAgent.class,
                    TokenExchangeService.class);

    /**
     * Names of the builtin services which are automatically started at launch and injected as default
     * dependencies of main. Derived from static identity (the {@link ImplementsService} annotations of
     * {@link #BUILTIN_SERVICES}) so that consumers which protect builtin service config do not depend on
     * the live dependency graph, which can be missing builtins while their services are still running.
     */
    public static final Set<String> AUTOSTART_BUILTIN_SERVICE_NAMES = Collections.unmodifiableSet(
            BUILTIN_SERVICES.stream()
                    .map(cl -> cl.getAnnotation(ImplementsService.class))
                    .filter(Objects::nonNull)
                    .filter(ImplementsService::autostart)
                    .map(ImplementsService::name)
                    .collect(Collectors.toSet()));

    private final Kernel kernel;
    private final KernelCommandLine kernelCommandLine;
    private final Map<String, Class<?>> serviceImplementors = new HashMap<>();
    private final NucleusPaths nucleusPaths;
    @Setter (AccessLevel.PACKAGE)
    private ProvisioningConfigUpdateHelper provisioningConfigUpdateHelper;
    @Setter (AccessLevel.PACKAGE)
    private ProvisioningPluginFactory provisioningPluginFactory;
    // setter for unit testing
    @Setter(AccessLevel.PACKAGE)
    private List<Class<? extends Startable>> startables = Arrays.asList(IPCEventStreamService.class,
            AuthorizationService.class, ConfigStoreIPCService.class, LifecycleIPCService.class,
            PubSubIPCService.class, ComponentMetricIPCService.class);
    @Setter(AccessLevel.PACKAGE)
    private List<Class<? extends Startable>> postPluginStartables =
            Collections.singletonList(MqttProxyIPCService.class);
    @Getter
    private ConfigurationWriter tlog;
    private GreengrassService mainService;
    @Getter
    private final AtomicBoolean isShutdownInitiated = new AtomicBoolean(false);

    /**
     * Constructor.
     *
     * @param kernel kernel
     * @param kernelCommandLine command line
     * @param nucleusPaths paths
     */
    public KernelLifecycle(Kernel kernel, KernelCommandLine kernelCommandLine, NucleusPaths nucleusPaths) {
        this.kernel = kernel;
        this.kernelCommandLine = kernelCommandLine;
        this.nucleusPaths = nucleusPaths;
        this.provisioningConfigUpdateHelper = new ProvisioningConfigUpdateHelper(kernel);
        this.provisioningPluginFactory = new ProvisioningPluginFactory();
    }

    /**
     * Startup the Kernel and all services.
     */
    public void launch() {
        logger.atInfo("system-start").kv("version",
                kernel.getContext().get(DeviceConfiguration.class).getNucleusVersion())
                .kv("rootPath", nucleusPaths.rootPath())
                .kv("configPath", nucleusPaths.configPath()).log("Launch Nucleus");

        // Startup builtin non-services. This is blocking, so it will wait for them to be running.
        // This guarantees that IPC, for example, is running before any user code
        for (Class<? extends Startable> c : startables) {
            kernel.getContext().get(c).startup();
        }

        final List<DeviceIdentityInterface> provisioningPlugins = findProvisioningPlugins();
        // Must be called before everything else so that these are available to be
        // referenced by main/dependencies of main
        final Queue<String> autostart = findBuiltInServicesAndPlugins(); //NOPMD
        loadPlugins();

        // Start MqttProxyIPCService after plugins are loaded, as it requires
        // DiskSpooler Implementation Plugin. This behavior is only needed in testing
        // as we scan our own classpath to find the @ImplementsService
        for (Class<? extends Startable> c : postPluginStartables) {
            kernel.getContext().get(c).startup();
        }

        // run the provisioning if device is not provisioned
        if (!kernel.getContext().get(DeviceConfiguration.class).isDeviceConfiguredToTalkToCloud()
                && !provisioningPlugins.isEmpty()) {
            // Multiple provisioning plugins may need plugin ordering. We do not support plugin ordering right now
            // There is also no compelling use case right now for multiple provisioning plugins.
            if (provisioningPlugins.size() > 1) {
                String errorString = String.format(MULTIPLE_PROVISIONING_PLUGINS_FOUND_EXCEPTION,
                        provisioningPlugins.toString());
                throw new RuntimeException(errorString);
            }
            executeProvisioningPlugin(provisioningPlugins.get(0));
        }

        mainService = kernel.locateIgnoreError(KernelCommandLine.MAIN_SERVICE_NAME);

        autostart.forEach(s -> {
            try {
                mainService.addOrUpdateDependency(kernel.locate(s), DependencyType.HARD, true);
            } catch (ServiceLoadException se) {
                logger.atError().log("Unable to load service {}", s, se);
            } catch (InputValidationException e) {
                logger.atError().log("Unable to add auto-starting dependency {} to main", s, e);
            }
        });

        kernel.writeEffectiveConfig();

        logger.atInfo().setEventType("system-start").addKeyValue("main", kernel.getMain()).log();
        startupAllServices();

        try {
            GreengrassService fleetStatusService = kernel.locate(FleetStatusService.FLEET_STATUS_SERVICE_TOPICS);
            if (fleetStatusService instanceof FleetStatusService) {
                ((FleetStatusService) fleetStatusService).triggerFleetStatusUpdateAtKernelLaunch();
            }
        } catch (ServiceLoadException e) {
            logger.atError().setCause(e).log("Failed to send status update at kernel launch because kernel was "
                    + "unable to locate FleetStatusService");
        }
    }

    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void executeProvisioningPlugin(DeviceIdentityInterface provisioningPlugin) {
        logger.atDebug().kv("plugin", provisioningPlugin.name()).log("Found provisioning plugin to run");
        RetryUtils.RetryConfig retryConfig = RetryUtils.RetryConfig.builder()
                .maxAttempt(MAX_PROVISIONING_PLUGIN_RETRY_ATTEMPTS)
                .retryableExceptions(Collections.singletonList(RetryableProvisioningException.class))
                .build();
        ExecutorService executorService = kernel.getContext().get(ExecutorService.class);
        executorService.execute(() -> {
            String pluginName = provisioningPlugin.name();
            logger.atInfo().log("Running provisioning plugin: " + pluginName);
            Topics pluginConfig = kernel.getConfig()
                    .findTopics(SERVICES_NAMESPACE_TOPIC, pluginName, CONFIGURATION_CONFIG_KEY);
            ProvisionConfiguration provisionConfiguration = null;
            try {
                provisionConfiguration = RetryUtils.runWithRetry(retryConfig,
                        () -> provisioningPlugin.updateIdentityConfiguration(new ProvisionContext(
                                DEFAULT_PROVISIONING_POLICY, pluginConfig == null
                                ? Collections.emptyMap() : pluginConfig.toPOJO())),
                        "Running provisioning plugin", logger);
            } catch (Exception e) {
                logger.atError().setCause(e).log("Caught exception while running provisioning plugin. "
                        + "Moving on to run Greengrass without provisioning");
                return;
            }

            provisioningConfigUpdateHelper.updateSystemConfiguration(provisionConfiguration
                    .getSystemConfiguration(), UpdateBehaviorTree.UpdateBehavior.MERGE);
            provisioningConfigUpdateHelper.updateNucleusConfiguration(provisionConfiguration
                    .getNucleusConfiguration(), UpdateBehaviorTree.UpdateBehavior.MERGE);
            logger.atDebug().kv("PluginName", pluginName)
                    .log(UPDATED_PROVISIONING_MESSAGE);
        });
    }

    @SuppressWarnings("PMD.CloseResource")
    private List<DeviceIdentityInterface> findProvisioningPlugins() {
        List<DeviceIdentityInterface> provisioningPlugins = new ArrayList<>();
        Set<String> provisioningPluginNames = new HashSet<>();
        EZPlugins ezPlugins = kernel.getContext().get(EZPlugins.class);
        try {
            ezPlugins.withCacheDirectory(nucleusPaths.pluginPath());
            ezPlugins.implementing(DeviceIdentityInterface.class, (c) -> {
                try {
                    if (!provisioningPluginNames.contains(c.getName())) {
                        provisioningPlugins.add(provisioningPluginFactory.getPluginInstance(c));
                        provisioningPluginNames.add(c.getName());
                    }
                } catch (InstantiationException | IllegalAccessException e) {
                    logger.atError().kv("Plugin", c.getName()).setCause(e)
                            .log("Error instantiating a provisioning plugin");
                }
            });
        } catch (IOException t) {
            logger.atError().log("Error finding provisioning plugins", t);
        }
        return provisioningPlugins;
    }

    void initConfigAndTlog(String configFilePath) {
        String configFileInput = kernelCommandLine.getProvidedConfigPathName();
        if (!Utils.isEmpty(configFileInput)) {
            logger.atWarn().kv("configFileInput", configFileInput).kv("configOverride", configFilePath)
                    .log("Detected ongoing deployment. Ignore the config file from input and use "
                    + "config file override");
        }
        kernelCommandLine.setProvidedConfigPathName(configFilePath);
        initConfigAndTlog();
    }

    void initConfigAndTlog() {
        try {
            Path transactionLogPath = nucleusPaths.configPath().resolve(Kernel.DEFAULT_CONFIG_TLOG_FILE);
            boolean readFromTlog = true;

            if (Objects.nonNull(kernelCommandLine.getProvidedConfigPathName())) {
                // If a config file is provided, kernel will use the provided file as a new base
                // and ignore existing config and tlog files.
                // This is used by the nucleus bootstrap workflow
                kernel.getConfig().read(kernelCommandLine.getProvidedConfigPathName());
                readFromTlog = false;
            } else {
                Path bootstrapTlogPath = nucleusPaths.configPath().resolve(Kernel.DEFAULT_BOOTSTRAP_CONFIG_TLOG_FILE);

                // config.tlog is valid if any incomplete tlog truncation is handled correctly and the tlog content
                // is validated
                boolean transactionTlogValid =
                        handleIncompleteTlogTruncation(transactionLogPath) && ConfigurationReader.validateTlog(
                                transactionLogPath);

                // if config.tlog is valid, read the tlog first because the yaml config file may not be up to date
                if (transactionTlogValid) {
                    kernel.getConfig().read(transactionLogPath);
                } else {
                    // if config.tlog is not valid, try to read config from backup tlogs
                    readConfigFromBackUpTLog(transactionLogPath, bootstrapTlogPath);
                    readFromTlog = false;
                }

                // read from external configs
                Path externalConfig = nucleusPaths.configPath().resolve(Kernel.DEFAULT_CONFIG_YAML_FILE_READ);
                boolean externalConfigFromCmd = Utils.isNotEmpty(kernelCommandLine.getProvidedInitialConfigPath());
                if (externalConfigFromCmd) {
                    externalConfig = Paths.get(kernelCommandLine.getProvidedInitialConfigPath());
                }
                // not validating its content since the file could be in non-tlog format
                boolean externalConfigExists = Files.exists(externalConfig);
                // If there is no tlog, or the path was provided via commandline, read in that file
                if ((externalConfigFromCmd || !transactionTlogValid) && externalConfigExists) {
                    kernel.getConfig().read(externalConfig);
                    readFromTlog = false;
                }

                // If no bootstrap was present, then write one out now that we've loaded our config so that we can
                // fallback to something in future
                if (!Files.exists(bootstrapTlogPath)) {
                    kernel.writeEffectiveConfigAsTransactionLog(bootstrapTlogPath);
                }
            }

            // write new tlog and config files
            // only dump out the current config if we read from a source which was not the tlog
            if (!readFromTlog) {
                kernel.writeEffectiveConfigAsTransactionLog(transactionLogPath);
            }

            // On a normal reboot config.tlog is only appended to, never rewritten, so a device that reboots
            // frequently (never crossing the runtime 15k-entry auto-truncate, whose counter resets each boot)
            // accumulates duplicate no-op entries without bound, slowing every subsequent boot's tlog replay.
            // Compact here when over threshold, reusing the same crash-safe CommitableFile dump path.
            try {
                compactConfigTlogIfNeeded(transactionLogPath, readFromTlog);
            } catch (IOException e) {
                // Compaction is an optimization; a bloated-but-valid tlog still boots. Never let a failed
                // dump (e.g. disk full) abort launch — log and continue; the next boot retries.
                logger.atError().setCause(e).kv(PATH_LOG_KEY, transactionLogPath)
                        .log("Failed to compact config.tlog at boot; continuing with uncompacted tlog");
            }

            kernel.writeEffectiveConfig();

            // hook tlog to config so that changes over time are persisted to the tlog
            tlog = ConfigurationWriter.logTransactionsTo(kernel.getConfig(), transactionLogPath)
                    .flushImmediately(true).withAutoTruncate(kernel.getContext());
        } catch (IOException ioe) {
            logger.atError().setEventType("nucleus-read-config-error").setCause(ioe).log();
            throw new RuntimeException(ioe);
        }
    }

    /**
     * Compact config.tlog and its backup at boot when either exceeds the configured size threshold.
     *
     * <p>Both gates reuse the existing atomic {@link Kernel#writeEffectiveConfigAsTransactionLog}
     * (CommitableFile) path, and run before the append writer is attached, so there is no open-writer
     * contention and no concurrent service writes:
     * <ol>
     *     <li>ACTIVE: on a normal reboot ({@code readFromTlog == true}) a bloated config.tlog is rewritten
     *     from the in-memory effective config, collapsing duplicate no-op entries. The {@code !readFromTlog}
     *     paths (deployment/rollback/recovery) already rewrote config.tlog above, so they skip this gate.</li>
     *     <li>BACKUP: the dump above demotes the old (possibly bloated) config.tlog to config.tlog~. If that
     *     backup is still over threshold, dump once more so the now-small config.tlog cascades into
     *     config.tlog~, atomically evicting the bloated backup while keeping a valid, current first-tier
     *     recovery copy. This gate also self-heals a crash that occurred between the two dumps on a
     *     subsequent boot (active is small but the backup is still large).</li>
     * </ol>
     *
     * @param transactionLogPath path to config.tlog
     * @param readFromTlog       whether config was loaded from the existing tlog (a normal reboot)
     * @throws IOException on failure to stat or rewrite the tlog
     */
    private void compactConfigTlogIfNeeded(Path transactionLogPath, boolean readFromTlog) throws IOException {
        // Read the threshold without mutating the config tree; DeviceConfiguration seeds the default later.
        Topic thresholdTopic = kernel.getConfig().find(SERVICES_NAMESPACE_TOPIC,
                DeviceConfiguration.DEFAULT_NUCLEUS_COMPONENT_NAME, CONFIGURATION_CONFIG_KEY,
                DeviceConfiguration.BOOT_CONFIG_TLOG_COMPACTION_THRESHOLD_BYTES);
        long threshold = DeviceConfiguration.DEFAULT_BOOT_CONFIG_TLOG_COMPACTION_THRESHOLD_BYTES;
        Object rawValue = thresholdTopic == null ? null : thresholdTopic.getOnce();
        if (rawValue instanceof Number) {
            // Preserve the lenient numeric handling (e.g. a value deserialized as a float).
            threshold = Coerce.toLong(rawValue);
        } else if (rawValue != null) {
            // Parse the raw string ourselves: Coerce.toLong collapses unparseable input to 0, which would
            // be indistinguishable from the intentional disable value, so a typo would silently disable.
            try {
                threshold = Long.parseLong(Coerce.toString(rawValue).trim());
            } catch (NumberFormatException e) {
                logger.atWarn().kv("value", Coerce.toString(rawValue))
                        .kv("defaultBytes", threshold)
                        .log("Invalid bootConfigTlogCompactionThresholdBytes; using default");
            }
        }
        if (threshold < 0) {
            logger.atWarn().kv("value", threshold)
                    .log("Negative bootConfigTlogCompactionThresholdBytes; treating as disabled");
        }
        if (threshold <= 0) {
            return;
        }

        // Gate 1: compact a bloated active tlog on a normal reboot (the !readFromTlog paths already dumped).
        if (readFromTlog && Files.exists(transactionLogPath)
                && Files.size(transactionLogPath) > threshold) {
            logger.atInfo().kv(PATH_LOG_KEY, transactionLogPath).kv("thresholdBytes", threshold)
                    .kv("sizeBytes", Files.size(transactionLogPath))
                    .log("config.tlog exceeds boot compaction threshold; compacting");
            kernel.writeEffectiveConfigAsTransactionLog(transactionLogPath);
        }

        // Gate 2: reclaim a bloated backup (config.tlog~) left by the demote above or by a prior boot.
        Path backupTlogPath = CommitableFile.getBackupFile(transactionLogPath);
        if (Files.exists(backupTlogPath) && Files.size(backupTlogPath) > threshold) {
            logger.atInfo().kv(PATH_LOG_KEY, backupTlogPath).kv("thresholdBytes", threshold)
                    .kv("sizeBytes", Files.size(backupTlogPath))
                    .log("config.tlog~ backup exceeds threshold; compacting to reclaim space");
            kernel.writeEffectiveConfigAsTransactionLog(transactionLogPath);
        }

        // If the effective config itself exceeds the threshold, compaction can't get below it and would
        // re-fire every boot. Warn so the operator can raise the threshold.
        if (Files.exists(transactionLogPath) && Files.size(transactionLogPath) > threshold) {
            logger.atWarn().kv(PATH_LOG_KEY, transactionLogPath).kv("thresholdBytes", threshold)
                    .kv("sizeBytes", Files.size(transactionLogPath))
                    .log("config.tlog still exceeds threshold after compaction; effective config may be larger "
                            + "than the threshold — consider raising bootConfigTlogCompactionThresholdBytes");
        }
    }

    /*
     * Check if last tlog truncation was interrupted and undo its effect
     *
     * @param transactionLogPath path to config.tlog
     * @return true if last tlog truncation was complete or if we are able to undo its effect;
     *         false only if there was an IO error while undoing its effect (renaming the old tlog file)
     */
    private boolean handleIncompleteTlogTruncation(Path transactionLogPath) {
        Path oldTlogPath = ConfigurationWriter.getOldTlogPath(transactionLogPath);
        // At the beginning of tlog truncation, the original config.tlog file is moved to config.tlog.old
        // If .old file exists, then the last truncation was incomplete, so we need to undo its effect by moving it
        // back to the original location.
        if (Files.exists(oldTlogPath)) {
            // we don't need to validate the content of old tlog here, since the existence of old tlog itself signals
            // that the content in config.tlog at the moment is unusable
            logger.atWarn().log("Config tlog truncation was interrupted by last nucleus shutdown and an old version "
                    + "of config.tlog exists. Undoing the effect of incomplete truncation by moving {} back to {}",
                    oldTlogPath, transactionLogPath);
            try {
                Files.move(oldTlogPath, transactionLogPath, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                logger.atError().setCause(e).log("An IO error occurred while moving the old tlog file. Will "
                        + "attempt to load from backup configs");
                return false;
            }
        }
        // also delete the new file (config.tlog+) as part of undoing the effect of incomplete truncation
        Path newTlogPath = CommitableFile.getNewFile(transactionLogPath);
        try {
            Files.deleteIfExists(newTlogPath);
        } catch (IOException e) {
            // do not throw since it does not impact loading configs
            logger.atWarn().setCause(e).log("Failed to delete {}", newTlogPath);
        }
        return true;
    }

    /*
     * Read configs from backup tlog files.
     * the fallback order is config.tlog~ -> bootstrap.tlog -> bootstrap.tlog~
     *
     * @param transactionLogPath path to main config tlog
     * @param bootstrapTlogPath  path to bootstrap config tlog
     * @throws IOException       IO error while reading file
     */
    private void readConfigFromBackUpTLog(Path transactionLogPath, Path bootstrapTlogPath) throws IOException {
        List<Path> tlogBackupPathsInOrder =
                Arrays.asList(CommitableFile.getBackupFile(transactionLogPath), // config.tlog~
                        bootstrapTlogPath, // bootstrap.tlog
                        CommitableFile.getBackupFile(bootstrapTlogPath) // bootstrap.tlog~
                );
        for (Path tlogBackupPath : tlogBackupPathsInOrder) {
            if (ConfigurationReader.validateTlog(tlogBackupPath)) {
                logger.atError().log("Transaction log {} is invalid, will attempt to load configuration from {}",
                        transactionLogPath, tlogBackupPath);
                kernel.getConfig().read(tlogBackupPath);
                return;
            }
        }
        logger.atWarn().log("Transaction log {} is invalid and no usable backup transaction log exists. Either an "
                        + "initial Nucleus setup is ongoing or all config tlogs were corrupted",
                transactionLogPath);
    }

    @SuppressWarnings("PMD.CloseResource")
    private Queue<String> findBuiltInServicesAndPlugins() {
        Queue<String> autostart = new LinkedList<>();
        try {
            EZPlugins pim = kernel.getContext().get(EZPlugins.class);
            pim.withCacheDirectory(nucleusPaths.pluginPath());
            pim.annotated(ImplementsService.class, cl -> {
                if (!GreengrassService.class.isAssignableFrom(cl)) {
                    logger.atError().log("{} needs to be a subclass of GreengrassService "
                            + "in order to use ImplementsService", cl);
                    return;
                }
                ImplementsService is = cl.getAnnotation(ImplementsService.class);
                if (is.autostart() && !autostart.contains(is.name())) {
                    autostart.add(is.name());
                }
                serviceImplementors.put(is.name(), cl);
                logger.atInfo().log("Found Plugin: {}", cl.getSimpleName());
            });
        } catch (IOException t) {
            logger.atError().log("Error finding built in service plugins", t);
        }

        for (Class<? extends GreengrassService> cl : BUILTIN_SERVICES) {
            ImplementsService is = cl.getAnnotation(ImplementsService.class);
            if (is.autostart() && !autostart.contains(is.name())) {
                autostart.add(is.name());
            }
            serviceImplementors.put(is.name(), cl);
        }

        return autostart;
    }

    @SuppressWarnings("PMD.CloseResource")
    private void loadPlugins() {
        EZPlugins pim = kernel.getContext().get(EZPlugins.class);
        try {
            // For integration testing of plugins, scan our own classpath to find the @ImplementsService
            if ("true".equals(System.getProperty("aws.greengrass.scanSelfClasspath"))) {
                pim.scanSelfClasspath();
            }
            pim.loadCache();
            if (!serviceImplementors.isEmpty()) {
                kernel.getContext().put(Kernel.CONTEXT_SERVICE_IMPLEMENTERS, serviceImplementors);
            }
            logger.atInfo().log("serviceImplementors: {}", deepToString(serviceImplementors));
        } catch (IOException e) {
            logger.atError().log("Error launching plugins", e);
        }
    }

    /**
     * Make all services startup in order.
     */
    public void startupAllServices() {
        kernel.orderedDependencies().stream().filter(GreengrassService::shouldAutoStart)
                .forEach(GreengrassService::requestStart);
    }

    /**
     * Shutdown all services in dependency order.
     *
     * @param timeoutSeconds timeout seconds for waiting all services to shutdown. Use -1 to wait infinitely.
     */
    @SuppressWarnings("PMD.AvoidCatchingThrowable")
    public void stopAllServices(int timeoutSeconds) {
        GreengrassService[] d = kernel.orderedDependencies().toArray(new GreengrassService[0]);

        CompletableFuture<?>[] arr = new CompletableFuture[d.length];
        for (int i = d.length - 1; i >= 0; --i) { // shutdown in reverse order
            String serviceName = d[i].getName();
            try {
                arr[i] = d[i].close();
                arr[i].whenComplete((v, t) -> {
                    if (t != null) {
                        logger.atError("service-shutdown-error", t).kv(GreengrassService.SERVICE_NAME_KEY, serviceName)
                                .log();
                    }
                });
            } catch (Throwable t) {
                logger.atError("service-shutdown-error", t).kv(GreengrassService.SERVICE_NAME_KEY, serviceName).log();
                arr[i] = CompletableFuture.completedFuture(Optional.empty());
            }
        }

        try {
            CompletableFuture<Void> combinedFuture = CompletableFuture.allOf(arr);
            logger.atInfo().log("Waiting for services to shutdown");
            if (timeoutSeconds == -1) {
                combinedFuture.get();
                return;
            }
            combinedFuture.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            List<String> unclosedServices =
                    IntStream.range(0, arr.length).filter((i) -> !arr[i].isDone() || arr[i].isCompletedExceptionally())
                            .mapToObj((i) -> d[i].getName()).collect(Collectors.toList());

            logger.atError("services-shutdown-errored", e).kv("unclosedServices", unclosedServices)
                    .log("Force closing services");

            for (String unclosedService : unclosedServices) {
                try {
                    GreengrassService service = kernel.locate(unclosedService);
                    // for generic external service, kill processes and clean up
                    if (service instanceof GenericExternalService) {
                        GenericExternalService genericService = (GenericExternalService) service;
                        genericService.forceShutdown();
                    }
                } catch (ServiceLoadException ex) {
                    logger.atWarn().log("Could not locate service: {} for forced process cleanup. "
                            + "Skipping cleanup for this service.", unclosedService, ex);
                }
            }
        }
    }

    /**
     * Shutdown transaction log and all services with given timeout.
     * @param timeoutSeconds Timeout in seconds
     */
    public void softShutdown(int timeoutSeconds) {
        // Clear a pending interrupt so services stop gracefully and config is written; restored in finally.
        boolean interrupted = Thread.interrupted();
        try {
            kernel.getContext().waitForPublishQueueToClear();
            logger.atDebug(SYSTEM_SHUTDOWN_EVENT).log("Start soft shutdown");
            stopAllServices(timeoutSeconds);
            logger.atDebug(SYSTEM_SHUTDOWN_EVENT).log("Closing transaction log");
            close(tlog);
            // Update effective config with our last known state
            kernel.writeEffectiveConfig();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void shutdown() {
        shutdown(EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS);
    }

    /**
     * Shutdown all services and the kernel with given timeout, and exit with the given code.
     *
     * @param timeoutSeconds Timeout in seconds
     * @param exitCode exit code
     */
    @SuppressWarnings("PMD.DoNotCallSystemExit")
    @SuppressFBWarnings("DM_EXIT")
    public void shutdown(int timeoutSeconds, int exitCode) {
        shutdown(timeoutSeconds);
        logger.atInfo(SYSTEM_SHUTDOWN_EVENT).kv("exitCode", exitCode).log();
        System.exit(exitCode);
    }

    /**
     * Shutdown all services and the kernel with given timeout, but not exit the process.
     *
     * @param timeoutSeconds Timeout in seconds
     */
    @SuppressWarnings("PMD.AvoidCatchingThrowable")
    public void shutdown(int timeoutSeconds) {
        if (!isShutdownInitiated.compareAndSet(false, true)) {
            logger.info("Shutdown already initiated, returning...");
            return;
        }
        boolean selfInterrupted = Thread.interrupted();
        try {
            logger.atInfo().setEventType(SYSTEM_SHUTDOWN_EVENT).addKeyValue("main", getMain()).log();
            softShutdown(timeoutSeconds);

            // Do not wait for tasks in the executor to end.
            ScheduledExecutorService scheduledExecutorService = kernel.getContext().get(ScheduledExecutorService.class);
            ExecutorService executorService = kernel.getContext().get(ExecutorService.class);
            kernel.getContext().runOnPublishQueueAndWait(() -> {
                executorService.shutdownNow();
                scheduledExecutorService.shutdownNow();
                logger.atInfo().setEventType("executor-service-shutdown-initiated").log();
            });
            // shutdownNow() interrupts this thread when shutdown runs on the executor; clear it so cleanup completes.
            selfInterrupted |= Thread.interrupted();
            logger.atInfo().log("Waiting for executors to shutdown");
            // when kernel shuts down due to external signal, give some time for executor service to stop so that
            // threads are interrupted correctly
            int executorServiceShutdownTimeoutSecond =
                    timeoutSeconds == -1 ? EXECUTOR_SERVICE_SHUTDOWN_TIMEOUT_SECONDS : timeoutSeconds;
            boolean executorTerminated =
                    executorService.awaitTermination(executorServiceShutdownTimeoutSecond, TimeUnit.SECONDS);
            boolean scheduledExecutorTerminated =
                    scheduledExecutorService.awaitTermination(executorServiceShutdownTimeoutSecond, TimeUnit.SECONDS);
            logger.atInfo("executor-service-shutdown-complete")
                    .kv("executor-terminated", executorTerminated)
                    .kv("scheduled-executor-terminated", scheduledExecutorTerminated).log();
            //Stop the telemetry logger context after each test so we can delete the telemetry log files that are
            // created during the test.
            TelemetryConfig.getInstance().closeContext();
            logger.atInfo("context-shutdown-initiated").log();
            kernel.getContext().close();
            logger.atInfo("context-shutdown-complete").log();
        } catch (Throwable ex) {
            logger.atError("system-shutdown-error", ex).log();
        } finally {
            try {
                // Stop all the contexts for the loggers.
                LogConfig.getRootLogConfig().closeContext();
                for (LogConfig logConfig : LogManager.getLogConfigurations().values()) {
                    logConfig.closeContext();
                }
            } finally {
                if (selfInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    GreengrassService getMain() {
        return mainService;
    }

    /**
     * Check if all services has reached to terminal state: RUNNING, FINISHED or BROKEN.
     * @return true if all services in terminal states
     */
    public boolean allServicesInTerminalState() {
        List<GreengrassService> servicesToTrack = kernel.findAutoStartableServicesToTrack()
                .stream().collect(Collectors.toList());
        return servicesToTrack.stream().allMatch(service -> {
            State state = service.getState();
            // service is broken
            if (State.BROKEN.equals(state)) {
                return true;
            }
            // or service has reached desired state, and it is either running or finished
            if (service.reachedDesiredState()) {
                return State.RUNNING.equals(state) || State.FINISHED.equals(state);
            }
            return false;
        });
    }
}
