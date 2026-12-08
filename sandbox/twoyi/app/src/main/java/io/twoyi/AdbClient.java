/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs the audited libadb.so as a child process to talk to the guest adbd.
 *
 * adbd in the ROM has ro.adb.secure=1, so a per-install RSA key is generated
 * and its public half is placed in the guest before boot. No shell string is
 * built by this class for the host; callers pass explicit argv entries.
 */
final class AdbClient {

    static final class Result {
        final int exitCode;
        final String output;
        final boolean timedOut;

        Result(int exitCode, String output, boolean timedOut) {
            this.exitCode = exitCode;
            this.output = output;
            this.timedOut = timedOut;
        }

        boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }
    }

    private final File adbBinary;
    private final File homeDir;
    private final File rootfsDir;
    private final int serverPort;

    AdbClient(File nativeLibDir, File filesDir, File rootfsDir, int serverPort) {
        this.adbBinary = new File(nativeLibDir, "libadb.so");
        this.homeDir = filesDir;
        this.rootfsDir = rootfsDir;
        this.serverPort = serverPort;
    }

    void prepareKey() throws IOException {
        if (!adbBinary.isFile()) {
            throw new IOException("libadb.so missing: " + adbBinary);
        }
        File key = new File(homeDir, "adbkey");
        File pub = new File(homeDir, "adbkey.pub");
        if (!key.isFile() || !pub.isFile()) {
            Result result = run(30, "keygen", key.getAbsolutePath());
            if (!key.isFile() || !pub.isFile()) {
                throw new IOException("adb keygen failed: " + result.output);
            }
        }
        String publicKey = new String(readAll(pub), StandardCharsets.US_ASCII).trim();
        if (publicKey.isEmpty()) {
            throw new IOException("empty adb public key");
        }
        writeGuestKey(new File(rootfsDir, "adb_keys"), publicKey);
        File dataMisc = new File(rootfsDir, "data/misc/adb");
        if (!dataMisc.isDirectory() && !dataMisc.mkdirs() && !dataMisc.isDirectory()) {
            throw new IOException("cannot create guest adb key dir");
        }
        writeGuestKey(new File(dataMisc, "adb_keys"), publicKey);
    }

    private static void writeGuestKey(File target, String publicKey) throws IOException {
        try (FileOutputStream out = new FileOutputStream(target, false)) {
            out.write((publicKey + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        target.setReadable(true, false);
        target.setWritable(true, true);
    }

    Result connect() {
        return run(60, "-P", String.valueOf(serverPort), "connect", "localhost:22122");
    }

    Result push(File local, String remote, int timeoutSeconds) {
        return run(timeoutSeconds,
                "-P", String.valueOf(serverPort),
                "-s", "localhost:22122",
                "push", local.getAbsolutePath(), remote);
    }

    Result shell(String command, int timeoutSeconds) {
        return run(timeoutSeconds,
                "-P", String.valueOf(serverPort),
                "-s", "localhost:22122",
                "shell", command);
    }

    void killServer() {
        run(15, "-P", String.valueOf(serverPort), "kill-server");
    }

    private Result run(int timeoutSeconds, String... arguments) {
        List<String> command = new ArrayList<>();
        command.add(adbBinary.getAbsolutePath());
        for (String argument : arguments) {
            command.add(argument);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.environment().put("HOME", homeDir.getAbsolutePath());
        builder.environment().put("TMPDIR", homeDir.getAbsolutePath());
        builder.environment().put("ADB_VENDOR_KEYS", homeDir.getAbsolutePath());
        try {
            Process process = builder.start();
            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (InputStream in = process.getInputStream()) {
                    byte[] buffer = new byte[4096];
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        synchronized (output) {
                            if (output.length() < 256 * 1024) {
                                output.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "adb-output");
            reader.start();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
            }
            reader.join(2000);
            synchronized (output) {
                return new Result(finished ? process.exitValue() : -1, output.toString(), !finished);
            }
        } catch (IOException error) {
            return new Result(-1, "cannot start adb: " + error, false);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Result(-1, "interrupted", true);
        }
    }

    private static byte[] readAll(File file) throws IOException {
        return java.nio.file.Files.readAllBytes(file.toPath());
    }
}
