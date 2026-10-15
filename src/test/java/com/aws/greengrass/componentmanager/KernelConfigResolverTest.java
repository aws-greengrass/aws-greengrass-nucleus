/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.componentmanager;

import com.amazon.aws.iot.greengrass.component.common.ComponentConfiguration;
import com.amazon.aws.iot.greengrass.component.common.ComponentType;
import com.amazon.aws.iot.greengrass.component.common.DependencyProperties;
import com.amazon.aws.iot.greengrass.component.common.DependencyType;
import com.amazon.aws.iot.greengrass.component.common.RecipeFormatVersion;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.componentmanager.models.ComponentRecipe;
import com.aws.greengrass.config.Configuration;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.config.UpdateBehaviorTree;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.deployment.model.ConfigurationUpdateOperation;
import com.aws.greengrass.deployment.model.DeploymentDocument;
import com.aws.greengrass.deployment.model.DeploymentPackageConfiguration;
import com.aws.greengrass.deployment.model.RunWith;
import com.aws.greengrass.deployment.model.SystemResourceLimits;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.lifecyclemanager.KernelLifecycle;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.NucleusPaths;
import com.aws.greengrass.util.Utils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vdurmont.semver4j.Semver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.CONFIGURATION_CONFIG_KEY;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.PREV_VERSION_CONFIG_KEY;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEFAULT_NUCLEUS_COMPONENT_NAME;
import static com.aws.greengrass.deployment.DeviceConfiguration.DEVICE_PARAM_INTERPOLATE_COMPONENT_CONFIGURATION;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.POSIX_USER_KEY;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.RUN_WITH_NAMESPACE_TOPIC;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICES_NAMESPACE_TOPIC;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SERVICE_DEPENDENCIES_NAMESPACE_TOPIC;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.SYSTEM_RESOURCE_LIMITS_TOPICS;
import static com.aws.greengrass.lifecyclemanager.GreengrassService.WINDOWS_USER_KEY;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.collection.IsMapContaining.hasKey;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMostOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({GGExtension.class, MockitoExtension.class})
@SuppressWarnings("PMD.ExcessiveClassLength")
class KernelConfigResolverTest {
    private static final String LIFECYCLE_INSTALL_KEY = "install";
    private static final String LIFECYCLE_RUN_KEY = "run";
    private static final String LIFECYCLE_SCRIPT_KEY = "script";
    private static final String LIFECYCLE_MOCK_INSTALL_COMMAND_FORMAT =
            "echo installing service in Package %s with param , kernel rootPath as {"
                    + KernelConfigResolver.KERNEL_NAMESPACE + ":" + KernelConfigResolver.KERNEL_ROOT_PATH + "} and "
                    + "unpack dir as {{" + KernelConfigResolver.ARTIFACTS_NAMESPACE + ":"
                    + KernelConfigResolver.DECOMPRESSED_PATH_KEY + "}}";
    private static final String LIFECYCLE_INSTALL_COMMAND_FORMAT =
            "echo installing service in Component %s with param {" + KernelConfigResolver.CONFIGURATION_NAMESPACE
                    + ":%s}, kernel rootPath as {" + KernelConfigResolver.KERNEL_NAMESPACE + ":"
                    + KernelConfigResolver.KERNEL_ROOT_PATH + "} and " + "unpack dir as {"
                    + KernelConfigResolver.ARTIFACTS_NAMESPACE + ":" + KernelConfigResolver.DECOMPRESSED_PATH_KEY
                    + "}, thing name is {" + KernelConfigResolver.IOT_NAMESPACE + ":"
                    + KernelConfigResolver.THING_NAME_PATH + "}";

    private static final String LIFECYCLE_MOCK_RUN_COMMAND_FORMAT =
            "echo running service in Package %s ";
    private static final String LIFECYCLE_RUN_COMMAND_FORMAT =
            "echo running service in Component %s with param {" + KernelConfigResolver.CONFIGURATION_NAMESPACE + ":%s}";

    private static final String LIFECYCLE_MOCK_CROSS_COMPONENT_FORMAT =
            "Package %s with param {{%s:params:%s_Param_1.value}} {{%s:" + KernelConfigResolver.ARTIFACTS_NAMESPACE
                    + ":" + KernelConfigResolver.PATH_KEY + "}}";
    private static final String LIFECYCLE_CROSS_COMPONENT_FORMAT =
            "Component %s with param {%s:" + KernelConfigResolver.CONFIGURATION_NAMESPACE + ":%s}"
                    + " cross component %s artifact dir {%s:" + KernelConfigResolver.ARTIFACTS_NAMESPACE + ":"
                    + KernelConfigResolver.PATH_KEY + "}";

    private static final String TEST_INPUT_PACKAGE_A = "PackageA";
    private static final String TEST_INPUT_PACKAGE_B = "PackageB";
    private static final String TEST_INPUT_PACKAGE_C = "PackageC";
    private static final String TEST_NAMESPACE = "test";
    private static final Path DUMMY_ROOT_PATH = Paths.get("/dummyroot");
    private static final Path DUMMY_DECOMPRESSED_PATH_KEY = Paths.get("/dummyCompDir");
    private static final Path DUMMY_ARTIFACT_PATH = Paths.get("/dummyArtifactDir");

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    protected static final String THE_THINGNAME = "ThisIsMyThingName";

    @Mock
    private Kernel kernel;
    @Mock
    private ComponentStore componentStore;
    @Mock
    private NucleusPaths nucleusPaths;
    @Mock
    private DeviceConfiguration deviceConfiguration;
    @Mock
    private GreengrassService mainService;
    @Mock
    private GreengrassService alreadyRunningService;
    @Mock
    private Topics alreadyRunningServiceConfig;

    @Mock
    private Topics alreadyRunningServiceRunWithConfig;

    private Path path;
    private Configuration config;

    @BeforeEach
    void setupMocks() throws IOException {
        path = Paths.get("Artifacts", TEST_INPUT_PACKAGE_A);
        lenient().when(nucleusPaths.artifactPath(any())).thenReturn(path.toAbsolutePath());
        config = new Configuration(new Context());
        lenient().when(kernel.getConfig()).thenReturn(config);
        lenient().when(deviceConfiguration.getNucleusComponentName()).thenReturn(DEFAULT_NUCLEUS_COMPONENT_NAME);
        lenient().when(deviceConfiguration.getThingName())
                .thenReturn(config.lookup("thingname").withValue(THE_THINGNAME));
    }

    @AfterEach
    void afterEach() throws IOException {
        kernel.getConfig().context.close();
    }

    @Test
    void GIVEN_deployment_for_package_WHEN_config_resolution_requested_THEN_add_service_and_dependency_service()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0", Semver.SemverType.NPM));
        ComponentIdentifier dependencyComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier,
                dependencyComponentIdentifier);

        ComponentRecipe rootComponentRecipe = getPackage(TEST_INPUT_PACKAGE_A, "1.2.0",
                Collections.singletonMap(TEST_INPUT_PACKAGE_B,
                        DependencyProperties.builder().versionRequirement("2.3").build()), TEST_INPUT_PACKAGE_A);
        ComponentRecipe dependencyComponentRecipe =
                getPackage(TEST_INPUT_PACKAGE_B, "2.3.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_B);

        SystemResourceLimits systemResourceLimits = new SystemResourceLimits(102400L, 1.5);
        Map<String, Object> expectedSystemResourceLimits = new HashMap<>();
        expectedSystemResourceLimits.put("cpus", 1.5);
        expectedSystemResourceLimits.put("memory", 102400L);
        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .runWith(RunWith.builder().posixUser("foo:bar").windowsUser("test-win-user")
                        .systemResourceLimits(systemResourceLimits).build())
                .build();

        DeploymentPackageConfiguration dependencyPackageDeploymentConfig =  DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(false)
                .resolvedVersion("=2.3")
                .build();

        DeploymentDocument document = DeploymentDocument.builder()
                                                        .deploymentPackageConfigurationList(
                                                                Arrays.asList(rootPackageDeploymentConfig,
                                                                        dependencyPackageDeploymentConfig))
                                                        .timestamp(10_000L)
                                                        .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(componentStore.getPackageRecipe(dependencyComponentIdentifier)).thenReturn(dependencyComponentRecipe);
        when(nucleusPaths.unarchiveArtifactPath(any())).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(
                Collections.singletonMap(alreadyRunningService, DependencyType.HARD));
        when(alreadyRunningService.getName()).thenReturn("IpcService");
        when(alreadyRunningService.isBuiltin()).thenReturn(true);

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        // service config
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        assertThat("Must contain main service", servicesConfig, hasKey("main"));
        assertThat("Must contain top level package service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_A));
        assertThat("Must contain dependency service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_B));

        Map<String, Object> serviceA = (Map<String, Object>)servicesConfig.get(TEST_INPUT_PACKAGE_A);
        assertThat("Service A must contain runWith", serviceA, hasKey(RUN_WITH_NAMESPACE_TOPIC));
        Map<String, Object> runWith = (Map<String, Object>)serviceA.get(RUN_WITH_NAMESPACE_TOPIC);
        assertThat("Service A must set posix user", runWith, hasEntry(POSIX_USER_KEY, "foo:bar"));
        assertThat("Service A must set windows user", runWith, hasEntry(WINDOWS_USER_KEY, "test-win-user"));
        assertThat("Service A must have system resource limits",runWith,
                hasEntry(SYSTEM_RESOURCE_LIMITS_TOPICS, expectedSystemResourceLimits) );

        Map<String, Object> serviceB = (Map<String, Object>)servicesConfig.get(TEST_INPUT_PACKAGE_B);
        assertThat("Service B must not have runWith", serviceB, not(hasKey(RUN_WITH_NAMESPACE_TOPIC)));

        // dependencies
        assertThat("Main service must depend on new service",
                dependencyListContains("main", TEST_INPUT_PACKAGE_A, servicesConfig));
        assertThat("Main service must depend on existing service",
                dependencyListContains("main", "IpcService" + ":" + DependencyType.HARD, servicesConfig));
        assertThat("New service must depend on dependency service",
                dependencyListContains(TEST_INPUT_PACKAGE_A, TEST_INPUT_PACKAGE_B, servicesConfig));
    }

    @Test
    void GIVEN_deployment_for_existing_package_WHEN_config_resolution_requested_THEN_update_service() throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe =
                getPackage(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_A);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                new DeploymentPackageConfiguration(TEST_INPUT_PACKAGE_A, true, "=1.2");
        DeploymentDocument document = DeploymentDocument.builder()
                                                        .deploymentPackageConfigurationList(
                                                                Arrays.asList(rootPackageDeploymentConfig))
                                                        .timestamp(10_000L)
                                                        .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.unarchiveArtifactPath(rootComponentIdentifier)).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(
                Collections.singletonMap(alreadyRunningService, DependencyType.HARD));
        when(alreadyRunningService.getName()).thenReturn(TEST_INPUT_PACKAGE_A);
        when(alreadyRunningService.isBuiltin()).thenReturn(true);

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        // service config
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        assertThat("Must contain main service", servicesConfig, hasKey("main"));
        assertThat("Must contain updated service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_A));

        // dependencies
        assertThat("Main service must depend on updated service",
                dependencyListContains("main", TEST_INPUT_PACKAGE_A, servicesConfig));
    }

    @ParameterizedTest
    @CsvSource({"1.2.0, 1.1.0", "1.3.0, 1.2.0"})
    void GIVEN_existing_version_and_previous_version_WHEN_config_resolution_requested_THEN_previous_version_set(
            String deploymentVersion, String expectedPreviousVersion) throws Exception {
        // GIVEN
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, VERSION_CONFIG_KEY).withValue("1.2.0");
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, PREV_VERSION_CONFIG_KEY).withValue("1.1.0");

        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver(deploymentVersion, Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe =
                getPackage(TEST_INPUT_PACKAGE_A, deploymentVersion, Collections.emptyMap(), TEST_INPUT_PACKAGE_A);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                new DeploymentPackageConfiguration(TEST_INPUT_PACKAGE_A, true, "=" + deploymentVersion);
        DeploymentDocument document = DeploymentDocument.builder()
                                                        .deploymentPackageConfigurationList(
                                                                Arrays.asList(rootPackageDeploymentConfig))
                                                        .timestamp(10_000L)
                                                        .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.unarchiveArtifactPath(rootComponentIdentifier)).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(
                Collections.singletonMap(alreadyRunningService, DependencyType.HARD));
        when(alreadyRunningService.getName()).thenReturn(TEST_INPUT_PACKAGE_A);
        when(alreadyRunningService.isBuiltin()).thenReturn(true);

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A),
                        document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        Map<String, Object> serviceConfig = getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat(serviceConfig, hasEntry(VERSION_CONFIG_KEY, deploymentVersion));
        assertThat(serviceConfig, hasEntry(PREV_VERSION_CONFIG_KEY, expectedPreviousVersion));
    }

    @Test
    void GIVEN_deployment_removing_run_with_user_WHEN_previous_deployment_had_params_THEN_remove_run_with_posix_user()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = getPackage(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                TEST_INPUT_PACKAGE_A);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                DeploymentPackageConfiguration.builder().packageName(TEST_INPUT_PACKAGE_A)
                        .rootComponent(true)
                        .resolvedVersion("=1.2")
                        .runWith(RunWith.builder().windowsUser(null).posixUser(null).build())
                        .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.unarchiveArtifactPath(rootComponentIdentifier)).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(alreadyRunningServiceConfig);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(
                Collections.singletonMap(alreadyRunningService, DependencyType.HARD));
        when(alreadyRunningService.getName()).thenReturn(TEST_INPUT_PACKAGE_A);
        when(alreadyRunningService.isBuiltin()).thenReturn(true);
        when(alreadyRunningServiceConfig.findTopics(RUN_WITH_NAMESPACE_TOPIC)).thenReturn(alreadyRunningServiceRunWithConfig);
        SystemResourceLimits systemResourceLimits = new SystemResourceLimits(102400L, 1.5);
        when(alreadyRunningServiceRunWithConfig.toPOJO()).thenReturn(new HashMap<String, Object>() {{
            put(POSIX_USER_KEY, "foo:bar");
            put(WINDOWS_USER_KEY, "foobar");
            put(SYSTEM_RESOURCE_LIMITS_TOPICS, systemResourceLimits);
        }});

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        // service config
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        assertThat("Must contain main service", servicesConfig, hasKey("main"));
        assertThat("Must contain top level package service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_A));

        assertThat(getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig), hasKey(RUN_WITH_NAMESPACE_TOPIC));
        assertThat((Map<String, Object>)getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig)
                .get(RUN_WITH_NAMESPACE_TOPIC), not(hasKey(POSIX_USER_KEY)));
        assertThat((Map<String, Object>)getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig)
                .get(RUN_WITH_NAMESPACE_TOPIC), not(hasKey(WINDOWS_USER_KEY)));
        assertThat((Map<String, Object>)getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig)
                .get(RUN_WITH_NAMESPACE_TOPIC), not(hasKey(SYSTEM_RESOURCE_LIMITS_TOPICS)));
    }

    @Test
    void GIVEN_deployment_with_artifact_WHEN_config_resolution_requested_THEN_artifact_path_should_be_interpolated()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {artifacts:path}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                new DeploymentPackageConfiguration(TEST_INPUT_PACKAGE_A, true, "=1.2");
        DeploymentDocument document = DeploymentDocument.builder()
                                                        .deploymentPackageConfigurationList(
                                                                Arrays.asList(rootPackageDeploymentConfig))
                                                        .timestamp(10_000L)
                                                        .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.artifactPath(rootComponentIdentifier)).thenReturn(Paths.get("/packages/artifacts"));
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        Path jarPath = Paths.get("/packages/artifacts").toAbsolutePath();
        assertThat("{artifacts:path} should be replace by the package's artifact path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar " + jarPath + "/test.jar -x arg"));
    }

    @Test
    void GIVEN_deployment_with_artifact_and_interpolate_config_set_WHEN_config_resolution_requested_THEN_artifact_path_should_be_interpolated_in_deployment_configuration()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {configuration:/jarPath}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .configurationUpdateOperation(new ConfigurationUpdateOperation(
                        new HashMap<String, Object>() {{
                            put("jarPath", "{artifacts:path}");
                        }}, new ArrayList<String>()))
	        .build();
        DeploymentDocument document = DeploymentDocument.builder()
                                                        .deploymentPackageConfigurationList(
                                                                Arrays.asList(rootPackageDeploymentConfig))
                                                        .timestamp(10_000L)
                                                        .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.artifactPath(rootComponentIdentifier)).thenReturn(Paths.get("/packages/artifacts"));
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());
        when(deviceConfiguration.getInterpolateComponentConfiguration()).thenReturn(config.lookup("interpolateComponentConfiguration").withValue(true));

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        Path jarPath = Paths.get("/packages/artifacts").toAbsolutePath();
        assertThat("{configuration:/jarPath} should be replace by the package's artifact path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar " + jarPath + "/test.jar -x arg"));

        ComponentIdentifier nucleusComponentIdentifier =
                new ComponentIdentifier(DEFAULT_NUCLEUS_COMPONENT_NAME, new Semver("1.2.0", Semver.SemverType.NPM));
        ComponentRecipe nucleusComponentRecipe =
                new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, nucleusComponentIdentifier.getName(),
                        nucleusComponentIdentifier.getVersion(), "", "", null, new HashMap<>(), Collections.emptyList(),
                        Collections.emptyMap(), ComponentType.NUCLEUS);
        when(componentStore.getPackageRecipe(nucleusComponentIdentifier)).thenReturn(nucleusComponentRecipe);
        DeploymentPackageConfiguration nucleusDeploymentConfig =
                DeploymentPackageConfiguration.builder()
                        .packageName(DEFAULT_NUCLEUS_COMPONENT_NAME)
                        .rootComponent(true)
                        .resolvedVersion("=1.2")
                        .configurationUpdateOperation(new ConfigurationUpdateOperation(
                                Utils.immutableMap(DEVICE_PARAM_INTERPOLATE_COMPONENT_CONFIGURATION, "true"),
                                new ArrayList<>())).build();
        document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig, nucleusDeploymentConfig))
                .timestamp(10_000L)
                .build();

        kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        packagesToDeploy = Arrays.asList(rootComponentIdentifier, nucleusComponentIdentifier);
        resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document,
                        Arrays.asList(TEST_INPUT_PACKAGE_A, DEFAULT_NUCLEUS_COMPONENT_NAME), document.getTimestamp());

        // THEN
        servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        assertThat("{configuration:/jarPath} should be replace by the package's artifact path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar " + jarPath + "/test.jar -x arg"));
        // We provided a value, so do not fallback
        verify(deviceConfiguration, atMostOnce()).getInterpolateComponentConfiguration();


        // Now have the nucleus set the value to false explicitly
        nucleusDeploymentConfig =
                DeploymentPackageConfiguration.builder()
                        .packageName(DEFAULT_NUCLEUS_COMPONENT_NAME)
                        .rootComponent(true)
                        .resolvedVersion("=1.2")
                        .configurationUpdateOperation(new ConfigurationUpdateOperation(
                                Utils.immutableMap(DEVICE_PARAM_INTERPOLATE_COMPONENT_CONFIGURATION, "false"),
                                new ArrayList<>())).build();
        document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig, nucleusDeploymentConfig))
                .timestamp(10_000L)
                .build();

        kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        packagesToDeploy = Arrays.asList(rootComponentIdentifier, nucleusComponentIdentifier);
        resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document,
                        Arrays.asList(TEST_INPUT_PACKAGE_A, DEFAULT_NUCLEUS_COMPONENT_NAME), document.getTimestamp());

        // THEN
        servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        assertThat("{configuration:/jarPath} should NOT be replaced by the package's artifact path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar {artifacts:path}/test.jar -x arg"));
        // We provided a value, so do not fallback
        verify(deviceConfiguration, atMostOnce()).getInterpolateComponentConfiguration();
    }

    @Test
    void GIVEN_deployment_with_artifact_and_interpolate_config_set_WHEN_config_resolution_requested_THEN_inner_level_is_resolved_for_nested_namespace()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {configuration:/jarPath}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                DeploymentPackageConfiguration.builder().packageName(TEST_INPUT_PACKAGE_A).rootComponent(true).resolvedVersion("=1.2")
                        .configurationUpdateOperation(new ConfigurationUpdateOperation(new HashMap<String, Object>() {{
                            put("jarPath", "{artifacts:{randomNameSpace:{artifacts:path}}}");
                        }}, new ArrayList<>())).build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(rootPackageDeploymentConfig)).timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.artifactPath(rootComponentIdentifier)).thenReturn(Paths.get("/packages/artifacts"));
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());
        when(deviceConfiguration.getInterpolateComponentConfiguration()).thenReturn(
                config.lookup("interpolateComponentConfiguration").withValue(true));

        // WHEN
        KernelConfigResolver kernelConfigResolver =
                new KernelConfigResolver(componentStore, kernel, nucleusPaths, deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        Path artifactsPath = Paths.get("/packages/artifacts").toAbsolutePath();
        assertThat("{configuration:/jarPath} should be replace by {artifacts:{randomNameSpace:/packages/artifacts}}",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar " + "{artifacts:{randomNameSpace:" + artifactsPath + "}}" + "/test.jar -x arg"));
    }

    @Disabled("Interpolation with configuration not supported yet")
    void GIVEN_interpolate_config_set_WHEN_config_resolution_requested_THEN_self_referential_config_resolved_one_level()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {configuration:/jarPath}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .configurationUpdateOperation(new ConfigurationUpdateOperation(
                        new HashMap<String, Object>() {{
                            put("a", "{configuration:/b}");
                            put("b", "{configuration:/c}");
                            put("c", "{configuration:/a}");
                            put("d", "{configuration:/d}");
                        }}, new ArrayList<String>()))
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());
        when(deviceConfiguration.getInterpolateComponentConfiguration()).thenReturn(config.lookup("interpolateComponentConfiguration").withValue(true));

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        assertThat("{configuration:/a} should be replaced with {configuration:/b}",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("c"),
                equalTo("{configuration:/b}"));
        assertThat("{configuration:/b} should be replaced with {configuration:/c}",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("a"),
                equalTo("{configuration:/c}"));
        assertThat("{configuration:/c} should be replaced with {configuration:/a}",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("b"),
                equalTo("{configuration:/a}"));
        assertThat("{configuration:/d} should be unchanged",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("d"),
                equalTo("{configuration:/d}"));
    }

    @Test
    void GIVEN_deployment_with_artifact_and_interpolate_config_set_WHEN_config_resolution_requested_THEN_artifact_path_should_be_interpolated_in_list()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {artifacts:path}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .configurationUpdateOperation(new ConfigurationUpdateOperation(
                        new HashMap<String, Object>() {{
                            put("paths", new ArrayList<String>() {{ add("/some/path"); add("{artifacts:path}"); }});
                        }}, new ArrayList<>()))
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.artifactPath(rootComponentIdentifier)).thenReturn(Paths.get("/packages/artifacts"));
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());
        when(deviceConfiguration.getInterpolateComponentConfiguration()).thenReturn(config.lookup("interpolateComponentConfiguration").withValue(true));

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        Path jarPath = Paths.get("/packages/artifacts").toAbsolutePath();
        assertThat("{artifacts:path} should be replaced in a list inside configuration",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("paths"),
                equalTo(new ArrayList<String>() {{ add("/some/path"); add(jarPath.toString()); }}));
    }

    @Test
    void GIVEN_deployment_with_artifact_and_interpolate_config_not_set_WHEN_config_resolution_requested_THEN_artifact_path_should_not_be_interpolated_in_deployment_configuration()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {configuration:/jarPath}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .configurationUpdateOperation(new ConfigurationUpdateOperation(
                        new HashMap<String, Object>() {{
                            put("jarPath", "{artifacts:path}");
                        }}, new ArrayList<String>()))
	        .build();
        DeploymentDocument document = DeploymentDocument.builder()
                                                        .deploymentPackageConfigurationList(
                                                                Arrays.asList(rootPackageDeploymentConfig))
                                                        .timestamp(10_000L)
                                                        .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        assertThat("{configuration:/jarPath} should not be be replaced by the package's artifact path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar " + "{artifacts:path}/test.jar -x arg"));
    }

    @Test
    void GIVEN_interpolate_config_set_with_recipe_WHEN_config_resolution_requested_THEN_only_system_parameters_got_interpolated_not_configuration()
            throws Exception {
        // GIVEN
        // A depends on B not C
        ComponentIdentifier componentIdentifierA =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        ComponentIdentifier componentIdentifierB =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0"));
        ComponentIdentifier componentIdentifierC =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_C, new Semver("3.4.0"));

        Map<String, DependencyProperties> componentADependencies = new HashMap<>();
        componentADependencies.put(TEST_INPUT_PACKAGE_B, DependencyProperties.builder().versionRequirement("2.3").build());

        ObjectNode configNodeA = OBJECT_MAPPER.createObjectNode();
        configNodeA.put("paramA", "valueA");
        configNodeA.put("shouldNotInterpolateLocalConfig", "{configuration:/paramA}");
        configNodeA.put("shouldInterpolateLocalSystemParameter", "{iot:thingName}");
        configNodeA.put("shouldNotInterpolateDependencyConfig", String.format("{%s:configuration:/paramB}", TEST_INPUT_PACKAGE_B));
        configNodeA.put("shouldInterpolateDependencySystemParameter", String.format("{%s:work:path}", TEST_INPUT_PACKAGE_B));
        configNodeA.put("shouldNotInterpolateNoneDependencySystemParameter", String.format("{%s:work:path}", TEST_INPUT_PACKAGE_C));

        ComponentRecipe componentRecipeA = getComponent(TEST_INPUT_PACKAGE_A,
                componentIdentifierA.getVersion().toString(), componentADependencies, configNodeA, "", null, null);

        ObjectNode configNodeB = OBJECT_MAPPER.createObjectNode();
        configNodeB.put("paramB", "valueB");
        ComponentRecipe componentRecipeB = getComponent(TEST_INPUT_PACKAGE_B,
                componentIdentifierB.getVersion().toString(), Collections.emptyMap(), configNodeB, "", null, null);

        ComponentRecipe componentRecipeC = getComponent(TEST_INPUT_PACKAGE_C,
                componentIdentifierC.getVersion().toString(), Collections.emptyMap(), null, "", null, null);

        DeploymentPackageConfiguration componentDeploymentConfigA = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .configurationUpdateOperation(new ConfigurationUpdateOperation(
                        new HashMap<String, Object>() {{
                            put("shouldInterpolateDeploymentSystemParameter", "{kernel:rootPath}");
                        }}, new ArrayList<>()))
                .build();

        DeploymentPackageConfiguration componentDeploymentConfigB = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(false)
                .resolvedVersion("=2.3")
                .build();

        DeploymentPackageConfiguration componentDeploymentConfigC = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_C)
                .rootComponent(false)
                .resolvedVersion("=3.4")
                .build();

        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(componentDeploymentConfigA,
                        componentDeploymentConfigB, componentDeploymentConfigC))
                .timestamp(10_000L)
                .build();

        // WHEN
        when(deviceConfiguration.getInterpolateComponentConfiguration()).thenReturn(config.lookup(
                "interpolateComponentConfiguration").withValue(true));
        Map<ComponentIdentifier, ComponentRecipe> componentsToResolve = new HashMap<>();
        componentsToResolve.put(componentIdentifierA, componentRecipeA);
        componentsToResolve.put(componentIdentifierB, componentRecipeB);
        componentsToResolve.put(componentIdentifierC, componentRecipeC);

        Path expectedCompBWorkPath = Paths.get("/work/" + TEST_INPUT_PACKAGE_B).toAbsolutePath();
        when(nucleusPaths.workPath(TEST_INPUT_PACKAGE_B)).thenReturn(expectedCompBWorkPath);
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, componentsToResolve);

        // THEN
        assertThat("Configuration parameter should NOT be interpolated",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("shouldNotInterpolateLocalConfig"),
                equalTo("{configuration:/paramA}"));
        assertThat("System parameter should be interpolated",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("shouldInterpolateLocalSystemParameter"),
                equalTo(THE_THINGNAME));
        assertThat("Dependency configuration parameter should NOT be interpolated",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("shouldNotInterpolateDependencyConfig"),
                equalTo(String.format("{%s:configuration:/paramB}", TEST_INPUT_PACKAGE_B)));
        assertThat("Dependency system parameter should be interpolated",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("shouldInterpolateDependencySystemParameter"),
                equalTo(expectedCompBWorkPath.toAbsolutePath().toString()));
        assertThat("None dependency system parameter should NOT be interpolated",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("shouldNotInterpolateNoneDependencySystemParameter"),
                equalTo(String.format("{%s:work:path}", TEST_INPUT_PACKAGE_C)));
        assertThat("System parameter from deployment should be interpolated",
                getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig).get("shouldInterpolateDeploymentSystemParameter"),
                equalTo(DUMMY_ROOT_PATH.toAbsolutePath().toString()));
    }

    @Test
    void GIVEN_deployment_WHEN_config_resolution_requested_THEN_work_path_interpolated() throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                rootComponentIdentifier.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {work:path}/test.jar -x arg");
        }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                new DeploymentPackageConfiguration(TEST_INPUT_PACKAGE_A, true, "=1.2");
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        Path expectedWorkPath = Paths.get("/work/" + TEST_INPUT_PACKAGE_A).toAbsolutePath();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.workPath(TEST_INPUT_PACKAGE_A)).thenReturn(expectedWorkPath);
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);

        assertThat("{work:path} should be replaced by the component's work path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("java -jar " + expectedWorkPath + "/test.jar -x arg"));
    }

    @Test
    void GIVEN_deployment_WHEN_recipe_interpolate_non_dependency_THEN_config_not_interpolated() throws Exception {
        // GIVEN
        ComponentIdentifier componentIdentifierA =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        ComponentIdentifier componentIdentifierB =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0"));

        String expectedRunCommand = String.format("java -jar -Dtestval={%s:work:path}", TEST_INPUT_PACKAGE_B);
        ComponentRecipe componentRecipeA = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                componentIdentifierA.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, expectedRunCommand);
        }}, Collections.emptyList(), Collections.emptyMap(), null);
        ComponentRecipe componentRecipeB = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_B,
                componentIdentifierB.getVersion(), "", "", null, null, Collections.emptyList(), Collections.emptyMap(),
                null);

        DeploymentPackageConfiguration componentDeploymentConfigA = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .build();

        DeploymentPackageConfiguration componentDeploymentConfigB = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(true)
                .resolvedVersion("=2.3")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(componentDeploymentConfigA,
                        componentDeploymentConfigB))
                .timestamp(10_000L)
                .build();

        Map<ComponentIdentifier, ComponentRecipe> componentsToResolve = new HashMap<>();
        componentsToResolve.put(componentIdentifierA, componentRecipeA);
        componentsToResolve.put(componentIdentifierB, componentRecipeB);
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, componentsToResolve);

        assertThat("variables should not be interpolated because of non-dependency",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo(expectedRunCommand));
    }

    @Test
    void GIVEN_deployment_with_dependencies_WHEN_config_resolution_requested_THEN_cross_component_work_path_interpolated()
            throws Exception {
        // A depends on both B and C
        // GIVEN
        ComponentIdentifier componentIdentifierA =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        ComponentIdentifier componentIdentifierB =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0"));
        ComponentIdentifier componentIdentifierC =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_C, new Semver("3.4.0"));

        Map<String, DependencyProperties> componentADependencies = new HashMap<>();
        componentADependencies.put(TEST_INPUT_PACKAGE_B,
                DependencyProperties.builder().versionRequirement("2.3").build());
        componentADependencies.put(TEST_INPUT_PACKAGE_C,
                DependencyProperties.builder().versionRequirement("3.4").build());

        ComponentRecipe componentRecipeA = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                componentIdentifierA.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY,
                    String.format("java -jar {%s:work:path}/test.jar -Dtestval={%s:work:path}", TEST_INPUT_PACKAGE_B,
                            TEST_INPUT_PACKAGE_C));
        }}, Collections.emptyList(), componentADependencies, null);
        ComponentRecipe componentRecipeB = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_B,
                componentIdentifierB.getVersion(), "", "", null, null, Collections.emptyList(), Collections.emptyMap(),
                null);
        ComponentRecipe componentRecipeC = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_C,
                componentIdentifierC.getVersion(), "", "", null, null, Collections.emptyList(), Collections.emptyMap(),
                null);

        DeploymentPackageConfiguration componentDeploymentConfigA = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .build();

        DeploymentPackageConfiguration componentDeploymentConfigB = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(false)
                .resolvedVersion("=2.3")
                .build();
        DeploymentPackageConfiguration componentDeploymentConfigC = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_C)
                .rootComponent(false)
                .resolvedVersion("=3.4")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(componentDeploymentConfigA,
                        componentDeploymentConfigB, componentDeploymentConfigC))
                .timestamp(10_000L)
                .build();

        // WHEN
        Map<ComponentIdentifier, ComponentRecipe> componentsToResolve = new HashMap<>();
        componentsToResolve.put(componentIdentifierA, componentRecipeA);
        componentsToResolve.put(componentIdentifierB, componentRecipeB);
        componentsToResolve.put(componentIdentifierC, componentRecipeC);
        Path expectedCompBWorkPath = Paths.get("/work/" + TEST_INPUT_PACKAGE_B).toAbsolutePath();
        Path expectedCompCWorkPath = Paths.get("/work/" + TEST_INPUT_PACKAGE_C).toAbsolutePath();
        when(nucleusPaths.workPath(TEST_INPUT_PACKAGE_B)).thenReturn(expectedCompBWorkPath);
        when(nucleusPaths.workPath(TEST_INPUT_PACKAGE_C)).thenReturn(expectedCompCWorkPath);
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, componentsToResolve);

        // THEN
        String expectedRunCommand = String.format("java -jar %s/test.jar -Dtestval=%s",
                expectedCompBWorkPath, expectedCompCWorkPath);
        assertThat("{artifacts:path} should be replace by the package's artifact path",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo(expectedRunCommand));
    }

    @Test
    void GIVEN_deployment_with_dependencies_WHEN_config_resolution_requested_THEN_in_nested_namespace_cross_component_configuration_interpolated_for_inner_level()
            throws Exception {
        // A depends on both B and C
        // GIVEN
        ComponentIdentifier componentIdentifierA =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        ComponentIdentifier componentIdentifierB =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0"));
        ComponentIdentifier componentIdentifierC =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_C, new Semver("3.4.0"));

        Map<String, DependencyProperties> componentADependencies = new HashMap<>();
        componentADependencies.put(TEST_INPUT_PACKAGE_B,
                DependencyProperties.builder().versionRequirement("2.3").build());
        componentADependencies.put(TEST_INPUT_PACKAGE_C,
                DependencyProperties.builder().versionRequirement("3.4").build());

        ComponentRecipe componentRecipeA = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_A,
                componentIdentifierA.getVersion(), "", "", null, new HashMap<String, Object>() {{
            put(LIFECYCLE_RUN_KEY, "java -jar {configuration:/jarPath}/test.jar");
        }}, Collections.emptyList(), componentADependencies, null);
        ComponentRecipe componentRecipeB = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_B,
                componentIdentifierB.getVersion(), "", "", null, null, Collections.emptyList(), Collections.emptyMap(),
                null);
        ComponentRecipe componentRecipeC = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, TEST_INPUT_PACKAGE_C,
                componentIdentifierC.getVersion(), "", "", null, null, Collections.emptyList(), Collections.emptyMap(),
                null);

        DeploymentPackageConfiguration componentDeploymentConfigA = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .configurationUpdateOperation(new ConfigurationUpdateOperation(
                        new HashMap<String, Object>() {{
                            // using work path because only root component supports update config
                            put("jarPath", String.format("{randomName:{{{%s:work:path}:{%s:work:path}}:randomVal}}",
                                    TEST_INPUT_PACKAGE_B,
                                    TEST_INPUT_PACKAGE_C));
                        }}, new ArrayList<>()))
                .build();

        DeploymentPackageConfiguration componentDeploymentConfigB = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(false)
                .resolvedVersion("=2.3")
                .build();
        DeploymentPackageConfiguration componentDeploymentConfigC = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_C)
                .rootComponent(false)
                .resolvedVersion("=3.4")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(componentDeploymentConfigA,
                        componentDeploymentConfigB, componentDeploymentConfigC))
                .timestamp(10_000L)
                .build();

        // WHEN
        Map<ComponentIdentifier, ComponentRecipe> componentsToResolve = new HashMap<>();
        componentsToResolve.put(componentIdentifierA, componentRecipeA);
        componentsToResolve.put(componentIdentifierB, componentRecipeB);
        componentsToResolve.put(componentIdentifierC, componentRecipeC);
        Path expectedCompBWorkPath = Paths.get("/work/" + TEST_INPUT_PACKAGE_B).toAbsolutePath();
        Path expectedCompCWorkPath = Paths.get("/work/" + TEST_INPUT_PACKAGE_C).toAbsolutePath();
        when(nucleusPaths.workPath(TEST_INPUT_PACKAGE_B)).thenReturn(expectedCompBWorkPath);
        when(nucleusPaths.workPath(TEST_INPUT_PACKAGE_C)).thenReturn(expectedCompCWorkPath);
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, componentsToResolve);

        // THEN
        String expectedRunCommand = String.format("java -jar {randomName:{{%s:%s}:randomVal}}/test.jar",
                expectedCompBWorkPath, expectedCompCWorkPath);
        assertThat("jarPath should be replace by the {randomName:{{/work/PackageB:/work/PackageC}:randomVal}}",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo(expectedRunCommand));
    }

    @Test
    void GIVEN_component_has_default_configuration_and_no_running_configuration_WHEN_config_resolution_requested_THEN_correct_value_applied() throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.with("startup").put("paramA", "valueA");
        ComponentRecipe rootComponentRecipe = getComponent(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                node, "/startup/paramA", null, null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion(">=1.2")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(rootPackageDeploymentConfig))
                .timestamp(System.currentTimeMillis())
                .build();

        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document,
                Collections.singletonMap(rootComponentIdentifier, rootComponentRecipe));

        // parameter interpolation
        Map<String, String> serviceInstallCommand =
                (Map<String, String>) getServiceInstallCommand(TEST_INPUT_PACKAGE_A, servicesConfig);

        assertThat("no running and no update configuration, the default value should be used",
                serviceInstallCommand.get(LIFECYCLE_SCRIPT_KEY),
                equalTo("echo installing service in Component PackageA with param valueA,"
                        + " kernel rootPath as " + DUMMY_ROOT_PATH.toAbsolutePath().toString() + " and unpack dir as "
                        + DUMMY_DECOMPRESSED_PATH_KEY.toAbsolutePath().toString() + ", thing name is " + THE_THINGNAME));

        assertThat("no running and no update configuration, the default value should be used",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("echo running service in Component PackageA with param valueA"));
    }

    @Test
    void GIVEN_component_with_config_WHEN_interpolate_empty_jsonpointer_THEN_interpolates_from_full_config() throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.with("startup").put("paramA", "valueA");
        ComponentRecipe rootComponentRecipe = getComponent(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                // "" is empty json pointer, so the config we're interpolating is {configuration:}
                node, "", null, null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion(">=1.2")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(rootPackageDeploymentConfig))
                .timestamp(System.currentTimeMillis())
                .build();

        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document,
                Collections.singletonMap(rootComponentIdentifier, rootComponentRecipe));

        // parameter interpolation
        Map<String, String> serviceInstallCommand =
                (Map<String, String>) getServiceInstallCommand(TEST_INPUT_PACKAGE_A, servicesConfig);

        assertThat("no running and no update configuration, the default value should be used",
                serviceInstallCommand.get(LIFECYCLE_SCRIPT_KEY),
                equalTo("echo installing service in Component PackageA with param "
                        // interpolated config from the root config object
                        + "{\"startup\":{\"paramA\":\"valueA\"}},"
                        + " kernel rootPath as " + DUMMY_ROOT_PATH.toAbsolutePath().toString() + " and unpack dir as "
                        + DUMMY_DECOMPRESSED_PATH_KEY.toAbsolutePath().toString() + ", thing name is " + THE_THINGNAME));
    }

    @Test
    void GIVEN_component_has_running_configuration_and_no_update_WHEN_config_resolution_requested_THEN_correct_value_applied() throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.with("startup").put("paramA", "valueA");
        ComponentRecipe rootComponentRecipe = getComponent(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                node, "/startup/paramA", null, null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion(">=1.2")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(config.lookupTopics(SERVICES_NAMESPACE_TOPIC,
                TEST_INPUT_PACKAGE_A));
        config.lookupTopics(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, CONFIGURATION_CONFIG_KEY)
                .updateFromMap(Collections.singletonMap("startup", Collections.singletonMap("paramA",
                        "valueB")), new UpdateBehaviorTree(UpdateBehaviorTree.UpdateBehavior.REPLACE, 9_000L));


        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document,
                Collections.singletonMap(rootComponentIdentifier, rootComponentRecipe));

        // parameter interpolation
        Map<String, String> serviceInstallCommand =
                (Map<String, String>) getServiceInstallCommand(TEST_INPUT_PACKAGE_A, servicesConfig);

        assertThat("has running and no update configuration, the running value should be used",
                serviceInstallCommand.get(LIFECYCLE_SCRIPT_KEY),
                equalTo("echo installing service in Component PackageA with param valueB,"
                        + " kernel rootPath as " + DUMMY_ROOT_PATH.toAbsolutePath() + " and unpack dir as "
                        + DUMMY_DECOMPRESSED_PATH_KEY.toAbsolutePath() + ", thing name is " + THE_THINGNAME));

        assertThat("has running and no update configuration, the running value should be used",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("echo running service in Component PackageA with param valueB"));

        assertThat("no runwith is present", getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig),
                not(hasKey(RUN_WITH_NAMESPACE_TOPIC)));
    }

    @SuppressWarnings("PMD.UnusedPrivateMethod")
    private static Stream<Arguments> multiTimestampDeploymentSource() {
        return Stream.of(
                // Previous deployment was in the past, so use the new version
                Arguments.of(9000L, "valueC"),
                // Previous deployment was in the future, so use its version
                Arguments.of(11_000L, "valueB"),
                // Previous deployment had no value and current deployment has no value, so use the default
                Arguments.of(-1L, "valueA"));
    }

    @ParameterizedTest
    @MethodSource("multiTimestampDeploymentSource")
    void GIVEN_deployment_with_configuration_update_WHEN_config_resolution_requested_THEN_correct_value_applied
            (long previousDeploymentTimestamp, String expectedValue) throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.with("startup").put("paramA", "valueA");
        ComponentRecipe rootComponentRecipe = getComponent(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                node, "/startup/paramA", null, null);

        ConfigurationUpdateOperation updateOperation = new ConfigurationUpdateOperation();
        updateOperation.setValueToMerge(Collections.singletonMap("startup", Collections.singletonMap("paramA",
                "valueC")));
        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion(">=1.2")
                // For a timestamp of -1, we want to not update anything so that the default gets used instead
                .configurationUpdateOperation(previousDeploymentTimestamp == -1 ? null : updateOperation)
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(config.lookupTopics(SERVICES_NAMESPACE_TOPIC,
                TEST_INPUT_PACKAGE_A));
        config.lookupTopics(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, CONFIGURATION_CONFIG_KEY)
                .updateFromMap(Collections.singletonMap("startup", Collections.singletonMap("paramA",
                        "valueB")), new UpdateBehaviorTree(UpdateBehaviorTree.UpdateBehavior.REPLACE,
                        previousDeploymentTimestamp));

        Map<String, Object> servicesConfig =
                serviceConfigurationProperlyResolved(document, Collections.singletonMap(rootComponentIdentifier,
                        rootComponentRecipe));

        // parameter interpolation
        Map<String, String> serviceInstallCommand =
                (Map<String, String>) getServiceInstallCommand(TEST_INPUT_PACKAGE_A, servicesConfig);

        assertThat("has running and has update configuration, the updated value should be used",
                serviceInstallCommand.get(LIFECYCLE_SCRIPT_KEY),
                equalTo("echo installing service in Component PackageA with param "+expectedValue+","
                        + " kernel rootPath as " + DUMMY_ROOT_PATH.toAbsolutePath().toString() + " and unpack dir as "
                        + DUMMY_DECOMPRESSED_PATH_KEY.toAbsolutePath().toString() + ", thing name is " + THE_THINGNAME));

        assertThat("has running and has update configuration, the updated value should be used",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("echo running service in Component PackageA with param " + expectedValue));
    }

    @Test
    void GIVEN_deployment_with_configuration_reset_WHEN_config_resolution_requested_THEN_default_value_applied() throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.with("startup").put("paramA", "valueA");
        ComponentRecipe rootComponentRecipe = getComponent(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                node, "/startup/paramA", null, null);

        ConfigurationUpdateOperation updateOperation = new ConfigurationUpdateOperation();
        updateOperation.setPathsToReset(Arrays.asList("/startup/paramA", "/startup/paramB"));
        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion(">=1.2")
                .configurationUpdateOperation(updateOperation)
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();
        Map<String, Object> paramMap = new HashMap<>();
        paramMap.put("paramA", "valueB");
        paramMap.put("paramB", "valueD");
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(config.lookupTopics(SERVICES_NAMESPACE_TOPIC,
                TEST_INPUT_PACKAGE_A));
        config.lookupTopics(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, CONFIGURATION_CONFIG_KEY)
                .updateFromMap(paramMap, new UpdateBehaviorTree(UpdateBehaviorTree.UpdateBehavior.REPLACE, 9_000L));

        Map<String, Object> servicesConfig =
                serviceConfigurationProperlyResolved(document, Collections.singletonMap(rootComponentIdentifier,
                        rootComponentRecipe));

        // parameter interpolation
        Map<String, String> serviceInstallCommand =
                (Map<String, String>) getServiceInstallCommand(TEST_INPUT_PACKAGE_A, servicesConfig);

        assertThat("reset configuration, the default value should be used",
                serviceInstallCommand.get(LIFECYCLE_SCRIPT_KEY),
                equalTo("echo installing service in Component PackageA with param valueA,"
                        + " kernel rootPath as " + DUMMY_ROOT_PATH.toAbsolutePath() + " and unpack dir as "
                        + DUMMY_DECOMPRESSED_PATH_KEY.toAbsolutePath() + ", thing name is " + THE_THINGNAME));

        assertThat("reset configuration, the default value should be used",
                getServiceRunCommand(TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("echo running service in Component PackageA with param valueA"));

        Map<String, Object> serviceConfiguration = getServiceConfiguration(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat("configuration with default value should be reset to default value", ((Map)serviceConfiguration.get(
                "startup")).get("paramA"), is("valueA"));
        assertThat("configuration without default value should be removed", ((Map)serviceConfiguration.get(
                "startup")).get("paramB"), nullValue());
    }

    @Test
    void GIVEN_deployment_with_configuration_update_on_dependency_component_WHEN_config_resolution_requested_THEN_correct_value_applied_to_dependent_component() throws Exception {
        // GIVEN
        ComponentIdentifier componentIdentifierA =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        ComponentIdentifier componentIdentifierB =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0"));
        ComponentIdentifier componentIdentifierC =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_C, new Semver("3.4.0"));

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.with("startup").put("paramA", "valueA");
        ComponentRecipe componentRecipeA = getComponent(TEST_INPUT_PACKAGE_A, "1.2.0",
                Collections.singletonMap(TEST_INPUT_PACKAGE_B,
                DependencyProperties.builder().versionRequirement("2.3").build()),
                node, "/startup/paramA", TEST_INPUT_PACKAGE_B, "/startup/paramB");
        ComponentRecipe componentRecipeB =
                getComponent(TEST_INPUT_PACKAGE_B, "2.3.0", Collections.emptyMap(),
                        null, "/startup/paramC", null, null);
        ComponentRecipe componentRecipeC =
                getComponent(TEST_INPUT_PACKAGE_C, "3.4.0", Collections.emptyMap(),
                        null, "/startup/paramA", TEST_INPUT_PACKAGE_B, "/startup/paramB");

        DeploymentPackageConfiguration componentDeploymentConfigA = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .build();
        ConfigurationUpdateOperation updateOperation = new ConfigurationUpdateOperation();
        updateOperation.setValueToMerge(Collections.singletonMap("startup", Collections.singletonMap("paramB",
                "valueB1")));
        DeploymentPackageConfiguration componentDeploymentConfigB = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(true)
                .resolvedVersion("=2.3")
                .configurationUpdateOperation(updateOperation)
                .build();
        DeploymentPackageConfiguration componentDeploymentConfigC = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_C)
                .rootComponent(true)
                .resolvedVersion("=3.4")
                .build();
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(componentDeploymentConfigA,
                        componentDeploymentConfigB, componentDeploymentConfigC))
                .timestamp(10_000L)
                .build();

        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(null);
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_C)).thenReturn(null);
        Map<String, String> runningConfig = new HashMap<>();
        runningConfig.put("paramB", "valueB");
        runningConfig.put("paramC", "valueC");
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_B))
                .thenReturn(config.lookupTopics(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_B));
        config.lookupTopics(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_B, CONFIGURATION_CONFIG_KEY)
                .updateFromMap(Collections.singletonMap("startup", runningConfig),
                        new UpdateBehaviorTree(UpdateBehaviorTree.UpdateBehavior.REPLACE, 9_000L));

        when(nucleusPaths.artifactPath(any())).thenReturn(DUMMY_ARTIFACT_PATH);

        Map<ComponentIdentifier, ComponentRecipe> componentsToResolve = new HashMap<>();
        componentsToResolve.put(componentIdentifierA, componentRecipeA);
        componentsToResolve.put(componentIdentifierB, componentRecipeB);
        componentsToResolve.put(componentIdentifierC, componentRecipeC);
        Map<String, Object> servicesConfig =
                serviceConfigurationProperlyResolved(document, componentsToResolve);

        // parameter interpolation
        assertThat("service can reference the configuration of dependency service",
                getValueForLifecycleKey(TEST_NAMESPACE, TEST_INPUT_PACKAGE_A, servicesConfig),
                equalTo("Component PackageA with param valueB1 cross component " + TEST_INPUT_PACKAGE_B + " artifact "
                        + "dir " + DUMMY_ARTIFACT_PATH.toAbsolutePath()));

        // Since package C didn't have a dependency on B, it should not be allowed to read from B's configuration
        // this results in the configuration not being filled in
        assertThat("service cannot reference the configuration of non dependency service",
                getValueForLifecycleKey(TEST_NAMESPACE, TEST_INPUT_PACKAGE_C, servicesConfig),
                equalTo("Component PackageC with param {PackageB:configuration:/startup/paramB} cross component PackageB artifact dir {PackageB:artifacts:path}"));
    }

    @Test
    void GIVEN_deployment_with_params_not_set_WHEN_previous_deployment_had_params_THEN_use_params_from_previous_deployment()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0"));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = getPackage(TEST_INPUT_PACKAGE_A, "1.2.0", Collections.emptyMap(),
                TEST_INPUT_PACKAGE_A);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                new DeploymentPackageConfiguration(TEST_INPUT_PACKAGE_A, true, "=1.2");
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(nucleusPaths.unarchiveArtifactPath(rootComponentIdentifier)).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(alreadyRunningServiceConfig);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(
                Collections.singletonMap(alreadyRunningService, DependencyType.HARD));
        when(alreadyRunningService.getName()).thenReturn(TEST_INPUT_PACKAGE_A);
        when(alreadyRunningService.isBuiltin()).thenReturn(true);
        when(alreadyRunningServiceConfig.findTopics(RUN_WITH_NAMESPACE_TOPIC)).thenReturn(alreadyRunningServiceRunWithConfig);
        when(alreadyRunningServiceRunWithConfig.toPOJO()).thenReturn(new HashMap<String, Object>() {{
            put("posixUser", "foo:bar");
        }});
        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        // service config
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        assertThat("Must contain main service", servicesConfig, hasKey("main"));
        assertThat("Must contain top level package service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_A));

        assertThat(getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig), hasKey(RUN_WITH_NAMESPACE_TOPIC));
        assertThat((Map<String,
                        Object>)getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig).get(RUN_WITH_NAMESPACE_TOPIC),
                hasEntry(POSIX_USER_KEY, "foo:bar"));
    }

    @Test
    void GIVEN_deployment_for_package_WHEN_run_with_not_specified_on_non_root_component_THEN_existing_run_with_used()
            throws Exception {
        // GIVEN
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2.0", Semver.SemverType.NPM));
        ComponentIdentifier dependencyComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("2.3.0", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier,
                dependencyComponentIdentifier);

        ComponentRecipe rootComponentRecipe = getPackage(TEST_INPUT_PACKAGE_A, "1.2.0",
                Collections.singletonMap(TEST_INPUT_PACKAGE_B,
                        DependencyProperties.builder().versionRequirement("2.3").build()), TEST_INPUT_PACKAGE_A);
        ComponentRecipe dependencyComponentRecipe =
                getPackage(TEST_INPUT_PACKAGE_B, "2.3.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_B);

        DeploymentPackageConfiguration rootPackageDeploymentConfig = DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_A)
                .rootComponent(true)
                .resolvedVersion("=1.2")
                .build();

        DeploymentPackageConfiguration dependencyPackageDeploymentConfig =  DeploymentPackageConfiguration.builder()
                .packageName(TEST_INPUT_PACKAGE_B)
                .rootComponent(false)
                .resolvedVersion("=2.3")
                .build();

        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(
                        Arrays.asList(rootPackageDeploymentConfig,
                                dependencyPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(componentStore.getPackageRecipe(dependencyComponentIdentifier)).thenReturn(dependencyComponentRecipe);
        when(nucleusPaths.unarchiveArtifactPath(any())).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(mainService.getName()).thenReturn("main");

        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_A)).thenReturn(null); // no config for service a

        // existing config for non root service b
        when(kernel.findServiceTopic(TEST_INPUT_PACKAGE_B)).thenReturn(alreadyRunningServiceConfig);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(
                Collections.singletonMap(alreadyRunningService, DependencyType.HARD));
        when(alreadyRunningService.getName()).thenReturn(TEST_INPUT_PACKAGE_B); // not a root component
        when(alreadyRunningService.isBuiltin()).thenReturn(true);
        when(alreadyRunningServiceConfig.findTopics(RUN_WITH_NAMESPACE_TOPIC)).thenReturn(alreadyRunningServiceRunWithConfig);
        when(alreadyRunningServiceRunWithConfig.toPOJO()).thenReturn(new HashMap<String, Object>() {{
            put("posixUser", "foo:bar");
        }});
        when(alreadyRunningService.isBuiltin()).thenReturn(true);

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(packagesToDeploy, document, Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN
        // service config
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        assertThat("Must contain main service", servicesConfig, hasKey("main"));
        assertThat("Must contain top level package service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_A));
        assertThat("Must contain dependency service", servicesConfig, hasKey(TEST_INPUT_PACKAGE_B));

        Map<String, Object> serviceA = (Map<String, Object>)servicesConfig.get(TEST_INPUT_PACKAGE_A);
        assertThat("Service A must not have runWith", serviceA, not(hasKey(RUN_WITH_NAMESPACE_TOPIC)));

        Map<String, Object> serviceB = (Map<String, Object>)servicesConfig.get(TEST_INPUT_PACKAGE_B);
        assertThat("Service B must contain runWith", serviceB, hasKey(RUN_WITH_NAMESPACE_TOPIC));
        Map<String, Object> runWith = (Map<String, Object>)serviceB.get(RUN_WITH_NAMESPACE_TOPIC);
        assertThat("Service B must set posix user", runWith, hasEntry(POSIX_USER_KEY, "foo:bar"));
    }

    @Test
    void GIVEN_component_upgrade_WHEN_config_resolution_requested_THEN_previous_version_rotates_to_replaced_version()
            throws Exception {
        // GIVEN a component running 1.0.0
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, VERSION_CONFIG_KEY)
                .withValue("1.0.0");

        ComponentIdentifier componentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("2.0.0", Semver.SemverType.NPM));
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(DeploymentPackageConfiguration.builder()
                        .packageName(TEST_INPUT_PACKAGE_A).rootComponent(true).resolvedVersion("=2.0.0").build()))
                .timestamp(10_000L)
                .build();

        // WHEN deploying 2.0.0
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, Collections.singletonMap(
                componentIdentifier,
                getPackage(TEST_INPUT_PACKAGE_A, "2.0.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_A)));

        // THEN previousVersion names the version actually replaced
        Map<String, Object> serviceConfig = getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat(serviceConfig, hasEntry(VERSION_CONFIG_KEY, "2.0.0"));
        assertThat(serviceConfig, hasEntry(PREV_VERSION_CONFIG_KEY, "1.0.0"));
    }

    @Test
    void GIVEN_deployment_of_running_version_WHEN_config_resolution_requested_THEN_previous_version_is_preserved()
            throws Exception {
        // GIVEN a component running 1.1.0 which replaced 1.0.0
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, VERSION_CONFIG_KEY)
                .withValue("1.1.0");
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, PREV_VERSION_CONFIG_KEY)
                .withValue("1.0.0");

        ComponentIdentifier componentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.1.0", Semver.SemverType.NPM));
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(DeploymentPackageConfiguration.builder()
                        .packageName(TEST_INPUT_PACKAGE_A).rootComponent(true).resolvedVersion("=1.1.0").build()))
                .timestamp(10_000L)
                .build();

        // WHEN deploying the version already running
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, Collections.singletonMap(
                componentIdentifier,
                getPackage(TEST_INPUT_PACKAGE_A, "1.1.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_A)));

        // THEN previousVersion still names the version 1.1.0 actually replaced, not 1.1.0 itself
        Map<String, Object> serviceConfig = getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat(serviceConfig, hasEntry(VERSION_CONFIG_KEY, "1.1.0"));
        assertThat(serviceConfig, hasEntry(PREV_VERSION_CONFIG_KEY, "1.0.0"));
    }

    @Test
    void GIVEN_deployment_of_running_version_with_no_previous_version_WHEN_config_resolution_requested_THEN_none_is_written()
            throws Exception {
        // GIVEN a component running 1.0.0 that has never been upgraded
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, VERSION_CONFIG_KEY)
                .withValue("1.0.0");

        ComponentIdentifier componentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.0.0", Semver.SemverType.NPM));
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(DeploymentPackageConfiguration.builder()
                        .packageName(TEST_INPUT_PACKAGE_A).rootComponent(true).resolvedVersion("=1.0.0").build()))
                .timestamp(10_000L)
                .build();

        // WHEN deploying the version already running
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, Collections.singletonMap(
                componentIdentifier,
                getPackage(TEST_INPUT_PACKAGE_A, "1.0.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_A)));

        // THEN no previousVersion is fabricated
        Map<String, Object> serviceConfig = getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat(serviceConfig, hasEntry(VERSION_CONFIG_KEY, "1.0.0"));
        assertThat(serviceConfig, not(hasKey(PREV_VERSION_CONFIG_KEY)));
    }

    @Test
    void GIVEN_deployment_of_running_version_with_empty_previous_version_WHEN_config_resolution_requested_THEN_none_is_written()
            throws Exception {
        // GIVEN a component running 1.0.0 whose previousVersion topic exists but holds no value
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, VERSION_CONFIG_KEY)
                .withValue("1.0.0");
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, PREV_VERSION_CONFIG_KEY);

        ComponentIdentifier componentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.0.0", Semver.SemverType.NPM));
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Collections.singletonList(DeploymentPackageConfiguration.builder()
                        .packageName(TEST_INPUT_PACKAGE_A).rootComponent(true).resolvedVersion("=1.0.0").build()))
                .timestamp(10_000L)
                .build();

        // WHEN deploying the version already running
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, Collections.singletonMap(
                componentIdentifier,
                getPackage(TEST_INPUT_PACKAGE_A, "1.0.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_A)));

        // THEN no previousVersion, and in particular no null one, is written
        Map<String, Object> serviceConfig = getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat(serviceConfig, not(hasKey(PREV_VERSION_CONFIG_KEY)));
    }

    @Test
    void GIVEN_deployment_changing_one_component_WHEN_config_resolution_requested_THEN_unchanged_sibling_previous_version_is_preserved()
            throws Exception {
        // GIVEN component A running 1.0.0, and component B running 1.1.0 which replaced 1.0.0
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_A, VERSION_CONFIG_KEY)
                .withValue("1.0.0");
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_B, VERSION_CONFIG_KEY)
                .withValue("1.1.0");
        config.lookup(SERVICES_NAMESPACE_TOPIC, TEST_INPUT_PACKAGE_B, PREV_VERSION_CONFIG_KEY)
                .withValue("1.0.0");

        ComponentIdentifier componentA =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("2.0.0", Semver.SemverType.NPM));
        ComponentIdentifier componentB =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_B, new Semver("1.1.0", Semver.SemverType.NPM));
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(
                        DeploymentPackageConfiguration.builder().packageName(TEST_INPUT_PACKAGE_A).rootComponent(true)
                                .resolvedVersion("=2.0.0").build(),
                        DeploymentPackageConfiguration.builder().packageName(TEST_INPUT_PACKAGE_B).rootComponent(true)
                                .resolvedVersion("=1.1.0").build()))
                .timestamp(10_000L)
                .build();

        Map<ComponentIdentifier, ComponentRecipe> componentsToResolve = new HashMap<>();
        componentsToResolve.put(componentA,
                getPackage(TEST_INPUT_PACKAGE_A, "2.0.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_A));
        componentsToResolve.put(componentB,
                getPackage(TEST_INPUT_PACKAGE_B, "1.1.0", Collections.emptyMap(), TEST_INPUT_PACKAGE_B));

        // WHEN a deployment upgrades only component A, with B unchanged in the closure
        Map<String, Object> servicesConfig = serviceConfigurationProperlyResolved(document, componentsToResolve);

        // THEN the changed component rotates and the unchanged sibling is untouched
        Map<String, Object> serviceConfigA = getServiceConfig(TEST_INPUT_PACKAGE_A, servicesConfig);
        assertThat(serviceConfigA, hasEntry(PREV_VERSION_CONFIG_KEY, "1.0.0"));
        Map<String, Object> serviceConfigB = getServiceConfig(TEST_INPUT_PACKAGE_B, servicesConfig);
        assertThat(serviceConfigB, hasEntry(VERSION_CONFIG_KEY, "1.1.0"));
        assertThat(serviceConfigB, hasEntry(PREV_VERSION_CONFIG_KEY, "1.0.0"));
    }

    private Map<String, Object> serviceConfigurationProperlyResolved(DeploymentDocument deploymentDocument,
                                                                     Map<ComponentIdentifier,
                                                                             ComponentRecipe> componentsToResolve)
            throws Exception {
        for (ComponentIdentifier componentIdentifier : componentsToResolve.keySet()) {
            when(componentStore.getPackageRecipe(componentIdentifier)).thenReturn(componentsToResolve.get(componentIdentifier));
        }
        lenient().when(nucleusPaths.unarchiveArtifactPath(any())).thenReturn(DUMMY_DECOMPRESSED_PATH_KEY);
        when(kernel.getMain()).thenReturn(mainService);
        lenient().when(nucleusPaths.rootPath()).thenReturn(DUMMY_ROOT_PATH);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig =
                kernelConfigResolver.resolve(new ArrayList<>(componentsToResolve.keySet()), deploymentDocument,
                        deploymentDocument.getDeploymentPackageConfigurationList().stream().filter(
                                DeploymentPackageConfiguration::isRootComponent).map(
                                DeploymentPackageConfiguration::getPackageName).collect(
                                Collectors.toList()), deploymentDocument.getTimestamp());

        // THEN
        // service config
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        assertThat("Must contain main service", servicesConfig, hasKey("main"));
        for (ComponentIdentifier componentIdentifier : componentsToResolve.keySet()) {
            assertThat("Must contain top level package service", servicesConfig, hasKey(componentIdentifier.getName()));
        }

        return servicesConfig;
    }

    // utilities for mocking input
    private ComponentRecipe getPackage(String packageName, String packageVersion,
                                       Map<String, DependencyProperties> dependencies,
                                       String crossComponentName) {

        Semver version = new Semver(packageVersion);
        return new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, packageName, version, "Test package", "Publisher",
                null, getSimplePackageLifecycle(packageName, crossComponentName), Collections.emptyList(),
                dependencies, null);
    }

    private ComponentRecipe getComponent(String componentName, String componentVersion, Map<String,
            DependencyProperties> dependencies, JsonNode defaultConfiguration, String jsonPointerStr,
                                         String crossComponentName, String crossComponentJsonPointerStr) {
        ComponentConfiguration componentConfiguration = defaultConfiguration == null ? null :
                ComponentConfiguration.builder().defaultConfiguration(defaultConfiguration).build();

        Semver version = new Semver(componentVersion);
        return new ComponentRecipe(RecipeFormatVersion.JAN_25_2020, componentName, version, "component in test",
                "publisher", componentConfiguration,
                getSimpleComponentLifecycle(componentName, jsonPointerStr, crossComponentName,
                        crossComponentJsonPointerStr), Collections.emptyList(), dependencies, null);
    }

    private Map<String, Object> getSimplePackageLifecycle(String packageName, String crossComponentName) {
        Map<String, Object> lifecycle = new HashMap<>();
        Map<String, Object> installCommands = new HashMap<>();
        lifecycle.put(TEST_NAMESPACE,
                String.format(LIFECYCLE_MOCK_CROSS_COMPONENT_FORMAT, packageName, crossComponentName,
                        crossComponentName, crossComponentName));
        lifecycle.put(LIFECYCLE_INSTALL_KEY, installCommands);
        installCommands.put(LIFECYCLE_SCRIPT_KEY,
                String.format(LIFECYCLE_MOCK_INSTALL_COMMAND_FORMAT, packageName, packageName));

        // Short form is allowed as well, test both cases
        lifecycle.put(LIFECYCLE_RUN_KEY, String.format(LIFECYCLE_MOCK_RUN_COMMAND_FORMAT, packageName, packageName));
        return lifecycle;
    }

    private Map<String, Object> getSimpleComponentLifecycle(String componentName, String jsonPointerStr,
                                                            String crossComponentName,
                                                            String crossComponentJsonPointerStr) {
        Map<String, Object> lifecycle = new HashMap<>();
        Map<String, Object> installCommands = new HashMap<>();

        if (crossComponentName != null) {
            lifecycle.put(TEST_NAMESPACE,
                    String.format(LIFECYCLE_CROSS_COMPONENT_FORMAT, componentName, crossComponentName,
                            crossComponentJsonPointerStr, crossComponentName, crossComponentName));
        }

        installCommands.put(LIFECYCLE_SCRIPT_KEY, String.format(LIFECYCLE_INSTALL_COMMAND_FORMAT, componentName, jsonPointerStr));
        lifecycle.put(LIFECYCLE_INSTALL_KEY, installCommands);

        // Short form is allowed as well, test both cases
        lifecycle.put(LIFECYCLE_RUN_KEY, String.format(LIFECYCLE_RUN_COMMAND_FORMAT, componentName, jsonPointerStr));
        return lifecycle;
    }

    // utilities for verification
    private Object getServiceRunCommand(String serviceName, Map<String, Object> config) {
        return getValueForLifecycleKey(LIFECYCLE_RUN_KEY, serviceName, config);
    }

    private Object getServiceInstallCommand(String serviceName, Map<String, Object> config) {
        return getValueForLifecycleKey(LIFECYCLE_INSTALL_KEY, serviceName, config);
    }

    private boolean dependencyListContains(String serviceName, String dependencyName, Map<String, Object> config) {
        Iterable<String> dependencyList =
                (Iterable<String>) getServiceConfig(serviceName, config).get(SERVICE_DEPENDENCIES_NAMESPACE_TOPIC);
        return StreamSupport.stream(dependencyList.spliterator(), false).anyMatch(itr -> itr.contains(dependencyName));
    }

    private Object getValueForLifecycleKey(String key, String serviceName, Map<String, Object> config) {
        Map<String, Object> serviceConfig = getServiceConfig(serviceName, config);
        return ((Map<String, Object>) serviceConfig.get(GreengrassService.SERVICE_LIFECYCLE_NAMESPACE_TOPIC)).get(key);
    }

    private Map<String, Object> getServiceConfiguration(String serviceName, Map<String, Object> config) {
        Map<String, Object> serviceConfig = getServiceConfig(serviceName, config);
        return (Map<String, Object>) serviceConfig.get(CONFIGURATION_CONFIG_KEY);
    }

    private Map<String, Object> getServiceConfig(String serviceName, Map<String, Object> config) {
        return (Map<String, Object>) config.get(serviceName);
    }

    @Test
    void GIVEN_builtins_missing_from_dependency_graph_WHEN_config_resolution_requested_THEN_builtins_carried_forward()
            throws Exception {
        // GIVEN: the dependency graph is damaged — main's dependencies contain no builtin services
        // even though the builtin services are still running
        ComponentIdentifier rootComponentIdentifier =
                new ComponentIdentifier(TEST_INPUT_PACKAGE_A, new Semver("1.2", Semver.SemverType.NPM));
        List<ComponentIdentifier> packagesToDeploy = Arrays.asList(rootComponentIdentifier);

        ComponentRecipe rootComponentRecipe = new ComponentRecipe(RecipeFormatVersion.JAN_25_2020,
                TEST_INPUT_PACKAGE_A, rootComponentIdentifier.getVersion(), "", "", null,
                new HashMap<String, Object>() {{
                    put(LIFECYCLE_RUN_KEY, "java -jar test.jar");
                }}, Collections.emptyList(), Collections.emptyMap(), null);

        DeploymentPackageConfiguration rootPackageDeploymentConfig =
                new DeploymentPackageConfiguration(TEST_INPUT_PACKAGE_A, true, "=1.2");
        DeploymentDocument document = DeploymentDocument.builder()
                .deploymentPackageConfigurationList(Arrays.asList(rootPackageDeploymentConfig))
                .timestamp(10_000L)
                .build();

        when(componentStore.getPackageRecipe(rootComponentIdentifier)).thenReturn(rootComponentRecipe);
        when(kernel.getMain()).thenReturn(mainService);
        when(mainService.getName()).thenReturn("main");
        when(mainService.getDependencies()).thenReturn(Collections.emptyMap());

        // WHEN
        KernelConfigResolver kernelConfigResolver = new KernelConfigResolver(componentStore, kernel, nucleusPaths,
                deviceConfiguration);
        Map<String, Object> resolvedConfig = kernelConfigResolver.resolve(packagesToDeploy, document,
                Arrays.asList(TEST_INPUT_PACKAGE_A), document.getTimestamp());

        // THEN: main's resolved dependencies must still contain every autostart builtin service, so
        // that merging this config repairs the damaged dependency graph (the dependencies topic
        // subscriber re-adds the missing builtins) instead of perpetuating the damage
        Map<String, Object> servicesConfig = (Map<String, Object>) resolvedConfig.get(SERVICES_NAMESPACE_TOPIC);
        for (String builtinName : KernelLifecycle.AUTOSTART_BUILTIN_SERVICE_NAMES) {
            assertTrue(dependencyListContains("main", builtinName + ":" + DependencyType.HARD, servicesConfig),
                    builtinName + " must be carried forward in main dependencies");
        }
        assertTrue(dependencyListContains("main", TEST_INPUT_PACKAGE_A, servicesConfig),
                "root component must be in main dependencies");
    }
}
