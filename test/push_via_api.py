#!/usr/bin/env python3
"""通过 GitHub REST API 推送本地提交（绕过 git 的 TLS/代理问题）。

流程：
  1. 用 git cat-file 读取本地对象
  2. 逐个上传 blob / tree / commit 到 GitHub
  3. 更新 refs/heads/main
"""
import base64
import json
import subprocess
import sys

GH = r"C:\Program Files\GitHub CLI\gh.exe"
REPO = "yaochunliu/TuwaServer-PC"
API = f"repos/{REPO}/git"


def gh(*args, input_bytes=None):
    """调用 gh api。input_bytes 给出时用 --input - 从 stdin 传原始 JSON body。"""
    cmd = [GH, "api"]
    if input_bytes is not None:
        cmd += ["--input", "-"]
    cmd += list(args)
    p = subprocess.run(cmd, input=input_bytes if input_bytes is not None else b"",
                       capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(f"gh failed: {' '.join(args)}\n{p.stderr.decode('utf-8', 'replace')}")
    return p.stdout


def gh_json(*args, input_bytes=None):
    out = gh(*args, input_bytes=input_bytes)
    return json.loads(out.decode("utf-8"))


def git(*args, binary=False):
    p = subprocess.run(["git", "-C", REPO_DIR, *args], capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(f"git failed: {' '.join(args)}\n{p.stderr.decode('utf-8','replace')}")
    return p.stdout if binary else p.stdout.decode("utf-8", "replace")


REPO_DIR = sys.argv[1]
TARGET_REF = sys.argv[2] if len(sys.argv) > 2 else "refs/heads/main"

# 远程当前 ref
remote = gh_json(API + f"/refs/heads/main")
remote_sha = remote["object"]["sha"]
print(f"远程 main = {remote_sha}")

local_head = git("rev-parse", "HEAD").strip()
print(f"本地 HEAD  = {local_head}")

if remote_sha == local_head:
    print("远程已是最新，无需推送")
    sys.exit(0)

# 找出需要上传的 commit（远程没有的）
def commit_ancestors(sha):
    out = git("rev-list", f"{sha}", "--not", remote_sha)
    return [s for s in out.split() if s]


pending = commit_ancestors(local_head)
print(f"待上传 commit: {len(pending)} 个")

uploaded = {"blobs": set(), "trees": set(), "commits": set()}


def ensure_blob(sha):
    if sha in uploaded["blobs"]:
        return
    data = git("cat-file", "blob", sha, binary=True)
    gh_json(API + "/blobs", "-X", "POST", input_bytes=json.dumps({
        "content": base64.b64encode(data).decode(),
        "encoding": "base64",
    }).encode())
    uploaded["blobs"].add(sha)


def ensure_tree(sha):
    """上传 tree 及其引用的所有 blob/subtree。"""
    if sha in uploaded["trees"]:
        return
    raw = git("cat-file", "tree", sha, binary=True)
    entries = []
    i = 0
    while i < len(raw):
        sp = raw.index(b" ", i)
        mode = raw[i:sp].decode()
        nul = raw.index(b"\x00", sp)
        name = raw[sp + 1:nul].decode("utf-8", "replace")
        oid = raw[nul + 1:nul + 21].hex()
        i = nul + 21
        if mode == "40000" or mode == "040000":  # subtree
            ensure_tree(oid)
            entries.append({"path": name, "mode": "040000", "type": "tree", "sha": oid})
        elif mode == "160000":  # submodule
            entries.append({"path": name, "mode": mode, "type": "commit", "sha": oid})
        else:
            ensure_blob(oid)
            entries.append({"path": name, "mode": mode, "type": "blob", "sha": oid})
    gh_json(API + "/trees", "-X", "POST", input_bytes=json.dumps({"tree": entries}).encode())
    uploaded["trees"].add(sha)


def parse_git_date(s):
    """把 git 的 '1797741245 +0800' 转成 GitHub 需要的 ISO 8601。"""
    import datetime
    parts = s.split()
    ts = int(parts[0])
    tz = parts[1] if len(parts) > 1 else "+0000"
    sign = 1 if tz[0] == "+" else -1
    tz = tz[1:]
    offset = datetime.timedelta(hours=int(tz[:2]), minutes=int(tz[2:4])) * sign
    dt = datetime.datetime.fromtimestamp(ts, datetime.timezone(offset))
    return dt.isoformat()


def ensure_commit(sha):
    if sha in uploaded["commits"]:
        return
    raw = git("cat-file", "commit", sha, binary=True)
    text = raw.decode("utf-8", "replace")
    header, _, body = text.partition("\n\n")
    tree = None
    parents = []
    author = None
    committer = None
    msg = body
    for line in header.split("\n"):
        if line.startswith("tree "):
            tree = line[5:].strip()
        elif line.startswith("parent "):
            parents.append(line[7:].strip())
        elif line.startswith("author "):
            author = line[7:]
        elif line.startswith("committer "):
            committer = line[10:]
    ensure_tree(tree)
    payload = {
        "message": msg,
        "tree": tree,
        "parents": parents,
    }
    if author:
        name, rest = author.split(" <", 1)
        email, rest2 = rest.split("> ", 1)
        payload["author"] = {"name": name, "email": email, "date": parse_git_date(rest2)}
    if committer:
        name, rest = committer.split(" <", 1)
        email, rest2 = rest.split("> ", 1)
        payload["committer"] = {"name": name, "email": email, "date": parse_git_date(rest2)}
    res = gh_json(API + "/commits", "-X", "POST", input_bytes=json.dumps(payload).encode())
    uploaded["commits"].add(sha)
    print(f"  commit {sha[:8]} -> {res['sha'][:8]}")


# 从最早的待上传 commit 开始（git rev-list 是倒序）
for sha in reversed(pending):
    print(f"上传 commit {sha[:8]}")
    ensure_commit(sha)

# 更新 ref
new_sha = local_head
# 验证新 commit 在远端可见
try:
    gh_json(API + f"/commits/{new_sha}")
except RuntimeError:
    # 本地 commit sha 与远端生成的 sha 可能不同（作者/日期格式差异），需用上传返回的 sha
    raise

# 更新 ref（TARGET_REF 传 refs/heads/main 形式，API 路径需去掉 refs/ 前缀）
ref_path = TARGET_REF[len("refs/"):] if TARGET_REF.startswith("refs/") else TARGET_REF
print(f"更新 ref {TARGET_REF} -> {new_sha}")
gh_json(API + f"/refs/{ref_path}", "-X", "PATCH", input_bytes=json.dumps({
    "sha": new_sha,
    "force": False,
}).encode())

print("推送完成")
