package com.tom.rv2ide.utils;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class UpdateSourcesTest {
  private static final String VERSION = "1.0.0+gh.r40";
  private static final String ABI = "arm64-v8a";

  private JSONObject manifest() throws Exception {
    return new JSONObject().put("baseVersionCode", 1090).put("baseVersionName", VERSION)
        .put("baseUrl", "https://github.com/706412584/android-code-studio/releases/download/v{versionName}")
        .put("variants", new JSONObject().put(ABI, new JSONObject()
            .put("versionCode", 1090).put("versionName", VERSION)
            .put("apkUrl", "{baseUrl}/android-code-studio-arm64-v8a-{versionName}.apk")));
  }

  @Test public void candidatesArePublicAndKeepOriginalFirst() {
    List<String> urls = UpdateSources.manifestCandidates(false);
    assertEquals(UpdateSources.GITHUB_MANIFEST, urls.get(0));
    assertTrue(urls.get(1).contains("@dev/updater.json"));
    assertEquals(UpdateSources.CN_MANIFEST, UpdateSources.manifestCandidates(true).get(0));
    for (String bad : new String[] {
        "https://github.com.evil.test/706412584/android-code-studio/releases/download/a",
        "https://evil.test/github.com/706412584/android-code-studio/releases/download/a",
        "http://github.com/706412584/android-code-studio/releases/download/a",
        "https://user:secret@github.com/706412584/android-code-studio/releases/download/a",
        UpdateSources.GITHUB_MANIFEST + "?token=secret",
        "https://github.com/other/repo/releases/download/a"}) {
      assertThrows(IllegalArgumentException.class, () -> UpdateSources.publicFileCandidates(bad));
    }
  }

  @Test public void cnFallbackCannotReuseRegularApkOrItsHash() throws Exception {
    JSONObject json = manifest();
    json.getJSONObject("variants").getJSONObject(ABI).put("sha256", "a".repeat(64));
    UpdateSources.Target target = UpdateSources.parse(json.toString(), true, true).variants.get(ABI);
    assertEquals(1090, target.versionCode);
    for (UpdateSources.Source source : target.sources) {
      assertTrue(source.parts.get(0).contains("arm64-v8a-cn-" + VERSION + ".apk"));
      assertNull(source.sha256);
    }
    assertEquals("a".repeat(64),
        UpdateSources.parse(json.toString(), false, true).variants.get(ABI).sources.get(0).sha256);
  }

  @Test public void rejectsForeignAssetsAndConflictingVersions() throws Exception {
    JSONObject json = manifest();
    JSONObject variant = json.getJSONObject("variants").getJSONObject(ABI);
    variant.put("apkUrl", "https://github.com/other/repo/releases/download/v1/update.apk");
    assertThrows(IOException.class, () -> UpdateSources.parse(json.toString(), false, true));
    variant.put("apkUrl", UpdateSources.githubApk(VERSION, ABI, false));
    variant.put("versionCode", 1091);
    assertThrows(IOException.class, () -> UpdateSources.parse(json.toString(), false, true));
    for (String text : new String[] {"", "<html>error</html>", "{}", "{broken"}) {
      assertThrows(IOException.class, () -> UpdateSources.parse(text, false, true));
    }
  }

  @Test public void rejectsNonIntegerAndOverflowedVersionCodes() throws Exception {
    for (Object code : new Object[] {1090.5, "1090", 2147483648L, -1, 0}) {
      JSONObject json = manifest().put("baseVersionCode", code);
      assertThrows(IOException.class, () -> UpdateSources.parse(json.toString(), false, true));
    }
  }

  @Test public void cnPartsAreOrderedAndCannotSwitchAbi() throws Exception {
    JSONObject json = manifest();
    JSONObject variant = json.getJSONObject("variants").getJSONObject(ABI);
    String prefix = "https://gitee.com/wu-yongchengsvip_admin/acs-cn-releases/releases/download/cn-v"
        + VERSION + "/android-code-studio-arm64-v8a-cn-1.0.0-gh.r40.apk.part.";
    variant.put("apkUrl", "").put("parts", new JSONArray().put(prefix + "00").put(prefix + "01"))
        .put("sha256", "b".repeat(64));
    UpdateSources.Target target = UpdateSources.parse(json.toString(), true, false).variants.get(ABI);
    assertEquals(2, target.sources.get(0).parts.size());
    assertEquals("b".repeat(64), target.sources.get(0).sha256);
    assertEquals("b".repeat(64), target.sources.get(1).sha256);
    assertTrue(target.sources.get(1).parts.get(0).contains("-cn-"));
    variant.put("parts", new JSONArray().put(prefix + "01").put(prefix + "00"));
    assertThrows(IOException.class, () -> UpdateSources.parse(json.toString(), true, false));
    variant.put("parts", new JSONArray().put((prefix + "00").replace(ABI, "armeabi-v7a")));
    assertThrows(IOException.class, () -> UpdateSources.parse(json.toString(), true, false));
  }
}
