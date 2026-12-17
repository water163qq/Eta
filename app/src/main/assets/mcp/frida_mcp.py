#!/usr/bin/env python3
# Frida MCP server (stdio JSON-RPC 2.0), built into Eta/KS Code.
# Runs inside the Linux rootfs; talks to the local frida (device "local").
# Tools: frida_status, frida_ps, frida_apps, frida_devices,
#        frida_spawn, frida_attach, frida_script, frida_kill
import json
import sys
import time

PROTOCOL_VERSION = "2025-11-25"
SERVER_NAME = "frida-mcp"
SERVER_VERSION = "1.0.0"

TOOLS = [
    {
        "name": "frida_status",
        "description": "报告 frida-python 版本、local 设备是否可用，以及当前 frida-server 进程 PID（若可读 /proc）。",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "frida_devices",
        "description": "列出 frida 设备（local/usb 等）。",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "frida_ps",
        "description": "列出设备进程；可选 filter 按进程名子串过滤（不区分大小写）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "filter": {"type": "string", "description": "进程名过滤子串"},
                "limit": {"type": "integer", "description": "最多返回条数，默认 100，上限 500"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "frida_apps",
        "description": "列出可 spawn 的应用（identifier/name/pid）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "filter": {"type": "string", "description": "按 identifier 或 name 过滤"},
                "limit": {"type": "integer", "description": "最多返回条数，默认 100，上限 500"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "frida_spawn",
        "description": "spawn 一个应用包名，返回 pid。之后可用 frida_script(pid=...) 注入脚本。",
        "inputSchema": {
            "type": "object",
            "properties": {"target": {"type": "string", "description": "应用包名，例如 com.example.app"}},
            "required": ["target"],
            "additionalProperties": False,
        },
    },
    {
        "name": "frida_attach",
        "description": "attach 到一个 pid 或进程名，验证可连接。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "pid": {"type": "integer", "description": "进程 PID"},
                "target": {"type": "string", "description": "进程名（pid 未给时使用）"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "frida_script",
        "description": "向 pid 或进程名注入 JavaScript（Frida API：Java.perform、Interceptor.attach、send() 等），收集 send() 消息 duration_ms 毫秒后返回。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "pid": {"type": "integer", "description": "进程 PID（与 target 二选一）"},
                "target": {"type": "string", "description": "进程名或包名（pid 未给时使用）"},
                "script": {"type": "string", "description": "Frida JavaScript 源码"},
                "duration_ms": {"type": "integer", "description": "收集 send 消息时长，默认 5000，上限 60000"},
                "args": {"type": "string", "description": "可选 JSON 文本，脚本里可用 global.ETA_ARGS 读取"},
                "spawn": {"type": "boolean", "description": "为 true 时先 spawn target 再注入"},
            },
            "required": ["script"],
            "additionalProperties": False,
        },
    },
    {
        "name": "frida_kill",
        "description": "kill 一个 frida spawn 的 pid。",
        "inputSchema": {
            "type": "object",
            "properties": {"pid": {"type": "integer", "description": "要 kill 的 PID"}},
            "required": ["pid"],
            "additionalProperties": False,
        },
    },
]


def _text_result(payload):
    return {"content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}], "isError": False}


def _error_result(code, message):
    return {"content": [{"type": "text", "text": json.dumps({"ok": False, "error": code, "message": str(message)}, ensure_ascii=False)}], "isError": True}


def _get_device():
    import frida
    return frida.get_device("local")


def _handle_tool_call(name, arguments):
    try:
        import frida
    except Exception as e:
        return _error_result("FRIDA_PYTHON_MISSING", "frida python 不可用: %s" % e)

    version = getattr(frida, "__version__", "")
    try:
        if name == "frida_status":
            try:
                d = _get_device()
                devices = [{"id": x.id, "name": x.name, "type": x.type} for x in frida.enumerate_devices()]
                return _text_result({"ok": True, "frida_python": version, "local_ok": True, "devices": devices})
            except Exception as e:
                return _text_result({"ok": True, "frida_python": version, "local_ok": False, "error": str(e)})

        if name == "frida_devices":
            devices = [{"id": x.id, "name": x.name, "type": x.type} for x in frida.enumerate_devices()]
            return _text_result({"ok": True, "frida_python": version, "devices": devices})

        d = _get_device()

        if name == "frida_ps":
            flt = (arguments.get("filter") or "").lower()
            limit = int(arguments.get("limit") or 100)
            limit = max(1, min(500, limit))
            out = []
            for p in d.enumerate_processes():
                if flt and flt not in p.name.lower():
                    continue
                out.append({"pid": p.pid, "name": p.name})
                if len(out) >= limit:
                    break
            return _text_result({"ok": True, "count": len(out), "processes": out})

        if name == "frida_apps":
            flt = (arguments.get("filter") or "").lower()
            limit = int(arguments.get("limit") or 100)
            limit = max(1, min(500, limit))
            out = []
            for a in d.enumerate_applications():
                key = ((a.identifier or "") + " " + (a.name or "")).lower()
                if flt and flt not in key:
                    continue
                out.append({"identifier": a.identifier, "name": a.name, "pid": a.pid})
                if len(out) >= limit:
                    break
            return _text_result({"ok": True, "count": len(out), "applications": out})

        if name == "frida_spawn":
            target = arguments.get("target") or ""
            if not target:
                return _error_result("INVALID_ARGUMENT", "frida_spawn 需要 target（包名）")
            pid = d.spawn([target])
            return _text_result({"ok": True, "pid": pid, "target": target})

        if name == "frida_kill":
            pid = int(arguments.get("pid") or -1)
            if pid <= 0:
                return _error_result("INVALID_ARGUMENT", "frida_kill 需要 pid")
            d.kill(pid)
            return _text_result({"ok": True, "pid": pid})

        if name == "frida_attach":
            pid = int(arguments.get("pid") or -1)
            target = arguments.get("target") or ""
            if pid > 0:
                s = d.attach(pid)
            elif target:
                try:
                    s = d.attach(int(target))
                except Exception:
                    s = d.attach(target)
            else:
                return _error_result("INVALID_ARGUMENT", "frida_attach 需要 pid 或 target")
            result = {"ok": True, "pid": getattr(s, "pid", pid) or pid, "target": target}
            try:
                s.detach()
            except Exception:
                pass
            return _text_result(result)

        if name == "frida_script":
            js = arguments.get("script") or ""
            if not js.strip():
                return _error_result("INVALID_ARGUMENT", "frida_script 需要 script")
            pid = int(arguments.get("pid") or -1)
            target = arguments.get("target") or ""
            duration = int(arguments.get("duration_ms") or 5000)
            duration = max(100, min(60000, duration))
            spawn_flag = bool(arguments.get("spawn"))
            eta_args = arguments.get("args") or ""
            messages = []
            session = None
            spawned_pid = None
            try:
                if pid > 0:
                    session = d.attach(pid)
                elif spawn_flag and target:
                    spawned_pid = d.spawn([target])
                    session = d.attach(spawned_pid)
                elif target:
                    try:
                        session = d.attach(int(target))
                    except Exception:
                        session = d.attach(target)
                elif spawned_pid:
                    session = d.attach(spawned_pid)
                if session is None:
                    return _error_result("INVALID_ARGUMENT", "frida_script 需要 pid、target 或 spawn+target")
                if eta_args:
                    js = "global.ETA_ARGS = " + eta_args + ";\n" + js
                script = session.create_script(js)

                def on_message(message, data):
                    try:
                        messages.append({
                            "message": message,
                            "data": data.hex()[:400] if isinstance(data, (bytes, bytearray)) else None,
                        })
                    except Exception:
                        messages.append({"message": str(message)[:1000]})

                script.on("message", on_message)
                script.load()
                if spawned_pid:
                    try:
                        d.resume(spawned_pid)
                    except Exception:
                        pass
                time.sleep(duration / 1000.0)
                try:
                    session.detach()
                except Exception:
                    pass
                return _text_result({
                    "ok": True,
                    "pid": getattr(session, "pid", pid) or pid,
                    "spawned_pid": spawned_pid,
                    "messages": messages[:200],
                    "message_count": len(messages),
                })
            except Exception as e:
                return _error_result("FRIDA_SCRIPT_FAILED", e)

        return _error_result("UNKNOWN_TOOL", "未知工具: %s" % name)
    except Exception as e:
        return _error_result("FRIDA_ERROR", e)


def _send(msg):
    sys.stdout.write(json.dumps(msg, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        msg_id = req.get("id")
        method = req.get("method") or ""
        params = req.get("params") or {}
        if msg_id is None:
            continue  # notification (notifications/initialized)
        try:
            if method == "initialize":
                _send({
                    "jsonrpc": "2.0", "id": msg_id,
                    "result": {
                        "protocolVersion": PROTOCOL_VERSION,
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                    },
                })
            elif method == "tools/list":
                _send({"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}})
            elif method == "tools/call":
                name = params.get("name") or ""
                arguments = params.get("arguments") or {}
                result = _handle_tool_call(name, arguments)
                _send({"jsonrpc": "2.0", "id": msg_id, "result": result})
            elif method == "ping":
                _send({"jsonrpc": "2.0", "id": msg_id, "result": {}})
            else:
                _send({"jsonrpc": "2.0", "id": msg_id,
                       "error": {"code": -32601, "message": "Method not found: %s" % method}})
        except Exception as e:
            _send({"jsonrpc": "2.0", "id": msg_id,
                   "error": {"code": -32603, "message": str(e)}})


if __name__ == "__main__":
    main()
