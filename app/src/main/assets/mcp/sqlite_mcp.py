#!/usr/bin/env python3
# SQLite MCP server (stdio JSON-RPC 2.0), built into Eta/KS Code.
# Built-in adaptation inspired by the official MCP "sqlite" server (MIT), read-only by design.
# Tools: sqlite_list_databases, sqlite_info, sqlite_list_tables,
#        sqlite_describe_table, sqlite_query, sqlite_sample_table
import json
import os
import sqlite3
import stat
import sys
import time
import urllib.parse

PROTOCOL_VERSION = "2025-11-25"
SERVER_NAME = "sqlite-mcp"
SERVER_VERSION = "1.0.0"

SEARCH_ROOTS = ["/workspace", "/storage/emulated/0", "/root", "/tmp"]
SKIP_DIRS = {
    ".git", "node_modules", "__pycache__", ".cache", ".gradle", ".m2",
    "Android", "DCIM", "Movies", "Music", "Pictures", "Download", "Documents",
    ".thumbnails", ".Trashes", ".eta-dropbox",
}
DB_SUFFIXES = (".db", ".sqlite", ".sqlite3", ".db3", ".s3db")
MAX_DBS = 300
MAX_ROWS = 1000

ALLOWED_PRAGMAS = {
    "table_info", "table_xinfo", "index_list", "index_info", "index_xinfo",
    "foreign_key_list", "database_list", "encoding", "page_count", "page_size",
    "user_version", "schema_version", "freelist_count", "compile_options",
    "collation_list", "function_list", "module_list",
}

TOOLS = [
    {
        "name": "sqlite_list_databases",
        "description": "扫描手机/工作区内常见的 SQLite 数据库文件（.db/.sqlite/.sqlite3），返回路径、大小和修改时间。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "roots": {"type": "array", "items": {"type": "string"}, "description": "可选搜索根目录，默认 /workspace、/storage/emulated/0 等"},
                "max_depth": {"type": "integer", "description": "最大扫描深度，默认 6，上限 12"},
                "limit": {"type": "integer", "description": "最多返回条数，默认 100，上限 300"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "sqlite_info",
        "description": "查看一个 SQLite 数据库的基本信息（大小、页数、编码、表/视图/触发器数量）。",
        "inputSchema": {
            "type": "object",
            "properties": {"path": {"type": "string", "description": "数据库文件路径（可相对 /workspace）"}},
            "required": ["path"],
            "additionalProperties": False,
        },
    },
    {
        "name": "sqlite_list_tables",
        "description": "列出 SQLite 数据库中的表和视图（名称、类型、建表 SQL 摘要）。",
        "inputSchema": {
            "type": "object",
            "properties": {"path": {"type": "string", "description": "数据库文件路径"}},
            "required": ["path"],
            "additionalProperties": False,
        },
    },
    {
        "name": "sqlite_describe_table",
        "description": "查看表结构：列定义（PRAGMA table_info）、索引列表和外键列表。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": {"type": "string", "description": "数据库文件路径"},
                "table": {"type": "string", "description": "表名或视图名"},
            },
            "required": ["path", "table"],
            "additionalProperties": False,
        },
    },
    {
        "name": "sqlite_query",
        "description": "在 SQLite 数据库上执行只读查询（SELECT / WITH / EXPLAIN / 只读 PRAGMA）。写操作会被 SQLite authorizer 拒绝。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": {"type": "string", "description": "数据库文件路径"},
                "sql": {"type": "string", "description": "只读 SQL 语句"},
                "limit": {"type": "integer", "description": "最多返回行数，默认 100，上限 1000"},
            },
            "required": ["path", "sql"],
            "additionalProperties": False,
        },
    },
    {
        "name": "sqlite_sample_table",
        "description": "快速查看某张表的前 N 行数据（等价于 SELECT * FROM table LIMIT N）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": {"type": "string", "description": "数据库文件路径"},
                "table": {"type": "string", "description": "表名"},
                "limit": {"type": "integer", "description": "返回行数，默认 20，上限 200"},
            },
            "required": ["path", "table"],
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


def _resolve_path(p):
    if not p or not str(p).strip():
        raise ValueError("需要 path")
    p = os.path.expanduser(str(p).strip())
    if not os.path.isabs(p):
        p = os.path.join("/workspace", p)
    p = os.path.realpath(p)
    st = os.stat(p)
    if not stat.S_ISREG(st.st_mode):
        raise ValueError("不是普通文件: %s" % p)
    return p


def _quote_ident(name):
    return '"' + str(name).replace('"', '""') + '"'


def _connect(path):
    p = _resolve_path(path)
    with open(p, "rb") as f:
        header = f.read(16)
    if header != b"SQLite format 3\x00":
        raise ValueError("不是有效的 SQLite 数据库文件头部: %s" % p)
    quoted = urllib.parse.quote(p, safe="/")
    conn = sqlite3.connect("file:%s?mode=ro" % quoted, uri=True, timeout=5.0)
    conn.text_factory = bytes if False else str

    def authorizer(action, arg1, arg2, dbname, source):
        if action == sqlite3.SQLITE_SELECT or action == sqlite3.SQLITE_READ or action == sqlite3.SQLITE_FUNCTION:
            return sqlite3.SQLITE_OK
        rec = getattr(sqlite3, "SQLITE_RECURSIVE", None)
        if rec is not None and action == rec:
            return sqlite3.SQLITE_OK
        if action == sqlite3.SQLITE_PRAGMA:
            # allow read-only introspection pragmas only
            if arg1 is None:
                return sqlite3.SQLITE_DENY
            if str(arg1).lower() in ALLOWED_PRAGMAS:
                return sqlite3.SQLITE_OK
            return sqlite3.SQLITE_DENY
        # Allow internal transaction bookkeeping from sqlite itself, deny everything else.
        if action in (sqlite3.SQLITE_TRANSACTION, sqlite3.SQLITE_SAVEPOINT):
            return sqlite3.SQLITE_OK
        return sqlite3.SQLITE_DENY

    conn.set_authorizer(authorizer)
    return p, conn


def _conv(v):
    if v is None or isinstance(v, (int, float, str)):
        if isinstance(v, float) and (v != v or v in (float("inf"), float("-inf"))):
            return str(v)
        if isinstance(v, str) and len(v) > 4000:
            return v[:4000] + "…(%d chars)" % len(v)
        return v
    if isinstance(v, (bytes, bytearray, memoryview)):
        b = bytes(v)
        if len(b) > 512:
            return {"type": "blob", "length": len(b), "hex": b[:512].hex() + "…"}
        try:
            s = b.decode("utf-8")
            if all(ord(c) >= 32 or c in "\n\r\t" for c in s):
                return s[:4000]
        except Exception:
            pass
        return {"type": "blob", "length": len(b), "hex": b.hex()}
    return str(v)


def _rows_from_cursor(cur, limit):
    cols = [d[0] for d in (cur.description or [])]
    rows = cur.fetchmany(limit + 1)
    truncated = len(rows) > limit
    out = [[_conv(v) for v in row] for row in rows[:limit]]
    return cols, out, truncated


def _list_dbs(args):
    roots = args.get("roots")
    if not isinstance(roots, list) or not roots:
        roots = SEARCH_ROOTS
    roots = [os.path.abspath(os.path.expanduser(str(r))) for r in roots if str(r).strip()]
    depth = int(args.get("max_depth") or 6)
    depth = max(1, min(12, depth))
    limit = int(args.get("limit") or 100)
    limit = max(1, min(MAX_DBS, limit))
    found = []
    seen = set()
    for root in roots:
        if not os.path.isdir(root):
            continue
        root_depth = root.rstrip("/").count("/")
        for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
            cur_depth = dirpath.rstrip("/").count("/") - root_depth
            if cur_depth >= depth:
                dirnames[:] = []
            else:
                dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS and not d.startswith(".")]
            for fn in filenames:
                low = fn.lower()
                if not (low.endswith(DB_SUFFIXES) or low in ("sqlite.db",)):
                    continue
                p = os.path.join(dirpath, fn)
                if p in seen:
                    continue
                seen.add(p)
                try:
                    st = os.stat(p)
                except Exception:
                    continue
                if not stat.S_ISREG(st.st_mode):
                    continue
                found.append({"path": p, "size": st.st_size, "modified": int(st.st_mtime)})
                if len(found) >= limit:
                    return {"ok": True, "count": len(found), "truncated": True, "databases": found}
    return {"ok": True, "count": len(found), "truncated": False, "databases": found}


def _handle(name, args):
    try:
        if name == "sqlite_list_databases":
            return _text_result(_list_dbs(args))

        if name == "sqlite_info":
            p, conn = _connect(args.get("path"))
            try:
                cur = conn.cursor()
                info = {"path": p, "size": os.path.getsize(p)}
                for key in ("page_size", "page_count", "encoding", "user_version", "schema_version", "journal_mode", "freelist_count"):
                    try:
                        row = cur.execute("PRAGMA %s" % key).fetchone()
                        if row is not None:
                            info[key] = _conv(row[0])
                    except Exception:
                        pass
                for typ in ("table", "view", "trigger", "index"):
                    try:
                        n = cur.execute("SELECT COUNT(*) FROM sqlite_master WHERE type = ?", (typ,)).fetchone()[0]
                        info[typ + "_count"] = int(n)
                    except Exception:
                        pass
                return _text_result({"ok": True, **info})
            finally:
                conn.close()

        if name == "sqlite_list_tables":
            p, conn = _connect(args.get("path"))
            try:
                cur = conn.cursor()
                rows = cur.execute(
                    "SELECT name, type, sql FROM sqlite_master WHERE type IN ('table','view') ORDER BY type DESC, name ASC"
                ).fetchall()
                tables = []
                for nm, typ, sql in rows:
                    tables.append({"name": nm, "type": typ, "sql": (sql[:400] + "…") if sql and len(sql) > 400 else sql})
                return _text_result({"ok": True, "path": p, "count": len(tables), "tables": tables})
            finally:
                conn.close()

        if name == "sqlite_describe_table":
            p, conn = _connect(args.get("path"))
            table = str(args.get("table") or "").strip()
            if not table:
                conn.close()
                return _error_result("INVALID_ARGUMENT", "需要 table")
            try:
                cur = conn.cursor()
                q = _quote_ident(table)
                cols = [dict(zip(["cid", "name", "type", "notnull", "dflt_value", "pk"], r))
                        for r in cur.execute("PRAGMA table_info(%s)" % q).fetchall()]
                if not cols:
                    # maybe it's a view; try table_xinfo
                    cols = [dict(zip(["cid", "name", "type", "notnull", "dflt_value", "pk", "hidden"], r))
                            for r in cur.execute("PRAGMA table_xinfo(%s)" % q).fetchall()]
                idx = [dict(zip(["seq", "name", "unique", "origin", "partial"], r))
                       for r in cur.execute("PRAGMA index_list(%s)" % q).fetchall()]
                fks = [dict(zip(["id", "seq", "table", "from", "to", "on_update", "on_delete", "match"], r))
                       for r in cur.execute("PRAGMA foreign_key_list(%s)" % q).fetchall()]
                exists = cur.execute(
                    "SELECT COUNT(*) FROM sqlite_master WHERE name = ? AND type IN ('table','view')", (table,)
                ).fetchone()[0] > 0
                if not exists:
                    conn.close()
                    return _error_result("TABLE_NOT_FOUND", "表不存在: %s" % table)
                return _text_result({"ok": True, "path": p, "table": table, "columns": cols, "indexes": idx, "foreign_keys": fks})
            finally:
                try:
                    conn.close()
                except Exception:
                    pass

        if name == "sqlite_query":
            p, conn = _connect(args.get("path"))
            sql = str(args.get("sql") or "").strip()
            if not sql:
                conn.close()
                return _error_result("INVALID_ARGUMENT", "需要 sql")
            # strip trailing semicolon only
            if sql.endswith(";"):
                sql = sql[:-1].rstrip()
            if ";" in sql:
                conn.close()
                return _error_result("INVALID_ARGUMENT", "只支持单条只读 SQL 语句")
            low = sql.lstrip().lower()
            first = low.split(None, 1)[0] if low else ""
            if first not in ("select", "with", "explain", "pragma"):
                conn.close()
                return _error_result("READ_ONLY", "仅允许 SELECT/WITH/EXPLAIN/只读 PRAGMA 查询")
            if first == "pragma":
                pname = low[len("pragma"):].strip().split("(", 1)[0].split()[0].strip(";")
                if "=" in low or pname not in ALLOWED_PRAGMAS:
                    conn.close()
                    return _error_result("READ_ONLY", "不允许写入型 PRAGMA: %s" % pname)
            limit = int(args.get("limit") or 100)
            limit = max(1, min(MAX_ROWS, limit))
            try:
                cur = conn.cursor()
                cur.execute(sql)
                cols, rows, truncated = _rows_from_cursor(cur, limit)
                return _text_result({
                    "ok": True, "path": p, "columns": cols, "rows": rows,
                    "returned": len(rows), "truncated": truncated,
                })
            except sqlite3.Error as e:
                return _error_result("SQLITE_ERROR", str(e))
            finally:
                conn.close()

        if name == "sqlite_sample_table":
            p, conn = _connect(args.get("path"))
            table = str(args.get("table") or "").strip()
            if not table:
                conn.close()
                return _error_result("INVALID_ARGUMENT", "需要 table")
            limit = int(args.get("limit") or 20)
            limit = max(1, min(200, limit))
            try:
                cur = conn.cursor()
                exists = cur.execute(
                    "SELECT COUNT(*) FROM sqlite_master WHERE name = ? AND type IN ('table','view')", (table,)
                ).fetchone()[0] > 0
                if not exists:
                    return _error_result("TABLE_NOT_FOUND", "表不存在: %s" % table)
                cur.execute("SELECT * FROM %s LIMIT ?" % _quote_ident(table), (limit,))
                cols, rows, truncated = _rows_from_cursor(cur, limit)
                return _text_result({
                    "ok": True, "path": p, "table": table, "columns": cols,
                    "rows": rows, "returned": len(rows), "truncated": truncated,
                })
            except sqlite3.Error as e:
                return _error_result("SQLITE_ERROR", str(e))
            finally:
                conn.close()

        return _error_result("UNKNOWN_TOOL", "未知工具: %s" % name)
    except Exception as e:
        return _error_result("SQLITE_MCP_ERROR", e)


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
