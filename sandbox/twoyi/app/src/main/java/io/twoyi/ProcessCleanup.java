/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.os.Process;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Stops leftover processes that share this app's UID.
 *
 * The upstream project kills every process whose PPID is 1, which can hit
 * unrelated apps. This app owns a dedicated UID, so limiting the scan to that
 * UID is both sufficient for its guest processes and much narrower.
 */
final class ProcessCleanup {

    private ProcessCleanup() {
    }

    static int killOtherUidProcesses() {
        int myPid = Process.myPid();
        int myUid = Process.myUid();
        File proc = new File("/proc");
        String[] entries = proc.list();
        if (entries == null) {
            return 0;
        }
        int killed = 0;
        for (String entry : entries) {
            if (!entry.matches("[0-9]+")) {
                continue;
            }
            int pid;
            try {
                pid = Integer.parseInt(entry);
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (pid == myPid) {
                continue;
            }
            if (uidOf(proc, entry) != myUid) {
                continue;
            }
            try {
                Process.sendSignal(pid, Process.SIGNAL_KILL);
                killed++;
            } catch (Throwable ignored) {
            }
        }
        return killed;
    }

    private static int uidOf(File proc, String pid) {
        try {
            File status = new File(proc, pid + "/status");
            for (String line : Files.readAllLines(status.toPath(), StandardCharsets.UTF_8)) {
                if (line.startsWith("Uid:")) {
                    String[] parts = line.substring(4).trim().split("\\s+");
                    return Integer.parseInt(parts[0]);
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }
}
