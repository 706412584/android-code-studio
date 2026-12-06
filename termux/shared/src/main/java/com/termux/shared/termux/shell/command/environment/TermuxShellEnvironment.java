package com.termux.shared.termux.shell.command.environment;

import static com.tom.rv2ide.utils.Environment.ANDROID_HOME;

import android.content.Context;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.AndroidShellEnvironment;
import com.termux.shared.shell.command.environment.ShellEnvironmentUtils;
import com.termux.shared.shell.command.environment.ShellCommandShellEnvironment;
import com.termux.shared.termux.TermuxBootstrap;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.TermuxShellUtils;

import java.io.File;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

/**
 * Environment for Termux.
 */
public class TermuxShellEnvironment extends AndroidShellEnvironment {

    private static final String LOG_TAG = "TermuxShellEnvironment";

    /** Environment variable for the termux {@link TermuxConstants#TERMUX_PREFIX_DIR_PATH}. */
    public static final String ENV_PREFIX = "PREFIX";

    /** termux-exec 预加载库可用性缓存：null 未探测，true/false 为探测结果。 */
    private static volatile Boolean sTermuxExecPreloadAvailable;

    public TermuxShellEnvironment() {
        super();
        shellCommandShellEnvironment = new TermuxShellCommandShellEnvironment();
    }


    /** Init {@link TermuxShellEnvironment} constants and caches. */
    public synchronized static void init(@NonNull Context currentPackageContext) {
        TermuxAppShellEnvironment.setTermuxAppEnvironment(currentPackageContext);
    }

    /** Init {@link TermuxShellEnvironment} constants and caches. */
    public synchronized static void writeEnvironmentToFile(@NonNull Context currentPackageContext) {
        HashMap<String, String> environmentMap = new TermuxShellEnvironment().getEnvironment(currentPackageContext, false);
        String environmentString = ShellEnvironmentUtils.convertEnvironmentToDotEnvFile(environmentMap);

        // Write environment string to temp file and then move to final location since otherwise
        // writing may happen while file is being sourced/read
        Error error = FileUtils.writeTextToFile("termux.env.tmp", TermuxConstants.TERMUX_ENV_TEMP_FILE_PATH,
            Charset.defaultCharset(), environmentString, false);
        if (error != null) {
            Logger.logErrorExtended(LOG_TAG, error.toString());
            return;
        }

        error = FileUtils.moveRegularFile("termux.env.tmp", TermuxConstants.TERMUX_ENV_TEMP_FILE_PATH, TermuxConstants.TERMUX_ENV_FILE_PATH, true);
        if (error != null) {
            Logger.logErrorExtended(LOG_TAG, error.toString());
        }
    }

    /**
     * $PREFIX/bin/login 会给交互 shell 设置 LD_PRELOAD=libtermux-exec-ld-preload.so，
     * 让 execve 能重写脚本 shebang（#!/usr/bin/env bash、#!/bin/sh 等）到 Termux prefix。
     * APP_SHELL（AI 的 shell_execute、后台命令）不经过 login，在此做同样的注入。
     * 部分设备不支持应用目录的 LD_PRELOAD，加载失败会导致进程无法启动，因此先探测、
     * 失败则回退（与 login 中的 coreutils 探测是同一思路）。
     */
    private static boolean isTermuxExecPreloadAvailable() {
        Boolean cached = sTermuxExecPreloadAvailable;
        if (cached != null) return cached;
        synchronized (TermuxShellEnvironment.class) {
            if (sTermuxExecPreloadAvailable != null) return sTermuxExecPreloadAvailable;
            boolean available = false;
            File preload = new File(TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH, "libtermux-exec-ld-preload.so");
            if (preload.isFile()) {
                try {
                    ProcessBuilder probe = new ProcessBuilder("/system/bin/sh", "-c", "exit 0");
                    probe.redirectErrorStream(true);
                    probe.environment().put(ENV_LD_PRELOAD, preload.getAbsolutePath());
                    Process process = probe.start();
                    available = process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
                    if (!available) process.destroyForcibly();
                } catch (Exception e) {
                    Logger.logWarn(LOG_TAG, "termux-exec LD_PRELOAD probe failed: " + e);
                }
            }
            sTermuxExecPreloadAvailable = available;
            return available;
        }
    }

    /** Get shell environment for Termux. */
    @NonNull
    @Override
    public HashMap<String, String> getEnvironment(@NonNull Context currentPackageContext, boolean isFailSafe) {

        // Termux environment builds upon the Android environment
        HashMap<String, String> environment = super.getEnvironment(currentPackageContext, isFailSafe);

        HashMap<String, String> termuxAppEnvironment = TermuxAppShellEnvironment.getEnvironment(currentPackageContext);
        if (termuxAppEnvironment != null)
            environment.putAll(termuxAppEnvironment);

        environment.put(ENV_HOME, TermuxConstants.TERMUX_HOME_DIR_PATH);
        environment.put(ENV_PREFIX, TermuxConstants.TERMUX_PREFIX_DIR_PATH);

        // If failsafe is not enabled, then we keep default PATH and TMPDIR so that system binaries can be used
        if (!isFailSafe) {
            environment.put(ENV_TMPDIR, TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            StringBuilder path = new StringBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
            // Flutter SDK 由工具链镜像装到 opt/flutter（不在标准 bin 中）。profile.d 的注入
            // 只对 login shell 生效，这里补上，使 shell_execute 也能直接调用 flutter。
            File flutterBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "opt/flutter/bin");
            if (flutterBin.isDirectory()) path.append(':').append(flutterBin.getAbsolutePath());
            path.append(String.format(":%s/cmdline-tools/latest/bin", ANDROID_HOME.getAbsolutePath()));
            environment.put(ENV_PATH, path.toString());
            // 补齐 termux-exec（见 isTermuxExecPreloadAvailable），让 shebang 脚本
            // （flutter、gradlew、npm 等）在 APP_SHELL 中与终端行为一致。
            if (isTermuxExecPreloadAvailable()) {
                environment.put(ENV_LD_PRELOAD,
                    new File(TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH, "libtermux-exec-ld-preload.so").getAbsolutePath());
            }
            environment.remove(ENV_LD_LIBRARY_PATH);
        }

        return environment;
    }


    @NonNull
    @Override
    public String getDefaultWorkingDirectoryPath() {
        return TermuxConstants.TERMUX_HOME_DIR_PATH;
    }

    @NonNull
    @Override
    public String getDefaultBinPath() {
        return TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH;
    }

    @NonNull
    @Override
    public String[] setupShellCommandArguments(@NonNull String executable, String[] arguments) {
        return TermuxShellUtils.setupShellCommandArguments(executable, arguments);
    }

}
