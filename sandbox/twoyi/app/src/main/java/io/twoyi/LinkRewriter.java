/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.system.Os;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Converts the ROM's host-path symlinks into relative links that stay inside
 * the extracted rootfs.
 *
 * The release archive contains two classes of links that are unsafe or broken
 * on the host:
 *   - 5 app JNI libraries whose target escapes the archive and ends in
 *     /rootfs/system/lib64/<name>;
 *   - 3 sdcard aliases that point at /data/data/io.twoyi/rootfs/...
 * Both are rewritten to relative, in-rootfs targets. Anything that cannot be
 * mapped deterministically is rejected before extraction.
 */
final class LinkRewriter {

    private LinkRewriter() {
    }

    static Map<String, String> plan(TarScanner.Result scan) throws IOException {
        Map<String, String> rewrites = new LinkedHashMap<>();
        for (String[] link : scan.absoluteLinks) {
            String relative = guestRelative(link[1]);
            rewrites.put(link[0], relativeLink(link[0], relative));
        }
        for (String[] link : scan.escapingLinks) {
            String relative = guestRelative(link[1]);
            rewrites.put(link[0], relativeLink(link[0], relative));
        }
        return rewrites;
    }

    static void apply(File rootfs, Map<String, String> rewrites) throws IOException {
        for (Map.Entry<String, String> entry : rewrites.entrySet()) {
            File link = new File(rootfs, entry.getKey());
            File parent = link.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("cannot create link parent: " + parent);
            }
            Files.deleteIfExists(link.toPath());
            try {
                Os.symlink(entry.getValue(), link.getAbsolutePath());
            } catch (Exception error) {
                throw new IOException("cannot rewrite symlink " + entry.getKey(), error);
            }
        }
    }

    /**
     * Rejects any remaining absolute or root-escaping symlink in the tree.
     */
    static void verify(File rootfs) throws IOException {
        List<String> problems = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(rootfs.toPath())) {
            paths.forEach(path -> {
                if (!Files.isSymbolicLink(path)) {
                    return;
                }
                try {
                    String target = Os.readlink(path.toString());
                    if (target.startsWith("/")) {
                        problems.add("absolute: " + path + " -> " + target);
                        return;
                    }
                    String resolved = resolveInside(rootfs.toPath(), rootfs.toPath().relativize(path), target);
                    if (resolved == null) {
                        problems.add("escaping: " + path + " -> " + target);
                    }
                } catch (Exception error) {
                    problems.add("unreadable: " + path + " (" + error + ")");
                }
            });
        }
        if (!problems.isEmpty()) {
            throw new IOException("unsafe symlinks after rewrite: " + problems);
        }
    }

    private static String guestRelative(String target) throws IOException {
        String marker = "/rootfs/";
        int index = target.lastIndexOf(marker);
        if (index >= 0) {
            return normalizeInside(target.substring(index + marker.length()));
        }
        if (target.startsWith("/system/") || target.startsWith("/vendor/")
                || target.startsWith("/storage/") || target.startsWith("/sdcard/")
                || target.startsWith("/mnt/")) {
            return normalizeInside(target.substring(1));
        }
        throw new IOException("cannot map link target into guest root: " + target);
    }

    private static String normalizeInside(String path) throws IOException {
        String[] parts = path.split("/");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                throw new IOException("link target still escapes root: " + path);
            }
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(part);
        }
        if (out.length() == 0) {
            throw new IOException("empty link target");
        }
        return out.toString();
    }

    private static String relativeLink(String linkName, String target) {
        String[] parent = parentParts(linkName);
        String[] wanted = target.split("/");
        int common = 0;
        while (common < parent.length && common < wanted.length
                && parent[common].equals(wanted[common])) {
            common++;
        }
        StringBuilder out = new StringBuilder();
        for (int i = common; i < parent.length; i++) {
            if (out.length() > 0) {
                out.append('/');
            }
            out.append("..");
        }
        for (int i = common; i < wanted.length; i++) {
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(wanted[i]);
        }
        return out.length() == 0 ? "." : out.toString();
    }

    private static String[] parentParts(String linkName) {
        String parent = linkName.contains("/")
                ? linkName.substring(0, linkName.lastIndexOf('/')) : "";
        return parent.isEmpty() ? new String[0] : parent.split("/");
    }

    private static String resolveInside(Path root, Path relativeLink, String target) {
        Path parent = relativeLink.getParent();
        String combined = (parent == null ? "" : parent.toString().replace('\\', '/'))
                + "/" + target;
        String[] parts = combined.split("/");
        int depth = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (depth == 0) {
                    return null;
                }
                depth--;
            } else {
                depth++;
            }
        }
        return "ok";
    }
}
