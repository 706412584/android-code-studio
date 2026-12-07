package io.twoyi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

public class RomPatcherTest {

    @Test
    public void replacesNulTerminatedPathAndPads() {
        byte[] data = "x\0/data/data/io.twoyi/rootfs/dev/socket/property_service\0tail"
                .getBytes(StandardCharsets.UTF_8);
        int count = RomPatcher.replaceFixedLength(data, "/data/data/io.twy");
        assertEquals(1, count);
        String text = new String(data, StandardCharsets.UTF_8);
        assertTrue(text.contains("/data/data/io.twy/rootfs/dev/socket/property_service"));
        assertTrue(text.contains("tail"));
        assertEquals(data.length, text.length());
    }

    @Test
    public void skipsUnterminatedOccurrence() {
        byte[] data = "/data/data/io.twoyi/rootfs".getBytes(StandardCharsets.UTF_8);
        assertEquals(0, RomPatcher.replaceFixedLength(data, "/data/data/io.twy"));
        assertEquals("/data/data/io.twoyi/rootfs", new String(data, StandardCharsets.UTF_8));
    }

    @Test
    public void skipsWhenReplacementIsLonger() {
        byte[] data = "/data/data/io.twoyi/rootfs\0".getBytes(StandardCharsets.UTF_8);
        assertEquals(0, RomPatcher.replaceFixedLength(data, "/data/data/com.example.twoyi"));
    }
}
