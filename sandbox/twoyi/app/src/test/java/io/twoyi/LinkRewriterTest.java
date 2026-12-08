package io.twoyi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.Map;

public class LinkRewriterTest {

    @Test
    public void mapsKnownRomLinksToRelativeTargets() throws Exception {
        TarScanner.Result result = new TarScanner.Result();
        result.absoluteLinks.add(new String[]{
                "mnt/user/0/primary", "/data/data/io.twoyi/rootfs/storage/emulated/0"});
        result.absoluteLinks.add(new String[]{
                "mnt/sdcard", "/data/data/io.twoyi/rootfs/storage/self/primary"});
        result.escapingLinks.add(new String[]{
                "system/app/Bluetooth/lib/arm64/libbluetooth_jni.so",
                "../../../../../../../../../../user/0/io.twoyi/profiles/default/rootfs/system/lib64/libbluetooth_jni.so"});

        Map<String, String> plan = LinkRewriter.plan(result);
        assertEquals("../../../storage/emulated/0", plan.get("mnt/user/0/primary"));
        assertEquals("../storage/self/primary", plan.get("mnt/sdcard"));
        assertEquals("../../../../lib64/libbluetooth_jni.so",
                plan.get("system/app/Bluetooth/lib/arm64/libbluetooth_jni.so"));
    }

    @Test
    public void rejectsUnmappableLink() {
        TarScanner.Result result = new TarScanner.Result();
        result.escapingLinks.add(new String[]{"system/evil", "../../outside"});
        try {
            LinkRewriter.plan(result);
            fail("expected rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("cannot map"));
        }
    }
}
