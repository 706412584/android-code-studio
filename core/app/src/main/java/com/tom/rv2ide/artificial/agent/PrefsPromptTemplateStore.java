/*
 * This file is part of AndroidCodeStudio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent;

import android.content.Context;
import android.content.SharedPreferences;
import com.tom.rv2ide.ai.agent.prompt.PromptTemplateStore;
import com.tom.rv2ide.ai.agent.prompt.PromptTemplates;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 用偏好设置实现 {@link PromptTemplateStore}，并支持**多套模板方案**。
 *
 * <p>每套方案是「一组自定义模板」的命名集合：方案内每个模板一个键，而不是把所有模板塞进
 * 一个 JSON——模板文本较长且含换行，JSON 序列化会引入转义问题；分开存也让用户能通过偏好
 * 文件单独检查某个模板。
 *
 * <p><b>默认方案（{@link #DEFAULT_PROFILE_ID}）沿用旧键名</b> {@code tpl_<模板ID>}，
 * 因此升级前已有的自定义无需迁移即可继续使用。命名方案的键为
 * {@code tpl_<方案ID>:<模板ID>}；方案 ID 由本类生成，不含分隔符，所以默认方案的
 * 「键里带分隔符即属于其它方案」这一判断是可靠的。
 *
 * <p>读写都作用于**当前方案**（{@link #activeProfileId()}）。切换方案只是改一个偏好键，
 * 而 {@code AgentPromptBuilder} 在每次运行前才 resolve 模板，因此切换后下一条消息即生效，
 * 无需重启应用或重开会话。
 *
 * <p>键名不存在的模板即为「未自定义」，由 {@link PromptTemplateStore#resolve} 回退到默认。
 */
public final class PrefsPromptTemplateStore implements PromptTemplateStore {

  /** 验证用日志标签：{@code adb logcat -s ACSPrompt} 可见方案切换与主模板来源。 */
  private static final Logger log = LoggerFactory.getLogger("ACSPrompt");

  /** 默认方案：空串。使用不带方案段的旧键，兼容升级前的数据。 */
  public static final String DEFAULT_PROFILE_ID = "";

  private static final String PREFS_NAME = "ai_prompt_templates";

  /** 键前缀。加前缀是为了与方案元数据（profile_* / active_profile）共存而不冲突。 */
  private static final String KEY_PREFIX = "tpl_";

  /** 方案段分隔符。方案 ID 由本类生成（p1、p2…），不含此字符。 */
  private static final String PROFILE_SEPARATOR = ":";

  /** 命名方案 ID 列表，逗号分隔，保持创建顺序。 */
  private static final String KEY_PROFILE_IDS = "profile_ids";

  /** 方案名：{@code profile_name_<方案ID>}。 */
  private static final String PROFILE_NAME_PREFIX = "profile_name_";

  /** 下一个方案序号，避免删除后重建时 ID 复用。 */
  private static final String KEY_PROFILE_SEQ = "profile_seq";

  /** 当前选中的方案 ID；缺省表示默认方案。 */
  private static final String KEY_ACTIVE_PROFILE = "active_profile";

  private final SharedPreferences prefs;

  public PrefsPromptTemplateStore(Context context) {
    this(context.getApplicationContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
  }

  /** 直接注入偏好存储；JVM 单测用它绕开 Android Context。 */
  public PrefsPromptTemplateStore(SharedPreferences prefs) {
    this.prefs = prefs;
  }

  // ---- PromptTemplateStore（作用于当前方案） ----

  @Override
  public String read(String templateId) {
    if (templateId == null || templateId.isEmpty()) {
      return null;
    }
    return prefs.getString(keyFor(activeProfileId(), templateId), null);
  }

  @Override
  public void write(String templateId, String content) {
    if (templateId == null || templateId.isEmpty()) {
      return;
    }
    String key = keyFor(activeProfileId(), templateId);
    if (content == null || content.trim().isEmpty()) {
      // 写空等同于恢复默认：不留下「自定义为空」的中间态，
      // 否则 isCustomized 会返回 true 但 resolve 又走默认，UI 显示矛盾。
      prefs.edit().remove(key).apply();
      return;
    }
    prefs.edit().putString(key, content).apply();
  }

  @Override
  public void reset(String templateId) {
    if (templateId != null && !templateId.isEmpty()) {
      prefs.edit().remove(keyFor(activeProfileId(), templateId)).apply();
    }
  }

  /** 当前方案里被自定义的模板 ID → 内容。 */
  @Override
  public Map<String, String> readAll() {
    return rawEntries(activeProfileId());
  }

  /**
   * 解析模板并记录来源。
   *
   * <p>主模板（SYSTEM_PROMPT）每次运行用 INFO 记一行：方案、自定义/默认、字符数与内容哈希。
   * 切换方案或改完模板后，对比这一行即可确认「下一条消息是否真的用了新模板」。
   * 其余段落一次运行会解析十余个，用 DEBUG 避免刷屏。
   */
  @Override
  public String resolve(String templateId) {
    String custom = read(templateId);
    boolean customized = custom != null && !custom.trim().isEmpty();
    String resolved = PromptTemplateStore.super.resolve(templateId);
    String profile = describeProfile(activeProfileId());
    int length = resolved.length();
    if (PromptTemplates.SYSTEM_PROMPT.equals(templateId)) {
      log.info(
          "主模板 方案={} 来源={} {}字 hash={}",
          profile,
          customized ? "自定义" : "默认",
          length,
          Integer.toHexString(resolved.hashCode()));
    } else {
      log.debug(
          "模板 {} 方案={} 来源={} {}字",
          templateId,
          profile,
          customized ? "自定义" : "默认",
          length);
    }
    return resolved;
  }

  // ---- 方案管理 ----

  /** 当前方案 ID；记录指向已删除的方案时回退到默认方案。 */
  public String activeProfileId() {
    String id = prefs.getString(KEY_ACTIVE_PROFILE, DEFAULT_PROFILE_ID);
    if (id == null || id.isEmpty()) {
      return DEFAULT_PROFILE_ID;
    }
    return profileIds().contains(id) ? id : DEFAULT_PROFILE_ID;
  }

  /** 命名方案的 ID 列表（不含默认方案），按创建顺序。 */
  public List<String> profileIds() {
    String raw = prefs.getString(KEY_PROFILE_IDS, "");
    List<String> ids = new ArrayList<>();
    if (raw == null || raw.isEmpty()) {
      return ids;
    }
    for (String part : raw.split(",")) {
      String id = part.trim();
      if (!id.isEmpty() && !ids.contains(id)) {
        ids.add(id);
      }
    }
    return ids;
  }

  /** 方案名；默认方案返回 null（由界面取文案资源）。 */
  public String profileName(String profileId) {
    if (profileId == null || profileId.isEmpty()) {
      return null;
    }
    return prefs.getString(PROFILE_NAME_PREFIX + profileId, null);
  }

  /** 切换当前方案。未知 ID 会被忽略。 */
  public void setActiveProfile(String profileId) {
    String target = profileId == null ? DEFAULT_PROFILE_ID : profileId;
    if (!target.isEmpty() && !profileIds().contains(target)) {
      log.warn("切换方案被忽略：未知方案 {}", target);
      return;
    }
    String before = activeProfileId();
    prefs.edit().putString(KEY_ACTIVE_PROFILE, target).apply();
    log.info("切换方案 {} -> {}", describeProfile(before), describeProfile(target));
  }

  /**
   * 新建方案：以**当前方案**为副本（便于在现有自定义上改出变体），并设为当前方案。
   *
   * @return 新方案 ID
   */
  public String createProfile(String name) {
    String base = activeProfileId();
    List<String> ids = profileIds();

    int seq = prefs.getInt(KEY_PROFILE_SEQ, 1);
    String id;
    do {
      id = "p" + seq++;
    } while (ids.contains(id));

    String cleanName = name == null ? "" : name.trim();
    if (cleanName.isEmpty()) {
      cleanName = "模板 " + (ids.size() + 1);
    }

    Map<String, String> inherited = rawEntries(base);
    SharedPreferences.Editor editor = prefs.edit();
    ids.add(id);
    editor.putString(KEY_PROFILE_IDS, join(ids));
    editor.putInt(KEY_PROFILE_SEQ, seq);
    editor.putString(PROFILE_NAME_PREFIX + id, cleanName);
    for (Map.Entry<String, String> entry : inherited.entrySet()) {
      editor.putString(keyFor(id, entry.getKey()), entry.getValue());
    }
    editor.putString(KEY_ACTIVE_PROFILE, id);
    editor.apply();
    log.info(
        "新建方案 {} 复制自 {} 继承模板={}",
        describeProfile(id),
        describeProfile(base),
        inherited.size());
    return id;
  }

  /** 重命名命名方案；默认方案或空名字返回 false。 */
  public boolean renameProfile(String profileId, String name) {
    if (profileId == null
        || profileId.isEmpty()
        || name == null
        || name.trim().isEmpty()
        || !profileIds().contains(profileId)) {
      return false;
    }
    String before = profileName(profileId);
    prefs.edit().putString(PROFILE_NAME_PREFIX + profileId, name.trim()).apply();
    log.info("重命名方案 {} {} -> {}", profileId, before, name.trim());
    return true;
  }

  /**
   * 删除命名方案及其全部自定义模板；当前方案被删时回退到默认方案。
   *
   * <p>默认方案不能删除（它是旧数据的归属，也是回退终点）。
   */
  public boolean deleteProfile(String profileId) {
    if (profileId == null || profileId.isEmpty()) {
      return false;
    }
    List<String> ids = profileIds();
    if (!ids.remove(profileId)) {
      return false;
    }
    String activeBefore = activeProfileId();

    SharedPreferences.Editor editor = prefs.edit();
    editor.putString(KEY_PROFILE_IDS, join(ids));
    editor.remove(PROFILE_NAME_PREFIX + profileId);
    String prefix = KEY_PREFIX + profileId + PROFILE_SEPARATOR;
    for (String key : prefs.getAll().keySet()) {
      if (key.startsWith(prefix)) {
        editor.remove(key);
      }
    }
    if (profileId.equals(prefs.getString(KEY_ACTIVE_PROFILE, DEFAULT_PROFILE_ID))) {
      editor.remove(KEY_ACTIVE_PROFILE);
    }
    editor.apply();
    log.info(
        "删除方案 {}，删除前当前方案={}，现在={}",
        describeProfile(profileId),
        describeProfile(activeBefore),
        describeProfile(activeProfileId()));
    return true;
  }

  // ---- 内部 ----

  /** 日志里的方案展示：默认方案写「默认」，命名方案写 {@code id/名字}。 */
  private String describeProfile(String profileId) {
    if (profileId == null || profileId.isEmpty()) {
      return "默认";
    }
    String name = profileName(profileId);
    return name == null || name.isEmpty() ? profileId : profileId + "/" + name;
  }

  /** 某个方案下的全部自定义模板；profileId 为空表示默认方案。 */
  private Map<String, String> rawEntries(String profileId) {
    boolean isDefault = profileId == null || profileId.isEmpty();
    String prefix =
        KEY_PREFIX + (isDefault ? "" : profileId + PROFILE_SEPARATOR);
    Map<String, String> result = new HashMap<>();
    for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
      String key = entry.getKey();
      Object value = entry.getValue();
      if (!key.startsWith(prefix) || !(value instanceof String)) {
        continue;
      }
      String templateId = key.substring(prefix.length());
      // 默认方案的键不带方案段；带分隔符的属于其它方案，必须排除。
      if (isDefault && templateId.contains(PROFILE_SEPARATOR)) {
        continue;
      }
      result.put(templateId, (String) value);
    }
    return result;
  }

  private static String keyFor(String profileId, String templateId) {
    if (profileId == null || profileId.isEmpty()) {
      return KEY_PREFIX + templateId;
    }
    return KEY_PREFIX + profileId + PROFILE_SEPARATOR + templateId;
  }

  private static String join(List<String> ids) {
    StringBuilder sb = new StringBuilder();
    for (String id : ids) {
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(id);
    }
    return sb.toString();
  }
}
