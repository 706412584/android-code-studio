/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.system.Os;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Verifies and imports the pinned Twoyi rootfs, then applies the local-only
 * path rewrite and boot-file scaffolding.
 */
final class RootfsImporter {

    static final String EXPECTED_SHA256 =
            "f5f5f2c7cd2d48821fe211c625353bf85b36e30a7609e3f14ed4c460479baef0";
    static final long EXPECTED_SIZE = 275_269_626L;

    private static final long EXTRACT_TIMEOUT_MINUTES = 15;

    private RootfsImporter() {
    }

    static void importRootfs(File archive, File rootfsDir, File appDataDir, File nativeLibDir)
            throws IOException {
        verifyArchive(archive);
        TarScanner.Result scan;
        try (InputStream in = new GZIPInputStream(
                new BufferedInputStream(new FileInputStream(archive), 64 * 1024))) {
            scan = TarScanner.scan(in);
            if (!scan.isSafe()) {
                throw new IOException("unsafe ROM archive: " + scan.unsafeReason);
            }
        }
        java.util.Map<String, String> linkRewrites = LinkRewriter.plan(scan);

        deleteTree(rootfsDir);
        if (!rootfsDir.mkdirs() && !rootfsDir.isDirectory()) {
            throw new IOException("cannot create rootfs dir");
        }

        ProcessBuilder builder = new ProcessBuilder(
                "/system/bin/tar", "-xzf", archive.getAbsolutePath(),
                "-C", rootfsDir.getAbsolutePath());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        StringBuilder output = new StringBuilder();
        try (InputStream stdout = process.getInputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stdout.read(buffer)) >= 0) {
                if (output.length() < 8192) {
                    output.append(new String(buffer, 0, read, java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
        try {
            if (!process.waitFor(EXTRACT_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("tar extraction timed out");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("tar extraction interrupted", error);
        }

        File init = new File(rootfsDir, "init");
        if (!init.isFile()) {
            throw new IOException("tar extraction did not produce init (exit="
                    + process.exitValue() + "): " + output);
        }

        RomPatcher.patchRootfs(rootfsDir, appDataDir.getAbsolutePath());
        LinkRewriter.apply(rootfsDir, linkRewrites);
        LinkRewriter.verify(rootfsDir);

        ensureDir(new File(rootfsDir, "dev/input"));
        ensureDir(new File(rootfsDir, "dev/socket"));
        ensureDir(new File(rootfsDir, "dev/maps"));
        ensureDir(new File(appDataDir, "socket"));
        ensureLoaderSymlink(appDataDir, nativeLibDir);
    }

    private static void verifyArchive(File archive) throws IOException {
        if (!archive.isFile()) {
            throw new IOException("ROM archive not found: " + archive);
        }
        if (archive.length() != EXPECTED_SIZE) {
            throw new IOException("ROM size mismatch: " + archive.length()
                    + " != " + EXPECTED_SIZE);
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception error) {
            throw new IOException("SHA-256 unavailable", error);
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(archive), 64 * 1024)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) {
            hex.append(String.format(java.util.Locale.US, "%02x", value));
        }
        if (!EXPECTED_SHA256.equals(hex.toString())) {
            throw new IOException("ROM SHA-256 mismatch: " + hex);
        }
    }

    private static void ensureDir(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("cannot create dir: " + dir);
        }
    }

    private static void ensureLoaderSymlink(File appDataDir, File nativeLibDir) throws IOException {
        File loader = new File(nativeLibDir, "libloader.so");
        if (!loader.isFile()) {
            throw new IOException("native loader missing: " + loader);
        }
        File link = new File(appDataDir, "loader64");
        Files.deleteIfExists(link.toPath());
        try {
            Os.symlink(loader.getAbsolutePath(), link.getAbsolutePath());
        } catch (Exception error) {
            throw new IOException("cannot create loader64 symlink", error);
        }
    }

    private static void deleteTree(File target) throws IOException {
        if (!target.exists()) {
            return;
        }
        ProcessBuilder builder = new ProcessBuilder("/system/bin/rm", "-rf", target.getAbsolutePath());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            if (!process.waitFor(2, TimeUnit.MINUTES) || process.exitValue() != 0) {
                process.destroyForcibly();
                throw new IOException("cannot delete " + target);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("delete interrupted", error);
        }
    }
}
