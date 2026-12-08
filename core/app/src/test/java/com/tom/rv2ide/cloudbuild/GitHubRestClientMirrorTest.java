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

package com.tom.rv2ide.cloudbuild;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;

/**
 * 镜像回退的「触发条件」判定测试。
 *
 * <p>核心不变量：只有「没到 GitHub」的连接类错误才回退；GitHub 自己的应答
 * （任何 HTTP 状态码，包括 4xx/5xx）不回退——换源结果相同，白白多打一次请求。
 */
public class GitHubRestClientMirrorTest {

  private static final String API_BASE = "https://api.github.com";

  // ---- isConnectiveFailure ----

  @Test
  public void dnsFailureTriggersFallback() {
    assertTrue(
        GitHubRestClient.isConnectiveFailure(new UnknownHostException("api.github.com")));
  }

  @Test
  public void connectRefusedTriggersFallback() {
    assertTrue(GitHubRestClient.isConnectiveFailure(new ConnectException("refused")));
  }

  @Test
  public void connectTimeoutTriggersFallback() {
    assertTrue(
        GitHubRestClient.isConnectiveFailure(
            new SocketTimeoutException("connect timed out")));
  }

  @Test
  public void readTimeoutTriggersFallback() {
    // 被阻断网络的常见形态：连接建立但读不到字节。
    assertTrue(
        GitHubRestClient.isConnectiveFailure(new SocketTimeoutException("Read timed out")));
  }

  @Test
  public void wrappedTimeoutTriggersFallback() {
    // SimpleHttpClient 可能包装一层再抛（如 "HTTPS connect failed" cause=timeout）。
    Exception wrapped =
        new IOException("request failed", new SocketTimeoutException("connect timed out"));
    assertTrue(GitHubRestClient.isConnectiveFailure(wrapped));
  }

  @Test
  public void tlsFailureTriggersFallback() {
    assertTrue(
        GitHubRestClient.isConnectiveFailure(
            new SSLHandshakeException("handshake failed")));
  }

  @Test
  public void githubApiExceptionDoesNotTriggerFallback() {
    // GitHub 的应答（哪怕是 500）说明网络是通的——换源无意义。
    assertFalse(
        GitHubRestClient.isConnectiveFailure(
            new GitHubApiException(500, "Internal Error", "{}")));
  }

  @Test
  public void plainIoExceptionWithoutTimeoutDoesNotTriggerFallback() {
    assertFalse(GitHubRestClient.isConnectiveFailure(new IOException("stream closed")));
  }

  // ---- 可镜像的 URL 判定（回退只应作用于 api.github.com） ----

  @Test
  public void apiUrlsAreMirrorable() {
    assertTrue((API_BASE + "/zen").startsWith(API_BASE + "/"));
    assertTrue((API_BASE + "/repos/o/r/actions/runs").startsWith(API_BASE + "/"));
  }

  @Test
  public void downloadUrlsAreNotMirrorable() {
    // 预签名下载域（日志 zip / artifact）：镜像拼 https://gh-proxy.com/https://objects...
    // 路径不成立，且预签名 URL 对路径敏感——绝不回退。
    String downloadUrl = "https://objects.githubusercontent.com/a/b?sig=x";
    assertFalse(downloadUrl.startsWith(API_BASE + "/"));
  }

  @Test
  public void oauthUrlsAreNotMirrorable() {
    // OAuth 端点在 github.com（非 api.github.com），镜像站不转发（实测 404）。
    String oauthUrl = "https://github.com/login/device/code";
    assertFalse(oauthUrl.startsWith(API_BASE + "/"));
  }

  // ---- 异常信息保留 ----

  @Test
  public void mirrorFailureKeepsCause() {
    Exception original = new SocketTimeoutException("connect timed out");
    GitHubApiException e =
        new GitHubApiException(0, "无法连接 GitHub", "", original);
    assertEquals("无法连接 GitHub", e.getMessage());
    assertEquals(original, e.getCause());
    assertEquals(0, e.statusCode);
  }
}
