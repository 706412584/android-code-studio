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
          .concat("Content-Length: " + route.body.length + "\r\n")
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
