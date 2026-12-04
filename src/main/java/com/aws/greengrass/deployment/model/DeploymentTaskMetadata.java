/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.deployment.model;

import lombok.Getter;
import lombok.NonNull;
import lombok.Synchronized;

import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

public class DeploymentTaskMetadata {
    // TODO: [P41179644] clean up duplicate information
    @NonNull @Getter
    private Deployment deployment;
    @NonNull @Getter
    private DeploymentTask deploymentTask;
    private Future<DeploymentResult> deploymentResultFuture;
    @NonNull @Getter
    private AtomicInteger deploymentAttemptCount;
    @Getter
    private volatile boolean carriedRollbackInProgress;

    /**
     * Construct metadata for a submitted deployment task.
     *
     * @param deployment deployment being processed
     * @param deploymentTask task processing the deployment
     * @param deploymentResultFuture submitted task future
     * @param deploymentAttemptCount attempt counter
     */
    public DeploymentTaskMetadata(Deployment deployment, DeploymentTask deploymentTask,
                                  Future<DeploymentResult> deploymentResultFuture,
                                  AtomicInteger deploymentAttemptCount) {
        this.deployment = deployment;
        this.deploymentTask = deploymentTask;
        this.deploymentResultFuture = deploymentResultFuture;
        this.deploymentAttemptCount = deploymentAttemptCount;
    }

    /**
     * Construct metadata before the deployment task is submitted to the executor.
     * The deploymentResultFuture must be set via {@link #setDeploymentResultFuture} once available.
     *
     * @param deployment the deployment
     * @param deploymentTask the deployment task
     * @param deploymentAttemptCount attempt counter
     */
    public DeploymentTaskMetadata(Deployment deployment, DeploymentTask deploymentTask,
                                  AtomicInteger deploymentAttemptCount) {
        this.deployment = deployment;
        this.deploymentTask = deploymentTask;
        this.deploymentAttemptCount = deploymentAttemptCount;
    }

    @Synchronized
    public void setDeploymentResultFuture(Future<DeploymentResult> deploymentResultFuture) {
        this.deploymentResultFuture = deploymentResultFuture;
    }

    @Synchronized
    public Future<DeploymentResult> getDeploymentResultFuture() {
        return deploymentResultFuture;
    }

    public void setCarriedRollbackInProgress(boolean carriedRollbackInProgress) {
        this.carriedRollbackInProgress = carriedRollbackInProgress;
    }

    public String getDeploymentId() {
        return this.deployment.getId();
    }

    public String getGreengrassDeploymentId() {
        return this.deployment.getGreengrassDeploymentId();
    }

    public String getConfigurationArn() {
        return this.deployment.getConfigurationArn();
    }

    public Deployment.DeploymentType getDeploymentType() {
        return this.deployment.getDeploymentType();
    }

    public DeploymentDocument getDeploymentDocument() {
        return this.deployment.getDeploymentDocumentObj();
    }

    public List<String> getRootPackages() {
        return this.getDeploymentDocument().getRootPackages();
    }

    public void cancel(boolean mayInterruptIfRunning) {
        deploymentTask.cancel();
        deploymentResultFuture.cancel(mayInterruptIfRunning);
    }
}
