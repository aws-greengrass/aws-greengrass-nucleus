/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms.unix;

/**
 * Lets tests outside this package choose which sudo implementation {@link UnixPlatform.SudoDecorator} builds command
 * lines for, whatever sudo the test host has.
 */
public final class SudoCapabilityTestUtils {
    private SudoCapabilityTestUtils() {
    }

    /**
     * Build command lines for sudo-rs 0.2.7 or later, which lists the variable names with --preserve-env=.
     */
    public static void pinSudoRs() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.SUDO_RS_WITH_LIST);
    }

    /**
     * Build command lines for classic sudo, which keeps the environment with -E.
     */
    public static void pinClassicSudo() {
        SudoCapabilityDetector.pinCapabilityForTesting(SudoCapabilityDetector.Capability.CLASSIC);
    }

    /**
     * Detect the sudo implementation of the test host again.
     */
    public static void resetSudoDetection() {
        SudoCapabilityDetector.pinCapabilityForTesting(null);
    }
}
