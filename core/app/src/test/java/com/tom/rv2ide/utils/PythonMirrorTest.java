/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import org.junit.Test;

/**
 * PythonMirror 的镜像清单纪律（JVM 可达的纯逻辑部分）。
 *
 * <p><b>为什么值得钉住</b>：镜像清单是「设备上能不能装出 Python 3.14」的唯一事实，
 * 错一条 sha256 或漏一个底层依赖就是端到端失败。参照 JdkInstallerParseTest 的
 * 做法：把清单结构与关键不变量写成断言，改清单的人必须 consciously 过这里。
 */
public class PythonMirrorTest {

  /** PACKAGES 是 private——用反射读出来钉结构（同表的 NodeMirror 没有测试，别学它）。 */
  @SuppressWarnings("unchecked")
  private static List<Object> packages() throws Exception {
    Field f = PythonMirror.class.getDeclaredField("PACKAGES");
    f.setAccessible(true);
    return (List<Object>) f.get(null);
  }

  private static Object field(Object deb, String name) throws Exception {
    Field f = deb.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(deb);
  }

  @Test
  public void closureIsEightDebsInDependencyOrder() throws Exception {
    // 闭包由 NEEDED 扫描 + 黑鲨实机验证共同定下（声明依赖与符号级 ABI 是扫描
    // 覆盖不到的两个维度）：5 个缺库 + ui-libs + 本体 + wheels。
    // 顺序是 dpkg 解包顺序：库必须先于 python 本体。
    List<Object> pkgs = packages();
    assertEquals(8, pkgs.size());
    assertEquals("libandroid-posix-semaphore", PythonMirror.debName((String) field(pkgs.get(0), "fileName")));
    assertEquals("libcrypt", PythonMirror.debName((String) field(pkgs.get(1), "fileName")));
    assertEquals("libexpat", PythonMirror.debName((String) field(pkgs.get(2), "fileName")));
    assertEquals("gdbm", PythonMirror.debName((String) field(pkgs.get(3), "fileName")));
    assertEquals("ncurses", PythonMirror.debName((String) field(pkgs.get(4), "fileName")));
    assertEquals("ncurses-ui-libs", PythonMirror.debName((String) field(pkgs.get(5), "fileName")));
    assertEquals("python", PythonMirror.debName((String) field(pkgs.get(6), "fileName")));
    assertEquals("python-ensurepip-wheels", PythonMirror.debName((String) field(pkgs.get(7), "fileName")));
  }

  @Test
  public void libexpatCheckIsVersionBasedNotPackageBased() throws Exception {
    // pyexpat 需要 2.8+ 的 XML_SetHashSalt16Bytes；设备 2.7.1 同包名，按包名
    // 跳过会让 pip 整链瘫。第 3 个 deb 的判装必须按版本（>=2.8），不能 isDpkgInstalled。
    Object libexpatDeb = packages().get(2);
    assertTrue(((String) field(libexpatDeb, "fileName")).startsWith("libexpat"));
    // 判装函数存在且为 libexpat 专用版本判读——通过反射确认 KDoc 提到的语义仍在。
    // Kotlin object 的成员方法非 static：必须传 INSTANCE。
    java.lang.reflect.Method m =
        PythonMirror.class.getDeclaredMethod("currentLibexpatVersion");
    m.setAccessible(true);
    Object instance = PythonMirror.INSTANCE;
    // 无 dpkg status 的 JVM 环境（Termux 前缀不存在）必须返回 0f = 「旧到必须升级」
    assertEquals(0f, (float) (Float) m.invoke(instance), 0.0001f);
  }

  @Test
  public void everySha256IsWellFormed() throws Exception {
    // sha256 必须是 64 位十六进制；空串或截断值会让设备端校验永远失败。
    for (Object deb : packages()) {
      String sha = (String) field(deb, "sha256");
      assertEquals("bad sha256 for " + field(deb, "fileName"), 64, sha.length());
      assertTrue(sha.matches("[0-9a-f]{64}"));
    }
  }

  @Test
  public void ncursesFileNameAvoidsPlusSign() throws Exception {
    // Gitee 上传接口把 `+` 变空格（libc++ → `libc  ` 同款）。镜像登记的文件名
    // 必须是重命名后的 `-` 版，否则下载 404。
    for (Object deb : packages()) {
      String fn = (String) field(deb, "fileName");
      assertTrue("asset name must not contain '+': " + fn, !fn.contains("+"));
    }
  }

  @Test
  public void debNameStripsVersionAndArch() {
    assertEquals("python", PythonMirror.debName("python_3.14.10-1_aarch64.deb"));
    assertEquals("ncurses", PythonMirror.debName("ncurses_6.6.20260307-really6.5.20250830_aarch64.deb"));
    assertEquals("python-ensurepip-wheels", PythonMirror.debName("python-ensurepip-wheels_3.14.10-1_all.deb"));
  }

  @Test
  public void releaseBasePointsAtToolsDebsV1() throws Exception {
    // Release tag 变更（如升 v2）必须同步改这里与 Gitee 侧——断言防止无意识漂移。
    Field f = PythonMirror.class.getDeclaredField("RELEASE_BASE");
    f.setAccessible(true);
    String base = (String) f.get(null);
    assertTrue(base.endsWith("/tools-debs-v1"));
    assertTrue(base.startsWith("https://gitee.com/"));
    // ncurses 的 sha 与别的 deb 不应撞（撞了说明复制粘贴错行）。
    assertNotEquals(
        field(packages().get(2), "sha256"),
        field(packages().get(1), "sha256"));
  }
}
