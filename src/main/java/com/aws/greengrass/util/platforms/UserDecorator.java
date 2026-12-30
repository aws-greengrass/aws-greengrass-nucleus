/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.util.platforms;

import lombok.Getter;

import java.util.Collection;
import java.util.Collections;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Decorate a command to run as another user or group.
 */
public abstract class UserDecorator implements CommandDecorator {
    @Getter
    protected String user;
    @Getter
    protected String group;
    private Supplier<? extends Collection<String>> environmentNames = Collections::emptySortedSet;

    /**
     * Set the user to run with.
     * @param user a user identifier.
     * @return this.
     */
    public UserDecorator withUser(String user) {
        this.user = user;
        return this;
    }

    /**
     * Set the group to run with.
     * @param group a group identifier.
     * @return this.
     */
    public UserDecorator withGroup(String group) {
        this.group = group;
        return this;
    }

    /**
     * Set where the decorator gets the names of the environment variables the command must keep after it switches
     * user. The decorator calls the supplier only when its command line lists names, so a command that keeps the
     * environment another way, or that does not switch user, never computes them. Only the names are used, never
     * the values, because other local users can read a command line.
     *
     * @param names supplier of environment variable names. Null means none.
     * @return this.
     */
    public UserDecorator withEnvironmentNames(Supplier<? extends Collection<String>> names) {
        if (names == null) {
            this.environmentNames = Collections::emptySortedSet;
        } else {
            this.environmentNames = names;
        }
        return this;
    }

    /**
     * Get the names of the environment variables the command must keep, sorted. Each call asks the supplier set
     * with {@link #withEnvironmentNames(Supplier)}.
     *
     * @return the names; empty when there are none
     */
    public SortedSet<String> getEnvironmentNames() {
        Collection<String> names = environmentNames.get();
        if (names == null || names.isEmpty()) {
            return Collections.emptySortedSet();
        }
        return Collections.unmodifiableSortedSet(new TreeSet<>(names));
    }
}
