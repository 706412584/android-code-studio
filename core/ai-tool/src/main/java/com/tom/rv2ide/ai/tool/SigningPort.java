/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.tool;

import java.util.Collections;
import java.util.List;

/**
 * 签名管理端口：把 IDE 的签名管理器（密钥库列表、生成、应用）暴露给 AI 工具层。
 *
 * <p>ai-tool 模块是纯 JVM、零 Android 依赖的，不能引用 app 层的 SigningManager；这里只定义
 * 纯数据的 {@link Key} / {@link Library}，由 app 层的适配器完成转换。
 *
 * <p><b>密码不经过这里</b>：端口的入参和返回值里都没有密码。生成密钥库时由实现随机生成密码并
 * 保存（构建时直接取用），用户要备份到别处用时在 IDE 的签名管理里查看。这样发布密钥的密码
 * 既不会出现在工具参数和结果里，也不会进入对话记录或发给模型服务商。
 */
public interface SigningPort {

  /**
   * 列出签名管理器里的全部密钥库，以及全局「当前签名」和某个工程的单独指定。
   *
   * @param projectPath 要查看的工程根目录；空串表示不关心工程级的指定
   * @throws Failure 读取失败；文案给用户看
   */
  Library list(String projectPath) throws Failure;

  /**
   * 生成一个新的密钥库。密码由实现随机生成。
   *
   * <p>与 IDE 界面的行为一致：此前全局没有应用任何签名时，新生成的这个直接成为全局当前签名。
   *
   * @return 结果里带着新条目，以及它是否因此成为当前签名
   * @throws Failure 失败（名称重复、JDK 里没有 keytool、keytool 报错等）；文案给用户看
   */
  Outcome generate(GenerateRequest request) throws Failure;

  /**
   * 设置签名：把 {@code keyId} 这个密钥库设为签名；{@code keyId} 为空串表示取消。
   *
   * @param keyId 密钥库 id；空串表示取消应用
   * @param projectPath 空串＝全局当前签名；否则是工程根目录，只对这个工程生效
   * @throws Failure 密钥库不存在或写入失败；文案给用户看
   */
  Outcome apply(String keyId, String projectPath) throws Failure;

  /**
   * 取当前签名的材料，供 apk_resign / apk_build 用它重签改过的包。
   *
   * <p>工程单独指定的签名优先，其次是全局「当前签名」；都没有时抛 {@link Failure}。
   *
   * <p><b>密码仍然不经过接口</b>：实现方把密码写进应用私有目录下的临时文件，
   * 只把文件路径交给调用方（apksigner 支持 `--ks-pass file:`），工具用完负责删除。
   *
   * @param projectPath 工程根目录；空串表示只看全局签名
   * @throws Failure 没有可用签名或读取失败；文案给用户看
   */
  ResignMaterial resignMaterial(String projectPath) throws Failure;

  /** 一次操作失败；{@link #getUserMessage()} 是已按当前语言取好的文案。 */
  final class Failure extends Exception {
    private final String userMessage;

    public Failure(String userMessage) {
      super(userMessage);
      this.userMessage = userMessage == null ? "" : userMessage;
    }

    public String getUserMessage() {
      return userMessage;
    }
  }

  /**
   * 重签材料：密钥库与别名的路径信息，加上两个只含密码的临时文件。
   *
   * <p>密码文件由 {@link SigningPort#resignMaterial} 的实现创建，调用方用完必须
   * {@link #deleteTempFiles()}；文件内容只是密码本身（apksigner 的 `file:` 参数格式）。
   */
  final class ResignMaterial {
    private final String keystoreFile;
    private final String alias;
    private final String storePasswordFile;
    private final String keyPasswordFile;

    public ResignMaterial(
        String keystoreFile, String alias, String storePasswordFile, String keyPasswordFile) {
      this.keystoreFile = keystoreFile == null ? "" : keystoreFile;
      this.alias = alias == null ? "" : alias;
      this.storePasswordFile = storePasswordFile == null ? "" : storePasswordFile;
      this.keyPasswordFile = keyPasswordFile == null ? "" : keyPasswordFile;
    }

    public String getKeystoreFile() {
      return keystoreFile;
    }

    public String getAlias() {
      return alias;
    }

    public String getStorePasswordFile() {
      return storePasswordFile;
    }

    public String getKeyPasswordFile() {
      return keyPasswordFile;
    }

    /** 删除临时密码文件；调用方在签名结束后（无论成败）调用。 */
    public void deleteTempFiles() {
      deleteQuietly(storePasswordFile);
      if (!keyPasswordFile.equals(storePasswordFile)) {
        deleteQuietly(keyPasswordFile);
      }
    }

    private static void deleteQuietly(String path) {
      if (path == null || path.isEmpty()) {
        return;
      }
      //noinspection ResultOfMethodCallIgnored
      new java.io.File(path).delete();
    }
  }

  /** 生成请求；除有效期与格式外都是可空字符串。 */
  final class GenerateRequest {
    private final String name;
    private final String alias;
    private final int validityYears;
    private final String commonName;
    private final String organization;
    private final String country;

    /** 密钥库格式：空串 / "pkcs12"（默认）、"jks" 或 "bks"。 */
    private final String storeType;

    public GenerateRequest(
        String name,
        String alias,
        int validityYears,
        String commonName,
        String organization,
        String country,
        String storeType) {
      this.name = name == null ? "" : name;
      this.alias = alias == null ? "" : alias;
      this.validityYears = validityYears;
      this.commonName = commonName == null ? "" : commonName;
      this.organization = organization == null ? "" : organization;
      this.country = country == null ? "" : country;
      this.storeType = storeType == null ? "" : storeType;
    }

    public String getName() {
      return name;
    }

    public String getAlias() {
      return alias;
    }

    public int getValidityYears() {
      return validityYears;
    }

    public String getCommonName() {
      return commonName;
    }

    public String getOrganization() {
      return organization;
    }

    public String getCountry() {
      return country;
    }

    public String getStoreType() {
      return storeType;
    }
  }

  /** 签名管理器里的一个密钥库。证书指纹和有效期读不到时为空串。 */
  final class Key {
    private final String id;
    private final String name;
    private final String alias;
    private final String storeType;
    private final String sha1;
    private final String validUntil;
    private final String file;

    public Key(
        String id,
        String name,
        String alias,
        String storeType,
        String sha1,
        String validUntil,
        String file) {
      this.id = id == null ? "" : id;
      this.name = name == null ? "" : name;
      this.alias = alias == null ? "" : alias;
      this.storeType = storeType == null ? "" : storeType;
      this.sha1 = sha1 == null ? "" : sha1;
      this.validUntil = validUntil == null ? "" : validUntil;
      this.file = file == null ? "" : file;
    }

    public String getId() {
      return id;
    }

    public String getName() {
      return name;
    }

    public String getAlias() {
      return alias;
    }

    public String getStoreType() {
      return storeType;
    }

    /** 证书的 SHA-1 指纹（冒号分隔的大写十六进制，与 keytool / apksigner 一致）。 */
    public String getSha1() {
      return sha1;
    }

    /** 证书到期日（yyyy-MM-dd）。 */
    public String getValidUntil() {
      return validUntil;
    }

    public String getFile() {
      return file;
    }
  }

  /** 全部密钥库和两层选择。 */
  final class Library {
    /** 工程没有单独指定。 */
    public static final String INHERIT = "";

    /** 工程单独指定了「不签名」。 */
    public static final String NONE = "none";

    private final List<Key> keys;
    private final String activeId; // 全局当前签名的 id；空串表示未应用
    private final String projectPath; // list 时传入的工程；空串表示没查
    private final String projectChoice; // INHERIT / NONE / 密钥库 id

    public Library(List<Key> keys, String activeId, String projectPath, String projectChoice) {
      this.keys = keys == null ? Collections.<Key>emptyList() : Collections.unmodifiableList(keys);
      this.activeId = activeId == null ? "" : activeId;
      this.projectPath = projectPath == null ? "" : projectPath;
      this.projectChoice = projectChoice == null ? "" : projectChoice;
    }

    public List<Key> getKeys() {
      return keys;
    }

    public String getActiveId() {
      return activeId;
    }

    public String getProjectPath() {
      return projectPath;
    }

    public String getProjectChoice() {
      return projectChoice;
    }
  }

  /** generate / apply 的结果：涉及哪个密钥库、是否成了签名、作用范围。 */
  final class Outcome {
    private final Key key; // 取消应用时为 null
    private final boolean applied;
    private final boolean forProject;

    private Outcome(Key key, boolean applied, boolean forProject) {
      this.key = key;
      this.applied = applied;
      this.forProject = forProject;
    }

    public static Outcome applied(Key key, boolean forProject) {
      return new Outcome(key, true, forProject);
    }

    public static Outcome unapplied(boolean forProject) {
      return new Outcome(null, false, forProject);
    }

    public static Outcome generated(Key key, boolean becameActive) {
      return new Outcome(key, becameActive, false);
    }

    /** 涉及的密钥库；取消应用时为 null。 */
    public Key getKey() {
      return key;
    }

    /** 现在是不是签名（全局当前签名，或工程的单独指定）。 */
    public boolean isApplied() {
      return applied;
    }

    /** 作用范围是单个工程而不是全局。 */
    public boolean isForProject() {
      return forProject;
    }
  }
}
