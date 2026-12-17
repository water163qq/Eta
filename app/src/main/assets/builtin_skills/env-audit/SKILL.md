---
name: env-audit
description: 基于当前 Skill 与 MCP 的环境链路审计。用户说“根据当前Skill、MCP去检查还有哪些环境、工具没补全，哪些链路是断开的，哪些是看起来好的但是不能使用的”（或环境查缺/查漏补缺/环境体检）时使用；逐项跑真实命令，区分「未补全 / 链路断开 / 假就绪」三类结论并给修复命令。
metadata:
  version: "3"
  triggers: 根据当前Skill、MCP去检查还有哪些环境、工具没补全,哪些链路是断开的,看起来好的但是不能使用,还有哪些环境、工具没补全,当前环境还有哪些是没补全的,查缺补漏,查漏补缺,环境查缺,环境体检,环境审计,环境自检,链路检查,环境补齐
tools:
  - python3
  - node
  - java
  - jadx
  - apktool
  - smali
  - rea
  - jadx-headless-mcp
  - procps
  - r2
  - nmap
  - binwalk
  - frida-tools
  - git
  - file
  - unzip
  - gdb
  - strace
  - upx
  - sqlmap
  - tshark
---

# 环境链路审计（Skill × MCP → 环境/工具）

用户要求检查环境时，做一次「以当前 Skill 与 MCP 为纲」的完整审计：先列出装了哪些 Skill、挂了哪些 MCP，
再按它们声明的工具链逐项跑真实命令，最后把结论分成三类：

- **A 未补全**：环境/档案/工具根本没装（命令不存在、标记缺失）。
- **B 链路断开**：上游就绪但下游缺位，链路走不通。例：`frida` CLI 有但设备侧无 frida-server / 无 root；
  `jadx` 有但 JDK 丢失（JAVA_HOME 悬空）；REA 的 `provider.env` 指向的文件不存在；`/workspace/mounts/` 为空（共享目录未挂载）；MCP 服务器已配置但无法连通。
- **C 假就绪**：看起来好、实际不能用。例：标记/命令存在但执行即失败、退出码非 0、动态库缺失
  （musl/glibc 混装）、架构不符、需要联网而网络不通、需要 root/frida-server 而当前没有。

硬性规则：
- 每条结论都要有真实命令输出支撑；禁止凭印象说“已安装/应该能用”。
- **两级验证**：先 `command -v` 查存在，再真实执行一次并检查退出码（`<cmd> --version >/dev/null 2>&1; echo $?`）。
  只存在但执行失败 → 归入 C（假就绪），不要归入已就绪。
- 输出精简：版本行取 `head -1`；失败时保留关键错误行（如 `error while loading shared libraries: ...`）。
- 最后必须给出修复路径与建议顺序，并可在用户确认后直接补装。

## 步骤 0：列出当前 Skill 与 MCP（审计纲目）
- 技能：查看当前可用技能清单与其 frontmatter `tools:` 声明（技能索引已在上下文里；需要细节用 `skills_read` 读取对应 SKILL.md）。
  逐个把「技能 → 需要的工具」记成清单（例如 apk-reverse → jadx/apktool/smali/frida-tools；动态调试 → frida-tools + 设备侧 frida-server）。
- MCP：内置 REA 逆向引擎（rea CLI + jadx-headless-mcp JAR）与用户配置的 MCP 服务器。
  本轮已挂载的 MCP 工具就是「当前 MCP 面」；对每个 MCP 做一次最小调用验证连通性，失败即为 B/C 类。
- 若某技能/ MCP 依赖的组别整体缺失，直接落入 A 类并给出安装入口。

## 步骤 1：Linux 环境与档案标记
```sh
cat /.milkcode-environment-ready 2>/dev/null || echo NO_ENV
ls -1a / | grep '^\.milkcode-'
cat /.milkcode-* 2>/dev/null
```
标记对照：`/.milkcode-common-tools-ready`（基础工具）、`/.milkcode-python-tools-ready`（Python/uv）、
`/.milkcode-node-tools-ready`（Node.js/npm）、`/.milkcode-apk-analysis-ready`（APK 分析）、
`/.milkcode-rea-tools-ready`（REA 引擎）、`/.milkcode-full-toolkit-ready`（全量工具）、
`/opt/milkcode/.milkcode-bundled-tools`（内置离线工具）。
若没有任何 `.milkcode-*` 标记：Linux 环境未安装 → 报告并引导「设置 → Linux 工具环境」安装发行版，不再继续逐条检查。

## 步骤 2：基础与内置工具
```sh
for c in curl jq git file unzip xz python3 uv node npm; do printf '%-8s ' "$c"; command -v "$c" >/dev/null 2>&1 && "$c" --version 2>&1 | head -1 || echo MISSING; done
```
## 步骤 3：APK 分析链路（JDK 是常见断点）
```sh
java -version 2>&1 | head -1; echo "JAVA_HOME=$JAVA_HOME"
jadx --version; apktool --version 2>&1 | head -1; smali --version 2>&1 | head -1; baksmali --version 2>&1 | head -1
```
JDK 存在但 JAVA_HOME 悬空 / jadx 报找不到 java → B 类（链路断开）。

## 步骤 4：REA / MCP 链路
```sh
rea --version; ls -1 /opt/rea/ 2>/dev/null
cat /opt/rea/provider.env 2>/dev/null
# provider.env 指向的文件是否真的存在（REA_* 断链最常见）
sed -n 's/^[A-Z_]*=//p' /opt/rea/provider.env 2>/dev/null | while read -r p; do case "$p" in /*) [ -e "$p" ] || echo "MISSING_TARGET: $p";; esac; done
# 期望注册（缺失即对应 REA provider missing）：REA_UNBLOB_COMMAND / REA_WAKARU_COMMAND /
# REA_SIGROK_COMMAND / REA_SIGROK_PRLIMIT_COMMAND / REA_TSHARK_COMMAND / REA_PWNTOOLS_PYTHON /
# REA_WABT_BIN_DIRECTORY；binwalk 仅 3.x 注册（2.x 不注册，固件提取以 unblob 为主路径）。
/usr/bin/python3 -c "import pwn, elftools, capstone; print('py-stack ok')" 2>/dev/null || \
  /opt/rea/pwntools-venv/bin/python3 -c "import pwn; print('venv ok')" 2>/dev/null || echo NO_PWN_STACK
```
## 步骤 5：全量工具（存在性 + 可执行性）
```sh
for c in r2 rabin2 gdb strace ltrace upx patchelf binwalk unsquashfs 7z xxd nmap tcpdump tshark socat sqlmap mitmproxy; do
  if command -v "$c" >/dev/null 2>&1; then "$c" --version >/dev/null 2>&1 || "$c" -v >/dev/null 2>&1 || "$c" -V >/dev/null 2>&1 \
    && echo "OK   $c" || echo "BROKEN $c（存在但执行失败，疑似缺库/参数不支持）"; else echo "MISSING $c"; fi
done
python3 -c "import frida; print('frida-python', frida.__version__)" 2>/dev/null || echo MISSING frida-python
frida --version 2>/dev/null || echo MISSING frida-cli
python3 -c "import androguard; print('androguard ok')" 2>/dev/null || echo MISSING androguard
js-beautify --version 2>/dev/null || echo MISSING js-beautify
wakaru --version 2>/dev/null || echo MISSING wakaru
adb version 2>/dev/null | head -1; sigrok-cli --version 2>/dev/null | head -1
unblob --version 2>/dev/null; python3 -c "import r2pipe; print('r2pipe ok')" 2>/dev/null || echo MISSING r2pipe; python3 -c "import capstone, elftools, unicorn, pwn; print('py-stack ok')" 2>/dev/null || echo NO_PY_STACK
```
## 步骤 6：假就绪与断链专项探针
```sh
# 动态库/架构：musl 环境常见的 "not found" 假就绪
for c in r2 radare2 gdb upx sqlmap nmap; do p=$(command -v "$c" 2>/dev/null) || continue; file "$p" | head -1; ldd "$p" 2>&1 | grep -i 'not found' && echo "BROKEN_LIB $c"; done
# Frida 链路：Linux 侧 CLI 与 Android 侧 server/root 是两段
frida --version 2>/dev/null && { ls /data/local/tmp 2>/dev/null | grep -i frida || echo "FRIDA_SERVER_MISSING（设备侧未部署，Hook 链路断开）"; }
# 设备侧连接验证（设备内不适用 -U）：返回进程列表 = Hook 链路可用
frida-ps -H 127.0.0.1:27042 2>&1 | head -3 || echo "FRIDA_CONNECT_FAILED（先到 设置 → Linux 工具环境 → Frida 设备侧 安装并启动）"
# 共享目录链路
ls /workspace/mounts/ 2>/dev/null || echo "MOUNTS_EMPTY（未挂载共享目录，文件链路断开）"
# 网络链路（装不上的根因排查）
curl -sS -m 8 -o /dev/null -w 'npmmirror=%{http_code}\n' https://registry.npmmirror.com 2>&1 | tail -1
```
MCP（用户配置的服务器）：对已挂载的每个 MCP 工具做一次最小调用；返回连接错误/超时 → B 类（已配置但不可用）。

## 步骤 7：输出模板
```
环境链路审计（<发行版> / proot，主管：当前 Skill 与 MCP）

A 未补全（缺环境/缺工具）
  - 首选修复：设置 → Linux 工具环境 → **一键安装**（自动补齐：APK 分析组件 + REA 逆向引擎 + 全部 Skill/MCP 依赖的工具包 +
    Frida 设备侧 frida-server 推送启动；Debian 下用 musl 运行库 + Alpine apk 回退安装 radare2 全家桶（/opt/musl-r2），
    并安装 frida-tools/androguard/pwntools/mitmproxy/r2pipe 等 Python 分析栈）
  - 单项补装（可选）：Alpine 用 milkcode-apk install <包名>；Debian 用 milkcode-apt install <包名>

B 链路断开（上游有、下游缺）
  - frida：Linux CLI ✓，但设备侧无 frida-server → Hook 不可用（修复：设置 → Linux 工具环境 → Frida 设备侧 安装并启动；需设备 root）
  - jadx：二进制 ✓，但 JAVA_HOME 悬空 → 执行失败

C 假就绪（存在但不可用）
  - <工具>：`--version` 退出码 non-zero / 缺 libxxx.so → 需重装或补库

证据：<每条一行真实输出>
建议顺序：先装 REA 引擎（带 capstone/pwntools + jadx-headless-mcp），再补全量工具缺口与 Python 组件，最后重跑本审计。
需要我现在补装哪几项？
```
修复后重跑对应检查并报告变化；仍缺失的说明原因（镜像缺包 / 网络失败 / 设备不支持 / 需要 root），不要假装成功。