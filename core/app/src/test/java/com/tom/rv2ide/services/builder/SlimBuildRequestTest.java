package com.tom.rv2ide.services.builder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SlimBuildRequestTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void argumentsDescribeOnlyThisRequest() throws IOException {
    File work = temp.newFolder("work");
    File cache = temp.newFolder("cache");

    SlimBuildRequest request =
        SlimBuildRequest.create(
            ":app", "debug", "shrink", ":app:assembleDebug", work, cache, "req-1");

    List<String> expected =
        Arrays.asList(
            "--no-configuration-cache",
            "--project-cache-dir",
            cache.getAbsolutePath(),
            "--init-script",
            new File(work, SlimBuildFiles.INIT_SCRIPT).getAbsolutePath(),
            "-Pacs.slim.home=" + work.getAbsolutePath(),
            "-Pacs.slim.module=:app",
            "-Pacs.slim.variant=debug",
            "-Pacs.slim.mode=shrink",
            "-Pacs.slim.report=" + request.getReportFile().getAbsolutePath(),
            "-Pacs.slim.request=req-1");
    assertEquals(expected, request.getArguments());
    assertEquals(Arrays.asList(":app:assembleDebug", ":app:acsSlimReport"), request.getTasks());
    assertEquals(new File(work, "report-req-1.properties"), request.getReportFile());
  }

  @Test
  public void obfuscateModeIsPassedThrough() throws IOException {
    SlimBuildRequest request =
        SlimBuildRequest.create(
            ":app",
            "release",
            SlimBuildRequest.MODE_OBFUSCATE,
            ":app:assembleRelease",
            temp.newFolder("work"),
            temp.newFolder("cache"),
            "req-2");
    assertTrue(request.getArguments().contains("-Pacs.slim.mode=obfuscate"));
  }

  @Test
  public void eachRequestGetsItsOwnIdAndReport() throws IOException {
    File work = temp.newFolder("work");
    File cache = temp.newFolder("cache");
    SlimBuildRequest first =
        SlimBuildRequest.create(":app", "debug", "shrink", ":app:assembleDebug", work, cache);
    SlimBuildRequest second =
        SlimBuildRequest.create(":app", "debug", "shrink", ":app:assembleDebug", work, cache);
    assertNotEquals(first.getRequestId(), second.getRequestId());
    assertNotEquals(first.getReportFile(), second.getReportFile());
  }

  @Test(expected = IllegalArgumentException.class)
  public void unknownModeIsRejected() throws IOException {
    SlimBuildRequest.create(
        ":app",
        "debug",
        "bogus",
        ":app:assembleDebug",
        temp.newFolder("work"),
        temp.newFolder("cache"));
  }

  @Test
  public void initScriptReadsOnlyPropertiesTheRequestProvides() throws IOException {
    // 防漂移：init script 里出现的每个 acs.slim.<key> 都必须由请求生成，否则脚本会读到 null。
    Set<String> keys = new LinkedHashSet<>();
    Matcher matcher = Pattern.compile("acs\\.slim\\.([A-Za-z]+)").matcher(initScript());
    while (matcher.find()) {
      keys.add(matcher.group(1));
    }
    assertTrue(keys.contains("module"));

    SlimBuildRequest request =
        SlimBuildRequest.create(
            ":app",
            "debug",
            "shrink",
            ":app:assembleDebug",
            temp.newFolder("work"),
            temp.newFolder("cache"),
            "req-3");
    List<String> produced = new ArrayList<>();
    for (String argument : request.getArguments()) {
      if (argument.startsWith("-Pacs.slim.")) {
        produced.add(argument.substring("-Pacs.slim.".length()).split("=", 2)[0]);
      }
    }
    for (String key : keys) {
      assertTrue("init script 读取了请求没有提供的属性：acs.slim." + key, produced.contains(key));
    }
  }

  private static String initScript() throws IOException {
    Path assets =
        Files.isDirectory(Path.of("src/main/assets/acs-slim"))
            ? Path.of("src/main/assets/acs-slim")
            : Path.of("core/app/src/main/assets/acs-slim");
    return Files.readString(assets.resolve(SlimBuildFiles.INIT_SCRIPT), StandardCharsets.UTF_8);
  }
}
