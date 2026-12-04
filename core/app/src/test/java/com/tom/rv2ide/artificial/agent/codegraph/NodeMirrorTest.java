/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.artificial.agent.codegraph;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * NodeMirror 的 deb 名解析。
 *
 * <p>解析错了不报错，只是「已装跳过」判据失效：`nodejs-lts_24.23.0_aarch64.deb`
 * 若解出 `nodejs-lts_24`，dpkg 清单永远查不到，镜像每次都重复装 50MB 的 node。
 * 这纯字符串逻辑，真机跑不出来，JVM 单测钉住。
 */
public class NodeMirrorTest {

  @Test
  public void debNameStripsVersionArchAndExt() {
    assertEquals("nodejs-lts", NodeMirror.debName("nodejs-lts_24.23.0_aarch64.deb"));
    assertEquals("nodejs", NodeMirror.debName("nodejs_26.14.0_aarch64.deb"));
    assertEquals("libicu", NodeMirror.debName("libicu_79.1_aarch64.deb"));
    // npm 是 all 架构：不带 aarch64 段，同样只取第一段。
    assertEquals("npm", NodeMirror.debName("npm_12.2.3_all.deb"));
  }

  @Test
  public void debNameToleratesExtraSegments() {
    // 将来若出现 openjdk-25_25.0.5.1_aarch64.deb 这类带修订的，第一段仍是包名。
    assertEquals("openjdk-25", NodeMirror.debName("openjdk-25_25.0.5.1_aarch64.deb"));
  }

  @Test
  public void debNameLibcxxMapsToDpkgName() {
    // Gitee 资产名用 libcxx（++ 会被上传接口破坏），但 deb 内 Package 名是 libc++，
    // debName 的 marker 用于默认 installedCheck 查 dpkg 清单，必须映射到 libc++。
    // 见 NodeMirror.PACKAGES 里 libcxx 条目的 KDoc。
    assertEquals("libcxx", NodeMirror.debName("libcxx_30_aarch64.deb"));
  }
}
