/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Receives the guest init's BOOT_COMPLETED signal over the abstract
 * TWOYI_SOCK. The socket name is global to the device, so the actual peer
 * UID must match this app before a signal is accepted.
 */
final class BootSignalServer {

    private final AtomicBoolean bootCompleted = new AtomicBoolean(false);
    private LocalServerSocket serverSocket;
    private volatile LocalSocket clientSocket;
    private Thread thread;

    void start() throws IOException {
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_SEQPACKET);
        socket.bind(new LocalSocketAddress("TWOYI_SOCK", LocalSocketAddress.Namespace.ABSTRACT));
        serverSocket = new LocalServerSocket(socket.getFileDescriptor());
        thread = new Thread(this::acceptLoop, "twoyi-boot-signal");
        thread.start();
    }

    boolean awaitBoot(long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (bootCompleted.get()) {
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return bootCompleted.get();
    }

    void stop() {
        LocalServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        LocalSocket client = clientSocket;
        clientSocket = null;
        if (client != null) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
        Thread current = thread;
        thread = null;
        if (current != null) {
            current.interrupt();
        }
    }

    private void acceptLoop() {
        LocalServerSocket server = serverSocket;
        if (server == null) {
            return;
        }
        while (true) {
            LocalSocket client = null;
            try {
                client = server.accept();
                Credentials credentials = client.getPeerCredentials();
                if (credentials == null || credentials.getUid() != Process.myUid()) {
                    client.close();
                    continue;
                }
                clientSocket = client;
                try (InputStream in = client.getInputStream()) {
                    byte[] buffer = new byte[1024];
                    // Keep this connection open: the guest init uses it as a
                    // host liveness channel and may shut down on premature EOF.
                    while (true) {
                        int length = in.read(buffer);
                        if (length < 0) {
                            break;
                        }
                        if (length > 0) {
                            String message = new String(buffer, 0, length, StandardCharsets.US_ASCII);
                            if (message.contains("BOOT_COMPLETED")) {
                                bootCompleted.set(true);
                            }
                        }
                    }
                }
            } catch (IOException error) {
                if (serverSocket == null || serverSocket != server) {
                    return;
                }
            } finally {
                clientSocket = null;
                if (client != null) {
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }
}
