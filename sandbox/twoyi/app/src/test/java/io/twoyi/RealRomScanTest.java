package io.twoyi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Optional integration check against the pinned ROM. Set TWOYI_ROM to the
 * local rootfs.tar.gz path; otherwise the test is skipped.
 */
public class RealRomScanTest {

    @Test
    public void scansPinnedRomAndPlansLinkRewrites() throws Exception {
        String path = System.getenv("TWOYI_ROM");
        Assume.assumeTrue(path != null && new File(path).isFile());

        TarScanner.Result result;
        try (InputStream in = new GZIPInputStream(
                new BufferedInputStream(new FileInputStream(path), 64 * 1024))) {
            result = TarScanner.scan(in);
        }
        assertTrue(result.isSafe());
        assertEquals(2521, result.entries);
        assertEquals(5, result.escapingLinks.size());
        assertEquals(3, result.absoluteLinks.size());

        Map<String, String> plan = LinkRewriter.plan(result);
        assertEquals(8, plan.size());
        assertEquals("../../../../lib64/libbluetooth_jni.so",
                plan.get("system/app/Bluetooth/lib/arm64/libbluetooth_jni.so"));
        assertEquals("../../../storage/emulated/0", plan.get("mnt/user/0/primary"));
        assertEquals("../storage/self/primary", plan.get("mnt/sdcard"));
    }
}
