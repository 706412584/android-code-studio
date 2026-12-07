/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/**
 * Shell-only Twoyi companion prototype.
 *
 * This activity deliberately implements only the minimum needed to boot the
 * guest and observe its lifecycle. ROM import, path patching and the command
 * channel are wired in later stages.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {

    private static final int VIRTUAL_WIDTH = 720;
    private static final int VIRTUAL_HEIGHT = 1280;
    private static final float DPI = 320f;
    private static final int FPS = 30;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SurfaceView surfaceView;
    private TextView statusView;
    private Button startButton;
    private Button stopButton;
    private Button smokeButton;

    private volatile boolean surfaceReady;
    private volatile String smokeReport;
    private BootSignalServer bootSignal;
    private AdbClient adbClient;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(24, 24, 24, 24);
        panel.setBackgroundColor(0xCC101418);

        statusView = new TextView(this);
        statusView.setTextColor(0xFFE8F0F8);
        statusView.setTextSize(14);
        panel.addView(statusView);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);

        Button importButton = new Button(this);
        importButton.setText("导入 ROM");
        importButton.setOnClickListener(v -> importRom());
        buttons.addView(importButton);

        startButton = new Button(this);
        startButton.setText("启动");
        startButton.setOnClickListener(v -> startGuest());
        buttons.addView(startButton);

        stopButton = new Button(this);
        stopButton.setText("停止");
        stopButton.setOnClickListener(v -> stopGuest());
        buttons.addView(stopButton);

        smokeButton = new Button(this);
        smokeButton.setText("客体烟测");
        smokeButton.setOnClickListener(v -> runSmoke());
        buttons.addView(smokeButton);

        panel.addView(buttons);
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        refreshStatus();
    }

    private File rootfsDir() {
        return new File(getDataDir(), "rootfs");
    }

    /** /data/data is the canonical alias expected by the Twoyi loader. */
    private File appDataAlias() {
        return new File("/data/data/" + getPackageName());
    }

    private File romArchive() {
        File external = getExternalFilesDir(null);
        return external == null ? null : new File(external, "rootfs.tar.gz");
    }

    private void refreshStatus() {
        File rom = romArchive();
        StringBuilder text = new StringBuilder();
        text.append("rootfs: ").append(rootfsDir()).append('\n');
        text.append(new File(rootfsDir(), "init").exists() ? "init: 已存在" : "init: 缺失");
        text.append('\n');
        if (rom == null) {
            text.append("ROM 临时文件目录不可用");
        } else if (rom.isFile()) {
            appendFileInfo(text, "待导入 ROM", rom);
        } else {
            text.append("待导入 ROM 缺失，请 push 到:\n").append(rom);
        }
        text.append('\n').append("surface: ").append(surfaceReady ? "ready" : "not ready");
        text.append('\n').append("guest: ").append(isGuestRunning() ? "running" : "stopped");
        statusView.setText(text.toString());
        boolean rootfsReady = new File(rootfsDir(), "init").isFile();
        boolean running = isGuestRunning();
        startButton.setEnabled(rootfsReady && surfaceReady && !running);
        stopButton.setEnabled(running);
        smokeButton.setEnabled(running && adbClient != null);
        String report = smokeReport;
        if (report != null) {
            if (report.length() > 2000) {
                report = report.substring(0, 2000) + "\n…";
            }
            text.append('\n').append("--- 烟测 ---\n").append(report);
        }
    }

    private static void appendFileInfo(StringBuilder text, String label, File file) {
        double mb = file.length() / (1024.0 * 1024.0);
        text.append(label).append(": ").append(String.format(java.util.Locale.US, "%.1f MiB", mb));
    }

    private boolean isGuestRunning() {
        try {
            return Renderer.isRunning();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void importRom() {
        File rom = romArchive();
        if (rom == null || !rom.isFile()) {
            updateStatus("请先把 rootfs.tar.gz push 到 " + romArchive());
            return;
        }
        updateStatus("正在校验并导入 ROM…");
        new Thread(() -> {
            try {
                File nativeLibDir = new File(getApplicationInfo().nativeLibraryDir);
                RootfsImporter.importRootfs(rom, rootfsDir(), appDataAlias(), nativeLibDir);
                runOnUiThread(() -> {
                    updateStatus("ROM 导入完成");
                    refreshStatus();
                });
            } catch (Throwable error) {
                runOnUiThread(() -> updateStatus("导入失败: " + error));
            }
        }, "rom-import").start();
    }

    private void startGuest() {
        if (!surfaceReady || surfaceView.getHolder().getSurface() == null) {
            updateStatus("surface 尚未就绪");
            return;
        }
        File rootfs = rootfsDir();
        if (!new File(rootfs, "init").isFile()) {
            updateStatus("rootfs 未准备");
            return;
        }
        File nativeLibDir = new File(getApplicationInfo().nativeLibraryDir);
        adbClient = new AdbClient(nativeLibDir, getFilesDir(), rootfs, 9563);
        try {
            bootSignal = new BootSignalServer();
            bootSignal.start();
        } catch (Throwable error) {
            updateStatus("启动信号监听失败: " + error);
            return;
        }
        File loader = new File(nativeLibDir, "libloader.so");
        File log = new File(getDataDir(), "guest.log");
        ProcessCleanup.killOtherUidProcesses();
        try {
            adbClient.prepareKey();
        } catch (Throwable error) {
            updateStatus("adb 密钥准备失败，客体可能要求界面授权: " + error);
        }
        try {
            Renderer.init(surfaceView.getHolder().getSurface(), loader.getAbsolutePath(),
                    rootfs.getAbsolutePath(), log.getAbsolutePath(),
                    VIRTUAL_WIDTH, VIRTUAL_HEIGHT, DPI, DPI, FPS);
            updateStatus("已请求启动，等待 guest init…");
        } catch (Throwable error) {
            updateStatus("启动失败: " + error);
            return;
        }
        new Thread(this::awaitGuestReady, "guest-ready").start();
        mainHandler.postDelayed(this::refreshStatus, 1500);
    }

    private void awaitGuestReady() {
        boolean signalled = bootSignal != null && bootSignal.awaitBoot(120_000);
        if (!signalled) {
            updateStatus("120 秒内未收到 BOOT_COMPLETED，改用 adb 探测");
        }
        if (adbClient == null) {
            return;
        }
        try {
            AdbClient.Result connected = adbClient.connect();
            AdbClient.Result boot = adbClient.shell("getprop sys.boot_completed", 10);
            updateStatus("adb: " + connected.output.trim() + "\n"
                    + "boot_completed: " + boot.output.trim() + "\n"
                    + "key: " + (boot.isSuccess() ? "accepted" : "unverified"));
        } catch (Throwable error) {
            updateStatus("adb 准备失败: " + error);
        }
        mainHandler.postDelayed(this::refreshStatus, 1500);
    }

    private void runSmoke() {
        AdbClient client = adbClient;
        if (client == null) {
            updateStatus("adb 客户端未就绪");
            return;
        }
        updateStatus("正在运行客体烟测…");
        new Thread(() -> {
            StringBuilder report = new StringBuilder();
            try {
                report.append("id: ").append(oneLine(client.shell("id", 8).output));
                report.append("\nboot_completed: ")
                        .append(oneLine(client.shell("getprop sys.boot_completed", 8).output));
                report.append("\nfile: ").append(oneLine(client.shell(
                        "echo ACS_SMOKE_OK > /data/local/tmp/acs-smoke.txt && cat /data/local/tmp/acs-smoke.txt", 8).output));
                AdbClient.Result exitTest = client.shell("sh -c 'exit 7'", 8);
                report.append("\nexit7: ").append(exitTest.exitCode);

                File script = new File(getFilesDir(), "acs-smoke.sh");
                String content = "#!/system/bin/sh\n"
                        + "echo ACS_SCRIPT_OK\n"
                        + "id\n"
                        + "exit 9\n";
                java.nio.file.Files.write(script.toPath(),
                        content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                report.append("\nscript_sha256: ").append(sha256(script));
                AdbClient.Result pushed = client.push(
                        script, "/data/local/tmp/acs-smoke.sh", 15);
                report.append("\npush_exit: ").append(pushed.exitCode);
                AdbClient.Result scriptResult = client.shell(
                        "sh /data/local/tmp/acs-smoke.sh", 15);
                report.append("\nscript_exit: ").append(scriptResult.exitCode)
                        .append(" output: ").append(oneLine(scriptResult.output));

                AdbClient.Result large = client.shell(
                        "sh -c 'i=0; while [ $i -lt 2000 ]; do echo line$i; i=$((i+1)); done'", 20);
                report.append("\nlarge_lines: ").append(countLines(large.output));
                AdbClient.Result timeout = client.shell("sleep 30", 3);
                report.append("\ntimeout: ").append(timeout.timedOut);
                AdbClient.Result su = client.shell("su -c id", 10);
                report.append("\nsu_exit: ").append(su.exitCode)
                        .append(" output: ").append(oneLine(su.output));
            } catch (Throwable error) {
                report.append("\nerror: ").append(error);
            }
            String finalReport = report.toString();
            smokeReport = finalReport;
            mainHandler.post(() -> {
                updateStatus(finalReport);
                refreshStatus();
            });
        }, "guest-smoke").start();
    }

    private static String oneLine(String text) {
        if (text == null) {
            return "<null>";
        }
        return text.trim().replace('\n', ' ').replace('\r', ' ');
    }

    private static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }

    private static String sha256(File file) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        java.io.InputStream in = new java.io.FileInputStream(file);
        try {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        } finally {
            in.close();
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) {
            hex.append(String.format(java.util.Locale.US, "%02x", value));
        }
        return hex.toString();
    }

    private void stopGuest() {
        updateStatus("正在停止 guest…");
        new Thread(() -> {
            String error = null;
            try {
                Renderer.stop();
                if (adbClient != null) {
                    adbClient.killServer();
                }
                if (bootSignal != null) {
                    bootSignal.stop();
                    bootSignal = null;
                }
                ProcessCleanup.killOtherUidProcesses();
            } catch (Throwable failure) {
                error = String.valueOf(failure);
            }
            String finalError = error;
            mainHandler.post(() -> {
                updateStatus(finalError == null ? "guest 已停止" : "停止失败: " + finalError);
                refreshStatus();
            });
        }, "guest-stop").start();
    }

    private void updateStatus(String message) {
        mainHandler.post(() -> statusView.setText(message));
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        mainHandler.post(this::refreshStatus);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surfaceReady = true;
        mainHandler.post(this::refreshStatus);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
    }

    @Override
    protected void onDestroy() {
        if (isGuestRunning()) {
            try {
                Renderer.stop();
            } catch (Throwable ignored) {
            }
        }
        ProcessCleanup.killOtherUidProcesses();
        if (bootSignal != null) {
            bootSignal.stop();
            bootSignal = null;
        }
        if (adbClient != null) {
            adbClient.killServer();
        }
        super.onDestroy();
    }
}
