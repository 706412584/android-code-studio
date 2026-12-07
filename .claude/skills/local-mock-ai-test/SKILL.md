---
name: local-mock-ai-test
description: 用手机本地的 mock provider（127.0.0.1:18080 SSE）驱动 ACS AI 助手执行真实工具调用——外网差/模型不稳时做 agent 工具链端到端测试的唯一路径，也适合跑 mcu_flash 等需要串口的实机流程（mock 下达指令、工具真执行、结果进会话历史）。**任何「想验证 AI 工具执行链路但不想依赖线上模型」的测试先用它**。不适用于验证模型输出质量（mock 的回复是假文案）。
---

# 本地 mock AI 测试（不依赖外网的 agent 工具循环）

## 适用场景

- **外网差 / 模型服务不稳**时测 ACS 的 agent 工具链：mock provider 按预置队列
  下发工具调用（`mcu_flash`、`mcu_backup`、`file_read`……），**工具真实执行**，
  结果写进会话历史——整条 AgentSession→ToolExecutor→工具→串口/文件系统链路
  都被压过，唯独不碰模型 API。
- **实机硬件流程**（烧录/备份）：mock 下指令 + u2 监视 USB 弹窗 + logcat 断言
  工具结果，全程零外网。
- 复现「第 N 轮工具调用后失败」类问题：队列精确控制调用次数与参数。

**不适用**：验证模型回复质量/提示词效果（mock 文案是假的）。

## 原理（一分钟理解）

```
ACS agent 循环 ──HTTP──> 127.0.0.1:18080 (mock server, Termux python)
                          │  按「会话里 tool 消息数」决定下一个动作：
                          │    已发工具调用数 < 队列长度 → 回 tool_calls chunk（SSE）
                          │    否则 → 回 stop 文案
                          ▼
                      ACS 执行工具 → 结果进历史 → 再问 mock → … → 队列耗尽收尾
```

关键设计：**mock 无状态**。每轮请求里数 `role=="tool"` 的消息数 = 已消费数，
取 `CALLS[done_calls]` 下一个——所以**旧会话（已消费过调用）会直接收尾**，
必须**新开会话**触发（这是头号坑）。

## 资产位置（持久，勿删）

| 文件 | 作用 |
|---|---|
| `F:/acs-build-cache/mcu-verify/mock-server.py` | SSE mock server（OpenAI 兼容 chat/completions） |
| `F:/acs-build-cache/mcu-verify/providers-mock.json` | 指向 mock 的 provider 配置（custom → baseUrl 127.0.0.1:18080/v1，模型名 mock） |
| `F:/acs-build-cache/mcu-verify/providers-backup.json` | **原 provider 备份**（恢复 agnes 用） |
| `F:/acs-build-cache/mcu-verify/probe.py` | 端口探针（回 `STATUS 200` 即 mock 活着） |

## 操作序列（五步）

### ① 推脚本 + 起 mock（带调用队列）

```bash
export MSYS_NO_PATHCONV=1 MS22_ARG_CONV_EXCL='*'
DEV=192.168.1.5:5555   # WiFi adb（黑鲨）；串口板占 OTG 时必须走 WiFi
ADB=/d/android/platform-tools/adb.exe

# 队列写在命令行：[[工具名, 参数JSON], ...]
$ADB -s $DEV push "F:/acs-build-cache/mcu-verify/mock-server.py" /data/local/tmp/
$ADB -s $DEV shell 'su -c "cp /data/local/tmp/mock-server.py /data/data/com.tom.rv2ide/files/home/"'
$ADB -s $DEV shell "run-as com.tom.rv2ide sh -c \"cd files/home && setsid ../usr/bin/python3 mock-server.py '[[\\\"mcu_flash\\\", {\\\"firmware_path\\\": \\\"x.bin\\\"}]]' >/dev/null 2>&1 < /dev/null &\" "
sleep 2
$ADB -s $DEV shell 'run-as com.tom.rv2ide sh -c "cd files/home && ../usr/bin/python3 probe.py"'
# 期望输出：STATUS 200
```

python 路径注意：`run-as com.tom.rv2ide` 的 cwd 是 `/data/data/<pkg>/`，
python 在 `files/usr/bin/python3`（**ACS 内嵌 Termux 前缀**，非系统 python），
相对路径写 `../usr/bin/python3`；脚本放 `files/home/`。

### ② 切 provider 指向 mock

```bash
$ADB -s $DEV push "F:/acs-build-cache/mcu-verify/providers-mock.json" /data/local/tmp/providers.json
$ADB -s $DEV shell 'su -c "cp /data/local/tmp/providers.json /data/data/com.tom.rv2ide/files/ai/providers.json"'
```

> providers.json 是**运行时读**的，但 ACS 启动时缓存——切完 provider
> **必须 force-stop 重启 ACS** 才生效。
>
> ⚠️ 其他会话/流程可能把它改回真 provider（发生过）——测试前先 cat 确认。

### ③ 重启 ACS → 新开会话 → 选 mock 模型 → 发消息

```python
# u2 部分（配合 android-ui-test 技能）
import uiautomator2 as u2, time, re, threading
d = u2.connect("192.168.1.5:5555")
# （冷启后处理"恢复项目"弹窗→否；进小栈）
# 新会话：抽屉(汉堡 x=70,y=160) → 搜索框右侧 +(x=620,y=270)
# 模型选 mock：点模型名(agnes-xxx) → 列表里点分组 custom (2)（在 y≈1225 行
#   点它展开）→ 点 mock
e = d(className="android.widget.EditText"); e.click(); e.set_text("执行")
# 发送键：无稳定 id——像素扫深棕圆钮（R 70-180>G 40-120>B 20-100, r-b>25），
#   取 30px 网格最大簇中心 +15。见下方完整代码。
```

**新会话是硬要求**（见原理）。发送键扫描片段：

```python
img = d.screenshot(); px = img.load()
found = [(x,y) for y in range(int(img.size[1]*0.45), img.size[1]-100, 3)
         for x in range(700, img.size[0], 3)
         if 70<=px[x,y][0]<=180 and 40<=px[x,y][1]<=120 and 20<=px[x,y][2]<=100
         and px[x,y][0]-px[x,y][2] > 25 and px[x,y][0] > px[x,y][1]]
if found:
    from collections import Counter
    (cx,cy),_ = Counter(((x//30)*30,(y//30)*30) for x,y in found).most_common(1)[0]
    d.click(cx+15, cy+15)
```

### ④ 硬件流程：监视线程点 USB 权限弹窗（第一次必弹）

```python
stop = False
def watch():
    while not stop:
        try:
            xml = d.dump_hierarchy()
            texts = [t for t in re.findall(r'text="([^"]{1,30})"', xml) if t]
            if "确定" in texts and "取消" in texts and "USB" in xml[:20000]:
                d(text="确定").click(); print("[监视] USB 弹窗→确定")
        except Exception: pass
        time.sleep(0.7)
threading.Thread(target=watch, daemon=True).start()
# 发消息前就启动——弹窗在工具执行第 1-5 秒内出现，晚了会漏
```

USB 断链重连（mcu 大流量烧录会发生）→ **再次弹权限** → 监视线程兜住。
断链后 Android USB 栈可能脏掉（设备在 sysfs 但 ACS 枚举不到）→ 需物理重插。

### ⑤ 断言 + 恢复

```bash
# 工具执行结果从 logcat 断言（app pid）：
APID=$($ADB -s $DEV shell pidof com.tom.rv2ide)
$ADB -s $DEV logcat -d --pid=$APID -t 2000 | grep -aA3 "Tool failed\|tool_execution"
# mcu 协议级：System.err 的 "acs-mcu: cmd=0x.." 序列（命令级诊断日志）

# 测完必须恢复真 provider + 杀 mock：
$ADB -s $DEV push "F:/acs-build-cache/mcu-verify/providers-backup.json" /data/local/tmp/providers.json
$ADB -s $DEV shell 'su -c "cp /data/local/tmp/providers.json /data/data/com.tom.rv2ide/files/ai/providers.json"'
$ADB -s $DEV shell 'su -c "pkill -f mock-server"'   # ⚠️ pkill 与 cp 同 shell 会自杀，分两条
```

## 已知坑（全部实测）

1. **SSE 必需**：非流式 JSON 会报「SSE 流被中断」——mock 必须回
   `data: {...chunk}\n\n` + `finish chunk` + `data: [DONE]`。
2. **旧会话直接收尾**：mock 按消息里的 tool 结果数推进，重试过的会话
   队列已消费 → 新建会话。
3. **providers.json 会被别的流程改回**：RN 会话恢复配置时改回过 agnes
   ——测试前 `su -c cat` 确认 baseUrl 是 127.0.0.1。
4. **切 provider 要重启 ACS**（运行时缓存）。
5. **pkill 自杀**：`su -c "pkill -f mock-server; cp ..."` 同 shell 会把
   自己也杀掉——分开执行。
6. **发送键无 id**：Compose 按钮对 a11y 不可见，只能像素扫描（代码见上）。
7. logcat `-t 2000` 截断：长时间烧录的前段命令会被滚掉，断言失败时
   先数 `cmd=0x3` 总量（块数）再看序列尾部。

## 依赖

- ACS 内嵌 Termux 的 python3（`files/usr/bin/python3`，python_exec 工具同款）
- WiFi adb（192.168.1.5:5555）——OTG 口被串口板占用时唯一调试通道
- 与 android-ui-test 技能配合（u2 操作 + 弹窗监视）
