/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package com.aws.greengrass.componentmanager;

import com.amazon.aws.iot.greengrass.component.common.Unarchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UnarchiverTest {
    @TempDir
    Path tempDir;

    @Test
    void GIVEN_zip_WHEN_get_unarchive_size_THEN_returns_bytes_not_yet_extracted() throws Exception {
        File zip = tempDir.resolve("archive.zip").toFile();
        try (OutputStream os = Files.newOutputStream(zip.toPath()); ZipOutputStream zos = new ZipOutputStream(os)) {
            zos.putNextEntry(new ZipEntry("dir/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("dir/a.txt"));
            zos.write(new byte[1000]);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("b.txt"));
            zos.write(new byte[300]);
            zos.closeEntry();
        }
        Path destination = tempDir.resolve("out");
        Unarchiver unarchiver = new Unarchiver();

        assertEquals(1300L, unarchiver.getBytesToUnarchive(Unarchive.ZIP, zip, destination));

        unarchiver.unarchive(Unarchive.ZIP, zip, destination);
        // unarchive skips files that already exist with the expected size, so they need no more space
        assertEquals(0L, unarchiver.getBytesToUnarchive(Unarchive.ZIP, zip, destination));
        assertEquals(0L, unarchiver.getBytesToUnarchive(Unarchive.NONE, zip, destination));
    }
}
