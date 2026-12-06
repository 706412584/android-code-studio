/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.artificial.agent;

import android.content.Context;
import com.tom.rv2ide.ai.tool.mcu.EspStubLoader;
import com.tom.rv2ide.ai.tool.mcu.McuBackupTool;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * [McuBackupTool.StubImageProvider] 的 assets 实现：读 mcu-stubs/&lt;chip&gt;-stub.json。
 *
 * <p>stub 来自 esptool 5.x（GPL v2+，仓库已整体 GPLv3 兼容；json 里
 * text/data 是 base64 段、entry/text_start 是地址）。首次访问时缓存。
 */
public final class McuStubAssets implements McuBackupTool.StubImageProvider {

  private final Context context;
  private final java.util.Map<String, EspStubLoader.StubImage> cache = new java.util.HashMap<>();

  public McuStubAssets(Context context) {
    this.context = context.getApplicationContext();
  }

  @Override
  public EspStubLoader.StubImage stubFor(String chip) throws IOException {
    synchronized (cache) {
      EspStubLoader.StubImage cached = cache.get(chip);
      if (cached != null) return cached;
    }
    try (InputStream in = context.getAssets().open("mcu-stubs/" + chip + "-stub.json")) {
      java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
      byte[] chunk = new byte[4096];
      int n;
      while ((n = in.read(chunk)) > 0) {
        buffer.write(chunk, 0, n);
      }
      String json = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
      EspStubLoader.StubImage image = McuBackupTool.parseStubJson(json);
      synchronized (cache) {
        cache.put(chip, image);
      }
      return image;
    }
  }
}
