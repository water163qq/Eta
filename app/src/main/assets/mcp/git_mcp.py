#!/usr/bin/env python3
# Git MCP server (stdio JSON-RPC 2.0), built into Eta/KS Code.
# Built-in adaptation inspired by the official MCP "git" server (MIT).
# Tools: git_status, git_diff_unstaged, git_diff_staged, git_diff, git_log,
#        git_show, git_branch_list, git_current_branch, git_branch_create,
#        git_branch_delete, git_checkout, git_add, git_commit, git_reset, git_ls_files
import json
import os
import subprocess
import sys

PROTOCOL_VERSION = "2025-11-25"
SERVER_NAME = "git-mcp"
SERVER_VERSION = "1.0.0"

MAX_OUTPUT_CHARS = 24000
GIT = "/usr/bin/git" if os.path.exists("/usr/bin/git") else "git"

TOOLS = [
    {
        "name": "git_status",
        "description": "查看 Git 仓库工作区状态（当前分支、修改/暂存/未跟踪文件）。",
        "inputSchema": {
            "type": "object",
            "properties": {"repo": {"type": "string", "description": "Git 仓库路径（默认 /workspace）"}},
            "additionalProperties": False,
        },
    },
    {
        "name": "git_diff_unstaged",
        "description": "查看尚未暂存的改动（git diff）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "context_lines": {"type": "integer", "description": "diff 上下文行数，默认 3"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "git_diff_staged",
        "description": "查看已暂存、等待提交的改动（git diff --cached）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "context_lines": {"type": "integer", "description": "diff 上下文行数，默认 3"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "git_diff",
        "description": "查看工作区与指定提交/分支之间的差异（git diff <target>）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "target": {"type": "string", "description": "目标提交/分支，例如 HEAD~1、main"},
                "context_lines": {"type": "integer", "description": "diff 上下文行数，默认 3"},
            },
            "required": ["target"],
            "additionalProperties": False,
        },
    },
    {
        "name": "git_log",
        "description": "查看提交历史（hash、日期、作者、标题）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "max_count": {"type": "integer", "description": "最多提交条数，默认 10，上限 100"},
                "branch": {"type": "string", "description": "可选分支或提交范围，例如 main 或 HEAD~5..HEAD"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "git_show",
        "description": "查看指定提交或对象的详细信息与补丁（git show）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "revision": {"type": "string", "description": "提交/标签/分支，例如 HEAD 或 HEAD~1"},
            },
            "required": ["revision"],
            "additionalProperties": False,
        },
    },
    {
        "name": "git_branch_list",
        "description": "列出本地与远程分支及跟踪状态。",
        "inputSchema": {
            "type": "object",
            "properties": {"repo": {"type": "string", "description": "Git 仓库路径"}},
            "additionalProperties": False,
        },
    },
    {
        "name": "git_current_branch",
        "description": "获取当前分支名称。",
        "inputSchema": {
            "type": "object",
            "properties": {"repo": {"type": "string", "description": "Git 仓库路径"}},
            "additionalProperties": False,
        },
    },
    {
        "name": "git_branch_create",
        "description": "创建并切换到新分支（git checkout -b）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "branch": {"type": "string", "description": "新分支名称"},
                "start_point": {"type": "string", "description": "可选起点（某个提交或分支）"},
            },
            "required": ["branch"],
            "additionalProperties": False,
        },
    },
    {
        "name": "git_branch_delete",
        "description": "删除本地分支（git branch -d，force=true 时使用 -D）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "branch": {"type": "string", "description": "要删除的分支名"},
                "force": {"type": "boolean", "description": "是否强制删除，默认 false"},
            },
            "required": ["branch"],
            "additionalProperties": False,
        },
    },
    {
        "name": "git_checkout",
        "description": "切换到已有分支（git checkout <branch>）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "branch": {"type": "string", "description": "目标分支名"},
            },
            "required": ["branch"],
            "additionalProperties": False,
        },
    },
    {
        "name": "git_add",
        "description": "把文件加入暂存区；不传 files 时等同于 git add -A。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "files": {"type": "array", "items": {"type": "string"}, "description": "要暂存的文件路径列表"},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "git_commit",
        "description": "提交已暂存的改动（git commit -m）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "message": {"type": "string", "description": "提交说明"},
            },
            "required": ["message"],
            "additionalProperties": False,
        },
    },
    {
        "name": "git_reset",
        "description": "取消所有已暂存的改动但保留工作区内容（git reset）。",
        "inputSchema": {
            "type": "object",
            "properties": {"repo": {"type": "string", "description": "Git 仓库路径"}},
            "additionalProperties": False,
        },
    },
    {
        "name": "git_ls_files",
        "description": "列出仓库中受版本控制的文件。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "repo": {"type": "string", "description": "Git 仓库路径"},
                "pattern": {"type": "string", "description": "可选路径或 glob 过滤"},
                "limit": {"type": "integer", "description": "最多返回条数，默认 200，上限 2000"},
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


def _repo_path(args):
    p = args.get("repo") or "/workspace"
    p = os.path.expanduser(str(p))
    if not os.path.isabs(p):
        p = os.path.join("/workspace", p)
    p = os.path.realpath(p)
    if not os.path.isdir(p):
        raise ValueError("仓库目录不存在: %s" % p)
    return p


def _git(repo, git_args, check_repo=True, timeout=120):
    env = os.environ.copy()
    env["GIT_PAGER"] = "cat"
    env["LC_ALL"] = "C.UTF-8"
    env["LANG"] = "C.UTF-8"
    if check_repo:
        try:
            r = subprocess.run([GIT, "rev-parse", "--is-inside-work-tree"], cwd=repo, env=env,
                               capture_output=True, text=True, timeout=15)
        except FileNotFoundError:
            return None, "git 未安装或不可用"
        except Exception as e:
            return None, "无法运行 git: %s" % e
        if r.returncode != 0 or r.stdout.strip() != "true":
            return None, "不是 Git 仓库: %s (%s)" % (repo, (r.stderr or r.stdout).strip()[:300])
    try:
        r = subprocess.run([GIT, "--no-pager"] + git_args, cwd=repo, env=env,
                           capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return None, "git 命令超时"
    except Exception as e:
        return None, "git 执行失败: %s" % e
    out = r.stdout or ""
    err = r.stderr or ""
    text = out if out else err
    if len(text) > MAX_OUTPUT_CHARS:
        text = text[:MAX_OUTPUT_CHARS] + "\n…(输出已截断，共 %d 字符)" % len(text)
    return {"returncode": r.returncode, "stdout": text.strip(), "success": r.returncode == 0}, None


def _handle(name, args):
    try:
        repo = _repo_path(args)

        if name == "git_status":
            res, err = _git(repo, ["status", "-sb"])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "status": res["stdout"]})

        if name in ("git_diff_unstaged", "git_diff_staged"):
            ctx = int(args.get("context_lines") or 3)
            ctx = max(0, min(50, ctx))
            ga = ["diff", "--no-color", "--unified=%d" % ctx]
            if name == "git_diff_staged":
                ga.append("--cached")
            res, err = _git(repo, ga)
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "diff": res["stdout"]})

        if name == "git_diff":
            target = str(args.get("target") or "").strip()
            if not target:
                return _error_result("INVALID_ARGUMENT", "git_diff 需要 target")
            ctx = int(args.get("context_lines") or 3)
            ctx = max(0, min(50, ctx))
            res, err = _git(repo, ["diff", "--no-color", "--unified=%d" % ctx, target])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "target": target, "diff": res["stdout"]})

        if name == "git_log":
            n = int(args.get("max_count") or 10)
            n = max(1, min(100, n))
            ga = ["log", "--no-color", "--date=short", "--pretty=format:%h %ad %an: %s", "-n", str(n)]
            branch = str(args.get("branch") or "").strip()
            if branch:
                ga.append(branch)
            res, err = _git(repo, ga)
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "log": res["stdout"]})

        if name == "git_show":
            rev = str(args.get("revision") or "").strip()
            if not rev:
                return _error_result("INVALID_ARGUMENT", "git_show 需要 revision")
            res, err = _git(repo, ["show", "--no-color", "--stat", "--patch", rev])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "revision": rev, "show": res["stdout"]})

        if name == "git_branch_list":
            res, err = _git(repo, ["branch", "-a", "-vv"])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "branches": res["stdout"]})

        if name == "git_current_branch":
            res, err = _git(repo, ["branch", "--show-current"])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "branch": res["stdout"]})

        if name == "git_branch_create":
            branch = str(args.get("branch") or "").strip()
            if not branch:
                return _error_result("INVALID_ARGUMENT", "需要 branch")
            ga = ["checkout", "-b", branch]
            start = str(args.get("start_point") or "").strip()
            if start:
                ga.append(start)
            res, err = _git(repo, ga)
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "branch": branch, "output": res["stdout"]})

        if name == "git_branch_delete":
            branch = str(args.get("branch") or "").strip()
            if not branch:
                return _error_result("INVALID_ARGUMENT", "需要 branch")
            flag = "-D" if args.get("force") else "-d"
            res, err = _git(repo, ["branch", flag, branch])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "branch": branch, "output": res["stdout"]})

        if name == "git_checkout":
            branch = str(args.get("branch") or "").strip()
            if not branch:
                return _error_result("INVALID_ARGUMENT", "需要 branch")
            res, err = _git(repo, ["checkout", branch])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "branch": branch, "output": res["stdout"]})

        if name == "git_add":
            files = args.get("files")
            if isinstance(files, list) and files:
                ga = ["add", "--"] + [str(f) for f in files]
            else:
                ga = ["add", "-A"]
            res, err = _git(repo, ga)
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "output": res["stdout"] or "已暂存"})

        if name == "git_commit":
            message = str(args.get("message") or "").strip()
            if not message:
                return _error_result("INVALID_ARGUMENT", "git_commit 需要 message")
            res, err = _git(repo, ["commit", "-m", message])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "output": res["stdout"]})

        if name == "git_reset":
            res, err = _git(repo, ["reset"])
            if err:
                return _error_result("GIT_ERROR", err)
            return _text_result({"ok": res["success"], "repo": repo, "output": res["stdout"]})

        if name == "git_ls_files":
            limit = int(args.get("limit") or 200)
            limit = max(1, min(2000, limit))
            ga = ["ls-files"]
            pattern = str(args.get("pattern") or "").strip()
            if pattern:
                ga.append(pattern)
            res, err = _git(repo, ga)
            if err:
                return _error_result("GIT_ERROR", err)
            files = [x for x in res["stdout"].splitlines() if x.strip()]
            truncated = len(files) > limit
            return _text_result({"ok": res["success"], "repo": repo, "count": len(files[:limit]),
                                 "truncated": truncated, "files": files[:limit]})

        return _error_result("UNKNOWN_TOOL", "未知工具: %s" % name)
    except Exception as e:
        return _error_result("GIT_MCP_ERROR", e)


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
