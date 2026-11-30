package com.tom.rv2ide.templates;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.tom.rv2ide.services.builder.SlimBuildFiles;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SlimTemplateExportTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void writesTheSameFilesThatShipInTheApk() throws IOException {
    File projectDir = temp.newFolder("project");
    Path assets = assets();

    SlimTemplateExport.write(projectDir, name -> open(assets.resolve(name)));

    assertEquals(3, SlimBuildFiles.EXPORT_PATHS.size());
    for (Map.Entry<String, String> entry : SlimBuildFiles.EXPORT_PATHS.entrySet()) {
      File exported = new File(projectDir, entry.getValue());
      assertTrue("导出后应存在：" + entry.getValue(), exported.isFile());
      assertEquals(
          "导出的文件应与资产一致：" + entry.getKey(),
          Files.readString(assets.resolve(entry.getKey())),
          Files.readString(exported.toPath()));
    }
  }

  @Test
  public void exportedRulesDocumentTheCommandLineUsage() throws IOException {
    File projectDir = temp.newFolder("project");
    SlimTemplateExport.write(projectDir, name -> open(assets().resolve(name)));

    String rules =
        Files.readString(
            new File(projectDir, SlimBuildFiles.EXPORT_PATHS.get(SlimBuildFiles.PROJECT_RULES))
                .toPath());
    assertTrue(rules.contains("--init-script gradle/acs-slim.init.gradle"));
    assertTrue(rules.contains("-Pacs.slim.mode=shrink"));
    assertTrue(rules.contains("-Pacs.slim.mode=obfuscate"));
  }

  private static InputStream open(Path file) {
    try {
      return new FileInputStream(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path assets() {
    return Files.isDirectory(Path.of("src/main/assets/acs-slim"))
        ? Path.of("src/main/assets/acs-slim")
        : Path.of("core/app/src/main/assets/acs-slim");
  }
}
