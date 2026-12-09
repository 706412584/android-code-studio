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

package com.tom.rv2ide.utils;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 可选组件下载：镜像回退、哈希校验、取消，以及失败时不碰已有文件。
 *
 * <p>用一个 {@link ServerSocket} 手写的最小 HTTP 服务冒充 Release 附件地址。Android 模块的
 * 单测按 android.jar 编译，用不了 JDK 自带的 {@code com.sun.net.httpserver}。
 */
public class ReleaseAssetsTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private static final String PREFIX = "/download/tag";

  /** 一条路由：状态码、响应体，以及写出前半之后的停顿（给进度回调留时间）。 */
  private static final class Route {
    final int status;
    final byte[] body;
    final long pauseMs;
    final AtomicInteger hits = new AtomicInteger();
    String location;
    int declaredLength = -1;

    Route(int status, byte[] body, long pauseMs) {
      this.status = status;
      this.body = body;
      this.pauseMs = pauseMs;
    }
  }

  private final Map<String, Route> routes = new ConcurrentHashMap<>();
  private ExecutorService workers;
  private ServerSocket serverSocket;
  private String base;
  private File dir;
  private final List<String> progress = new ArrayList<>();

  @Before
  public void setUp() throws IOException {
    serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
    workers = Executors.newCachedThreadPool();
    Thread acceptor = new Thread(this::accept, "release-assets-test-server");
    acceptor.setDaemon(true);
    acceptor.start();
    base = "http://127.0.0.1:" + serverSocket.getLocalPort() + PREFIX;
    dir = temp.newFolder("components");
  }

  @After
  public void tearDown() throws IOException {
    serverSocket.close();
    workers.shutdownNow();
  }

  @Test
  public void downloadsVerifiesAndThenReusesTheFile() throws Exception {
    byte[] body = "engine package".getBytes(StandardCharsets.UTF_8);
    ReleaseAssets.Asset asset = asset("comp.zip", body);
    Route route = serve("/comp.zip", 200, body, 0);
    File target = new File(dir, "comp.zip");

    ReleaseAssets downloader = new ReleaseAssets(base);
    assertEquals(target, downloader.ensureInstalled(asset, target, null, null));
    assertArrayEquals(body, Files.readAllBytes(target.toPath()));
    assertEquals(target, downloader.ensureInstalled(asset, target, null, null));
    assertEquals("the verified file is reused without going back to the network", 1, route.hits.get());
    assertNoLeftovers();
  }

  @Test
  public void fallsBackToTheNextMirrorWhenOneFails() throws Exception {
    byte[] body = "fallback".getBytes(StandardCharsets.UTF_8);
    ReleaseAssets.Asset asset = asset("comp.zip", body);
    Route broken = serve("-broken/comp.zip", 404, new byte[0], 0);
    Route good = serve("/comp.zip", 200, body, 0);
    File target = new File(dir, "comp.zip");

    new ReleaseAssets(base + "-broken", base).ensureInstalled(asset, target, null, null);

    assertArrayEquals(body, Files.readAllBytes(target.toPath()));
    assertEquals(1, broken.hits.get());
    assertEquals(1, good.hits.get());
  }

  @Test
  public void triesTheNextMirrorWhenTheHashDoesNotMatch() throws Exception {
    byte[] wanted = "wanted".getBytes(StandardCharsets.UTF_8);
    ReleaseAssets.Asset asset = asset("comp.zip", wanted);
    serve("-stale/comp.zip", 200, "an older or tampered build".getBytes(StandardCharsets.UTF_8), 0);
    Route good = serve("/comp.zip", 200, wanted, 0);

    File target = new File(dir, "comp.zip");
    new ReleaseAssets(base + "-stale", base).ensureInstalled(asset, target, null, null);

    assertArrayEquals(wanted, Files.readAllBytes(target.toPath()));
    assertEquals(1, good.hits.get());
  }

  @Test
  public void leavesTheTargetAndTheDirectoryAloneWhenEveryMirrorFails() throws Exception {
    ReleaseAssets.Asset asset = asset("comp.zip", "wanted".getBytes(StandardCharsets.UTF_8));
    serve("-a/comp.zip", 500, new byte[0], 0);
    serve("-b/comp.zip", 404, new byte[0], 0);
    File target = new File(dir, "comp.zip");
    Files.write(target.toPath(), "a corrupted earlier copy".getBytes(StandardCharsets.UTF_8));

    try {
      new ReleaseAssets(base + "-a", base + "-b").ensureInstalled(asset, target, null, null);
      fail("expected the download to fail");
    } catch (IOException e) {
      assertTrue(
          "the last mirror's reason is reported: " + e.getMessage(),
          e.getMessage().contains("HTTP 404"));
    }
    assertArrayEquals(
        "a failed download must not make things worse than they were",
        "a corrupted earlier copy".getBytes(StandardCharsets.UTF_8),
        Files.readAllBytes(target.toPath()));
    assertNoLeftovers();
  }

  @Test
  public void replacesAFileThatNoLongerMatchesThePinnedHash() throws Exception {
    byte[] wanted = "the new build".getBytes(StandardCharsets.UTF_8);
    ReleaseAssets.Asset asset = asset("comp.zip", wanted);
    Route route = serve("/comp.zip", 200, wanted, 0);
    File target = new File(dir, "comp.zip");
    Files.write(target.toPath(), "the previous build".getBytes(StandardCharsets.UTF_8));

    new ReleaseAssets(base).ensureInstalled(asset, target, null, null);

    assertArrayEquals(wanted, Files.readAllBytes(target.toPath()));
    assertEquals(1, route.hits.get());
    assertNoLeftovers();
  }

  @Test
  public void reportsHowMuchHasArrived() throws Exception {
    byte[] body = new byte[300 * 1024];
    Arrays.fill(body, (byte) 7);
    ReleaseAssets.Asset asset = asset("comp.zip", body);
    // 分两段发送，中间停一下：进度是按时间节流的，一口气发完一次回调都赶不上。
    serve("/comp.zip", 200, body, 400);

    new ReleaseAssets(base)
        .ensureInstalled(
            asset, new File(dir, "comp.zip"), (read, total) -> progress.add(read + "/" + total), null);

    assertFalse(progress.isEmpty());
    assertTrue(
        "the server declared the length, so every update knows the total: " + progress,
        progress.stream().allMatch(update -> update.endsWith("/" + body.length)));
    long lastRead = Long.parseLong(progress.get(progress.size() - 1).split("/")[0]);
    assertTrue(
        "the counter keeps moving after the pause: " + progress,
        lastRead > body.length / 2 && lastRead <= body.length);
  }

  @Test
  public void cancellationStopsWithoutTryingAnotherMirror() throws Exception {
    byte[] body = new byte[256 * 1024];
    ReleaseAssets.Asset asset = asset("comp.zip", body);
    Route first = serve("-a/comp.zip", 200, body, 0);
    Route second = serve("-b/comp.zip", 200, body, 0);
    File target = new File(dir, "comp.zip");

    try {
      new ReleaseAssets(base + "-a", base + "-b")
          .ensureInstalled(asset, target, null, () -> true);
      fail("expected the download to be cancelled");
    } catch (java.io.InterruptedIOException expected) {
      // 用户取消：换地址也没有意义。
    }
    assertEquals(1, first.hits.get());
    assertEquals(0, second.hits.get());
    assertFalse(target.exists());
    assertNoLeftovers();
  }

  @Test
  public void multipartAssetIsJoinedInOrderAndVerified() throws Exception {
    byte[] first = "the first half".getBytes(StandardCharsets.UTF_8);
    byte[] second = "and the second half".getBytes(StandardCharsets.UTF_8);
    byte[] whole = new byte[first.length + second.length];
    System.arraycopy(first, 0, whole, 0, first.length);
    System.arraycopy(second, 0, whole, first.length, second.length);

    Route p1 = serve("/big.jar.part1", 200, first, 0);
    Route p2 = serve("/big.jar.part2", 200, second, 0);
    ReleaseAssets.Asset asset =
        new ReleaseAssets.Asset(
            "big.jar", sha256(whole), new String[] {"big.jar.part1", "big.jar.part2"});
    File target = new File(dir, "big.jar");

    new ReleaseAssets(base).ensureInstalled(asset, target, null, null);

    assertArrayEquals(
        "分片按顺序拼接成完整文件", whole, Files.readAllBytes(target.toPath()));
    assertEquals(1, p1.hits.get());
    assertEquals(1, p2.hits.get());
    assertNoLeftovers();
  }

  @Test
  public void multipartAssetIsRejectedWhenAPieceIsMissing() throws Exception {
    byte[] first = "first piece".getBytes(StandardCharsets.UTF_8);
    ReleaseAssets.Asset asset =
        new ReleaseAssets.Asset(
            "big.jar", sha256(first), new String[] {"big.jar.part1", "big.jar.part2"});
    serve("/big.jar.part1", 200, first, 0);
    // part2 没有登记 -> 404
    File target = new File(dir, "big.jar");

    try {
      new ReleaseAssets(base).ensureInstalled(asset, target, null, null);
      fail("缺一片时下载必须失败");
    } catch (IOException e) {
      assertTrue(
          "报出缺片的原因：" + e.getMessage(), e.getMessage().contains("HTTP 404"));
    }
    assertFalse("失败时不能留下不完整的文件", target.exists());
    assertNoLeftovers();
  }

  @Test
  public void downloadHandsBackAVerifiedFileForTheCallerToPlace() throws Exception {
    byte[] body = "placement is up to the caller".getBytes(StandardCharsets.UTF_8);
    ReleaseAssets.Asset asset = asset("comp.zip", body);
    serve("/comp.zip", 200, body, 0);

    File fetched = new ReleaseAssets(base).fetch(asset, dir, null, null);

    assertArrayEquals(body, Files.readAllBytes(fetched.toPath()));
    assertEquals(dir, fetched.getParentFile());
  }

  @Test
  public void updateRetriesInvalidContentAndVerifiesBeforeReturning() throws Exception {
    byte[] body = "verified apk".getBytes(StandardCharsets.UTF_8);
    Route broken = serve("/broken.apk", 500, new byte[0], 0);
    Route html = serve("/html.apk", 200, "<html>blocked</html>".getBytes(StandardCharsets.UTF_8), 0);
    Route stale = serve("/stale.apk", 200, "old apk".getBytes(StandardCharsets.UTF_8), 0);
    Route good = serve("/good.apk", 200, body, 0);
    AtomicInteger verified = new AtomicInteger();
    List<UpdateSources.Source> sources = Arrays.asList(
        updateSource("/broken.apk", null), updateSource("/html.apk", null),
        updateSource("/stale.apk", sha256(body)), updateSource("/good.apk", sha256(body)));
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000, true)) {
      File apk = ReleaseAssets.downloadUpdate(sources, dir, null, request, file -> {
        verified.incrementAndGet();
        if (!Arrays.equals(body, Files.readAllBytes(file.toPath()))) {
          throw new IOException("完整验签失败");
        }
      });
      assertArrayEquals(body, Files.readAllBytes(apk.toPath()));
      assertEquals(1, dir.list().length);
      assertTrue(apk.delete());
    }
    assertEquals(2, verified.get());
    for (Route route : Arrays.asList(broken, html, stale, good)) assertEquals(1, route.hits.get());
    assertEquals(0, dir.list().length);
  }

  @Test
  public void updateRejectsTruncatedAndEmptyResponsesWithoutLeavingFiles() throws Exception {
    Route truncated = serve("/short.apk", 200, new byte[] {1, 2}, 0);
    truncated.declaredLength = 10;
    serve("/empty.apk", 200, new byte[0], 0);
    AtomicInteger verified = new AtomicInteger();
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000, true)) {
      assertThrows(IOException.class, () -> ReleaseAssets.downloadUpdate(
          Arrays.asList(updateSource("/short.apk", null), updateSource("/empty.apk", null)),
          dir, null, request, file -> verified.incrementAndGet()));
    }
    assertEquals(0, verified.get());
    assertEquals(0, dir.list().length);
  }

  @Test
  public void updateJoinsPartsButNeverMixesAMissingPartWithTheNextSource() throws Exception {
    byte[] body = "onetwo".getBytes(StandardCharsets.UTF_8);
    serve("/one", 200, "one".getBytes(StandardCharsets.UTF_8), 0);
    serve("/two", 200, "two".getBytes(StandardCharsets.UTF_8), 0);
    serve("/whole.apk", 200, body, 0);
    UpdateSources.Source parts = new UpdateSources.Source(
        Arrays.asList(base + "/one", base + "/two"), sha256(body));
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000, true)) {
      File apk = ReleaseAssets.downloadUpdate(Arrays.asList(parts), dir, null, request, file -> {});
      assertArrayEquals(body, Files.readAllBytes(apk.toPath()));
      assertTrue(apk.delete());
    }
    UpdateSources.Source missing = new UpdateSources.Source(
        Arrays.asList(base + "/one", base + "/missing"), sha256(body));
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000, true)) {
      File apk = ReleaseAssets.downloadUpdate(
          Arrays.asList(missing, updateSource("/whole.apk", sha256(body))),
          dir, null, request, file -> {});
      assertArrayEquals(body, Files.readAllBytes(apk.toPath()));
      assertEquals(1, dir.list().length);
      assertTrue(apk.delete());
    }
    UpdateSources.Source reversed = new UpdateSources.Source(
        Arrays.asList(base + "/two", base + "/one"), sha256(body));
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000, true)) {
      assertThrows(IOException.class, () -> ReleaseAssets.downloadUpdate(
          Arrays.asList(reversed), dir, null, request, file -> fail("错序不能通过摘要校验")));
    }
    assertEquals(0, dir.list().length);
  }

  @Test
  public void updateCancellationNeverTriesTheNextSource() throws Exception {
    byte[] body = new byte[256 * 1024];
    serve("/first.apk", 200, body, 0);
    Route second = serve("/second.apk", 200, body, 0);
    java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(cancelled::get, 5000, true)) {
      assertThrows(java.util.concurrent.CancellationException.class,
          () -> ReleaseAssets.downloadUpdate(
              Arrays.asList(updateSource("/first.apk", null), updateSource("/second.apk", null)),
              dir, (read, total) -> cancelled.set(true), request, file -> {}));
    }
    assertEquals(0, second.hits.get());
    assertEquals(0, dir.list().length);
  }

  @Test(timeout = 5000)
  public void updateCancellationDisconnectsAStalledResponse() throws Exception {
    serve("/stalled.apk", 200, new byte[256 * 1024], 10_000);
    Route next = serve("/next.apk", 200, new byte[] {1}, 0);
    java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(cancelled::get, 20_000, true)) {
      timer.schedule(() -> cancelled.set(true), 200, java.util.concurrent.TimeUnit.MILLISECONDS);
      assertThrows(java.util.concurrent.CancellationException.class,
          () -> ReleaseAssets.downloadUpdate(
              Arrays.asList(updateSource("/stalled.apk", null), updateSource("/next.apk", null)),
              dir, null, request, file -> {}));
    } finally {
      timer.shutdownNow();
    }
    assertEquals(0, next.hits.get());
    assertEquals(0, dir.list().length);
  }

  @Test
  public void updateTextHasSizeLengthRedirectAndBudgetLimits() throws Exception {
    serve("/text", 200, "manifest".getBytes(StandardCharsets.UTF_8), 0);
    Route redirect = serve("/redirect", 302, new byte[0], 0);
    redirect.location = base + "/text";
    Route loop = serve("/loop", 302, new byte[0], 0);
    loop.location = base + "/loop";
    Route downgrade = serve("/downgrade", 302, new byte[0], 0);
    downgrade.location = "http://github.com/706412584/android-code-studio/updater.json";
    Route truncated = serve("/short", 200, new byte[] {1}, 0);
    truncated.declaredLength = 3;
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000, true)) {
      assertEquals("manifest", request.readText(base + "/redirect", 100));
      assertThrows(IOException.class, () -> request.readText(base + "/text", 2));
      assertThrows(IOException.class, () -> request.readText(base + "/short", 100));
      assertThrows(IOException.class, () -> request.readText(base + "/loop", 100));
      assertThrows(IOException.class, () -> request.readText(base + "/downgrade", 100));
    }
    assertEquals(6, loop.hits.get());
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 0, true)) {
      assertThrows(java.net.SocketTimeoutException.class, () -> request.readText(base + "/text", 100));
    }
    try (ReleaseAssets.Request request = new ReleaseAssets.Request(null, 5000)) {
      for (String unsafe : Arrays.asList(base + "/text", "https://github.com.evil.test/file",
          "https://user:secret@github.com/file", "https://github.com:8443/file")) {
        assertThrows(IOException.class, () -> request.readText(unsafe, 100));
      }
    }
  }

  private UpdateSources.Source updateSource(String path, String hash) {
    return new UpdateSources.Source(java.util.Collections.singletonList(base + path), hash);
  }

  private ReleaseAssets.Asset asset(String fileName, byte[] body) throws Exception {
    return new ReleaseAssets.Asset(fileName, sha256(body));
  }

  private static String sha256(byte[] data) throws Exception {
    byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
    StringBuilder hex = new StringBuilder(64);
    for (byte b : hash) {
      hex.append(String.format("%02x", b));
    }
    return hex.toString();
  }

  /** 登记一条路由 {@code /download/tag<path>}；返回它的命中计数。 */
  private Route serve(String path, int status, byte[] body, long pauseMs) {
    Route route = new Route(status, body, pauseMs);
    routes.put(PREFIX + path, route);
    return route;
  }

  /** 来一个连接交给一个线程去应答，直到服务关闭。 */
  private void accept() {
    while (!serverSocket.isClosed()) {
      try {
        Socket socket = serverSocket.accept();
        workers.execute(() -> respond(socket));
      } catch (IOException e) {
        return;
      }
    }
  }

  /** 只实现这个测试用得到的那一点 HTTP：读掉请求头，按路径回一个带 Content-Length 的响应。 */
  private void respond(Socket socket) {
    try (Socket connection = socket;
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1))) {
      String requestLine = reader.readLine();
      String line;
      while ((line = reader.readLine()) != null && !line.isEmpty()) {
        // 请求头读完再应答：带着没读的数据关连接，客户端可能收到 RST 而不是响应。
      }
      String path = requestLine == null ? "" : requestLine.split(" ")[1];
      Route route = routes.getOrDefault(path, new Route(404, new byte[0], 0));
      route.hits.incrementAndGet();
      OutputStream out = connection.getOutputStream();
      out.write(("HTTP/1.1 " + route.status + " X\r\n")
          .concat("Content-Length: " + (route.declaredLength < 0 ? route.body.length : route.declaredLength) + "\r\n")
          .concat(route.location == null ? "" : "Location: " + route.location + "\r\n")
          .concat("Connection: close\r\n\r\n")
          .getBytes(StandardCharsets.ISO_8859_1));
      if (route.pauseMs > 0) {
        out.write(route.body, 0, route.body.length / 2);
        out.flush();
        Thread.sleep(route.pauseMs);
        out.write(route.body, route.body.length / 2, route.body.length - route.body.length / 2);
      } else {
        out.write(route.body);
      }
      out.flush();
    } catch (IOException | InterruptedException ignored) {
      // 客户端中途断开（取消、校验失败后换源）属正常路径。
    }
  }

  private void assertNoLeftovers() {
    File[] leftovers =
        dir.listFiles(
            (directory, name) -> name.endsWith(".part") || name.startsWith("acs-part-"));
    assertTrue(
        "no partial download is left behind: " + Arrays.toString(leftovers),
        leftovers == null || leftovers.length == 0);
  }
}
