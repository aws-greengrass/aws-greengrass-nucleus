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

/**
 * Decorate a command to run as another user or group.
 */
public abstract class UserDecorator implements CommandDecorator {
    @Getter
    protected String user;
    @Getter
    protected String group;
    @Getter
    protected SortedSet<String> environmentNames = Collections.emptySortedSet();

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
     * Set the names of the environment variables the command must keep after it switches user. Only the names are
     * used, never the values, because other local users can read a command line.
     *
     * @param names environment variable names. Null or empty means none.
     * @return this.
     */
    public UserDecorator withEnvironmentNames(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            this.environmentNames = Collections.emptySortedSet();
        } else {
            this.environmentNames = Collections.unmodifiableSortedSet(new TreeSet<>(names));
        }
        return this;
    }
}
