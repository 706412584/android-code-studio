/*
 * This file is part of AndroidCodeStudio.
 *
 * AndroidCodeStudio is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidCodeStudio is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/**
 * 多套提示词方案的行为：旧键兼容、副本隔离、删除回退。
 *
 * <p>用内存 {@link FakePrefs} 替代 Android 偏好，因此这些用例与设备无关，跑在 JVM 上。
 * 重点是**方案之间不能串数据**——切换后下一条消息用的提示词完全由当前方案的键决定，
 * 一旦键前缀判断出错，用户会看到「切了模板但内容没变」或「改一个方案影响另一个」。
 */
public class PrefsPromptTemplateStoreTest {

  @Test
  public void legacyKeysBelongToTheDefaultProfile() {
    FakePrefs prefs = new FakePrefs();
    prefs.edit().putString("tpl_systemPrompt", "legacy").apply();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);

    assertEquals(PrefsPromptTemplateStore.DEFAULT_PROFILE_ID, store.activeProfileId());
    assertEquals("legacy", store.read("systemPrompt"));
    assertEquals("legacy", store.readAll().get("systemPrompt"));

    store.write("notes", "custom notes");
    assertEquals("custom notes", prefs.getString("tpl_notes", null));
    assertTrue(store.isCustomized("notes"));

    // 写空等于恢复默认：键被移除，避免「已自定义但内容为空」的矛盾状态。
    store.write("notes", "   ");
    assertNull(store.read("notes"));
    assertFalse(store.isCustomized("notes"));
  }

  @Test
  public void createProfileCopiesCurrentThenStaysIsolated() {
    FakePrefs prefs = new FakePrefs();
    prefs.edit().putString("tpl_systemPrompt", "base").apply();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);

    String id = store.createProfile("变体");
    assertEquals(id, store.activeProfileId());
    assertEquals("变体", store.profileName(id));
    assertEquals("base", store.read("systemPrompt"));
    assertEquals("base", prefs.getString("tpl_" + id + ":systemPrompt", null));

    store.write("systemPrompt", "variant");
    assertEquals("variant", store.read("systemPrompt"));
    // 副本与默认方案互不影响。
    assertEquals("base", prefs.getString("tpl_systemPrompt", null));
    // 方案元数据不算模板。
    assertEquals(1, store.readAll().size());

    store.setActiveProfile(PrefsPromptTemplateStore.DEFAULT_PROFILE_ID);
    assertEquals("base", store.read("systemPrompt"));
    // 方案元数据不能落进模板键空间，否则会被 readAll 当成一个模板。
    assertFalse(prefs.contains("tpl_profile_ids"));
  }

  @Test
  public void readAllIgnoresOtherProfilesAndMetadata() {
    FakePrefs prefs = new FakePrefs();
    prefs.edit().putString("tpl_notes", "default notes").apply();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);

    String id = store.createProfile("A");
    store.write("notes", "A notes");
    store.write("guidance", "A guidance");

    assertEquals(2, store.readAll().size());
    assertEquals("A notes", store.readAll().get("notes"));
    // 默认方案只看到自己的条目。
    store.setActiveProfile(PrefsPromptTemplateStore.DEFAULT_PROFILE_ID);
    assertEquals(1, store.readAll().size());
    assertEquals("default notes", store.readAll().get("notes"));

    // 直接写一个「像方案键」的旧键也不会被默认方案误读。
    prefs.edit().putString("tpl_ghost:notes", "ghost").apply();
    assertEquals(1, store.readAll().size());
    store.setActiveProfile(id);
    assertEquals("A notes", store.readAll().get("notes"));
  }

  @Test
  public void deletingTheActiveProfileFallsBackToDefault() {
    FakePrefs prefs = new FakePrefs();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);
    String id = store.createProfile("临时");
    store.write("notes", "x");

    assertTrue(store.deleteProfile(id));
    assertEquals(PrefsPromptTemplateStore.DEFAULT_PROFILE_ID, store.activeProfileId());
    assertNull(store.read("notes"));
    assertFalse(store.profileIds().contains(id));
    assertNull(store.profileName(id));
    assertFalse(prefs.contains("tpl_" + id + ":notes"));

    // 默认方案是回退终点，不能删除。
    assertFalse(store.deleteProfile(PrefsPromptTemplateStore.DEFAULT_PROFILE_ID));
    // 未知方案不报错，也不影响现状。
    assertFalse(store.deleteProfile("ghost"));
  }

  @Test
  public void renameRequiresAnExistingNamedProfileAndANonBlankName() {
    FakePrefs prefs = new FakePrefs();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);
    String id = store.createProfile("旧名");

    assertTrue(store.renameProfile(id, "  发布  "));
    assertEquals("发布", store.profileName(id));
    assertFalse(store.renameProfile(id, "   "));
    assertEquals("发布", store.profileName(id));
    assertFalse(store.renameProfile(PrefsPromptTemplateStore.DEFAULT_PROFILE_ID, "x"));
    assertFalse(store.renameProfile("ghost", "x"));
  }

  @Test
  public void profileIdsAreNotReusedAfterDeletion() {
    FakePrefs prefs = new FakePrefs();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);

    String first = store.createProfile("A");
    store.deleteProfile(first);
    String second = store.createProfile("B");

    assertNotEquals(first, second);
    assertEquals(1, store.profileIds().size());
  }

  @Test
  public void switchingToAnUnknownProfileIsIgnored() {
    FakePrefs prefs = new FakePrefs();
    PrefsPromptTemplateStore store = new PrefsPromptTemplateStore(prefs);
    String id = store.createProfile("A");

    store.setActiveProfile("ghost");

    assertEquals(id, store.activeProfileId());
  }

  @org.junit.Test
  public void workStyleAndScopePersistIndependentlyWithoutChangingTemplates() {
    FakePrefs prefs = new FakePrefs();
    PrefsPromptTemplateStore templates = new PrefsPromptTemplateStore(prefs);
    String profile = templates.createProfile("保留的方案");
    templates.write(com.tom.rv2ide.ai.agent.prompt.PromptTemplates.SYSTEM_PROMPT, "用户模板");
    PrefsChatModeStore modes = new PrefsChatModeStore(prefs);
    assertEquals(com.tom.rv2ide.ai.agent.prompt.WorkStyle.GENERAL, modes.getWorkStyle());
    modes.set(com.tom.rv2ide.ai.agent.prompt.ChatMode.PLAN);
    modes.setWorkStyle(com.tom.rv2ide.ai.agent.prompt.WorkStyle.DEBUG);
    com.tom.rv2ide.ai.agent.prompt.RunConfiguration sent = modes.snapshot();
    modes.setWorkStyle(com.tom.rv2ide.ai.agent.prompt.WorkStyle.LEARN);
    assertEquals(com.tom.rv2ide.ai.agent.prompt.ChatMode.PLAN, modes.get());
    assertEquals(com.tom.rv2ide.ai.agent.prompt.WorkStyle.DEBUG, sent.getWorkStyle());
    assertEquals(modes.snapshot(), new PrefsChatModeStore(prefs).snapshot());
    assertEquals(profile, templates.activeProfileId());
    assertEquals("用户模板", templates.read(com.tom.rv2ide.ai.agent.prompt.PromptTemplates.SYSTEM_PROMPT));
  }

  /** 内存版 SharedPreferences：只实现本类用到的查询与编辑语义。 */
  private static final class FakePrefs implements SharedPreferences {

    private final Map<String, Object> values = new HashMap<>();

    @Override
    public Map<String, ?> getAll() {
      return new HashMap<>(values);
    }

    @Override
    public String getString(String key, String defValue) {
      Object value = values.get(key);
      return value instanceof String ? (String) value : defValue;
    }

    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
      Object value = values.get(key);
      if (!(value instanceof Set)) {
        return defValues;
      }
      @SuppressWarnings("unchecked")
      Set<String> result = (Set<String>) value;
      return result;
    }

    @Override
    public int getInt(String key, int defValue) {
      Object value = values.get(key);
      return value instanceof Integer ? (Integer) value : defValue;
    }

    @Override
    public long getLong(String key, long defValue) {
      Object value = values.get(key);
      return value instanceof Long ? (Long) value : defValue;
    }

    @Override
    public float getFloat(String key, float defValue) {
      Object value = values.get(key);
      return value instanceof Float ? (Float) value : defValue;
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
      Object value = values.get(key);
      return value instanceof Boolean ? (Boolean) value : defValue;
    }

    @Override
    public boolean contains(String key) {
      return values.containsKey(key);
    }

    @Override
    public Editor edit() {
      return new FakeEditor();
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(
        OnSharedPreferenceChangeListener listener) {
      // 单测不关心变更回调。
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(
        OnSharedPreferenceChangeListener listener) {
      // 单测不关心变更回调。
    }

    private final class FakeEditor implements Editor {

      private final Map<String, Object> puts = new HashMap<>();
      private final Set<String> removes = new HashSet<>();
      private boolean clear;

      @Override
      public Editor putString(String key, String value) {
        puts.put(key, value);
        return this;
      }

      @Override
      public Editor putStringSet(String key, Set<String> values) {
        puts.put(key, values == null ? null : new HashSet<>(values));
        return this;
      }

      @Override
      public Editor putInt(String key, int value) {
        puts.put(key, value);
        return this;
      }

      @Override
      public Editor putLong(String key, long value) {
        puts.put(key, value);
        return this;
      }

      @Override
      public Editor putFloat(String key, float value) {
        puts.put(key, value);
        return this;
      }

      @Override
      public Editor putBoolean(String key, boolean value) {
        puts.put(key, value);
        return this;
      }

      @Override
      public Editor remove(String key) {
        removes.add(key);
        return this;
      }

      @Override
      public Editor clear() {
        clear = true;
        return this;
      }

      @Override
      public boolean commit() {
        apply();
        return true;
      }

      @Override
      public void apply() {
        if (clear) {
          values.clear();
        }
        for (String key : removes) {
          values.remove(key);
        }
        for (Map.Entry<String, Object> entry : puts.entrySet()) {
          if (entry.getValue() == null) {
            values.remove(entry.getKey());
          } else {
            values.put(entry.getKey(), entry.getValue());
          }
        }
        puts.clear();
        removes.clear();
        clear = false;
      }
    }
  }
}
