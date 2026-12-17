#!/usr/bin/env python3
# KS Code 逆向工具箱后端（reverse_tool.py）
# 从 stdin 读 JSON，输出一行 `ETA_REVERSE_JSON:{...}`。
# action:
#   apk_info      manifest/证书/权限审计
#   apk_diff      两个 APK 对比（类/权限/URL/证书）
#   apk_index     为 APK 建索引（类/方法/字符串/URL）
#   apk_search    按 kind+query 搜索索引
#   bin_patch     对文件按偏移 patch（hex）
#   asm           用 rasm2 汇编/反汇编（x86/arm/arm64）
#   rebuild_apk   apktool b -> apksigner sign
#   frida_template 返回内置 Frida JS 模板（ssl_unpin/root_bypass/java_method/native_export/dex_dump）
#   net_capture   mitmproxy 抓包 start/stop/status
#   dex_dump_script 返回 frida 内存 dex dump 脚本
import json
import os
import sys
import hashlib
import subprocess
import time
import shutil


def emit(obj):
    print("ETA_REVERSE_JSON:" + json.dumps(obj, ensure_ascii=False))
    sys.stdout.flush()


def fail(code, msg):
    emit({"ok": False, "error": code, "message": str(msg)[:2000]})
    sys.exit(0)


def run(argv, timeout=120, cwd=None, env=None):
    try:
        p = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           timeout=timeout, cwd=cwd, env=env)
        return p.returncode, p.stdout.decode("utf-8", "ignore")
    except subprocess.TimeoutExpired:
        return -9, "TIMEOUT"
    except Exception as e:
        return -1, str(e)


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _androguard():
    try:
        from androguard.core.apk import APK
        return APK
    except Exception:
        try:
            from androguard.core.bytecodes.apk import APK
            return APK
        except Exception:
            return None


def _get_certs(apk_obj):
    out = []
    try:
        for c in apk_obj.get_certificates():
            out.append(c.sha256_fingerprint)
    except Exception:
        pass
    return out


def _safe(fn, default=None):
    try:
        return fn()
    except Exception:
        return default


def _get_certs(apk_obj):
    out = []
    try:
        for c in apk_obj.get_certificates():
            f = _safe(lambda: c.sha256_fingerprint)
            if f:
                out.append(f)
    except Exception:
        pass
    return out


def apk_info(path):
    APK = _androguard()
    if APK is None:
        return {"ok": False, "error": "ANDROGUARD_MISSING", "message": "androguard 不可用"}
    if not os.path.isfile(path):
        return {"ok": False, "error": "FILE_NOT_FOUND", "message": path}
    try:
        a = APK(path)
        info = {
            "ok": True,
            "path": path,
            "size": os.path.getsize(path),
            "sha256": sha256_file(path),
            "package": _safe(lambda: a.get_package()),
            "app_name": _safe(lambda: a.get_app_name()),
            "version_name": _safe(lambda: a.get_androidversion_name()),
            "version_code": _safe(lambda: a.get_androidversion_code()),
            "min_sdk": _safe(lambda: a.get_min_sdk_version()),
            "target_sdk": _safe(lambda: a.get_target_sdk_version()),
            "permissions": sorted(_safe(lambda: a.get_permissions(), []) or []),
            "activities": sorted(_safe(lambda: a.get_activities(), []) or []),
            "services": sorted(_safe(lambda: a.get_services(), []) or []),
            "receivers": sorted(_safe(lambda: a.get_receivers(), []) or []),
            "providers": sorted(_safe(lambda: a.get_providers(), []) or []),
            "is_signed": _safe(lambda: a.is_signed(), False),
            "certs_sha256": _get_certs(a),
            "main_activity": _safe(lambda: a.get_main_activity()),
        }
        try:
            info["debuggable"] = a.get_android_manifest_xml().getElementsByTagName("application")[0].getAttribute("android:debuggable")
        except Exception:
            info["debuggable"] = None
        exported = []
        for kind, getter in (("activity", "get_activity_exported"), ("service", "get_service_exported"),
                             ("receiver", "get_receiver_exported"), ("provider", "get_provider_exported")):
            fn = getattr(a, getter, None)
            if fn is None:
                continue
            for name in (info[kind + "s"] or []):
                try:
                    if fn(name) == "true" or fn(name) is True:
                        exported.append([kind, name])
                except Exception:
                    pass
        info["exported"] = exported
        return info
    except Exception as e:
        return {"ok": False, "error": "APK_INFO_FAILED", "message": str(e)}


def _dex_classes(path):
    """用 androguard 分析 APK 的 class/string/http url（可能较慢）。"""
    from androguard.core.apk import APK as APK_
    try:
        from androguard.misc import AnalyzeAPK
    except Exception:
        try:
            from androguard.core.analysis.analysis import Analysis
        except Exception:
            pass
        AnalyzeAPK = None
    a = APK_(path)
    classes = set()
    methods = set()
    strings = set()
    try:
        from androguard.core.dex import DEX
    except Exception:
        DEX = None
    if DEX is None:
        raise RuntimeError("androguard DEX 模块不可用")
    for dex in a.get_all_dex():
        try:
            d = DEX(dex)
        except Exception:
            continue
        try:
            for c in d.get_classes():
                cname = c.get_name()
                classes.add(cname)
                for m in c.get_methods():
                    try:
                        methods.add(cname + "#" + m.get_name())
                    except Exception:
                        pass
        except Exception:
            continue
        try:
            for s in d.get_strings():
                if len(s) >= 4:
                    strings.add(s)
        except Exception:
            pass
    return classes, methods, strings


def _is_interesting(s):
    if "http://" in s or "https://" in s:
        return True
    if "." in s and len(s) <= 120 and " " not in s and s.count(".") >= 1 and "/" not in s[:1]:
        # 粗略域名
        parts = s.split(".")
        if len(parts) >= 2 and all(0 < len(p) < 24 for p in parts[-3:]) and parts[-1].isalpha():
            return True
    return False


def _index_file(apk_path):
    key = hashlib.sha1((os.path.abspath(apk_path) + ":" + str(os.path.getmtime(apk_path))).encode()).hexdigest()[:12]
    return "/tmp/reverse_index_%s.json" % key


def apk_index(path, force=False):
    APK = _androguard()
    if APK is None:
        return {"ok": False, "error": "ANDROGUARD_MISSING", "message": "androguard 不可用"}
    if not os.path.isfile(path):
        return {"ok": False, "error": "FILE_NOT_FOUND", "message": path}
    out = _index_file(path)
    if (not force) and os.path.isfile(out):
        try:
            j = json.load(open(out, "r", encoding="utf-8"))
            j["ok"] = True
            j["cached"] = True
            return j
        except Exception:
            pass
    try:
        classes, methods, strings = _dex_classes(path)
    except Exception as e:
        return {"ok": False, "error": "APK_INDEX_FAILED", "message": str(e)}
    urls = sorted({s for s in strings if "http://" in s or "https://" in s})
    domains = sorted({s for s in strings if _is_interesting(s) and s not in urls})[:2000]
    data = {
        "ok": True,
        "apk": os.path.abspath(path),
        "index_path": out,
        "classes": sorted(classes),
        "methods": sorted(methods),
        "strings": sorted(strings)[:50000],
        "urls": urls,
        "domains": domains,
        "class_count": len(classes),
        "method_count": len(methods),
        "string_count": len(strings),
        "url_count": len(urls),
        "built_at": int(time.time()),
    }
    try:
        json.dump(data, open(out, "w", encoding="utf-8"), ensure_ascii=False)
    except Exception:
        pass
    return data


def _load_index(path):
    out = _index_file(path)
    if not os.path.isfile(out):
        return None
    try:
        return json.load(open(out, "r", encoding="utf-8"))
    except Exception:
        return None


def apk_search(path, query, kind, limit=80):
    idx = _load_index(path)
    if idx is None:
        r = apk_index(path, force=False)
        if not r.get("ok"):
            return r
        idx = _load_index(path)
        if idx is None:
            return {"ok": False, "error": "INDEX_UNAVAILABLE", "message": "索引不可用"}
    q = (query or "").lower()
    kind = (kind or "all").lower()
    if not q:
        return {"ok": False, "error": "INVALID_ARGUMENT", "message": "query 必填"}
    limit = max(1, min(500, int(limit or 80)))

    def search(lst, name):
        out = [x for x in lst if q in x.lower()]
        return out[:limit]

    res = {"ok": True, "apk": path, "query": query, "kind": kind}
    if kind in ("class", "classes", "all"):
        res["classes"] = search(idx.get("classes", []), "classes")
    if kind in ("method", "methods", "all"):
        res["methods"] = search(idx.get("methods", []), "methods")
    if kind in ("string", "strings", "all"):
        res["strings"] = search(idx.get("strings", []), "strings")
    if kind in ("url", "urls", "all"):
        res["urls"] = search(idx.get("urls", []), "urls")
    if kind in ("domain", "domains", "all"):
        res["domains"] = search(idx.get("domains", []), "domains")
    return res


def apk_diff(a_path, b_path):
    APK = _androguard()
    if APK is None:
        return {"ok": False, "error": "ANDROGUARD_MISSING", "message": "androguard 不可用"}
    try:
        ia = apk_info(a_path)
        ib = apk_info(b_path)
        if not ia.get("ok"):
            return ia
        if not ib.get("ok"):
            return ib
        ca, ma, sa = _dex_classes(a_path)
        cb, mb, sb = _dex_classes(b_path)
        ua = {s for s in sa if "http://" in s or "https://" in s}
        ub = {s for s in sb if "http://" in s or "https://" in s}
        res = {
            "ok": True,
            "a": {"path": a_path, "package": ia["package"], "version_name": ia["version_name"],
                  "version_code": ia["version_code"], "sha256": ia["sha256"],
                  "certs_sha256": ia["certs_sha256"]},
            "b": {"path": b_path, "package": ib["package"], "version_name": ib["version_name"],
                  "version_code": ib["version_code"], "sha256": ib["sha256"],
                  "certs_sha256": ib["certs_sha256"]},
            "same_cert": ia["certs_sha256"] == ib["certs_sha256"],
            "version_bumped": ia["version_code"] != ib["version_code"],
            "class_counts": [len(ca), len(cb)],
            "classes_added": sorted(cb - ca)[:600],
            "classes_removed": sorted(ca - cb)[:600],
            "methods_added": sorted(mb - ma)[:600],
            "methods_removed": sorted(ma - mb)[:600],
            "urls_added": sorted(ub - ua)[:400],
            "urls_removed": sorted(ua - ub)[:400],
            "permissions_added": sorted(set(ib["permissions"]) - set(ia["permissions"])),
            "permissions_removed": sorted(set(ia["permissions"]) - set(ib["permissions"])),
            "activity_added": sorted(set(ib["activities"]) - set(ia["activities"]))[:200],
            "activity_removed": sorted(set(ia["activities"]) - set(ib["activities"]))[:200],
            "counts": {
                "classes_added": len(cb - ca), "classes_removed": len(ca - cb),
                "methods_added": len(mb - ma), "methods_removed": len(ma - mb),
                "urls_added": len(ub - ua), "urls_removed": len(ua - ub),
            },
        }
        return res
    except Exception as e:
        return {"ok": False, "error": "APK_DIFF_FAILED", "message": str(e)}


def bin_patch(path, offset, hexdata, out=None):
    if not os.path.isfile(path):
        return {"ok": False, "error": "FILE_NOT_FOUND", "message": path}
    import re
    h = re.sub(r"[\s,0x]", "", (hexdata or ""))
    if not h or len(h) % 2 != 0 or re.search(r"[^0-9a-fA-F]", h):
        return {"ok": False, "error": "INVALID_ARGUMENT", "message": "hex 必须偶数位十六进制"}
    try:
        off = int(str(offset), 0)
    except Exception:
        return {"ok": False, "error": "INVALID_ARGUMENT", "message": "offset 非法"}
    patch = bytes.fromhex(h)
    with open(path, "rb") as f:
        f.seek(off)
        old = f.read(len(patch))
    if len(old) != len(patch):
        return {"ok": False, "error": "OUT_OF_RANGE", "message": "offset 超出文件"}
    target = out or path
    if target == path:
        bak = path + ".bak_%d" % int(time.time())
        shutil.copy2(path, bak)
    data = bytearray(open(path, "rb").read())
    data[off:off + len(patch)] = patch
    open(target, "wb").write(data)
    return {"ok": True, "file": target, "offset": off,
            "old_hex": old.hex(), "new_hex": patch.hex(),
            "backup": (path + ".bak_*") if target == path else None}


def asm_tool(mode, arch, text_or_hex):
    try:
        # rasm2 架构名：arm64 -> arm -b 64；x86 -> x86 -b 32；arm -> arm -b 32
        a = (arch or "arm64").lower()
        extra = []
        if a in ("arm64", "aarch64"):
            a, extra = "arm", ["-b", "64"]
        elif a in ("arm", "arm32", "thumb"):
            extra = ["-b", "32"] if a != "thumb" else ["-b", "32", "-a", "arm"]
        elif a in ("x86", "x86_32"):
            a = "x86"
        args = ["rasm2", "-a", a] + extra
        if mode == "disasm":
            args += ["-d", text_or_hex]
        else:
            args += [text_or_hex]
        code, out = run(args, timeout=60)
        return {"ok": code == 0, "mode": mode, "arch": arch, "output": out.strip()[:6000]}
    except Exception as e:
        return {"ok": False, "error": "ASM_FAILED", "message": str(e)}


def rebuild_apk(directory, out_apk, keystore, ks_pass, ks_alias, key_pass=None):
    if not os.path.isdir(directory):
        return {"ok": False, "error": "DIR_NOT_FOUND", "message": directory}
    out_apk = out_apk or os.path.join(directory, "out.apk")
    steps = []
    rc, o = run(["apktool", "b", directory, "-o", out_apk], timeout=900)
    steps.append({"step": "apktool b", "rc": rc, "tail": o[-1200:]})
    if rc != 0:
        return {"ok": False, "error": "APKTOOL_BUILD_FAILED", "steps": steps}
    apksigner_jar = "/opt/eta/apk-analysis/current/lib/apksigner.jar"
    if not os.path.isfile(keystore):
        return {"ok": False, "error": "KEYSTORE_NOT_FOUND", "message": keystore, "steps": steps}
    if not os.path.isfile(apksigner_jar):
        return {"ok": False, "error": "APKSIGNER_MISSING", "steps": steps}
    signed = out_apk[:-4] + "-signed.apk" if out_apk.endswith(".apk") else out_apk + "-signed.apk"
    cmd = ["java", "-jar", apksigner_jar, "sign", "--ks", keystore,
           "--ks-pass", "pass:" + (ks_pass or ""), "--ks-key-alias", ks_alias or "etaclone",
           "--key-pass", "pass:" + (key_pass or ks_pass or ""), "--out", signed, out_apk]
    rc, o = run(cmd, timeout=300)
    steps.append({"step": "apksigner", "rc": rc, "tail": o[-800:]})
    return {"ok": rc == 0, "unsigned_apk": out_apk, "signed_apk": signed if rc == 0 else None,
            "steps": steps}


FRIDA_TEMPLATES = {
    "ssl_unpin": r"""
// SSL Pinning 绕过（OkHttp / TrustManager / SSLContext）
Java.perform(function () {
  try {
    var X509TrustManager = Java.use('javax.net.ssl.X509TrustManager');
    var SSLContext = Java.use('javax.net.ssl.SSLContext');
    var TrustManager = Java.use('com.android.org.conscrypt.TrustManagerImpl');
    TrustManager.checkTrusted = function () { return; };
  } catch (e) { send({tpl: 'ssl_unpin', phase: 'javax', err: e.message}); }
  try {
    var okhttp = Java.use('okhttp3.CertificatePinner');
    okhttp.check$okhttp = function () { send({tpl: 'ssl_unpin', phase: 'okhttp3', bypass: true}); };
  } catch (e) {}
  try {
    var c = Java.use('android.net.http.X509TrustManagerExtensions');
    c.checkServerTrusted.overload('java.security.cert.X509Certificate[]', 'java.lang.String', 'java.lang.String').implementation = function () { return Java.use('java.util.ArrayList').jniNewObject(); };
  } catch (e) {}
  send({tpl: 'ssl_unpin', ok: true});
});
""",
    "root_bypass": r"""
// 常见 Root 检测绕过
Java.perform(function () {
  try {
    var File = Java.use('java.io.File');
    File.exists.implementation = function () {
      var p = this.getAbsolutePath();
      if (p.indexOf('su') >= 0 || p.indexOf('magisk') >= 0 || p.indexOf('busybox') >= 0) return false;
      return this.exists.call(this);
    };
  } catch (e) {}
  try {
    var Runtime = Java.use('java.lang.Runtime');
    Runtime.exec.overload('java.lang.String').implementation = function (cmd) {
      send({tpl: 'root_bypass', exec: cmd});
      return this.exec('/system/bin/true');
    };
  } catch (e) {}
  try {
    var Log = Java.use('android.util.Log');
    Log.w.overload('java.lang.String', 'java.lang.String').implementation = function (t, m) { return 0; };
  } catch (e) {}
  send({tpl: 'root_bypass', ok: true});
});
""",
    "java_method": r"""
// Java 方法追踪模板：把 global.ETA_ARGS = {"cls":"com.xxx.Yyy","method":"bar","args":true,"ret":true} 传进来
Java.perform(function () {
  var a = (typeof global.ETA_ARGS === 'object' && global.ETA_ARGS) ? global.ETA_ARGS : {};
  var clsName = a.cls || 'com.example.Target';
  var mname = a.method || 'targetMethod';
  try {
    var C = Java.use(clsName);
    var overloads = C[mname].overloads;
    overloads.forEach(function (ov) {
      ov.implementation = function () {
        var args = [];
        for (var i = 0; i < arguments.length; i++) args.push(String(arguments[i]));
        send({tpl: 'java_method', cls: clsName, method: mname, args: args});
        var r = ov.apply(this, arguments);
        send({tpl: 'java_method', cls: clsName, method: mname, ret: String(r)});
        return r;
      };
    });
    send({tpl: 'java_method', hooked: clsName + '.' + mname, overloads: overloads.length});
  } catch (e) { send({tpl: 'java_method', err: String(e)}); }
});
""",
    "native_export": r"""
// 原生导出函数 hook 模板：global.ETA_ARGS = {"lib":"libfoo.so","symbol":"open","dump":true}
Java.perform(function () {
  var a = (typeof global.ETA_ARGS === 'object' && global.ETA_ARGS) ? global.ETA_ARGS : {};
  var lib = a.lib || 'libc.so';
  var sym = a.symbol || 'open';
  var addr = Module.findExportByName(lib, sym);
  send({tpl: 'native_export', lib: lib, symbol: sym, addr: addr ? addr.toString() : null});
  if (!addr) return;
  Interceptor.attach(addr, {
    onEnter: function (args) {
      send({tpl: 'native_export', symbol: sym, arg0: args[0].toString()});
    },
    onLeave: function (retval) {
      send({tpl: 'native_export', symbol: sym, ret: retval.toString()});
    }
  });
});
""",
    "dex_dump": r"""
// 内存 DEX dump（脱壳）：hook DexFile / InMemoryDexClassLoader
Java.perform(function () {
  function hex(data) {
    var bytes = new Uint8Array(data);
    var out = '';
    for (var i = 0; i < Math.min(bytes.length, 64); i++) out += ('0' + bytes[i].toString(16)).slice(-2);
    return out;
  }
  try {
    var DexFile = Java.use('dalvik.system.DexFile');
    DexFile.openDexFile.overload('java.lang.String', 'java.lang.String', 'int', 'dalvik.system.DexFile$LoadDexResult').implementation = function () {
      var r = this.openDexFile.apply(this, arguments);
      send({tpl: 'dex_dump', hook: 'DexFile.openDexFile', args: arguments.length, mCookie: String(r)});
      return r;
    };
  } catch (e) { send({tpl: 'dex_dump', err: 'DexFile: ' + e.message}); }
  send({tpl: 'dex_dump', note: 'attach 时可用 Java.choose 或 hook InMemoryDexClassLoader 获取字节数组'});
});
""",
}


def frida_template(name):
    name = (name or "ssl_unpin")
    if name not in FRIDA_TEMPLATES:
        return {"ok": False, "error": "UNKNOWN_TEMPLATE", "templates": sorted(FRIDA_TEMPLATES.keys())}
    return {"ok": True, "template": name, "script": FRIDA_TEMPLATES[name], "templates": sorted(FRIDA_TEMPLATES.keys())}


def net_capture(action, port):
    port = int(port or 8080)
    pidfile = "/tmp/eta_mitm_%d.pid" % port
    if action == "status":
        running = False
        pid = None
        if os.path.isfile(pidfile):
            try:
                pid = int(open(pidfile).read().strip())
                os.kill(pid, 0)
                running = True
            except Exception:
                running = False
        return {"ok": True, "running": running, "pid": pid, "port": port}
    if action == "stop":
        pid = None
        if os.path.isfile(pidfile):
            try:
                pid = int(open(pidfile).read().strip())
                os.kill(pid, 15)
            except Exception:
                pass
            try:
                os.remove(pidfile)
            except Exception:
                pass
        return {"ok": True, "stopped": pid}
    if action == "start":
        # 用 mitmdump 起代理，流量写到 /tmp
        outdir = "/tmp/eta_mitm_%d" % port
        os.makedirs(outdir, exist_ok=True)
        cmd = ["mitmdump", "-p", str(port), "--set", "out_file=" + outdir + "/flows"]
        try:
            with open("/tmp/eta_mitm_%d.log" % port, "ab") as log:
                p = subprocess.Popen(cmd, stdout=log, stderr=log)
            open(pidfile, "w").write(str(p.pid))
            time.sleep(1.5)
            alive = p.poll() is None
            return {"ok": alive, "pid": p.pid, "port": port, "outdir": outdir,
                    "note": "mitmdump 监听 %d；设备需设代理 127.0.0.1:%d；HTTPS 需安装 mitmproxy 证书" % (port, port)}
        except Exception as e:
            return {"ok": False, "error": "MITM_START_FAILED", "message": str(e)}
    return {"ok": False, "error": "INVALID_ARGUMENT", "message": "action 只能是 start/stop/status"}


def main():
    raw = sys.stdin.read()
    req = json.loads(raw) if raw.strip() else {}
    action = (req.get("action") or "").lower()
    try:
        if action == "apk_info":
            emit(apk_info(req.get("path") or ""))
        elif action == "apk_index":
            emit(apk_index(req.get("path") or "", force=bool(req.get("force"))))
        elif action == "apk_search":
            emit(apk_search(req.get("path") or "", req.get("query") or "",
                            req.get("kind") or "all", req.get("limit") or 80))
        elif action == "apk_diff":
            emit(apk_diff(req.get("path_a") or "", req.get("path_b") or ""))
        elif action == "bin_patch":
            emit(bin_patch(req.get("path") or "", req.get("offset"), req.get("hex") or "",
                           req.get("out")))
        elif action == "asm":
            emit(asm_tool(req.get("mode") or "asm", req.get("arch") or "arm64", req.get("text") or ""))
        elif action == "rebuild_apk":
            emit(rebuild_apk(req.get("dir") or "", req.get("out") or "",
                             req.get("keystore") or "", req.get("ks_pass") or "",
                             req.get("ks_alias") or "etaclone", req.get("key_pass") or ""))
        elif action == "frida_template":
            emit(frida_template(req.get("name") or ""))
        elif action == "net_capture":
            emit(net_capture(req.get("net_action") or req.get("mode") or "status", req.get("port") or 8080))
        else:
            emit({"ok": False, "error": "UNKNOWN_ACTION", "message": "未知 action: " + action})
    except Exception as e:
        emit({"ok": False, "error": "REVERSE_TOOL_FAILED", "message": str(e)})


if __name__ == "__main__":
    main()
