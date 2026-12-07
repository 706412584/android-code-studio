/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Rewrites the upstream hardcoded /data/data/io.twoyi prefix inside the
 * imported ROM and the prebuilt renderer to this app's data directory.
 *
 * The replacement must not be longer than the original string: ELF string
 * literals are patched in place and NUL padded. The audit tool proves all
 * occurrences fit for /data/data/io.twy; anything else is refused.
 */
public final class RomPatcher {

    public static final String ORIGINAL_APP_DIR = "/data/data/io.twoyi";

    /** Files reported by the offline audit plus the upstream threetwi list. */
    private static final String[] ROM_ELF_FILES = {
            "init",
            "sbin/charger",
            "system/bin/adbd",
            "system/bin/linker64",
            "system/bin/mdnsd",
            "system/lib64/libc.so",
            "system/lib64/libOpenglRender.so",
            "system/lib64/libui.so",
            "system/vendor/lib64/egl/libEGL_emulation.so",
            "system/vendor/lib64/libOpenglSystemCommon.so",
            "system/xbin/su",
    };

    private RomPatcher() {
    }

    public static void patchRootfs(File rootfsDir, String appDataDir) throws IOException {
        if (appDataDir.length() > ORIGINAL_APP_DIR.length()) {
            throw new IOException("app data dir too long for in-place patching: " + appDataDir);
        }
        List<String> patched = new ArrayList<>();
        for (String relative : ROM_ELF_FILES) {
            File file = new File(rootfsDir, relative);
            if (!file.isFile()) {
                continue;
            }
            byte[] data = Files.readAllBytes(file.toPath());
            int changed = replaceFixedLength(data, appDataDir);
            if (changed > 0) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(data);
                }
                patched.add(relative + " (" + changed + ")");
            }
        }
        if (patched.isEmpty()) {
            throw new IOException("no ROM file contained " + ORIGINAL_APP_DIR
                    + "; refusing to start an unpatched ROM");
        }
    }

    /**
     * @return number of replaced occurrences
     */
    static int replaceFixedLength(byte[] data, String appDataDir) {
        byte[] needle = ORIGINAL_APP_DIR.getBytes(StandardCharsets.UTF_8);
        byte[] replacement = appDataDir.getBytes(StandardCharsets.UTF_8);
        int count = 0;
        int index = 0;
        while (index <= data.length - needle.length) {
            if (!matchesAt(data, needle, index)) {
                index++;
                continue;
            }
            int end = index + needle.length;
            while (end < data.length && data[end] != 0) {
                end++;
            }
            int tail = end - (index + needle.length);
            int newEnd = index + replacement.length + tail;
            if (newEnd > end || end == data.length) {
                // Not a NUL-terminated path string; leave untouched and let
                // the audit decide. Do not guess at a length.
                index += needle.length;
                continue;
            }
            // Shift the suffix left, then write the shorter prefix and clear
            // the bytes freed at the end. The string stays NUL terminated.
            System.arraycopy(data, index + needle.length, data, index + replacement.length, tail);
            System.arraycopy(replacement, 0, data, index, replacement.length);
            for (int i = newEnd; i < end; i++) {
                data[i] = 0;
            }
            count++;
            index = newEnd;
        }
        return count;
    }

    private static boolean matchesAt(byte[] data, byte[] needle, int offset) {
        for (int i = 0; i < needle.length; i++) {
            if (data[offset + i] != needle[i]) {
                return false;
            }
        }
        return true;
    }
}
