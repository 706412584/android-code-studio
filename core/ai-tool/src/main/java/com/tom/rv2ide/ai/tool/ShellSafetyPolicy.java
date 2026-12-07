package com.tom.rv2ide.ai.tool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** 确定性的正向命令语法；只判定明确列出的操作，不尝试证明任意脚本安全。 */
public final class ShellSafetyPolicy {
  public enum Tier { DIAGNOSTIC, CONFIRM_ONCE, DENY }

  public static final class Decision {
    public final Tier tier;
    public final String reason;
    public final String command;
    Decision(Tier tier, String reason, String command) {
      this.tier = tier;
      this.reason = reason;
      this.command = command;
    }
  }

  private static final Pattern ELEVATION = Pattern.compile(
      "(?i)(?<![a-z0-9_])(?:su|sudo|doas|rish|adb|frida(?:-server|-ps)?|frida_hook|"
          + "setenforce|reboot|poweroff|shutdown|fastboot|mkfs(?:\\.[a-z0-9]+)?|"
          + "system_server|zygote(?:64)?)(?![a-z0-9_])");
  private static final Pattern DESTRUCTIVE = Pattern.compile(
      "(?is)(?:\\b(?:dd|flash_image|mount|umount|insmod|rmmod|magiskpolicy|supolicy|chcon)\\b"
          + "|\\b(?:kill|killall|pkill)\\b[^\\n;]*(?:\\b1\\b|init|system_server|zygote)"
          + "|\\b(?:rm|chmod|chown|truncate|tee)\\b[^\\n;]*(?:/system|/vendor|/product|/apex|/dev/|/proc/|/sys/|/data/adb)"
          + "|(?:>|open\\s*\\()[^\\n;]*(?:/dev/block|/sys/fs/selinux|/sys/kernel))");
  private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+");

  private ShellSafetyPolicy() {}

  public static boolean containsKnownPrivilegedCode(String code) {
    return code != null && (ELEVATION.matcher(code).find() || DESTRUCTIVE.matcher(code).find());
  }

  public static Decision classify(String command, int uid, ToolSettingsPort settings) {
    if (uid < 0) return deny("无法核实实际执行 UID，拒绝执行。");
    if (containsKnownPrivilegedCode(command)) {
      return deny("包含提权通道、动态注入或系统核心目标；不得改投其他工具执行。");
    }
    if (uid != 0 && uid != 2000 && uid < 10000) return deny("非用户应用执行身份，不开放通用脚本。");
    if (uid != 0 && uid != 2000) {
      return new Decision(Tier.CONFIRM_ONCE,
          "普通脚本及依赖仍可能调用已授权 root。此处不是安全沙箱，必须逐次确认完整内容。", command);
    }
    List<String> args = tokenize(command);
    if (args == null || args.isEmpty()) return deny("特权入口仅接受可完整解析的单条命令；脚本、展开、管道和后台语法均不允许。");
    String executable = args.get(0);
    if (executable.startsWith("/system/bin/")) executable = executable.substring(12);
    if (executable.contains("/")) return deny("未知特权可执行文件，不能通过 -v/--help 将其视为只读。");
    args.set(0, executable);
    boolean read = false;
    boolean modify = false;
    switch (executable) {
      case "id":
        read = args.size() == 1 || (args.size() == 2 && Arrays.asList("-u", "-g", "-G").contains(args.get(1)));
        break;
      case "getprop":
        read = args.size() == 1 || (args.size() == 2 && args.get(1).matches("[A-Za-z0-9_.-]{1,160}"));
        break;
      case "ps":
        read = args.size() == 1 || args.equals(Arrays.asList("ps", "-A"))
            || args.equals(Arrays.asList("ps", "-A", "-o", "PID,PPID,UID,NAME"));
        break;
      case "pidof":
        read = args.size() == 2 && PACKAGE.matcher(args.get(1)).matches();
        break;
      case "dumpsys":
        read = args.equals(Arrays.asList("dumpsys", "battery"))
            || args.equals(Arrays.asList("dumpsys", "display"))
            || args.equals(Arrays.asList("dumpsys", "window"))
            || args.equals(Arrays.asList("dumpsys", "window", "windows"))
            || args.equals(Arrays.asList("dumpsys", "activity", "activities"))
            || (args.size() == 3 && Arrays.asList("meminfo", "gfxinfo").contains(args.get(1))
                && PACKAGE.matcher(args.get(2)).matches());
        break;
      case "logcat":
        read = boundedLogcat(args);
        break;
      case "cat":
        read = args.size() == 2 && Arrays.asList("/proc/uptime", "/proc/meminfo").contains(args.get(1));
        break;
      case "wm":
        read = args.equals(Arrays.asList("wm", "size")) || args.equals(Arrays.asList("wm", "density"));
        break;
      case "screencap":
        read = args.size() == 3 && args.get(1).equals("-p")
            && args.get(2).endsWith(".png") && settings.isDeviceArtifactPath(args.get(2));
        break;
      case "uiautomator":
        read = ((args.size() == 3 && args.get(1).equals("dump"))
            || (args.size() == 4 && args.subList(1, 3).equals(Arrays.asList("dump", "--compressed"))))
            && args.get(args.size() - 1).endsWith(".xml")
            && settings.isDeviceArtifactPath(args.get(args.size() - 1));
        break;
      case "pm":
        modify = (args.size() == 3 && args.get(1).equals("clear") && userPackage(args.get(2), settings))
            || (args.size() == 4 && args.subList(1, 3).equals(Arrays.asList("install", "-r"))
                && args.get(3).startsWith("/") && settings.isInstallableUserApk(args.get(3)));
        break;
      case "am":
        if (args.size() == 3 && args.get(1).equals("force-stop")) {
          modify = userPackage(args.get(2), settings);
        } else if ((args.size() == 4 && args.get(1).equals("start") && args.get(2).equals("-n"))
            || (args.size() == 5 && args.subList(1, 4).equals(Arrays.asList("start", "-W", "-n")))) {
          String component = args.get(args.size() - 1);
          String[] parts = component.split("/", -1);
          modify = parts.length == 2 && userPackage(parts[0], settings)
              && parts[1].matches("[A-Za-z0-9_.$]+") && !parts[1].contains("$");
        }
        break;
      case "settings":
        if (args.size() == 5 && args.get(1).equals("put") && args.get(2).equals("system")) {
          modify = (args.get(3).equals("screen_brightness") && number(args.get(4), 0, 255))
              || (args.get(3).equals("screen_off_timeout") && number(args.get(4), 15000, 1800000));
        }
        break;
      case "input":
        modify = (args.size() == 4 && args.get(1).equals("tap")
            && number(args.get(2), 0, 16384) && number(args.get(3), 0, 16384))
            || (args.size() == 3 && args.get(1).equals("keyevent")
                && Arrays.asList("3", "4", "19", "20", "21", "22", "23", "24", "25", "61", "66", "67", "82", "92", "93", "111", "112", "122", "123", "164", "187", "224",
                    "BACK", "HOME", "APP_SWITCH", "ENTER", "DEL", "FORWARD_DEL", "TAB", "ESCAPE", "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_CENTER", "MOVE_HOME", "MOVE_END", "PAGE_UP", "PAGE_DOWN", "VOLUME_UP", "VOLUME_DOWN", "VOLUME_MUTE", "WAKEUP").contains(args.get(2)))
            || (args.size() == 7 && args.get(1).equals("swipe")
                && number(args.get(2), 0, 16384) && number(args.get(3), 0, 16384)
                && number(args.get(4), 0, 16384) && number(args.get(5), 0, 16384)
                && number(args.get(6), 1, 30000))
            || (args.size() == 3 && args.get(1).equals("text") && args.get(2).length() <= 1500);
        break;
      default:
        return deny("此特权命令没有受控的参数与目标规则，拒绝执行。");
    }
    if (!read && !modify) return deny("命令参数或目标超出明确允许的范围；拒绝猜测其安全性。");
    args.set(0, "/system/bin/" + executable);
    StringBuilder normalized = new StringBuilder();
    for (String arg : args) {
      if (normalized.length() > 0) normalized.append(' ');
      normalized.append(ReverseToolSupport.quote(arg));
    }
    return new Decision(read ? Tier.DIAGNOSTIC : Tier.CONFIRM_ONCE,
        read ? "限定只读诊断，保留执行审计。" : "将修改设备状态或操作用户应用，必须允许一次。",
        normalized.toString());
  }

  private static boolean userPackage(String value, ToolSettingsPort settings) {
    return PACKAGE.matcher(value).matches() && settings.isUserApplication(value);
  }

  private static boolean boundedLogcat(List<String> args) {
    boolean dump = false;
    boolean bound = false;
    for (int i = 1; i < args.size(); i++) {
      String arg = args.get(i);
      if (arg.equals("-d") && !dump) { dump = true; continue; }
      if (arg.equals("-t") && !bound && i + 1 < args.size()) {
        bound = number(args.get(++i), 1, 2000);
        if (!bound) return false;
      } else if (arg.equals("-b") && i + 1 < args.size()) {
        if (!Arrays.asList("main", "system", "crash", "events").contains(args.get(++i))) return false;
      } else if (arg.equals("-v") && i + 1 < args.size()) {
        if (!Arrays.asList("brief", "threadtime", "time", "raw").contains(args.get(++i))) return false;
      } else if (arg.matches("\\*:[VDIWEFS]")) {
        // 只接受日志等级过滤，生成命令时始终加引号。
      } else if (arg.startsWith("--pid=") && number(arg.substring(6), 1, Integer.MAX_VALUE)) {
        // 精确进程过滤，不支持额外输出文件/清空缓冲参数。
      } else {
        return false;
      }
    }
    return dump && bound;
  }

  private static boolean number(String value, int min, int max) {
    if (!value.matches("[0-9]{1,10}")) return false;
    try { long n = Long.parseLong(value); return n >= min && n <= max; }
    catch (NumberFormatException e) { return false; }
  }

  /** 只解析字面量参数；不执行 shell 展开，最终用规范化后的绝对路径与引号重新构造。 */
  static List<String> tokenize(String command) {
    if (command == null || command.length() > 65536) return null;
    List<String> args = new ArrayList<>();
    StringBuilder token = new StringBuilder();
    char quote = 0;
    boolean started = false;
    for (int i = 0; i < command.length(); i++) {
      char c = command.charAt(i);
      if (c < 32 || c == 127) return null;
      if (c == '\\' && quote == 0 && i + 1 < command.length() && command.charAt(i + 1) == '\'') {
        token.append('\''); i++; started = true; continue;
      }
      if (quote != '\'' && ("\\`$".indexOf(c) >= 0
          || (quote == 0 && ";&|<>(){}*?!#~".indexOf(c) >= 0))) return null;
      if (c == '\'' || c == '"') {
        if (quote == 0) quote = c;
        else if (quote == c) quote = 0;
        else token.append(c);
        started = true;
      } else if (c == ' ' && quote == 0) {
        if (started) { args.add(token.toString()); token.setLength(0); started = false; }
      } else { token.append(c); started = true; }
    }
    if (quote != 0) return null;
    if (started) args.add(token.toString());
    return args;
  }

  private static Decision deny(String reason) { return new Decision(Tier.DENY, reason, ""); }
}
