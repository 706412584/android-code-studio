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

package com.tom.rv2ide.cloudbuild;

import com.tom.rv2ide.ai.protocol.SimpleHttpClient;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/**
 * GitHub REST API 的公共底座：拼请求、加鉴权头、把非 2xx 转成 {@link GitHubApiException}。
 *
 * <p><b>为什么抽成基类而不是各客户端各写一份</b>：项目的 HTTP 出口只有
 * {@link SimpleHttpClient} 一处（内含逐跳 {@code UrlPolicy} 校验与全局代理）。
 * 每个 GitHub 客户端各自 new 连接就等于复制出第二处安全边界；而鉴权头漏加、
 * 错误体解析漏判这类差异，表现是「某个工具莫名 401」，很难定位。
 *
 * <p><b>不引入 OkHttp/Retrofit</b>：理由同 {@link GitHubActionsClient}——GitHub API
 * 的调用形态简单（JSON in / JSON out），现有客户端足够。
 *
 * <p><b>线程模型</b>：所有方法同步阻塞，调用方负责放到后台线程。
 */
public abstract class GitHubRestClient {

  protected static final String API_BASE = "https://api.github.com";
  private static final String API_VERSION = "2022-11-28";

  protected static final int CONNECT_TIMEOUT_MS = 15_000;
  protected static final int READ_TIMEOUT_MS = 30_000;

  /**
   * API 镜像回退顺序（与更新下载的多源策略同一原则：原站优先、失败按序换源、
   * 拿到有效响应才算成功）。
   *
   * <p><b>为什么只回退 API 不回退 OAuth</b>：镜像站（gh-proxy 类）只转发
   * api.github.com 的 REST（实测 200），对 github.com/login 的 OAuth 端点
   * 返回 404——登录端点没有镜像，靠系统代理（AppProxy 已接）或直连。
   *
   * <p><b>回退触发条件</b>：连接类异常（UnknownHost/ConnectTimeout/
   * SocketTimeout 等「没到 GitHub」的错误）。HTTP 4xx/5xx **不**回退——那是
   * GitHub 自己的应答（鉴权失败、限流、资源不存在），换镜像结果一样，
   * 白白多打一次请求还放大限流。
   */
  private static final String[] API_MIRRORS = {
    "https://gh-proxy.com/",
    "https://ghproxy.net/",
  };

  /** 单个镜像的总失败次数上限后暂停使用的时间窗（避免每次请求都先等超时）。 */
  private static final long MIRROR_COOLDOWN_MS = 10 * 60_000L;

  /** 镜像近期是否连接失败（冷却期内直接跳过该镜像）。静态：进程内共享。 */
  private static final long[] mirrorCooldownUntil = new long[API_MIRRORS.length];

  protected final String token;
  protected final String owner;
  protected final String repo;

  protected GitHubRestClient(String token, String owner, String repo) {
    this.token = token == null ? "" : token.trim();
    this.owner = owner == null ? "" : owner.trim();
    this.repo = repo == null ? "" : repo.trim();
  }

  public String getOwner() {
    return owner;
  }

  public String getRepo() {
    return repo;
  }

  /** 是否配置了 token。未配置时私有仓库全部失败、公开仓库受匿名配额限制。 */
  public boolean hasToken() {
    return !token.isEmpty();
  }

  /** 仓库级 API 的路径前缀：{@code /repos/{owner}/{repo}}。 */
  protected String repoPath() {
    return API_BASE + "/repos/" + encodePathSegment(owner) + "/" + encodePathSegment(repo);
  }

  /** 构造带鉴权与 API 版本头的请求并执行（含镜像回退）。 */
  protected SimpleHttpClient.Response execute(String method, String url, String body)
      throws Exception {
    // 原站优先；连接类失败（到不了 GitHub）才按序试镜像。
    Exception first;
    try {
      return executeOnce(method, url, body);
    } catch (Exception e) {
      if (!isConnectiveFailure(e)) {
        throw e;
      }
      first = e;
    }
    // 只有 api.github.com 的请求才可镜像——其他域（如下载 URL）回退会拼坏路径。
    if (!url.startsWith(API_BASE + "/") && !url.equals(API_BASE)) {
      throw first;
    }
    SimpleHttpClient.Response response = tryMirrors(method, url, body);
    if (response != null) {
      return response;
    }
    throw mirrorFailure(method, url, first);
  }

  private SimpleHttpClient.Response executeOnce(String method, String url, String body)
      throws Exception {
    SimpleHttpClient.Request request = new SimpleHttpClient.Request(url, method, body);
    request.connectTimeoutMs = CONNECT_TIMEOUT_MS;
    request.readTimeoutMs = READ_TIMEOUT_MS;
    if (body != null) {
      request.headers.put("Content-Type", "application/json");
    }
    request.headers.putAll(authHeaders());
    return SimpleHttpClient.execute(request);
  }

  /** 按序试镜像（跳过冷却中的）；返回首个成功响应，全失败返回 null。 */
  private SimpleHttpClient.Response tryMirrors(String method, String url, String body) {
    for (int i = 0; i < API_MIRRORS.length; i++) {
      if (System.currentTimeMillis() < mirrorCooldownUntil[i]) {
        continue;
      }
      String mirrored = API_MIRRORS[i] + url;
      try {
        SimpleHttpClient.Response response = executeOnce(method, mirrored, body);
        mirrorCooldownUntil[i] = 0;
        return response;
      } catch (Exception e) {
        if (isConnectiveFailure(e)) {
          mirrorCooldownUntil[i] = System.currentTimeMillis() + MIRROR_COOLDOWN_MS;
        }
        // 镜像回了 HTTP 4xx/5xx（连上了但 GitHub 语义错误）：这个镜像对目标
        // 无效或上游一样拒绝——换下一个，但不设冷却（下次原站失败仍可再试它
        // 处理别的请求）。
      }
    }
    return null;
  }

  /**
   * 是否「连接类失败」——没到 GitHub 的错误（DNS/连接超时/TLS 握手）。
   * 只有这类错误换镜像才有意义；GitHub 的 HTTP 应答（GitHubApiException、
   * 或读到任何状态码）换源结果相同。package-private 以便单测。
   */
  static boolean isConnectiveFailure(Throwable t) {
    for (Throwable cur = t; cur != null; cur = cur.getCause()) {
      String name = cur.getClass().getName();
      if (name.endsWith("UnknownHostException")
          || name.endsWith("ConnectException")
          || name.endsWith("SocketTimeoutException")
          || name.endsWith("ConnectTimeoutException")
          || name.endsWith("SSLException")
          || name.endsWith("SSLHandshakeException")) {
        return true;
      }
      // HttpURLConnection 抛的 SocketTimeoutException 在 read 阶段也算——
      // 被阻断的网络常见形态是连接建立了但读不到任何字节。
      if ((cur instanceof java.io.IOException)
          && cur.getMessage() != null
          && cur.getMessage().toLowerCase(java.util.Locale.ROOT).contains("timeout")) {
        return true;
      }
    }
    return false;
  }

  /** 全部源失败后的汇总异常（保留原站原始异常作为 cause，便于诊断）。 */
  private Exception mirrorFailure(String method, String url, Exception original) {
    return new GitHubApiException(
        0,
        "无法连接 GitHub（直连与镜像均失败）: " + method + " " + url,
        "",
        original);
  }

  /** 执行并校验成功；失败抛 {@link GitHubApiException}。 */
  protected JSONObject executeJson(String method, String url, String body) throws Exception {
    SimpleHttpClient.Response response = execute(method, url, body);
    checkSuccess(response);
    return new JSONObject(response.body);
  }

  /**
   * 把非 2xx 响应转成带状态码的 {@link GitHubApiException}。
   *
   * <p>不抛裸 Exception：调用方需要按状态码分流处置（401/403 引导配 token、
   * 404 提示资源不存在、422 提示参数非法、429 提示限流）。
   */
  protected void checkSuccess(SimpleHttpClient.Response response) throws GitHubApiException {
    if (response.code >= 200 && response.code < 300) {
      return;
    }
    String message = "HTTP " + response.code;
    try {
      JSONObject json = new JSONObject(response.body);
      String apiMessage = json.optString("message", "");
      if (!apiMessage.isEmpty()) {
        message = apiMessage;
      }
    } catch (Throwable ignored) {
      // 错误响应体不是 JSON（例如网关返回的 HTML）——保留 HTTP 状态码即可。
    }
    throw new GitHubApiException(response.code, message, response.body);
  }

  protected Map<String, String> authHeaders() {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Accept", "application/vnd.github+json");
    headers.put("X-GitHub-Api-Version", API_VERSION);
    if (!token.isEmpty()) {
      headers.put("Authorization", "Bearer " + token);
    }
    return headers;
  }

  protected static String encodePathSegment(String value) {
    try {
      // URLEncoder 是 form 编码（空格变 +），路径段里不出现空格，够用；
      // 这里对常见特殊字符做最小转义。
      return URLEncoder.encode(value == null ? "" : value, "UTF-8").replace("+", "%20");
    } catch (java.io.UnsupportedEncodingException e) {
      return value == null ? "" : value;
    }
  }

  protected static String encodeQueryParam(String value) {
    try {
      return URLEncoder.encode(value == null ? "" : value, "UTF-8");
    } catch (java.io.UnsupportedEncodingException e) {
      return value == null ? "" : value;
    }
  }
}
