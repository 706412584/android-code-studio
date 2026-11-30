package com.tom.rv2ide.templates.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public class NoActivityTemplateTest {

  private static final Path APP =
      Files.isDirectory(Path.of("src/main/assets/NoActivity")) ? Path.of(".") : Path.of("core/app");

  // 模板入口需要 Android Context；JVM 锁定依赖配置和真实资源，完整生成由实机覆盖。
  @Test
  public void doesNotAddUiDependenciesOrCatalogEntries() throws IOException {
    String source = templateSource();
    assertFalse("空模板不应预装 UI 运行库", source.contains("addDependency("));
    for (String dependency : new String[] {
        "ANDROIDX_CORE", "ANDROIDX_APPCOMPAT", "GOOGLE_MATERIAL", "ANDROIDX_CONSTRAINTLAYOUT",
        "androidx-core", "androidx-appcompat", "constraintlayout", "coreKtx"
    }) {
      assertFalse("不应残留 UI 依赖或版本目录项：" + dependency, source.contains(dependency));
    }
  }

  @Test
  public void doesNotEnableViewBindingOrCreateLayoutDirectory() throws IOException {
    String source = templateSource();
    assertFalse(source.contains("BuildFeature.VIEW_BINDING"));
    assertTrue(source.contains("hasLayout = false"));
  }

  @Test
  public void keepsKotlinSupportWithoutForcingItOnJava() throws IOException {
    String source = templateSource();
    assertTrue(source.contains("if (options.languageType == LanguageType.KOTLIN)"));
    assertTrue(source.contains("id(\"org.jetbrains.kotlin.android\")"));
    assertTrue(source.contains("libs.plugins.kotlin.android"));
    assertTrue(source.contains("enableKotlinOptions(false)"));
    assertFalse("不能为了空包体积禁用 Kotlin 标准库", source.contains("kotlin.stdlib.default.dependency"));
  }

  @Test
  public void dayAndNightThemesUseOnlySystemParents() throws Exception {
    assertSystemTheme("values", "android:style/Theme.Material.Light.NoActionBar");
    assertSystemTheme("values-night", "android:style/Theme.Material.NoActionBar");
  }

  @Test
  public void loggerInjectionProvidesItsOwnKotlinRuntime() throws IOException {
    String source = Files.readString(
        APP.resolve("src/main/java/com/tom/rv2ide/services/builder/GradleBuildService.kt"),
        StandardCharsets.UTF_8);
    assertTrue("本地日志 AAR 必须自带 Kotlin 运行依赖，不能靠模板的 UI 库间接提供",
        source.contains("runtimeOnly 'org.jetbrains.kotlin:kotlin-stdlib:2.1.0'"));
    for (String plugin : new String[] {
        "org.jetbrains.kotlin.android", "org.jetbrains.kotlin.multiplatform", "com.android.built-in-kotlin"
    }) {
      assertTrue("Kotlin 工程应保留插件管理的标准库版本：" + plugin,
          source.contains("!project.plugins.hasPlugin('" + plugin + "')"));
    }
  }

  private static String templateSource() throws IOException {
    return Files.readString(
        APP.resolve("src/main/java/com/tom/rv2ide/templates/android/NoActivity.kt"),
        StandardCharsets.UTF_8);
  }

  private static void assertSystemTheme(String directory, String parent) throws Exception {
    Path path = APP.resolve("src/main/assets/NoActivity/resources/" + directory + "/themes.xml");
    NodeList styles =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path.toFile())
            .getElementsByTagName("style");
    assertEquals(2, styles.getLength());
    Element base = (Element) styles.item(0);
    assertEquals("Base.AppTheme", base.getAttribute("name"));
    assertEquals(parent, base.getAttribute("parent"));
    Element app = (Element) styles.item(1);
    assertEquals("AppTheme", app.getAttribute("name"));
    assertEquals("Base.AppTheme", app.getAttribute("parent"));
  }
}
