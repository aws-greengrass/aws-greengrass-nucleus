/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.dependency;

import com.aws.greengrass.testcommons.testutilities.GGExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(GGExtension.class)
class ContextTest {
    private Context context;
    private ExecutorService executor;
    private final CountDownLatch releasePublishThread = new CountDownLatch(1);

    @BeforeEach
    void beforeEach() {
        context = new Context();
        executor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void afterEach() throws IOException {
        releasePublishThread.countDown();
        executor.shutdownNow();
        context.close();
    }

    @Test
    void GIVEN_interrupted_thread_WHEN_runOnPublishQueueAndWait_THEN_interrupt_flag_is_preserved() throws Exception {
        Future<Boolean> stillInterrupted = executor.submit(() -> {
            Thread.currentThread().interrupt();
            Throwable ret = context.runOnPublishQueueAndWait(() -> {});
            assertInstanceOf(InterruptedException.class, ret);
            return Thread.currentThread().isInterrupted();
        });
        assertTrue(stillInterrupted.get(5, TimeUnit.SECONDS));
    }

    @Test
    void GIVEN_busy_publish_queue_WHEN_interrupted_during_waitForPublishQueueToClear_THEN_returns_with_flag_set()
            throws Exception {
        // Keep the publish thread busy so the queue never drains on its own.
        context.runOnPublishQueue(() -> {
            try {
                releasePublishThread.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        Future<Boolean> stillInterrupted = executor.submit(() -> {
            Thread.currentThread().interrupt();
            context.waitForPublishQueueToClear();
            return Thread.currentThread().isInterrupted();
        });
        assertTrue(stillInterrupted.get(5, TimeUnit.SECONDS));
    }
}
