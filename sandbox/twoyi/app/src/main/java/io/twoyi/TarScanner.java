/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Minimal, read-only tar header scanner used before extraction.
 *
 * It does not write files or follow links. It rejects host-absolute names,
 * ".." traversal, escaping relative links, device nodes and FIFOs, and it
 * caps entry count and total payload. Guest-absolute symlinks (e.g.
 * /system/bin/sh) are reported but permitted; they are resolved inside the
 * guest filesystem, never by the host.
 */
final class TarScanner {

    private static final int BLOCK = 512;
    private static final int MAX_ENTRIES = 300_000;
    private static final long MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024;

    static final class Result {
        long entries;
        long totalBytes;
        long duplicates;
        long guestAbsoluteLinks;
        final List<String[]> absoluteLinks = new ArrayList<>();
        final List<String[]> escapingLinks = new ArrayList<>();
        String unsafeReason;

        boolean isSafe() {
            return unsafeReason == null;
        }
    }

    private final InputStream in;
    private final Result result = new Result();
    private final Set<String> seen = new HashSet<>();
    private final Map<String, String> symlinks = new HashMap<>();
    private final byte[] header = new byte[BLOCK];
    private String pendingLongName;
    private String pendingLongLink;
    private String pendingPaxPath;
    private String pendingPaxLink;

    private TarScanner(InputStream in) {
        this.in = in;
    }

    static Result scan(InputStream in) throws IOException {
        TarScanner scanner = new TarScanner(in);
        scanner.run();
        return scanner.result;
    }

    private void run() throws IOException {
        while (true) {
            int read = readFully(header);
            if (read == 0) {
                return;
            }
            if (read != BLOCK) {
                throw new EOFException("truncated tar header");
            }
            if (isZeroBlock(header)) {
                continue;
            }
            verifyChecksum(header);

            char type = (char) (header[156] & 0xFF);
            if (type == 'L' || type == 'K') {
                String value = readPayloadString(parseSize(header));
                if (type == 'L') {
                    pendingLongName = value;
                } else {
                    pendingLongLink = value;
                }
                continue;
            }
            if (type == 'x' || type == 'g') {
                long size = parseSize(header);
                if (size > 1024 * 1024) {
                    throw new IOException("PAX header too large: " + size);
                }
                byte[] payload = readPayload(size);
                if (type == 'x') {
                    parsePax(payload);
                }
                continue;
            }

            String name = buildName();
            String link = buildLink();
            pendingLongName = null;
            pendingLongLink = null;
            pendingPaxPath = null;
            pendingPaxLink = null;

            result.entries++;
            if (result.entries > MAX_ENTRIES) {
                throw new IOException("too many tar entries");
            }

            String normalized = normalize(name);
            if (normalized == null) {
                throw new IOException("unsafe tar entry name: " + preview(name));
            }
            if (traversesSymlink(normalized)) {
                throw new IOException("tar entry traverses a symlink: " + normalized);
            }
            if (!seen.add(normalized)) {
                result.duplicates++;
            }

            switch (type) {
                case '0':
                case 0:
                case '7':
                    long size = parseSize(header);
                    if (size < 0 || size > MAX_TOTAL_BYTES) {
                        throw new IOException("invalid regular file size: " + size);
                    }
                    result.totalBytes += size;
                    if (result.totalBytes > MAX_TOTAL_BYTES) {
                        throw new IOException("tar payload exceeds limit");
                    }
                    skipPayload(size);
                    break;
                case '5':
                    skipPayload(parseSize(header));
                    break;
                case '1':
                    checkLink(normalized, link, false);
                    skipPayload(parseSize(header));
                    break;
                case '2':
                    checkLink(normalized, link, true);
                    symlinks.put(normalized, link);
                    skipPayload(parseSize(header));
                    break;
                case '3':
                case '4':
                case '6':
                    throw new IOException("device/FIFO entries are not allowed: " + normalized);
                default:
                    throw new IOException("unsupported tar entry type '" + type + "': " + normalized);
            }
        }
    }

    private String buildName() {
        if (pendingPaxPath != null) {
            return pendingPaxPath;
        }
        if (pendingLongName != null) {
            return pendingLongName;
        }
        String name = field(0, 100);
        String prefix = field(345, 155);
        if (!prefix.isEmpty()) {
            return prefix + "/" + name;
        }
        return name;
    }

    private String buildLink() {
        if (pendingPaxLink != null) {
            return pendingPaxLink;
        }
        if (pendingLongLink != null) {
            return pendingLongLink;
        }
        return field(157, 100);
    }

    private void checkLink(String name, String link, boolean symlink) throws IOException {
        if (link == null || link.isEmpty()) {
            throw new IOException("empty link target: " + name);
        }
        if (link.indexOf('\u0000') >= 0 || link.indexOf('\\') >= 0) {
            throw new IOException("unsafe link target: " + name);
        }
        if (link.startsWith("/")) {
            if (!symlink) {
                throw new IOException("absolute hardlink target is not allowed: " + name);
            }
            result.guestAbsoluteLinks++;
            if (result.absoluteLinks.size() < 50) {
                result.absoluteLinks.add(new String[]{name, link});
            }
            return;
        }
        String resolved = resolveLink(name, link);
        if (resolved == null) {
            if (!symlink) {
                throw new IOException("escaping hardlink target: " + name + " -> " + link);
            }
            if (result.escapingLinks.size() < 50) {
                result.escapingLinks.add(new String[]{name, link});
            }
        }
    }

    private static String resolveLink(String name, String link) {
        String base = posixDirname(name);
        return posixNormalize(base.isEmpty() ? link : base + "/" + link);
    }

    private boolean traversesSymlink(String name) {
        int index = name.indexOf('/');
        while (index >= 0) {
            if (symlinks.containsKey(name.substring(0, index))) {
                return true;
            }
            index = name.indexOf('/', index + 1);
        }
        return false;
    }

    private String normalize(String name) {
        if (name == null || name.isEmpty() || name.indexOf('\u0000') >= 0
                || name.indexOf('\\') >= 0 || name.startsWith("/")) {
            return null;
        }
        // Member names are extraction paths; never accept '..' components,
        // even when they would cancel out lexically.
        if (name.equals("..") || name.startsWith("../") || name.endsWith("/..")
                || name.contains("/../")) {
            return null;
        }
        return posixNormalize(name);
    }

    private static String posixDirname(String path) {
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "" : path.substring(0, slash);
    }

    /** @return normalized relative path, "" for the archive root, or null if it escapes. */
    private static String posixNormalize(String path) {
        if (path.isEmpty()) {
            return "";
        }
        String[] parts = path.split("/");
        java.util.ArrayList<String> kept = new java.util.ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (kept.isEmpty()) {
                    return null;
                }
                kept.remove(kept.size() - 1);
                continue;
            }
            if (kept.size() >= 128) {
                return null;
            }
            kept.add(part);
        }
        String joined = String.join("/", kept);
        return joined.length() > 4096 ? null : joined;
    }

    private void parsePax(byte[] payload) throws IOException {
        String text = new String(payload, StandardCharsets.UTF_8);
        int index = 0;
        while (index < text.length()) {
            int space = text.indexOf(' ', index);
            if (space <= index) {
                throw new IOException("malformed PAX record");
            }
            int length;
            try {
                length = Integer.parseInt(text.substring(index, space));
            } catch (NumberFormatException error) {
                throw new IOException("malformed PAX length");
            }
            if (length <= 0 || index + length > text.length()) {
                throw new IOException("malformed PAX record length");
            }
            String record = text.substring(space + 1, index + length).trim();
            int equals = record.indexOf('=');
            if (equals > 0) {
                String key = record.substring(0, equals);
                String value = record.substring(equals + 1);
                if (key.equals("path")) {
                    pendingPaxPath = value;
                } else if (key.equals("linkpath")) {
                    pendingPaxLink = value;
                }
            }
            index += length;
        }
    }

    private String field(int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).trim();
    }

    private static long parseSize(byte[] header) throws IOException {
        String value = new String(header, 124, 12, StandardCharsets.US_ASCII).trim();
        if (value.isEmpty()) {
            return 0;
        }
        if ((header[124] & 0x80) != 0) {
            throw new IOException("base-256 tar sizes are not supported");
        }
        try {
            return Long.parseLong(value, 8);
        } catch (NumberFormatException error) {
            throw new IOException("invalid octal tar size: " + value);
        }
    }

    private static void verifyChecksum(byte[] header) throws IOException {
        long expected;
        try {
            expected = Long.parseLong(new String(header, 148, 8, StandardCharsets.US_ASCII).trim(), 8);
        } catch (NumberFormatException error) {
            throw new IOException("invalid tar checksum field");
        }
        long actual = 0;
        for (int i = 0; i < BLOCK; i++) {
            actual += (i >= 148 && i < 156) ? ' ' : (header[i] & 0xFF);
        }
        if (actual != expected) {
            throw new IOException("tar header checksum mismatch");
        }
    }

    private String readPayloadString(long size) throws IOException {
        byte[] payload = readPayload(size);
        int end = payload.length;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        return new String(payload, 0, end, StandardCharsets.UTF_8);
    }

    private byte[] readPayload(long size) throws IOException {
        if (size < 0 || size > 16 * 1024 * 1024) {
            throw new IOException("long-name payload too large: " + size);
        }
        byte[] payload = new byte[(int) size];
        int read = readFully(payload);
        if (read != size) {
            throw new EOFException("truncated tar payload");
        }
        skipPadding(size);
        return payload;
    }

    private void skipPayload(long size) throws IOException {
        if (size < 0) {
            throw new IOException("negative tar payload");
        }
        long remaining = size;
        byte[] buffer = new byte[8192];
        while (remaining > 0) {
            int chunk = (int) Math.min(buffer.length, remaining);
            int read = readFully(buffer, chunk);
            if (read != chunk) {
                throw new EOFException("truncated tar payload");
            }
            remaining -= read;
        }
        skipPadding(size);
    }

    private void skipPadding(long size) throws IOException {
        long pad = (BLOCK - (size % BLOCK)) % BLOCK;
        byte[] buffer = new byte[(int) pad];
        int read = readFully(buffer);
        if (read != pad) {
            throw new EOFException("truncated tar padding");
        }
    }

    private int readFully(byte[] buffer) throws IOException {
        return readFully(buffer, buffer.length);
    }

    private int readFully(byte[] buffer, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int read = in.read(buffer, total, length - total);
            if (read < 0) {
                break;
            }
            total += read;
        }
        return total;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte value : block) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static String preview(String value) {
        if (value == null) {
            return "null";
        }
        return value.length() > 120 ? value.substring(0, 120) : value;
    }
}
