#!/usr/bin/env python3
# Memory MCP server (stdio JSON-RPC 2.0), built into Eta/KS Code.
# Built-in adaptation inspired by the official MCP "memory" knowledge-graph server (MIT).
# Tools: memory_read_graph, memory_search_nodes, memory_open_nodes,
#        memory_create_entities, memory_create_relations, memory_add_observations,
#        memory_delete_entities, memory_delete_observations, memory_delete_relations
import json
import os
import sys
import tempfile
import threading

PROTOCOL_VERSION = "2025-11-25"
SERVER_NAME = "memory-mcp"
SERVER_VERSION = "1.0.0"

DEFAULT_PATH = "/workspace/.eta-mcp/memory.json"
STORE_PATH = os.environ.get("ETA_MEMORY_MCP_PATH") or DEFAULT_PATH
_LOCK = threading.Lock()

TOOLS = [
    {
        "name": "memory_read_graph",
        "description": "读取完整的知识图谱（所有实体与关系）。",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "memory_search_nodes",
        "description": "按关键词搜索知识图谱中的实体（匹配名称、类型、观察内容），并返回它们之间的关系。",
        "inputSchema": {
            "type": "object",
            "properties": {"query": {"type": "string", "description": "搜索关键词（不区分大小写）"}},
            "required": ["query"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_open_nodes",
        "description": "按名称打开指定实体，并返回这些实体之间的直接关系。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "names": {"type": "array", "items": {"type": "string"}, "description": "实体名称列表"}
            },
            "required": ["names"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_create_entities",
        "description": "创建或更新知识图谱实体。已存在的实体会合并新的观察内容，不会重复创建。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "entities": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "name": {"type": "string", "description": "实体唯一名称"},
                            "entityType": {"type": "string", "description": "实体类型，例如 person / project / device / note"},
                            "observations": {
                                "type": "array",
                                "items": {"type": "string"},
                                "description": "关于该实体的观察/事实列表",
                            },
                        },
                        "required": ["name", "entityType", "observations"],
                        "additionalProperties": False,
                    },
                }
            },
            "required": ["entities"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_create_relations",
        "description": "在已有实体之间创建关系（from -> to, relationType）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "relations": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "from": {"type": "string", "description": "源实体名称"},
                            "to": {"type": "string", "description": "目标实体名称"},
                            "relationType": {"type": "string", "description": "关系类型，例如 uses / depends_on / owns"},
                        },
                        "required": ["from", "to", "relationType"],
                        "additionalProperties": False,
                    },
                }
            },
            "required": ["relations"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_add_observations",
        "description": "向已存在的实体追加观察内容（自动去重）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "observations": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "entityName": {"type": "string", "description": "已存在的实体名称"},
                            "contents": {"type": "array", "items": {"type": "string"}, "description": "要追加的观察内容"},
                        },
                        "required": ["entityName", "contents"],
                        "additionalProperties": False,
                    },
                }
            },
            "required": ["observations"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_delete_entities",
        "description": "删除指定名称的实体，以及所有与它们相关的关系。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "entityNames": {"type": "array", "items": {"type": "string"}, "description": "要删除的实体名称列表"}
            },
            "required": ["entityNames"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_delete_observations",
        "description": "从指定实体中删除匹配的观察内容。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "deletions": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "entityName": {"type": "string"},
                            "observations": {"type": "array", "items": {"type": "string"}},
                        },
                        "required": ["entityName", "observations"],
                        "additionalProperties": False,
                    },
                }
            },
            "required": ["deletions"],
            "additionalProperties": False,
        },
    },
    {
        "name": "memory_delete_relations",
        "description": "删除指定的关系。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "relations": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "from": {"type": "string"},
                            "to": {"type": "string"},
                            "relationType": {"type": "string"},
                        },
                        "required": ["from", "to", "relationType"],
                        "additionalProperties": False,
                    },
                }
            },
            "required": ["relations"],
            "additionalProperties": False,
        },
    },
]


def _empty_graph():
    return {"entities": [], "relations": []}


def _load():
    try:
        with open(STORE_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
        if not isinstance(data, dict):
            return _empty_graph()
        ents = data.get("entities")
        rels = data.get("relations")
        return {
            "entities": ents if isinstance(ents, list) else [],
            "relations": rels if isinstance(rels, list) else [],
        }
    except FileNotFoundError:
        return _empty_graph()
    except Exception:
        return _empty_graph()


def _save(graph):
    d = os.path.dirname(STORE_PATH) or "."
    os.makedirs(d, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".memory-", suffix=".tmp", dir=d)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(graph, f, ensure_ascii=False, indent=2)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, STORE_PATH)
    finally:
        try:
            if os.path.exists(tmp):
                os.unlink(tmp)
        except Exception:
            pass


def _text_result(payload):
    return {"content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}], "isError": False}


def _error_result(code, message):
    return {
        "content": [{"type": "text", "text": json.dumps({"ok": False, "error": code, "message": str(message)}, ensure_ascii=False)}],
        "isError": True,
    }


def _entity_names(graph):
    return {e.get("name"): e for e in graph["entities"] if isinstance(e, dict) and e.get("name")}


def _handle(name, args):
    with _LOCK:
        graph = _load()
        ents = graph["entities"]
        rels = graph["relations"]
        emap = _entity_names(graph)

        if name == "memory_read_graph":
            return _text_result({"ok": True, "path": STORE_PATH, "entities": ents, "relations": rels,
                                 "entity_count": len(ents), "relation_count": len(rels)})

        if name == "memory_search_nodes":
            q = str(args.get("query") or "").strip().lower()
            if not q:
                return _error_result("INVALID_ARGUMENT", "memory_search_nodes 需要 query")
            matched = []
            for e in ents:
                if not isinstance(e, dict):
                    continue
                hay = [str(e.get("name", "")), str(e.get("entityType", ""))] + [str(o) for o in (e.get("observations") or [])]
                if any(q in h.lower() for h in hay):
                    matched.append(e)
            names = {e.get("name") for e in matched}
            rel_out = [r for r in rels if isinstance(r, dict) and r.get("from") in names and r.get("to") in names]
            return _text_result({"ok": True, "query": q, "entities": matched, "relations": rel_out,
                                 "entity_count": len(matched)})

        if name == "memory_open_nodes":
            names = args.get("names") or []
            if not isinstance(names, list):
                names = [names]
            wanted = [str(n) for n in names if str(n)]
            found = [emap[n] for n in wanted if n in emap]
            missing = [n for n in wanted if n not in emap]
            name_set = {e.get("name") for e in found}
            rel_out = [r for r in rels if isinstance(r, dict) and r.get("from") in name_set and r.get("to") in name_set]
            return _text_result({"ok": True, "entities": found, "relations": rel_out, "missing": missing})

        if name == "memory_create_entities":
            incoming = args.get("entities")
            if not isinstance(incoming, list) or not incoming:
                return _error_result("INVALID_ARGUMENT", "memory_create_entities 需要 entities 数组")
            created, updated, unchanged, errors = [], [], [], []
            for item in incoming:
                if not isinstance(item, dict) or not item.get("name"):
                    errors.append("实体缺少 name")
                    continue
                ename = str(item.get("name"))
                etype = str(item.get("entityType") or "unknown")
                obs = item.get("observations") or []
                if not isinstance(obs, list):
                    obs = [str(obs)]
                obs = [str(o) for o in obs]
                existing = emap.get(ename)
                if existing is None:
                    ent = {"name": ename, "entityType": etype, "observations": []}
                    for o in obs:
                        if o not in ent["observations"]:
                            ent["observations"].append(o)
                    ents.append(ent)
                    emap[ename] = ent
                    created.append(ename)
                else:
                    changed = False
                    if etype and etype != "unknown" and existing.get("entityType") != etype:
                        existing["entityType"] = etype
                        changed = True
                    eobs = existing.setdefault("observations", [])
                    for o in obs:
                        if o not in eobs:
                            eobs.append(o)
                            changed = True
                    (updated if changed else unchanged).append(ename)
            _save(graph)
            return _text_result({"ok": True, "created": created, "updated": updated,
                                 "unchanged": unchanged, "errors": errors})

        if name == "memory_create_relations":
            incoming = args.get("relations")
            if not isinstance(incoming, list) or not incoming:
                return _error_result("INVALID_ARGUMENT", "memory_create_relations 需要 relations 数组")
            added, existing_rel = [], []
            for r in incoming:
                if not isinstance(r, dict) or not r.get("from") or not r.get("to") or not r.get("relationType"):
                    continue
                key = (str(r["from"]), str(r["to"]), str(r["relationType"]))
                found = any(
                    isinstance(x, dict) and (x.get("from"), x.get("to"), x.get("relationType")) == key
                    for x in rels
                )
                if found:
                    existing_rel.append(list(key))
                else:
                    rels.append({"from": key[0], "to": key[1], "relationType": key[2]})
                    added.append(list(key))
            _save(graph)
            return _text_result({"ok": True, "added": added, "existing": existing_rel})

        if name == "memory_add_observations":
            incoming = args.get("observations")
            if not isinstance(incoming, list) or not incoming:
                return _error_result("INVALID_ARGUMENT", "memory_add_observations 需要 observations 数组")
            results, errors = [], []
            for item in incoming:
                if not isinstance(item, dict):
                    continue
                ename = str(item.get("entityName") or "")
                contents = item.get("contents") or []
                if not isinstance(contents, list):
                    contents = [str(contents)]
                ent = emap.get(ename)
                if ent is None:
                    errors.append({"entityName": ename, "error": "实体不存在"})
                    continue
                eobs = ent.setdefault("observations", [])
                added = 0
                for c in contents:
                    c = str(c)
                    if c not in eobs:
                        eobs.append(c)
                        added += 1
                results.append({"entityName": ename, "added": added, "total_observations": len(eobs)})
            _save(graph)
            return _text_result({"ok": True, "results": results, "errors": errors})

        if name == "memory_delete_entities":
            names = args.get("entityNames") or []
            if not isinstance(names, list):
                names = [names]
            to_del = {str(n) for n in names}
            before = len(ents)
            graph["entities"] = [e for e in ents if not (isinstance(e, dict) and e.get("name") in to_del)]
            deleted = sorted(to_del & set(emap.keys()))
            graph["relations"] = [
                r for r in rels
                if not (isinstance(r, dict) and (r.get("from") in to_del or r.get("to") in to_del))
            ]
            _save(graph)
            return _text_result({"ok": True, "deleted_entities": deleted,
                                 "deleted_count": before - len(graph["entities"])})

        if name == "memory_delete_observations":
            incoming = args.get("deletions")
            if not isinstance(incoming, list) or not incoming:
                return _error_result("INVALID_ARGUMENT", "memory_delete_observations 需要 deletions 数组")
            results, errors = [], []
            for item in incoming:
                if not isinstance(item, dict):
                    continue
                ename = str(item.get("entityName") or "")
                targets = item.get("observations") or []
                if not isinstance(targets, list):
                    targets = [str(targets)]
                ent = emap.get(ename)
                if ent is None:
                    errors.append({"entityName": ename, "error": "实体不存在"})
                    continue
                eobs = ent.setdefault("observations", [])
                removed = []
                for t in targets:
                    t = str(t)
                    if t in eobs:
                        eobs.remove(t)
                        removed.append(t)
                results.append({"entityName": ename, "removed": removed, "remaining": len(eobs)})
            _save(graph)
            return _text_result({"ok": True, "results": results, "errors": errors})

        if name == "memory_delete_relations":
            incoming = args.get("relations")
            if not isinstance(incoming, list) or not incoming:
                return _error_result("INVALID_ARGUMENT", "memory_delete_relations 需要 relations 数组")
            keys = set()
            for r in incoming:
                if isinstance(r, dict):
                    keys.add((str(r.get("from")), str(r.get("to")), str(r.get("relationType"))))
            new_rels, removed = [], []
            for r in rels:
                if isinstance(r, dict) and (str(r.get("from")), str(r.get("to")), str(r.get("relationType"))) in keys:
                    removed.append([r.get("from"), r.get("to"), r.get("relationType")])
                else:
                    new_rels.append(r)
            graph["relations"] = new_rels
            _save(graph)
            return _text_result({"ok": True, "removed": removed, "remaining_relations": len(new_rels)})

        return _error_result("UNKNOWN_TOOL", "未知工具: %s" % name)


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
            continue  # notification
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
