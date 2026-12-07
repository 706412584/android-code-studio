package io.twoyi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class TarScannerTest {

    @Test
    public void acceptsRegularFilesAndGuestAbsoluteLinks() throws Exception {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        writeEntry(tar, "system/bin/sh", '0', "sh".getBytes(StandardCharsets.UTF_8), null);
        writeEntry(tar, "system/bin/mksh", '0', "mksh".getBytes(StandardCharsets.UTF_8), null);
        writeEntry(tar, "system/bin/link", '2', new byte[0], "/system/bin/mksh");
        writeEntry(tar, "system/bin/rel", '2', new byte[0], "mksh");
        finish(tar);

        TarScanner.Result result = scan(gzip(tar.toByteArray()));
        assertTrue(result.isSafe());
        assertEquals(4, result.entries);
        assertEquals(1, result.guestAbsoluteLinks);
    }

    @Test
    public void rejectsTraversalMemberName() throws Exception {
        assertRejected(writeSingle("../escape", '0', "x".getBytes(StandardCharsets.UTF_8), null));
        assertRejected(writeSingle("a/../../escape", '0', "x".getBytes(StandardCharsets.UTF_8), null));
        assertRejected(writeSingle("/host/absolute", '0', "x".getBytes(StandardCharsets.UTF_8), null));
    }

    @Test
    public void reportsEscapingRelativeSymlinkForRewriting() throws Exception {
        TarScanner.Result result = scan(gzip(
                writeSingle("system/evil", '2', new byte[0], "../../outside")));
        assertTrue(result.isSafe());
        assertEquals(1, result.escapingLinks.size());
        try {
            LinkRewriter.plan(result);
            fail("expected unmappable link rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("cannot map"));
        }
    }

    @Test
    public void acceptsInternalParentTraversalInSymlink() throws Exception {
        TarScanner.Result result = scan(gzip(
                writeSingle("sbin/ueventd", '2', new byte[0], "../init")));
        assertTrue(result.isSafe());
        assertEquals(0, result.escapingLinks.size());
        assertEquals(0, result.absoluteLinks.size());
    }

    @Test
    public void rejectsDeviceNodes() throws Exception {
        assertRejected(writeSingle("dev/null", '3', new byte[0], null));
    }

    @Test
    public void honoursGnuLongNameBeforeValidation() throws Exception {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        byte[] longName = "../escape-through-longname".getBytes(StandardCharsets.UTF_8);
        writeEntry(tar, "././@LongLink", 'L', longName, null);
        writeEntry(tar, "truncated-safe-name", '0', new byte[0], null);
        finish(tar);

        try {
            scan(gzip(tar.toByteArray()));
            fail("expected unsafe longname rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("unsafe tar entry name"));
        }
    }

    @Test
    public void countsDuplicateNames() throws Exception {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        writeEntry(tar, "dupe", '0', new byte[0], null);
        writeEntry(tar, "dupe", '0', new byte[0], null);
        finish(tar);

        TarScanner.Result result = scan(gzip(tar.toByteArray()));
        assertTrue(result.isSafe());
        assertEquals(1, result.duplicates);
    }

    @Test
    public void detectsTruncatedPayload() throws Exception {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        writeEntry(tar, "file", '0', "0123456789".getBytes(StandardCharsets.UTF_8), null);
        byte[] truncated = tar.toByteArray();
        try {
            scan(gzip(java.util.Arrays.copyOf(truncated, 512 + 5)));
            fail("expected truncation");
        } catch (EOFException expected) {
            assertFalse(expected.getMessage() == null);
        }
    }

    private static void assertRejected(byte[] tarBytes) throws Exception {
        try {
            scan(gzip(tarBytes));
            fail("expected rejection");
        } catch (IOException expected) {
            assertFalse(expected.getMessage() == null);
        }
    }

    private static TarScanner.Result scan(byte[] gz) throws Exception {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            return TarScanner.scan(in);
        }
    }

    private static byte[] writeSingle(String name, char type, byte[] content, String link) {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        writeEntry(tar, name, type, content, link);
        finish(tar);
        return tar.toByteArray();
    }

    private static void finish(ByteArrayOutputStream tar) {
        tar.write(new byte[1024], 0, 1024);
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        }
        return out.toByteArray();
    }

    private static void writeEntry(ByteArrayOutputStream out, String name, char type,
                                   byte[] content, String link) {
        byte[] header = new byte[512];
        put(header, 0, 100, name);
        putOctal(header, 100, 8, 0644);
        putOctal(header, 108, 8, 0);
        putOctal(header, 116, 8, 0);
        putOctal(header, 124, 12, content.length);
        putOctal(header, 136, 12, 0);
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        header[156] = (byte) type;
        if (link != null) {
            put(header, 157, 100, link);
        }
        put(header, 257, 6, "ustar");
        header[263] = '0';
        header[264] = '0';
        long checksum = 0;
        for (byte value : header) {
            checksum += value & 0xFF;
        }
        putOctal(header, 148, 8, checksum);
        out.write(header, 0, header.length);
        if (content.length > 0) {
            out.write(content, 0, content.length);
            int pad = (512 - (content.length % 512)) % 512;
            out.write(new byte[pad], 0, pad);
        }
    }

    private static void put(byte[] target, int offset, int length, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, target, offset, Math.min(bytes.length, length));
    }

    private static void putOctal(byte[] target, int offset, int length, long value) {
        String text = Long.toOctalString(value);
        int end = offset + length - 1;
        for (int i = offset; i < end; i++) {
            target[i] = (byte) '0';
        }
        int start = end - text.length();
        for (int i = 0; i < text.length(); i++) {
            target[start + i] = (byte) text.charAt(i);
        }
        target[end] = 0;
    }
}
