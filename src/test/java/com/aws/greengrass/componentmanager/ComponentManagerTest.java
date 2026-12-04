/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.componentmanager;

import com.amazon.aws.iot.greengrass.component.common.ComponentType;
import com.amazon.aws.iot.greengrass.component.common.RecipeFormatVersion;
import com.amazon.aws.iot.greengrass.component.common.SerializerFactory;
import com.aws.greengrass.componentmanager.builtins.ArtifactDownloaderFactory;
import com.aws.greengrass.componentmanager.converter.RecipeLoader;
import com.aws.greengrass.componentmanager.exceptions.MissingRequiredComponentsException;
import com.aws.greengrass.componentmanager.exceptions.NoAvailableComponentVersionException;
import com.aws.greengrass.componentmanager.exceptions.PackageDownloadException;
import com.aws.greengrass.componentmanager.exceptions.PackageLoadingException;
import com.aws.greengrass.componentmanager.exceptions.PackagingException;
import com.aws.greengrass.componentmanager.models.ComponentArtifact;
import com.aws.greengrass.componentmanager.models.ComponentIdentifier;
import com.aws.greengrass.componentmanager.models.ComponentMetadata;
import com.aws.greengrass.componentmanager.models.ComponentRecipe;
import com.aws.greengrass.componentmanager.models.RecipeMetadata;
import com.aws.greengrass.config.PlatformResolver;
import com.aws.greengrass.config.Topic;
import com.aws.greengrass.config.Topics;
import com.aws.greengrass.dependency.Context;
import com.aws.greengrass.deployment.DeviceConfiguration;
import com.aws.greengrass.deployment.converter.DeploymentDocumentConverter;
import com.aws.greengrass.deployment.exceptions.RetryableServerErrorException;
import com.aws.greengrass.lifecyclemanager.GreengrassService;
import com.aws.greengrass.lifecyclemanager.Kernel;
import com.aws.greengrass.testcommons.testutilities.GGExtension;
import com.aws.greengrass.util.Digest;
import com.aws.greengrass.util.NucleusPaths;
import com.aws.greengrass.util.RetryUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vdurmont.semver4j.Requirement;
import com.vdurmont.semver4j.Semver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.internal.util.collections.Sets;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.greengrassv2data.model.ResolvedComponentVersion;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.aws.greengrass.componentmanager.KernelConfigResolver.PREV_VERSION_CONFIG_KEY;
import static com.aws.greengrass.componentmanager.KernelConfigResolver.VERSION_CONFIG_KEY;
import static com.aws.greengrass.deployment.DeviceConfiguration.COMPONENT_STORE_MAX_SIZE_BYTES;
import static com.aws.greengrass.deployment.DeviceConfiguration.COMPONENT_STORE_MAX_SIZE_DEFAULT_BYTES;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionOfType;
import static com.aws.greengrass.testcommons.testutilities.ExceptionLogProtector.ignoreExceptionUltimateCauseOfType;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.core.Is.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;


@ExtendWith({GGExtension.class, MockitoExtension.class})
class ComponentManagerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_ARN = "testArn";
    private static final String MONITORING_SERVICE_PKG_NAME = "MonitoringService";
    private static final String ACTIVE_VERSION_STR = "2.0.0";
    private static final Semver ACTIVE_VERSION = new Semver(ACTIVE_VERSION_STR);
    private static final Semver v1_2_0 = new Semver("1.2.0");
    private static final Semver v1_0_0 = new Semver("1.0.0");
    private static final String componentA = "A";
    private static Path RECIPE_RESOURCE_PATH;

    static {
        try {
            RECIPE_RESOURCE_PATH = Paths.get(ComponentManagerTest.class.getResource("recipes").toURI());
        } catch (URISyntaxException ignore) {
        }
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    @TempDir
    Path tempDir;
    private ComponentManager componentManager;
    private RecipeLoader recipeLoader;
    @Mock
    private ArtifactDownloaderFactory artifactDownloaderFactory;
    @Mock
    private ArtifactDownloadManager artifactDownloadManager;
    @Mock
    private ComponentServiceHelper componentManagementServiceHelper;
    @Mock
    private Kernel kernel;
    @Mock
    private Context context;
    @Mock
    private ComponentStore componentStore;
    @Mock
    private GreengrassService mockService;
    @Mock
    private Unarchiver mockUnarchiver;
    @Mock
    private DeviceConfiguration deviceConfiguration;
    @Mock
    private NucleusPaths nucleusPaths;

    @BeforeEach
    void beforeEach() throws Exception {
        PlatformResolver platformResolver = new PlatformResolver(null);
        recipeLoader = new RecipeLoader(platformResolver);

        lenient().when(deviceConfiguration.isDeviceConfiguredToTalkToCloud()).thenReturn(true);
        Topic maxSizeTopic = Topic.of(context, COMPONENT_STORE_MAX_SIZE_BYTES, COMPONENT_STORE_MAX_SIZE_DEFAULT_BYTES);
        lenient().when(deviceConfiguration.getComponentStoreMaxSizeBytes()).thenReturn(maxSizeTopic);
        Topic regionTopic = Topic.of(context, DeviceConfiguration.DEVICE_PARAM_AWS_REGION, "us-east-1");
        lenient().when(deviceConfiguration.getAWSRegion()).thenReturn(regionTopic);
        componentManager =
                new ComponentManager(artifactDownloaderFactory, artifactDownloadManager, componentManagementServiceHelper,
                                     executor, componentStore, kernel, mockUnarchiver, deviceConfiguration, nucleusPaths);
    }

    @AfterEach
    void after() throws Exception {
        executor.shutdownNow();
        if (context != null) {
            context.close();
        }
    }

    @Test
    void GIVEN_package_identifier_WHEN_request_to_prepare_package_THEN_task_succeed() throws Exception {
        ComponentIdentifier pkgId = new ComponentIdentifier("MonitoringService", new Semver("1.0.0"));
        String fileName = "MonitoringService-1.0.0.yaml";
        Path sourceRecipe = RECIPE_RESOURCE_PATH.resolve(fileName);

        String sourceRecipeString = new String(Files.readAllBytes(sourceRecipe));
        ComponentRecipe componentRecipe = recipeLoader.loadFromFile(sourceRecipeString).get();


        when(componentStore.getPackageRecipe(pkgId)).thenReturn(componentRecipe);
        Future<Void> future = componentManager.preparePackages(Collections.singletonList(pkgId));
        future.get(5, TimeUnit.SECONDS);

        assertThat(future.isDone(), is(true));

        verify(componentStore).getPackageRecipe(pkgId);
        verifyNoMoreInteractions(componentStore);

    }

    @Test
    void GIVEN_package_service_error_out_WHEN_request_to_prepare_package_THEN_task_error_out(ExtensionContext context)
            throws Exception {
        ComponentIdentifier pkgId = new ComponentIdentifier("SomeService", new Semver("1.0.0"));
        ignoreExceptionUltimateCauseOfType(context, PackageLoadingException.class);
        when(componentStore.getPackageRecipe(pkgId)).thenThrow(new PackageLoadingException("failed to load recipe"));

        Future<Void> future = componentManager.preparePackages(Collections.singletonList(pkgId));
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    }

    @Test
    void GIVEN_download_fails_WHEN_prepare_packages_THEN_future_cause_is_not_double_wrapped(ExtensionContext context)
            throws Exception {
        ComponentIdentifier pkgId = new ComponentIdentifier("SimpleApp", new Semver("1.0.0"));
        when(componentStore.resolveArtifactDirectoryPath(pkgId)).thenReturn(tempDir);
        String sourceRecipeString = new String(Files.readAllBytes(RECIPE_RESOURCE_PATH.resolve("SimpleApp-1.0.0.yaml")));
        ComponentRecipe componentRecipe = recipeLoader.loadFromFile(sourceRecipeString).get();
        when(componentStore.getPackageRecipe(pkgId)).thenReturn(componentRecipe);
        when(artifactDownloaderFactory.getArtifactDownloader(eq(pkgId), any(), eq(tempDir)))
                .thenReturn(mock(com.aws.greengrass.componentmanager.builtins.ArtifactDownloader.class));

        // Simulate what the real ArtifactDownloadManager surfaces on a failed download: the download pool's
        // Future.get() wraps the artifact exception in an ExecutionException.
        PackageDownloadException original = new PackageDownloadException("download failed");
        doThrow(new ExecutionException(original)).when(artifactDownloadManager).invokeDownloadTasks(any());
        ignoreExceptionUltimateCauseOfType(context, PackageDownloadException.class);

        Future<Void> future = componentManager.preparePackages(Collections.singletonList(pkgId));
        ExecutionException thrown = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        // preparePackages must unwrap the download manager's ExecutionException so the outer Future's cause is
        // the original PackageDownloadException -- one level, as DefaultDeploymentTask expects -- not a nested
        // ExecutionException that would produce a doubled, class-name-leaking customer-visible failureCause.
        assertSame(original, thrown.getCause(),
                "future cause should be the original PackageDownloadException, not a nested ExecutionException");
    }

    @Test
    void GIVEN_download_fails_with_error_WHEN_prepare_packages_THEN_future_cause_is_the_error(
            ExtensionContext context) throws Exception {
        ComponentIdentifier pkgId = new ComponentIdentifier("SimpleApp", new Semver("1.0.0"));
        when(componentStore.resolveArtifactDirectoryPath(pkgId)).thenReturn(tempDir);
        String sourceRecipeString = new String(Files.readAllBytes(RECIPE_RESOURCE_PATH.resolve("SimpleApp-1.0.0.yaml")));
        ComponentRecipe componentRecipe = recipeLoader.loadFromFile(sourceRecipeString).get();
        when(componentStore.getPackageRecipe(pkgId)).thenReturn(componentRecipe);
        when(artifactDownloaderFactory.getArtifactDownloader(eq(pkgId), any(), eq(tempDir)))
                .thenReturn(mock(com.aws.greengrass.componentmanager.builtins.ArtifactDownloader.class));

        // The download pool's FutureTask captures any Throwable, so the ExecutionException can wrap an Error
        Error original = new NoClassDefFoundError("simulated");
        doThrow(new ExecutionException(original)).when(artifactDownloadManager).invokeDownloadTasks(any());
        ignoreExceptionUltimateCauseOfType(context, NoClassDefFoundError.class);

        Future<Void> future = componentManager.preparePackages(Collections.singletonList(pkgId));
        ExecutionException thrown = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertSame(original, thrown.getCause(), "future cause should be the original Error");
    }

    @Test
    void GIVEN_prepare_packages_running_WHEN_prepare_cancelled_THEN_task_stops() throws Exception {
        ComponentIdentifier pkgId1 = new ComponentIdentifier("MonitoringService", new Semver("1.0.0"));
        ComponentIdentifier pkgId2 = new ComponentIdentifier("CoolService", new Semver("1.0.0"));

        String fileName = "MonitoringService-1.0.0.yaml";
        Path sourceRecipe = RECIPE_RESOURCE_PATH.resolve(fileName);
        ComponentRecipe pkg1 = recipeLoader.loadFromFile(new String(Files.readAllBytes(sourceRecipe))).get();

        CountDownLatch startedPreparingPkgId1 = new CountDownLatch(1);
        when(componentStore.getPackageRecipe(pkgId1)).thenAnswer(invocationOnMock -> {
            startedPreparingPkgId1.countDown();
            Thread.sleep(2_000);
            return pkg1;
        });

        Future<Void> future = componentManager.preparePackages(Arrays.asList(pkgId1, pkgId2));
        assertTrue(startedPreparingPkgId1.await(1, TimeUnit.SECONDS));
        future.cancel(true);

        verify(componentStore).getPackageRecipe(pkgId1);
        verify(componentStore, times(0)).getPackageRecipe(pkgId2);
    }

    @Test
    void GIVEN_service_has_version_WHEN_getPackageVersionFromService_THEN_returnIt() {
        Topics serviceConfigTopics = mock(Topics.class);
        Topic versionTopic = mock(Topic.class);

        when(mockService.getServiceConfig()).thenReturn(serviceConfigTopics);
        when(serviceConfigTopics.findLeafChild(VERSION_CONFIG_KEY)).thenReturn(versionTopic);
        when(versionTopic.getOnce()).thenReturn(ACTIVE_VERSION_STR);

        assertThat(componentManager.getPackageVersionFromService(mockService), is(ACTIVE_VERSION));
    }

    @Test
    void GIVEN_requirement_is_from_local_group_and_has_local_version_WHEN_resolve_version_THEN_use_local_version() throws Exception {
        ComponentIdentifier componentA_1_2_0 = new ComponentIdentifier(componentA, v1_2_0);
        ComponentMetadata componentA_1_2_0_md = new ComponentMetadata(componentA_1_2_0, Collections.emptyMap());
        when(componentStore.findBestMatchAvailableComponent(eq(componentA), any()))
                .thenReturn(Optional.of(componentA_1_2_0));
        when(componentStore.getPackageMetadata(any())).thenReturn(componentA_1_2_0_md);
        when(componentStore.componentMetadataRegionCheck(componentA_1_2_0, "us-east-1")).thenReturn(true);

        ComponentMetadata componentMetadata = componentManager.resolveComponentVersion(componentA, Collections
                .singletonMap(DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME, Requirement.buildNPM("^1.0")));

        assertThat(componentMetadata, is(componentA_1_2_0_md));
        verify(componentStore).findBestMatchAvailableComponent(componentA, Requirement.buildNPM("^1.0"));
        verify(componentStore).getPackageMetadata(componentA_1_2_0);
        verify(componentManagementServiceHelper, never()).resolveComponentVersion(anyString(), any(), any());
    }

    @Test
    void GIVEN_locally_installed_component_WHEN_invalid_recipe_metadata_THEN_use_cloud_version() throws Exception {
        // has local version
        ComponentIdentifier componentA_1_2_0 = new ComponentIdentifier(componentA, v1_2_0);
        when(componentStore.findBestMatchAvailableComponent(eq(componentA), any()))
                .thenReturn(Optional.of(componentA_1_2_0));

        // has cloud version
        ComponentIdentifier componentA_1_0_0 = new ComponentIdentifier(componentA, v1_0_0);
        ComponentMetadata componentA_1_0_0_md = new ComponentMetadata(componentA_1_0_0, Collections.emptyMap());
        when(componentStore.getPackageMetadata(componentA_1_0_0)).thenReturn(componentA_1_0_0_md);
        com.amazon.aws.iot.greengrass.component.common.ComponentRecipe recipe =
                com.amazon.aws.iot.greengrass.component.common.ComponentRecipe.builder()
                        .componentName(componentA).componentVersion(v1_0_0)
                        .componentType(ComponentType.GENERIC).recipeFormatVersion(RecipeFormatVersion.JAN_25_2020)
                        .build();

        ResolvedComponentVersion resolvedComponentVersion =
                ResolvedComponentVersion.builder().componentName(componentA).componentVersion(v1_0_0.getValue())
                        .recipe(SdkBytes.fromByteArray(MAPPER.writeValueAsBytes(recipe))).arn(TEST_ARN).build();

        when(componentManagementServiceHelper.resolveComponentVersion(anyString(), any(), any()))
                .thenReturn(resolvedComponentVersion);

        // local recipe metadata invalid
        when(componentStore.componentMetadataRegionCheck(componentA_1_2_0, "us-east-1")).thenReturn(false);

        // resolve cloud instead of local
        ComponentMetadata componentMetadata = componentManager.resolveComponentVersion(componentA, Collections
                .singletonMap(DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME, Requirement.buildNPM("^1.0")));

        assertThat(componentMetadata, is(componentA_1_0_0_md));
        verify(componentStore).findBestMatchAvailableComponent(componentA, Requirement.buildNPM("^1.0"));
        verify(componentStore).getPackageMetadata(componentA_1_0_0);
        verify(componentStore).saveComponentRecipe(recipe);
        verify(componentStore).saveRecipeMetadata(componentA_1_0_0, new RecipeMetadata(TEST_ARN));
    }

    @Test
    void GIVEN_requirement_is_from_local_group_and_has_no_local_version_WHEN_resolve_version_THEN_use_cloud_version() throws Exception {
        ComponentIdentifier componentA_1_0_0 = new ComponentIdentifier(componentA, v1_0_0);
        ComponentMetadata componentA_1_0_0_md = new ComponentMetadata(componentA_1_0_0, Collections.emptyMap());

        // no local version
        when(componentStore.findBestMatchAvailableComponent(eq(componentA), any()))
                .thenReturn(Optional.empty());

        // has cloud version
        com.amazon.aws.iot.greengrass.component.common.ComponentRecipe recipe =
                com.amazon.aws.iot.greengrass.component.common.ComponentRecipe.builder()
                        .componentName(componentA).componentVersion(v1_0_0)
                        .componentType(ComponentType.GENERIC).recipeFormatVersion(RecipeFormatVersion.JAN_25_2020)
                        .build();

        ResolvedComponentVersion resolvedComponentVersion =
                ResolvedComponentVersion.builder().componentName(componentA).componentVersion(v1_0_0.getValue())
                .recipe(SdkBytes.fromByteArray(MAPPER.writeValueAsBytes(recipe))).arn(TEST_ARN).build();

        when(componentManagementServiceHelper.resolveComponentVersion(anyString(), any(), any()))
                .thenReturn(resolvedComponentVersion);
        // mock return metadata from the id
        when(componentStore.getPackageMetadata(any())).thenReturn(componentA_1_0_0_md);


        // WHEN
        ComponentMetadata componentMetadata = componentManager.resolveComponentVersion(componentA, Collections
                        .singletonMap(DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME, Requirement.buildNPM("^1.0")));

        // THEN
        assertThat(componentMetadata, is(componentA_1_0_0_md));

        verify(componentStore).findBestMatchAvailableComponent(componentA, Requirement.buildNPM("^1.0"));
        verify(componentManagementServiceHelper).resolveComponentVersion(componentA, null, Collections
                .singletonMap(DeploymentDocumentConverter.LOCAL_DEPLOYMENT_GROUP_NAME, Requirement.buildNPM("^1.0")));
        verify(componentStore).getPackageMetadata(componentA_1_0_0);
        verify(componentStore).saveComponentRecipe(recipe);
        verify(componentStore).saveRecipeMetadata(componentA_1_0_0, new RecipeMetadata(TEST_ARN));
    }

    @Test
    void GIVEN_component_is_local_active_WHEN_cloud_returns_a_recipe_THEN_use_cloud_recipe() throws Exception {
        ComponentIdentifier componentA_1_0_0 = new ComponentIdentifier(componentA, v1_0_0);
        ComponentMetadata componentA_1_0_0_md = new ComponentMetadata(componentA_1_0_0, Collections.emptyMap());
        Topics serviceConfigTopics = mock(Topics.class);
        Topic versionTopic = mock(Topic.class);
        Topics runtimeTopics = mock(Topics.class);
        Topic digestTopic = mock(Topic.class);

        com.amazon.aws.iot.greengrass.component.common.ComponentRecipe newRecipe =
                com.amazon.aws.iot.greengrass.component.common.ComponentRecipe.builder()
                        .componentName("SampleComponent2").componentVersion(new Semver("2.0.0"))
                        .componentType(ComponentType.PLUGIN).recipeFormatVersion(RecipeFormatVersion.JAN_25_2020)
                        .build();

        GreengrassService mockKernelService = mock(GreengrassService.class);
        when(kernel.findServiceTopic(componentA)).thenReturn(mock(Topics.class));
        when(kernel.locate(componentA)).thenReturn(mockService);
        when(kernel.getMain()).thenReturn(mockKernelService);
        when(mockKernelService.getRuntimeConfig()).thenReturn(runtimeTopics);
        when(runtimeTopics.lookup(any())).thenReturn(digestTopic);
        when(mockService.getServiceConfig()).thenReturn(serviceConfigTopics);
        when(serviceConfigTopics.findLeafChild(VERSION_CONFIG_KEY)).thenReturn(versionTopic);
        when(versionTopic.getOnce()).thenReturn(v1_0_0.getValue());

        ResolvedComponentVersion resolvedComponentVersion =
                ResolvedComponentVersion.builder().componentName(componentA).componentVersion(v1_0_0.getValue())
                .recipe(SdkBytes.fromByteArray(MAPPER.writeValueAsBytes(newRecipe))).arn(TEST_ARN).build();
        when(componentManagementServiceHelper.resolveComponentVersion(anyString(), any(), any()))
                .thenReturn(resolvedComponentVersion);
        when(componentStore.getPackageMetadata(any())).thenReturn(componentA_1_0_0_md);

        String recipeString = SerializerFactory.getRecipeSerializer().writeValueAsString(newRecipe);

        when(componentStore.saveComponentRecipe(any())).thenReturn(recipeString);

        ComponentMetadata componentMetadata = componentManager
                .resolveComponentVersion(componentA, Collections.singletonMap("X", Requirement.buildNPM("^1.0")));

        assertThat(componentMetadata, is(componentA_1_0_0_md));
        verify(componentManagementServiceHelper).resolveComponentVersion(componentA, v1_0_0, Collections
                .singletonMap("X", Requirement.buildNPM("^1.0")));
        verify(componentStore).saveComponentRecipe(newRecipe);
        verify(componentStore).getPackageMetadata(componentA_1_0_0);
        verify(componentStore).saveRecipeMetadata(componentA_1_0_0, new RecipeMetadata(TEST_ARN));
        verify(digestTopic).withValue(Digest.calculate(recipeString));
    }

    @Test
    void GIVEN_component_is_builtin_service_WHEN_cloud_service_exception_THEN_resolve_to_local_version(
            ExtensionContext context) throws Exception {

        ComponentIdentifier componentA_1_0_0 = new ComponentIdentifier(componentA, v1_0_0);
        ComponentMetadata componentA_1_0_0_md = new ComponentMetadata(componentA_1_0_0, Collections.emptyMap());

        Topics serviceConfigTopics = mock(Topics.class);
        Topic versionTopic = mock(Topic.class);

        when(kernel.findServiceTopic(componentA)).thenReturn(mock(Topics.class));
        when(kernel.locate(componentA)).thenReturn(mockService);
        when(mockService.getServiceConfig()).thenReturn(serviceConfigTopics);
        when(serviceConfigTopics.findLeafChild(VERSION_CONFIG_KEY)).thenReturn(versionTopic);
        when(versionTopic.getOnce()).thenReturn(v1_0_0.getValue());
        when(mockService.isBuiltin()).thenReturn(true);

        when(componentManagementServiceHelper.resolveComponentVersion(anyString(), any(), any()))
                .thenThrow(NoAvailableComponentVersionException.class);
        when(componentStore.getPackageMetadata(any())).thenThrow(PackagingException.class);

        ignoreExceptionOfType(context, NoAvailableComponentVersionException.class);

        ComponentMetadata componentMetadata = componentManager
                .resolveComponentVersion(componentA, Collections.singletonMap("X", Requirement.buildNPM("^1.0")));

        assertThat(componentMetadata, is(componentA_1_0_0_md));
        verify(componentStore, never()).findComponentRecipeContent(any());
        verify(componentStore, never()).saveComponentRecipe(any());
        verify(componentStore).getPackageMetadata(componentA_1_0_0);
    }

    @Test
    void GIVEN_component_no_local_version_WHEN_cloud_service_client_exception_THEN_retry(ExtensionContext context)
            throws Exception {
        ignoreExceptionOfType(context, SdkClientException.class);

        componentManager.setClientExceptionRetryConfig(
                RetryUtils.RetryConfig.builder().initialRetryInterval(Duration.ofSeconds(1))
                        .maxRetryInterval(Duration.ofSeconds(1)).maxAttempt(Integer.MAX_VALUE)
                        .retryableExceptions(Arrays.asList(SdkClientException.class)).build());

        ComponentIdentifier componentA_1_0_0 = new ComponentIdentifier(componentA, v1_0_0);
        ComponentMetadata componentA_1_0_0_md = new ComponentMetadata(componentA_1_0_0, Collections.emptyMap());

        // no local version
        when(componentStore.findBestMatchAvailableComponent(eq(componentA), any()))
                .thenReturn(Optional.empty());

        // has cloud version
        com.amazon.aws.iot.greengrass.component.common.ComponentRecipe recipe =
                com.amazon.aws.iot.greengrass.component.common.ComponentRecipe.builder()
                        .componentName(componentA).componentVersion(v1_0_0)
                        .componentType(ComponentType.GENERIC).recipeFormatVersion(RecipeFormatVersion.JAN_25_2020)
                        .build();

        ResolvedComponentVersion resolvedComponentVersion =
                ResolvedComponentVersion.builder().componentName(componentA).componentVersion(v1_0_0.getValue())
                        .recipe(SdkBytes.fromByteArray(MAPPER.writeValueAsBytes(recipe))).arn(TEST_ARN).build();

        // Retry succeeds
        when(componentManagementServiceHelper.resolveComponentVersion(anyString(), any(), any()))
                .thenThrow(SdkClientException.class).thenReturn(resolvedComponentVersion);
        // mock return metadata from the id
        when(componentStore.getPackageMetadata(any())).thenReturn(componentA_1_0_0_md);

        ComponentMetadata componentMetadata = componentManager
                .resolveComponentVersion(componentA, Collections.singletonMap("X", Requirement.buildNPM("^1.0")));

        assertThat(componentMetadata, is(componentA_1_0_0_md));
        verify(componentManagementServiceHelper, times(2)).resolveComponentVersion(componentA, null, Collections
                .singletonMap("X", Requirement.buildNPM("^1.0")));
        verify(componentStore, never()).findComponentRecipeContent(any());
        verify(componentStore).saveComponentRecipe(any());
        verify(componentStore).getPackageMetadata(componentA_1_0_0);
    }

    @Test
    void GIVEN_component_no_local_version_WHEN_cloud_deployment_exception_THEN_retry(ExtensionContext context)
            throws Exception {
        ignoreExceptionOfType(context, RetryableServerErrorException.class);

        componentManager.setClientExceptionRetryConfig(
                RetryUtils.RetryConfig.builder().initialRetryInterval(Duration.ofSeconds(1))
                        .maxRetryInterval(Duration.ofSeconds(1)).maxAttempt(Integer.MAX_VALUE)
                        .retryableExceptions(Arrays.asList(RetryableServerErrorException.class)).build());

        ComponentIdentifier componentA_1_0_0 = new ComponentIdentifier(componentA, v1_0_0);
        ComponentMetadata componentA_1_0_0_md = new ComponentMetadata(componentA_1_0_0, Collections.emptyMap());

        // no local version
        when(componentStore.findBestMatchAvailableComponent(eq(componentA), any()))
                .thenReturn(Optional.empty());

        // has cloud version and trigger negotiatetoCould
        com.amazon.aws.iot.greengrass.component.common.ComponentRecipe recipe =
                com.amazon.aws.iot.greengrass.component.common.ComponentRecipe.builder()
                        .componentName(componentA).componentVersion(v1_0_0)
                        .componentType(ComponentType.GENERIC).recipeFormatVersion(RecipeFormatVersion.JAN_25_2020)
                        .build();

        ResolvedComponentVersion resolvedComponentVersion =
                ResolvedComponentVersion.builder().componentName(componentA).componentVersion(v1_0_0.getValue())
                        .recipe(SdkBytes.fromByteArray(MAPPER.writeValueAsBytes(recipe))).arn(TEST_ARN).build();

        // Retry succeeds
        when(componentManagementServiceHelper.resolveComponentVersion(anyString(), any(), any()))
                .thenThrow(RetryableServerErrorException.class).thenReturn(resolvedComponentVersion);
        // mock return metadata from the id
        when(componentStore.getPackageMetadata(any())).thenReturn(componentA_1_0_0_md);

        ComponentMetadata componentMetadata = componentManager
                .resolveComponentVersion(componentA, Collections.singletonMap("X", Requirement.buildNPM("^1.0")));

        assertThat(componentMetadata, is(componentA_1_0_0_md));
        verify(componentManagementServiceHelper, times(2)).resolveComponentVersion(componentA, null, Collections
                .singletonMap("X", Requirement.buildNPM("^1.0")));
        verify(componentStore, never()).findComponentRecipeContent(any());
        verify(componentStore).saveComponentRecipe(any());
        verify(componentStore).getPackageMetadata(componentA_1_0_0);
    }

    @Test
    void GIVEN_component_with_artifacts_WHEN_prepare_packages_THEN_download_tasks_built_and_delegated()
            throws Exception {
        ComponentIdentifier pkgId = new ComponentIdentifier("SimpleApp", new Semver("1.0.0"));
        when(componentStore.resolveArtifactDirectoryPath(pkgId)).thenReturn(tempDir);
        String fileName = "SimpleApp-1.0.0.yaml";
        Path sourceRecipe = RECIPE_RESOURCE_PATH.resolve(fileName);
        String sourceRecipeString = new String(Files.readAllBytes(sourceRecipe));
        ComponentRecipe componentRecipe = recipeLoader.loadFromFile(sourceRecipeString).get();
        when(componentStore.getPackageRecipe(pkgId)).thenReturn(componentRecipe);
        when(artifactDownloaderFactory.getArtifactDownloader(eq(pkgId), any(), eq(tempDir)))
                .thenReturn(mock(com.aws.greengrass.componentmanager.builtins.ArtifactDownloader.class));

        Future<Void> future = componentManager.preparePackages(Collections.singletonList(pkgId));
        future.get(5, TimeUnit.SECONDS);

        assertThat(future.isDone(), is(true));
        verify(artifactDownloadManager).invokeDownloadTasks(argThat(tasks -> tasks.size() == componentRecipe
                .getArtifacts().size()));
    }

    @Test
    void GIVEN_kernel_service_configs_WHEN_get_versions_to_keep_THEN_return_correct_result() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);

        // WHEN
        Map<String, Set<String>> versionsToKeep = componentManager.getVersionsToKeep();

        Map<String, Set<String>> expectedResult = new HashMap<>();
        expectedResult.put(MONITORING_SERVICE_PKG_NAME, Sets.newSet("1.0.0", "2.0.0"));
        assertEquals(expectedResult, versionsToKeep);
    }

    @Test
    void GIVEN_stale_artifact_exists_WHEN_cleanup_THEN_delete_component_invoked_correctly() throws Exception {
        // mock service configs has version 1 and 2
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);

        GreengrassService mockKernelService = mock(GreengrassService.class);
        Topics runtimeTopics = mock(Topics.class);
        Topic digestTopic = mock(Topic.class);
        when(kernel.getMain()).thenReturn(mockKernelService);
        when(mockKernelService.getRuntimeConfig()).thenReturn(runtimeTopics);
        ArgumentCaptor<String> identifierCaptor = ArgumentCaptor.forClass(String.class);
        when(runtimeTopics.find(any(), identifierCaptor.capture())).thenReturn(digestTopic);

        // mock local artifacts with version 1, 2, 3 and another component
        String anotherCompName = "SimpleApp";
        Map<String, Set<String>> mockArtifacts = new HashMap<>();
        mockArtifacts.put(MONITORING_SERVICE_PKG_NAME, Sets.newSet("1.0.0", "2.0.0", "3.0.0"));
        mockArtifacts.put(anotherCompName, Sets.newSet("1.0.0", "2.0.0"));
        when(componentStore.listAvailableComponentVersions()).thenReturn(mockArtifacts);

        // WHEN
        componentManager.cleanupStaleVersions();

        // THEN
        verify(componentStore, times(1))
                .deleteComponent(new ComponentIdentifier(MONITORING_SERVICE_PKG_NAME, new Semver("3.0.0")), artifactDownloaderFactory);
        verify(componentStore, times(1)).deleteComponent(new ComponentIdentifier(anotherCompName, new Semver("1.0.0")), artifactDownloaderFactory);
        verify(componentStore, times(1)).deleteComponent(new ComponentIdentifier(anotherCompName, new Semver("2.0.0")), artifactDownloaderFactory);

        // verify digest was cleaned up
        verify(digestTopic, times(3)).remove();
        assertThat(identifierCaptor.getAllValues(),
                   containsInAnyOrder(MONITORING_SERVICE_PKG_NAME + "-v3.0.0", anotherCompName + "-v1.0.0",
                                      anotherCompName + "-v2.0.0"));
    }

    @Test
    void GIVEN_interrupted_thread_WHEN_cleanup_THEN_no_component_deleted() throws Exception {
        // Service config keeps 1.0.0 and 2.0.0, so 3.0.0 would otherwise be deleted.
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);

        Map<String, Set<String>> mockArtifacts = new HashMap<>();
        mockArtifacts.put(MONITORING_SERVICE_PKG_NAME, Sets.newSet("1.0.0", "2.0.0", "3.0.0"));
        when(componentStore.listAvailableComponentVersions()).thenReturn(mockArtifacts);

        // Mock the recipe digest path so that, if the interrupt guard were absent, this test would fail on the
        // deleteComponent assertion below rather than on an unmocked call.
        GreengrassService mockKernelService = mock(GreengrassService.class);
        Topics runtimeTopics = mock(Topics.class);
        lenient().when(kernel.getMain()).thenReturn(mockKernelService);
        lenient().when(mockKernelService.getRuntimeConfig()).thenReturn(runtimeTopics);
        lenient().when(runtimeTopics.find(any(), any())).thenReturn(null);

        try {
            // A cancel can land after the caller decided to clean up. Cleanup must stop rather than keep
            // deleting versions a subsequent deployment may already have staged.
            Thread.currentThread().interrupt();
            componentManager.cleanupStaleVersions(true, null);

            verify(componentStore, never()).deleteComponent(any(), any());
        } finally {
            // Clear the flag so it cannot leak into other tests running on this thread.
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_sweep_underway_WHEN_interrupted_mid_sweep_THEN_remaining_versions_kept() throws Exception {
        // The flag-set-on-entry case above is unreachable from both production callers: DefaultDeploymentTask
        // clears the flag immediately before calling, and KernelUpdateDeploymentTask arrives here after a
        // blocking get() threw InterruptedException, which clears it. The live path is an interrupt delivered
        // while the sweep runs -- DockerImageDownloader.cleanup() restores the flag after `docker rmi` is
        // interrupted, and the next loop iteration must then stop. This covers that path.
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);

        // Service config keeps 1.0.0 and 2.0.0, leaving three versions queued for deletion.
        Map<String, Set<String>> mockArtifacts = new HashMap<>();
        mockArtifacts.put(MONITORING_SERVICE_PKG_NAME,
                Sets.newSet("1.0.0", "2.0.0", "3.0.0", "4.0.0", "5.0.0"));
        when(componentStore.listAvailableComponentVersions()).thenReturn(mockArtifacts);

        GreengrassService mockKernelService = mock(GreengrassService.class);
        Topics runtimeTopics = mock(Topics.class);
        lenient().when(kernel.getMain()).thenReturn(mockKernelService);
        lenient().when(mockKernelService.getRuntimeConfig()).thenReturn(runtimeTopics);
        lenient().when(runtimeTopics.find(any(), any())).thenReturn(null);

        // Interrupt from inside the first deletion, the way DockerImageDownloader.cleanup() does.
        doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            return null;
        }).when(componentStore).deleteComponent(any(), any());

        try {
            componentManager.cleanupStaleVersions(true, null);

            // Exactly one deletion ran. The remaining two were skipped, so versions a subsequent deployment
            // may already have staged survive.
            verify(componentStore, times(1)).deleteComponent(any(), any());
            // The guard uses the non-clearing isInterrupted(), so the caller still sees the interrupt.
            assertTrue(Thread.currentThread().isInterrupted(),
                    "cleanup must not swallow the interrupt it stopped on");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void GIVEN_successful_deployment_WHEN_cleanup_with_deployment_result_THEN_keeps_current_and_previous() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep();
        
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_deployment_result_WHEN_cleanup_called_THEN_returns_correct_versions_to_keep() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        // Mock kernel for removeRecipeDigestIfExists
        GreengrassService mockKernelService = mock(GreengrassService.class);
        Topics runtimeTopics = mock(Topics.class);
        lenient().when(kernel.getMain()).thenReturn(mockKernelService);
        lenient().when(mockKernelService.getRuntimeConfig()).thenReturn(runtimeTopics);
        lenient().when(runtimeTopics.find(any(), any())).thenReturn(null);
        
        // Mock available versions in component store
        Map<String, Set<String>> availableVersions = new HashMap<>();
        availableVersions.put(MONITORING_SERVICE_PKG_NAME, new HashSet<>(Arrays.asList("1.0.0", "2.0.0", "3.0.0")));
        when(componentStore.listAvailableComponentVersions()).thenReturn(availableVersions);
        
        boolean isDeploymentAborted = false; // successful deployment
        Map<String, String> currentVersions = Collections.singletonMap(MONITORING_SERVICE_PKG_NAME, "3.0.0");
        
        // This should not throw an exception - testing that the method exists and can be called
        componentManager.cleanupStaleVersions(isDeploymentAborted, currentVersions);
        
        // Verify cleanup was attempted
        verify(componentStore).listAvailableComponentVersions();
        
        // Verify versions to keep for successful deployment (should not include failed version)
        Map<String, Set<String>> versionsToKeep = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0")), versionsToKeep.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_unsuccessful_deployment_WHEN_cleanup_with_unsuccessful_versions_THEN_keeps_unsuccessful_version() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // failed deployment
        Map<String, String> currentVersions = Collections.singletonMap(MONITORING_SERVICE_PKG_NAME, "3.0.0");
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        
        // Should keep current (2.0.0), previous (1.0.0), AND unsuccessful version (3.0.0)
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0", "3.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_null_deployment_result_WHEN_cleanup_THEN_keeps_only_current_and_previous() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(true, null);
        
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_unsuccessful_deployment_with_null_unsuccessful_versions_WHEN_cleanup_THEN_keeps_only_current_and_previous() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // failed deployment
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, null);
        
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_unsuccessful_deployment_with_empty_unsuccessful_versions_WHEN_cleanup_THEN_keeps_only_current_and_previous() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // failed deployment
        Map<String, String> currentVersions = Collections.emptyMap();
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_multiple_components_WHEN_cleanup_with_mixed_unsuccessful_versions_THEN_keeps_appropriate_versions() {
        GreengrassService service1 = getMockGreengrassService("Component1");
        GreengrassService service2 = getMockGreengrassService("Component2");
        Collection<GreengrassService> mockOrderedDeps = Arrays.asList(service1, service2);
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // failed deployment
        Map<String, String> currentVersions = new HashMap<>();
        currentVersions.put("Component1", "3.0.0"); // Component1 has new version
        // Component2 has no latest version
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        
        // Component1 should keep current, previous, AND latest
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0", "3.0.0")), versions.get("Component1"));
        // Component2 should keep only current and previous
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0")), versions.get("Component2"));
    }

    @Test
    void GIVEN_unsuccessful_rollback_deployment_WHEN_cleanup_THEN_keeps_unsuccessful_version() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // rollback failed deployment
        Map<String, String> currentVersions = Collections.singletonMap(MONITORING_SERVICE_PKG_NAME, "0.9.0");
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0", "0.9.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_component_with_no_previous_version_WHEN_cleanup_with_unsuccessful_version_THEN_keeps_current_and_latest() {
        // Create service with only current version, no previous
        GreengrassService mockService = mock(GreengrassService.class);
        Topics mockServiceConfig = mock(Topics.class);
        Topic mockVersionTopic = mock(Topic.class);
        
        when(mockService.getName()).thenReturn(MONITORING_SERVICE_PKG_NAME);
        when(mockService.getServiceConfig()).thenReturn(mockServiceConfig);
        when(mockServiceConfig.find(VERSION_CONFIG_KEY)).thenReturn(mockVersionTopic);
        when(mockServiceConfig.find(PREV_VERSION_CONFIG_KEY)).thenReturn(null); // No previous version
        when(mockVersionTopic.getOnce()).thenReturn("2.0.0");
        
        Collection<GreengrassService> mockOrderedDeps = Collections.singletonList(mockService);
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // failed deployment
        Map<String, String> currentVersions = Collections.singletonMap(MONITORING_SERVICE_PKG_NAME, "3.0.0");
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        
        // Should keep current (2.0.0) and unsuccessful (3.0.0), no previous version
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "3.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
    }

    @Test
    void GIVEN_unsuccessful_deployment_with_component_not_in_service_list_WHEN_cleanup_THEN_keeps_unsuccessful_version() {
        Collection<GreengrassService> mockOrderedDeps =
                Collections.singletonList(getMockGreengrassService(MONITORING_SERVICE_PKG_NAME));
        when(kernel.orderedDependencies()).thenReturn(mockOrderedDeps);
        
        boolean isDeploymentAborted = true; // failed deployment
        Map<String, String> currentVersions = new HashMap<>();
        currentVersions.put(MONITORING_SERVICE_PKG_NAME, "3.0.0"); // Existing service
        currentVersions.put("NonExistentComponent", "1.5.0"); // Component not in service list
        
        Map<String, Set<String>> versions = componentManager.getVersionsToKeep(isDeploymentAborted, currentVersions);
        
        // Existing service should keep current, previous, AND unsuccessful
        assertEquals(new HashSet<>(Arrays.asList("2.0.0", "1.0.0", "3.0.0")), versions.get(MONITORING_SERVICE_PKG_NAME));
        // Non-existent component should still have its unsuccessful version preserved
        assertEquals(new HashSet<>(Collections.singletonList("1.5.0")), versions.get("NonExistentComponent"));
    }

    @Test
    void GIVEN_deployment_WHEN_dependency_closure_has_download_prereq_component_THEN_succeed()
            throws Exception {
        ComponentIdentifier testComponent = new ComponentIdentifier("test.component", new Semver("1.0.0"));
        ComponentRecipe mockRecipe = mock(ComponentRecipe.class);
        Optional<ComponentRecipe> recipeResult = Optional.of(mockRecipe);
        // Private ECR image
        List<ComponentArtifact> artifacts = Collections.singletonList(ComponentArtifact.builder()
                .artifactUri(new URI("s3://some/artifact")).build());
        when(mockRecipe.getArtifacts()).thenReturn(artifacts);
        when(componentStore.findPackageRecipe(any())).thenReturn(recipeResult);

        List<ComponentIdentifier> dependencyClosure =
                Arrays.asList(
                        testComponent);
        componentManager.checkPreparePackagesPrerequisites(dependencyClosure);
    }

    @Test
    void GIVEN_deployment_WHEN_dependency_closure_is_missing_download_prereq_component_THEN_fail()
            throws Exception {
        ComponentIdentifier testComponent = new ComponentIdentifier("test.component", new Semver("1.0.0"));
        ComponentRecipe mockRecipe = mock(ComponentRecipe.class);
        Optional<ComponentRecipe> recipeResult = Optional.of(mockRecipe);
        // Private ECR image
        List<ComponentArtifact> artifacts = Collections.singletonList(ComponentArtifact.builder()
                .artifactUri(new URI("s3://some/artifact")).build());
        when(mockRecipe.getArtifacts()).thenReturn(artifacts);
        when(componentStore.findPackageRecipe(any())).thenReturn(recipeResult);
        doThrow(new MissingRequiredComponentsException("Missing required component for download")).when
         (artifactDownloaderFactory).checkDownloadPrerequisites(any(), any(), any());

        List<ComponentIdentifier> dependencyClosure =
                Arrays.asList(
                        testComponent);
        assertThrows(MissingRequiredComponentsException.class, () ->
                componentManager.checkPreparePackagesPrerequisites(dependencyClosure));
    }

    private GreengrassService getMockGreengrassService(String serviceName) {
        GreengrassService mockService = mock(GreengrassService.class);
        Topics mockServiceConfig = mock(Topics.class);
        Topic mockVersionTopic = mock(Topic.class);
        when(mockVersionTopic.getOnce()).thenReturn("2.0.0");
        Topic mockPrevVersionTopic = mock(Topic.class);
        when(mockPrevVersionTopic.getOnce()).thenReturn("1.0.0");
        when(mockServiceConfig.find(VERSION_CONFIG_KEY)).thenReturn(mockVersionTopic);
        when(mockServiceConfig.find(PREV_VERSION_CONFIG_KEY)).thenReturn(mockPrevVersionTopic);

        when(mockService.getName()).thenReturn(serviceName);
        when(mockService.getServiceConfig()).thenReturn(mockServiceConfig);
        return mockService;
    }
}
