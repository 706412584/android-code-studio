package com.tom.rv2ide.utils;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** 更新只允许使用本仓库公开发行的同版本、同架构、同渠道资产。 */
public final class UpdateSources {
  public static final String GITHUB_MANIFEST =
      "https://raw.githubusercontent.com/706412584/android-code-studio/refs/heads/dev/updater.json";
  public static final String CN_MANIFEST =
      "https://gitee.com/wu-yongchengsvip_admin/acs-mirror/raw/master/updater-cn.json";
  private static final String RAW_BASE =
      "https://raw.githubusercontent.com/706412584/android-code-studio/refs/heads/dev/";
  private static final String RELEASE_BASE =
      "https://github.com/706412584/android-code-studio/releases/download/v";
  private static final String CN_RELEASE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-cn-releases/releases/download/cn-v";
  private static final List<String> PROXIES =
      Arrays.asList("https://gh-proxy.com/", "https://ghproxy.net/");
  private static final List<String> ABIS =
      Arrays.asList("arm64-v8a", "armeabi-v7a", "x86_64", "x86");

  private UpdateSources() {}

  public static List<String> manifestCandidates(boolean cn) {
    List<String> urls = new ArrayList<>();
    if (cn) urls.add(CN_MANIFEST);
    urls.addAll(publicFileCandidates(GITHUB_MANIFEST));
    return Collections.unmodifiableList(urls);
  }

  public static List<String> publicFileCandidates(String original) {
    URI uri = requireHttps(original);
    boolean raw = "raw.githubusercontent.com".equals(uri.getHost())
        && uri.getPath().startsWith("/706412584/android-code-studio/refs/heads/dev/");
    boolean release = "github.com".equals(uri.getHost())
        && uri.getPath().startsWith("/706412584/android-code-studio/releases/download/");
    if (!raw && !release) throw new IllegalArgumentException("不是 ACS 公开发行地址");
    List<String> urls = new ArrayList<>();
    urls.add(original);
    if (raw) {
      urls.add("https://cdn.jsdelivr.net/gh/706412584/android-code-studio@dev/"
          + uri.getPath().substring("/706412584/android-code-studio/refs/heads/dev/".length()));
    }
    for (String proxy : PROXIES) urls.add(proxy + original);
    return Collections.unmodifiableList(urls);
  }

  private static URI requireHttps(String url) {
    try {
      URI uri = new URI(url);
      if (!"https".equals(uri.getScheme()) || uri.getHost() == null
          || uri.getRawUserInfo() != null || uri.getRawQuery() != null
          || uri.getRawFragment() != null || (uri.getPort() != -1 && uri.getPort() != 443)
          || !uri.normalize().equals(uri) || uri.getRawPath().contains("%")) {
        throw new IllegalArgumentException("更新地址必须是不带认证信息的 HTTPS 地址");
      }
      return uri;
    } catch (java.net.URISyntaxException e) {
      throw new IllegalArgumentException("更新地址格式无效", e);
    }
  }

  public static String githubApk(String version, String abi, boolean cn) {
    requireVersion(version);
    if (!ABIS.contains(abi)) throw new IllegalArgumentException("不支持的更新架构");
    return RELEASE_BASE + version + "/android-code-studio-" + abi
        + (cn ? "-cn-" : "-") + version + ".apk";
  }

  public static List<String> changelogCandidates(String version, boolean cn) {
    requireVersion(version);
    List<String> urls = new ArrayList<>();
    if (cn) {
      urls.add("https://gitee.com/wu-yongchengsvip_admin/acs-mirror/raw/master/whatsnew-cn/"
          + version + ".md");
    }
    urls.addAll(publicFileCandidates(RAW_BASE + "whatsnew/" + version + ".md"));
    return Collections.unmodifiableList(urls);
  }

  private static void requireVersion(String version) {
    if (version == null || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\+gh\\.r[0-9]+")) {
      throw new IllegalArgumentException("更新版本名无效");
    }
  }

  public static final class Source {
    public final List<String> parts;
    public final String sha256;

    public Source(List<String> parts, String sha256) {
      this.parts = Collections.unmodifiableList(new ArrayList<>(parts));
      this.sha256 = sha256;
    }
  }

  public static final class Target {
    public final String abi;
    public final int versionCode;
    public final String versionName;
    public final List<Source> sources;

    private Target(String abi, int code, String version, List<Source> sources) {
      this.abi = abi;
      this.versionCode = code;
      this.versionName = version;
      this.sources = Collections.unmodifiableList(sources);
    }
  }

  public static final class Manifest {
    public final int versionCode;
    public final String versionName;
    public final Map<String, Target> variants;
    public final List<String> changelogs;

    private Manifest(int code, String version, Map<String, Target> targets, boolean cn) {
      this.versionCode = code;
      this.versionName = version;
      this.variants = Collections.unmodifiableMap(targets);
      this.changelogs = changelogCandidates(version, cn);
    }
  }

  public static Manifest parse(String text, boolean cn, boolean fromGithub) throws IOException {
    try {
      JSONObject json = new JSONObject(text);
      int code = positiveVersionCode(json, "baseVersionCode");
      String version = json.getString("baseVersionName");
      requireVersion(version);
      JSONObject variants = json.getJSONObject("variants");
      String base = json.optString("baseUrl", "").replace("{versionName}", version);
      Map<String, Target> targets = new LinkedHashMap<>();
      for (String abi : ABIS) {
        JSONObject item = variants.optJSONObject(abi);
        if (item == null) continue;
        if (positiveVersionCode(item, "versionCode") != code || !version.equals(item.getString("versionName"))) {
          throw new IllegalArgumentException("清单的目标版本不一致");
        }
        String hash = item.optString("sha256", "").trim();
        if (!hash.isEmpty() && !hash.matches("(?i)[0-9a-f]{64}")) {
          throw new IllegalArgumentException("清单 SHA-256 无效");
        }
        List<Source> sources = new ArrayList<>();
        JSONArray parts = item.optJSONArray("parts");
        if (cn && !fromGithub) {
          if (parts == null || parts.length() == 0 || parts.length() > 8 || hash.isEmpty()) {
            throw new IllegalArgumentException("CN 分卷清单不完整");
          }
          List<String> partUrls = new ArrayList<>();
          for (int i = 0; i < parts.length(); i++) {
            String url = expand(parts.getString(i), base, version);
            String expected = CN_RELEASE_BASE + version + "/android-code-studio-" + abi
                + "-cn-" + version.replace('+', '-') + ".apk.part."
                + String.format(java.util.Locale.ROOT, "%02d", i);
            requireHttps(url);
            if (!expected.equals(url)) throw new IllegalArgumentException("CN 分卷地址或顺序无效");
            partUrls.add(url);
          }
          sources.add(new Source(partUrls, hash));
        } else {
          String declared = expand(item.getString("apkUrl"), base, version);
          if (!githubApk(version, abi, false).equals(declared)
              || (parts != null && parts.length() > 0)) {
            throw new IllegalArgumentException("清单不是本仓库的常规发行资产");
          }
        }
        // GitHub 常规清单只提供 CN 的版本元数据，不能把常规 APK 摘要用于 CN 包。
        String githubHash = (!cn || !fromGithub) && !hash.isEmpty() ? hash : null;
        for (String url : publicFileCandidates(githubApk(version, abi, cn))) {
          sources.add(new Source(Collections.singletonList(url), githubHash));
        }
        targets.put(abi, new Target(abi, code, version, sources));
      }
      if (targets.isEmpty()) throw new IllegalArgumentException("清单没有兼容架构");
      return new Manifest(code, version, targets, cn);
    } catch (Exception e) {
      throw new IOException("无效更新清单：" + e.getMessage(), e);
    }
  }

  private static int positiveVersionCode(JSONObject json, String key) throws org.json.JSONException {
    Object value = json.get(key);
    if (!(value instanceof Number) || !value.toString().matches("[0-9]{1,10}")) {
      throw new IllegalArgumentException("更新版本号必须是正整数");
    }
    long code = ((Number) value).longValue();
    if (code <= 0 || code > Integer.MAX_VALUE) throw new IllegalArgumentException("更新版本号超出范围");
    return (int) code;
  }

  private static String expand(String value, String base, String version) {
    return value.replace("{baseUrl}", base).replace("{versionName}", version);
  }
}
