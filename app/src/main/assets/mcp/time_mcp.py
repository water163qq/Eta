#!/usr/bin/env python3
# Time MCP server (stdio JSON-RPC 2.0), built into Eta/KS Code.
# Built-in adaptation inspired by the official MCP "time" server (MIT).
# Tools: time_now, time_convert_time, time_duration_between, time_add_duration, time_list_timezones
import json
import re
import sys
from datetime import datetime, timedelta, timezone

try:
    from zoneinfo import ZoneInfo, available_timezones
except Exception:
    ZoneInfo = None
    available_timezones = lambda: set()

PROTOCOL_VERSION = "2025-11-25"
SERVER_NAME = "time-mcp"
SERVER_VERSION = "1.0.0"

TOOLS = [
    {
        "name": "time_now",
        "description": "获取当前日期和时间（可指定 IANA 时区，例如 Asia/Shanghai、America/New_York）。",
        "inputSchema": {
            "type": "object",
            "properties": {"timezone": {"type": "string", "description": "IANA 时区名，省略则使用设备本地时区"}},
            "additionalProperties": False,
        },
    },
    {
        "name": "time_convert_time",
        "description": "在源时区与目标时区之间换算时间（HH:MM 格式，自动使用当天日期）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "source_timezone": {"type": "string", "description": "源 IANA 时区"},
                "time": {"type": "string", "description": "源时区的时间，格式 HH:MM（24 小时制）"},
                "target_timezone": {"type": "string", "description": "目标 IANA 时区"},
            },
            "required": ["source_timezone", "time", "target_timezone"],
            "additionalProperties": False,
        },
    },
    {
        "name": "time_duration_between",
        "description": "计算两个 ISO 8601 时间之间的时长（天/小时/分钟/秒）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "start": {"type": "string", "description": "起始时间，ISO 8601（例如 2025-01-01T10:00:00+08:00）"},
                "end": {"type": "string", "description": "结束时间，ISO 8601"},
            },
            "required": ["start", "end"],
            "additionalProperties": False,
        },
    },
    {
        "name": "time_add_duration",
        "description": "在指定时间（或当前时间）上加减一段时间，例如 1d12h30m、-2h、45m。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "base": {"type": "string", "description": "基准时间 ISO 8601，省略则使用当前时间"},
                "duration": {"type": "string", "description": "时长，例如 1d2h30m 或 -90m"},
                "timezone": {"type": "string", "description": "可选 IANA 时区，用于输出/解析不带偏移的 base"},
            },
            "required": ["duration"],
            "additionalProperties": False,
        },
    },
    {
        "name": "time_list_timezones",
        "description": "按关键词搜索可用 IANA 时区名（例如 Asia、Shanghai、New_York）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "关键词（不区分大小写），省略则返回部分常用时区"},
                "limit": {"type": "integer", "description": "最多返回条数，默认 50，上限 200"},
            },
            "additionalProperties": False,
        },
    },
]


def _text_result(payload):
    return {"content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}], "isError": False}


def _error_result(code, message):
    return {
        "content": [{"type": "text", "text": json.dumps({"ok": False, "error": code, "message": str(message)}, ensure_ascii=False)}],
        "isError": True,
    }


def _zone(name):
    if not name:
        return None
    if ZoneInfo is None:
        raise ValueError("当前 Python 缺少 zoneinfo/tzdata 支持")
    try:
        return ZoneInfo(str(name).strip())
    except Exception:
        raise ValueError("未知时区: %s（可用 time_list_timezones 搜索）" % name)


def _local_zone():
    try:
        tz = datetime.now().astimezone().tzinfo
        return tz
    except Exception:
        return timezone.utc


def _fmt_dt(dt):
    return {
        "datetime": dt.isoformat(timespec="seconds"),
        "date": dt.date().isoformat(),
        "time": dt.strftime("%H:%M:%S"),
        "weekday": dt.strftime("%A"),
        "utc_offset": dt.strftime("%z"),
        "timezone": getattr(dt.tzinfo, "key", None) or str(dt.tzinfo),
        "unix_timestamp": int(dt.timestamp()),
    }


_DUR_RE = re.compile(r"([+-]?\d+(?:\.\d+)?)\s*([smhdw])", re.IGNORECASE)


def _parse_duration(s):
    text = str(s or "").strip()
    if not text:
        raise ValueError("duration 不能为空")
    total = 0.0
    sign = 1.0
    if text.startswith("-"):
        # handle leading minus for whole duration e.g. -1h or -1d2h
        text = text[1:]
        sign = -1.0
    units = {"s": 1, "m": 60, "h": 3600, "d": 86400, "w": 604800}
    pos = 0
    matched = False
    for m in _DUR_RE.finditer(text):
        if m.start() != pos:
            break
        matched = True
        val = float(m.group(1)) * units[m.group(2).lower()]
        total += val
        pos = m.end()
    if not matched or pos != len(text):
        raise ValueError("无法解析时长: %s（示例: 1d2h30m 或 -90m）" % s)
    return timedelta(seconds=sign * total)


def _parse_iso(s, default_tz=None):
    text = str(s or "").strip()
    if not text:
        raise ValueError("时间不能为空")
    if text.endswith("Z") or text.endswith("z"):
        text = text[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(text)
    except Exception:
        raise ValueError("无法解析 ISO 时间: %s" % s)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=default_tz or _local_zone())
    return dt


def _handle(name, args):
    try:
        if name == "time_now":
            tzname = args.get("timezone")
            tz = _zone(tzname) if tzname else _local_zone()
            now = datetime.now(tz)
            return _text_result({"ok": True, "timezone": tzname or str(tz), **_fmt_dt(now)})

        if name == "time_convert_time":
            src = _zone(args.get("source_timezone"))
            dst = _zone(args.get("target_timezone"))
            if src is None or dst is None:
                return _error_result("INVALID_ARGUMENT", "需要 source_timezone 和 target_timezone")
            t = str(args.get("time") or "").strip()
            m = re.match(r"^(\d{1,2}):(\d{2})(?::(\d{2}))?$", t)
            if not m:
                return _error_result("INVALID_ARGUMENT", "time 需要 HH:MM 格式")
            hh, mm, ss = int(m.group(1)), int(m.group(2)), int(m.group(3) or 0)
            if hh > 23 or mm > 59 or ss > 59:
                return _error_result("INVALID_ARGUMENT", "时间超出范围")
            today = datetime.now(src).date()
            src_dt = datetime(today.year, today.month, today.day, hh, mm, ss, tzinfo=src)
            dst_dt = src_dt.astimezone(dst)
            return _text_result({
                "ok": True,
                "source": {"timezone": str(args.get("source_timezone")), "time": src_dt.strftime("%Y-%m-%d %H:%M:%S"), "weekday": src_dt.strftime("%A")},
                "target": {"timezone": str(args.get("target_timezone")), "time": dst_dt.strftime("%Y-%m-%d %H:%M:%S"), "weekday": dst_dt.strftime("%A")},
                "day_difference": (dst_dt.date() - src_dt.date()).days,
                "dst_time": dst_dt.isoformat(timespec="seconds"),
            })

        if name == "time_duration_between":
            tz = _zone(args.get("timezone")) if args.get("timezone") else None
            a = _parse_iso(args.get("start"), tz)
            b = _parse_iso(args.get("end"), tz)
            delta = b - a
            secs = int(delta.total_seconds())
            return _text_result({
                "ok": True,
                "start": a.isoformat(timespec="seconds"),
                "end": b.isoformat(timespec="seconds"),
                "total_seconds": secs,
                "days": delta.days,
                "hours": secs / 3600.0,
                "minutes": secs / 60.0,
                "human": _human_duration(secs),
            })

        if name == "time_add_duration":
            tz = _zone(args.get("timezone")) if args.get("timezone") else None
            base = args.get("base")
            dt = _parse_iso(base, tz) if base else datetime.now(tz or _local_zone())
            delta = _parse_duration(args.get("duration"))
            out = dt + delta
            return _text_result({
                "ok": True,
                "base": dt.isoformat(timespec="seconds"),
                "duration": str(args.get("duration")),
                "result": out.isoformat(timespec="seconds"),
                "result_utc": out.astimezone(timezone.utc).isoformat(timespec="seconds"),
                **_fmt_dt(out),
            })

        if name == "time_list_timezones":
            q = str(args.get("query") or "").strip().lower()
            limit = int(args.get("limit") or 50)
            limit = max(1, min(200, limit))
            zones = sorted(available_timezones())
            if q:
                matched = [z for z in zones if q in z.lower()]
            else:
                common = ["UTC", "Asia/Shanghai", "Asia/Tokyo", "Asia/Singapore", "Asia/Hong_Kong",
                          "Asia/Seoul", "Asia/Kolkata", "Asia/Dubai", "Europe/London", "Europe/Paris",
                          "Europe/Berlin", "Europe/Moscow", "America/New_York", "America/Chicago",
                          "America/Denver", "America/Los_Angeles", "America/Sao_Paulo",
                          "Australia/Sydney", "Pacific/Auckland", "Africa/Cairo"]
                present = set(zones)
                matched = [z for z in common if z in present] + [z for z in zones if z not in common]
            return _text_result({"ok": True, "query": q, "count": len(matched[:limit]),
                                 "truncated": len(matched) > limit, "timezones": matched[:limit]})

        return _error_result("UNKNOWN_TOOL", "未知工具: %s" % name)
    except Exception as e:
        return _error_result("TIME_MCP_ERROR", e)


def _human_duration(secs):
    neg = secs < 0
    s = abs(int(secs))
    d, s = divmod(s, 86400)
    h, s = divmod(s, 3600)
    m, s = divmod(s, 60)
    parts = []
    if d:
        parts.append("%d天" % d)
    if h:
        parts.append("%d小时" % h)
    if m:
        parts.append("%d分钟" % m)
    if s or not parts:
        parts.append("%d秒" % s)
    return ("-" if neg else "") + "".join(parts)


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
            continue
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
                result = _handle(params.get("name") or "", params.get("arguments") or {})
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
