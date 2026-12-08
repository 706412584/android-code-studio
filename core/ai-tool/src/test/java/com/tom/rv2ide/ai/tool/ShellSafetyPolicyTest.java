package com.tom.rv2ide.ai.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.tom.rv2ide.ai.tool.api.ToolCall;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

final class ShellSafetyPolicyTest {
  private static class Settings implements ToolSettingsPort {
    int confirmations;
    boolean allow = true;
    Runnable duringApproval = () -> {};
    @Override public String getPermissionMode() { return PERMISSION_AUTO; }
    @Override public boolean areDangerousToolsConfirmed() { return true; }
    @Override public boolean hasDangerousToolRule(String key) { return true; }
    @Override public boolean isUserApplication(String pkg) { return "com.example.app".equals(pkg); }
    @Override public boolean isDeviceArtifactPath(String path) {
      return "/app/phone/screen_1.png".equals(path) || "/app/phone/acs_ui_dump_1_1.xml".equals(path);
    }
    @Override public boolean confirmExecution(ControlledShellBackend.Approval request) {
      confirmations++;
      assertFalse(request.fingerprint.isEmpty());
      assertTrue(request.displayText().contains(request.executionId));
      duringApproval.run();
      return allow;
    }
  }

  private static final class Backend implements ShellBackend {
    int executions;
    Identity current;
    ShellRequest last;
    boolean present = true;
    Backend(int uid) { current = new Identity(uid, "binding-1"); }
    @Override public String id() { return "fake"; }
    @Override public String displayName() { return "假后端"; }
    @Override public boolean isAvailable() { return present; }
    @Override public boolean isPresent() { return present; }
    @Override public String unavailableReason() { return "不可用"; }
    @Override public Identity identity() { return current; }
    @Override public ShellRequest.ShellResult execute(ShellRequest request, ShellRequest.ShellOutputSink sink) {
      executions++;
      last = request;
      assertTrue(request.matchesIdentity(current));
      return new ShellRequest.ShellResult(0, "done", "", false, false);
    }
  }

  private ToolContext context(Settings settings, ToolExecutionAuditPort audit, AtomicBoolean cancelled) {
    return ToolContext.builder().homePath("/w").conversationId("c").settings(settings)
        .executionScope(ToolExecutionScope.forRun("c", audit, cancelled::get).child("call", "test_tool")).build();
  }

  @Test void rootOnlyAcceptsCompletePositiveGrammar() {
    Settings settings = new Settings();
    for (int uid : new int[] {0, 2000}) {
      for (String command : List.of("id", "/system/bin/id -u", "getprop ro.build.version.sdk", "ps -A",
          "dumpsys battery", "dumpsys activity activities", "dumpsys gfxinfo com.example.app",
          "logcat -d -t 200 -b crash -v threadtime '*:E'", "cat /proc/meminfo", "wm size",
          "screencap -p /app/phone/screen_1.png", "uiautomator dump /app/phone/acs_ui_dump_1_1.xml")) {
        var decision = ShellSafetyPolicy.classify(command, uid, settings);
        assertEquals(ShellSafetyPolicy.Tier.DIAGNOSTIC, decision.tier, command);
        assertTrue(decision.command.startsWith("'/system/bin/"), command);
      }
      for (String command : List.of("am start -W -n com.example.app/.Main", "am force-stop com.example.app",
          "pm clear com.example.app", "input tap 100 200", "input swipe 1 2 3 4 500",
          "input keyevent BACK", "input text 'hello%sit'\\''s'", "settings put system screen_brightness 100")) {
        assertEquals(ShellSafetyPolicy.Tier.CONFIRM_ONCE,
            ShellSafetyPolicy.classify(command, uid, settings).tier, command);
      }
    }
  }

  @Test void unknownDestructiveAndCompoundCommandsNeverCreateProcess() {
    for (int uid : new int[] {0, 2000}) {
      Settings settings = new Settings();
      Backend backend = new Backend(uid);
      ControlledShellBackend controlled = new ControlledShellBackend(backend,
          context(settings, event -> {}, new AtomicBoolean()));
      for (String command : List.of("frida-server -v", "/data/local/tmp/frida-server --version",
          "su -c id", "sh -c id", "python /tmp/script.py", "dumpsys battery set level 50",
          "dumpsys activity kill-all", "settings put global adb_enabled 0", "pm clear com.android.systemui",
          "am force-stop com.android.systemui", "unknown --help", "kill -9 1", "setenforce 0",
          "reboot", "dd if=/tmp/x of=/dev/block/sda", "rm -rf /system", "id; id",
          "id | cat", "id > /tmp/x", "id &", "$(id)", "id\nid", "id `id`", "id $UID",
          "logcat -d", "logcat -c", "logcat -d -t 0", "logcat -d -t 20 -f /tmp/x",
          "screencap -p /system/x", "uiautomator dump /sdcard/x", "input keyevent 26")) {
        assertFalse(controlled.execute(new ShellRequest(command, "/w", 1000, null), null).isSuccess(), command);
      }
      assertEquals(0, backend.executions);
      assertEquals(0, settings.confirmations);
    }
  }

  @Test void compatibilityRequiresEveryApprovalAndBlocksKnownElevation() {
    Settings settings = new Settings();
    Backend backend = new Backend(10234);
    ControlledShellBackend controlled = new ControlledShellBackend(backend,
        context(settings, event -> {}, new AtomicBoolean()));
    ShellRequest request = new ShellRequest("printf hello", "/w", 1000, null);
    assertTrue(controlled.execute(request, null).isSuccess());
    assertTrue(controlled.execute(request, null).isSuccess());
    assertEquals(2, settings.confirmations);
    settings.allow = false;
    assertFalse(controlled.execute(request, null).isSuccess());
    for (String command : List.of("su -c id", "python -c 'import os; os.system(\"reboot\")'",
        "dd if=x of=/dev/block/sda", "rm -rf /system", "setenforce 0")) {
      assertFalse(controlled.execute(new ShellRequest(command, "/w", 1000, null), null).isSuccess());
    }
    assertEquals(2, backend.executions);
  }

  @Test void approvalCannotSurviveIdentityChangeOrCancellation() {
    Settings settings = new Settings();
    Backend backend = new Backend(0);
    AtomicBoolean cancelled = new AtomicBoolean();
    ControlledShellBackend controlled = new ControlledShellBackend(backend,
        context(settings, event -> {}, cancelled));
    ShellRequest request = new ShellRequest("input tap 1 2", "/w", 1000, null);
    settings.duringApproval = () -> backend.current = new ShellBackend.Identity(0, "binding-2");
    assertFalse(controlled.execute(request, null).isSuccess());
    settings.duringApproval = () -> cancelled.set(true);
    assertFalse(controlled.execute(request, null).isSuccess());
    assertEquals(0, backend.executions);
  }

  @Test void preparedTicketIsSingleUseAndRechecksAtDispatch() {
    Settings settings = new Settings();
    Backend backend = new Backend(0);
    List<ToolExecutionAuditPort.Event> events = new ArrayList<>();
    ControlledShellBackend controlled = new ControlledShellBackend(backend,
        context(settings, events::add, new AtomicBoolean()));
    var request = new ShellRequest("id -u", "/w", 1000, null);
    var ticket = controlled.prepare(request);
    assertTrue(ticket.execute(null, null).isSuccess());
    assertFalse(ticket.execute(null, null).isSuccess());
    assertEquals(1, backend.executions);
    assertEquals("'/system/bin/id' '-u'", backend.last.getCommand());
    assertEquals(ToolExecutionAuditPort.Stage.FINISHED, events.get(events.size() - 1).getStage());
    ticket = controlled.prepare(request);
    backend.current = new ShellBackend.Identity(2000, "new-service");
    assertFalse(ticket.execute(null, null).isSuccess());
    assertEquals(1, backend.executions);
  }

  @Test void unknownIdentityMissingScopeAndAuditFailureFailClosed() {
    Settings settings = new Settings();
    Backend backend = new Backend(-1);
    var request = new ShellRequest("id", "/w", 1000, null);
    assertFalse(new ControlledShellBackend(backend, null).execute(request, null).isSuccess());
    assertFalse(new ControlledShellBackend(backend,
        context(settings, event -> {}, new AtomicBoolean())).execute(request, null).isSuccess());
    backend.current = new ShellBackend.Identity(0, "known");
    ControlledShellBackend controlled = new ControlledShellBackend(backend,
        context(settings, event -> {
          if (event.getStage() == ToolExecutionAuditPort.Stage.DISPATCHING) throw new IOException("disk full");
        }, new AtomicBoolean()));
    assertThrows(ToolExecutionScope.AuditFailure.class, () -> controlled.execute(request, null));
    assertEquals(0, backend.executions);
  }

  @Test void controlledRegistryNeverFallsBack() {
    ShellBackendRegistry registry = new ShellBackendRegistry();
    Backend missing = new Backend(10234);
    missing.present = false;
    registry.register(missing);
    registry.register(new RootShellBackend());
    assertFalse(registry.forCall(null).resolveActive().isUsable());
    assertFalse(registry.forCall(null).resolve("absent").isUsable());
  }

  @Test void actualFridaToolIsDeniedEvenWhenOuterInvocationWasConfirmed() {
    Backend backend = new Backend(0);
    ShellBackendRegistry shells = new ShellBackendRegistry();
    shells.register(backend);
    ToolRegistry tools = new ToolRegistry();
    tools.register(new FridaHookTool(shells));
    ToolExecutor executor = new ToolExecutor(tools, null, null);
    Settings settings = new Settings();
    ToolContext context = context(settings, event -> {}, new AtomicBoolean());
    ToolCall call = new ToolCall("f", "frida_hook", "{\"action\":\"ps\"}");
    assertTrue(executor.execute(call, context).isError());
    assertTrue(executor.executeConfirmed(call, context).isError());
    assertEquals(0, backend.executions);
    assertEquals(0, settings.confirmations);
  }

  @Test void scriptChangedAfterApprovalNeverDispatches(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    java.nio.file.Path script = temp.resolve("script.py");
    java.nio.file.Files.writeString(script, "print(1)");
    Settings settings = new Settings();
    Backend backend = new Backend(10234);
    ControlledShellBackend controlled = new ControlledShellBackend(backend,
        context(settings, event -> {}, new AtomicBoolean()));
    var ticket = controlled.prepare(new ShellRequest("python '" + script.toString().replace('\\', '/') + "'", temp.toString(), 1000, null));
    java.nio.file.Files.writeString(script, "print(2)");
    assertThrows(SecurityException.class, () -> ticket.execute(null, null));
    assertEquals(0, backend.executions);
  }

  @Test void genericCodeNeverRunsUnderPrivilegedIdentity() {
    Settings settings = new Settings();
    ToolContext context = context(settings, event -> {}, new AtomicBoolean());
    for (int uid : new int[] {-1, 0, 2000}) {
      assertFalse(ControlledShellBackend.confirmCode(context, "python", uid, "print(1)", "/w"));
    }
    assertFalse(ControlledShellBackend.confirmCode(context, "python", 10234, "os.system('su -c id')", "/w"));
    assertEquals(0, settings.confirmations);
  }
}
