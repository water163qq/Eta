#!/usr/bin/env python3
# Eta/KS Code Frida one-shot helper. Reads JSON from stdin, prints ETA_FRIDA_JSON:{...}.
import json, sys, time

def emit(obj):
    print("ETA_FRIDA_JSON:" + json.dumps(obj, ensure_ascii=False))
    sys.stdout.flush()

def fail(code, msg):
    emit({"ok": False, "error": code, "message": str(msg)[:2000]})
    sys.exit(0)

def main():
    raw = sys.stdin.read()
    req = json.loads(raw) if raw.strip() else {}
    action = (req.get("action") or "status").lower()
    try:
        import frida
    except Exception as e:
        fail("FRIDA_PYTHON_MISSING", "frida python 不可用: %s" % e)
        return
    version = getattr(frida, "__version__", "")

    def get_device():
        try:
            return frida.get_device("local")
        except Exception as e:
            fail("FRIDA_DEVICE_UNAVAILABLE", e)
            return None

    if action == "status":
        data = {"ok": True, "frida_python": version, "device": "local"}
        try:
            data["local_ok"] = True
            data["devices"] = [{"id": d.id, "name": d.name, "type": d.type} for d in frida.enumerate_devices()]
        except Exception as e:
            data["local_ok"] = False
            data["error"] = str(e)
        emit(data)
        return

    if action == "devices":
        try:
            ds = [{"id": d.id, "name": d.name, "type": d.type} for d in frida.enumerate_devices()]
            emit({"ok": True, "frida_python": version, "devices": ds})
        except Exception as e:
            fail("FRIDA_DEVICES_FAILED", e)
        return

    d = get_device()
    if d is None:
        return
    if action == "ps":
        flt = (req.get("filter") or "").lower()
        out = []
        for p in d.enumerate_processes():
            if flt and flt not in p.name.lower():
                continue
            out.append({"pid": p.pid, "name": p.name})
            if len(out) >= 200:
                break
        emit({"ok": True, "count": len(out), "processes": out})
        return

    if action == "apps":
        out = []
        try:
            for a in d.enumerate_applications():
                out.append({"identifier": a.identifier, "name": a.name, "pid": a.pid})
        except Exception as e:
            fail("FRIDA_APPS_FAILED", e)
        emit({"ok": True, "count": len(out), "applications": out[:200]})
        return

    if action == "spawn":
        tgt = req.get("target") or ""
        if not tgt:
            fail("INVALID_ARGUMENT", "spawn 需要 target（包名）")
        try:
            pid = d.spawn([tgt])
            emit({"ok": True, "action": "spawn", "pid": pid, "target": tgt})
        except Exception as e:
            fail("FRIDA_SPAWN_FAILED", e)
        return

    if action == "kill":
        try:
            pid = int(req.get("pid") or -1)
            d.kill(pid)
            emit({"ok": True, "action": "kill", "pid": pid})
        except Exception as e:
            fail("FRIDA_KILL_FAILED", e)
        return

    if action == "attach":
        tgt = req.get("target") or ""
        try:
            pid = int(req.get("pid") or -1)
            if pid > 0:
                s = d.attach(pid)
            elif tgt:
                try:
                    s = d.attach(int(tgt))
                except Exception:
                    s = d.attach(tgt)
            else:
                fail("INVALID_ARGUMENT", "attach 需要 pid 或 target")
                return
            emit({"ok": True, "action": "attach", "pid": getattr(s, "pid", None) or pid, "target": tgt})
        except Exception as e:
            fail("FRIDA_ATTACH_FAILED", e)
        return

    if action == "run_script":
        pid = int(req.get("pid") or -1)
        tgt = req.get("target") or ""
        js = req.get("script") or ""
        if not js.strip():
            fail("INVALID_ARGUMENT", "run_script 需要 script（JavaScript 源码）")
        extra_args = req.get("args")
        if extra_args:
            js = "globalThis.ETA_ARGS = " + str(extra_args) + ";\n" + js
        duration = max(100, min(60000, int(req.get("duration_ms") or 5000)))
        messages = []
        try:
            session = None
            spawn_mode = bool(req.get("spawn"))
            if spawn_mode and tgt:
                pid = d.spawn([tgt])
                session = d.attach(pid)
            elif pid > 0:
                session = d.attach(pid)
            elif tgt:
                try:
                    session = d.attach(int(tgt))
                except Exception:
                    session = d.attach(tgt)
            if session is None:
                fail("INVALID_ARGUMENT", "run_script 需要 pid 或 target")
                return
            target_pid = getattr(session, "pid", None) or pid
            script = session.create_script(js)
            def on_message(message, data):
                try:
                    messages.append({"message": message, "data": (data.hex()[:400] if isinstance(data, (bytes, bytearray)) else None)})
                except Exception:
                    messages.append({"message": str(message)[:1000]})
            script.on("message", on_message)
            script.load()
            if spawn_mode and tgt:
                try:
                    d.resume(target_pid)
                except Exception:
                    pass
            time.sleep(duration / 1000.0)
            try:
                session.detach()
            except Exception:
                pass
            emit({"ok": True, "action": "run_script", "pid": target_pid, "messages": messages[:200], "message_count": len(messages)})
        except Exception as e:
            fail("FRIDA_SCRIPT_FAILED", e)
        return

    fail("UNKNOWN_ACTION", "不支持的 action: %s" % action)

main()
