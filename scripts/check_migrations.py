#!/usr/bin/env python3
"""迁移版本号对账脚本。

在 CI 构建与本地合并含数据库迁移的 PR/分支时运行，校验三类不变量：

1. 连续性：assets/migrations 里的版本号严格递增、连续、无重复
   （防止增删迁移文件后出现缺档，导致某档用户升级被 fallback 清库）；
2. 一致性：AgentDatabase.kt 的 SCHEMA_VERSION 必须等于最大迁移版本；
3. 已发布冻结：版本号小于等于任一 v* tag 上 SCHEMA_VERSION 的迁移文件，
   内容必须与该 tag 上的一字不差——已打 tag 发布的迁移不可修改、不可复用。
   违反时说明 master 未在 hotfix 合流时把未发布迁移后移，或有人篡改了已发布迁移。

依赖本地 git refs：CI 用 actions/checkout fetch-depth: 0（含 tags）即可，本地请先 git fetch --tags。
用法：python3 scripts/check_migrations.py   （退出码 0 = 通过，1 = 有冲突）
"""

import io
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MIGRATIONS_REL = "app/src/main/assets/migrations"
DB_REL = "app/src/main/java/com/aharou/feature/agent/data/local/database/AgentDatabase.kt"
MIGRATIONS_DIR = os.path.join(ROOT, MIGRATIONS_REL)
DB_FILE = os.path.join(ROOT, DB_REL)

errors = []
notes = []


def git(*args, queries=None):
    data = None if queries is None else b"".join(q + b"\n" for q in queries)
    return subprocess.check_output(["git", "-C", ROOT, *args], input=data)


def release_objects(tags):
    # 旧标签可能只有迁移目录而没有当前包名下的数据库源码，两者独立解析。
    queries = [f"{tag}:{path}".encode() for tag in tags for path in (DB_REL, MIGRATIONS_REL)]
    rows = git("cat-file", "--batch-check", queries=queries).splitlines()
    if len(rows) != len(queries):
        raise ValueError("Git 返回的发布对象数量不匹配")
    databases = {}
    trees = {}
    for index, row in enumerate(rows):
        if row.endswith(b" missing"):
            continue
        oid, kind, _ = row.split()
        if index % 2 == 0 and kind == b"blob":
            databases.setdefault(oid, tags[index // 2])
        elif index % 2 == 1 and kind == b"tree":
            trees.setdefault(oid, tags[index // 2])
    return databases, trees


def read_blobs(ids):
    ids = list(dict.fromkeys(ids))
    if not ids:
        return {}
    stream = io.BytesIO(git("cat-file", "--batch", queries=ids))
    contents = {}
    for oid in ids:
        header = stream.readline().split()
        if header == [oid, b"missing"]:
            continue
        if len(header) != 3 or header[:2] != [oid, b"blob"]:
            raise ValueError("Git 批量读取对象顺序或类型不匹配")
        # Git 长度按字节计算，必须先读满再解码，不能按行切分多行 SQL。
        data = stream.read(int(header[2]))
        if stream.read(1) != b"\n":
            raise ValueError("Git 批量读取对象内容不完整")
        contents[oid] = data.decode("utf-8", errors="replace")
    return contents


def published_migrations(trees, wanted):
    published = {}
    for tree, tag in trees.items():
        if len(published) == len(wanted):
            break
        candidates = []
        for entry in git("ls-tree", "-z", tree.decode("ascii")).split(b"\0"):
            if not entry:
                continue
            meta, name = entry.split(b"\t", 1)
            _, kind, oid = meta.split()
            match = re.match(rb"(\d+)_", name)
            if kind != b"blob" or not match:
                continue
            version = int(match.group(1))
            if version in wanted and version not in published:
                candidates.append((version, name.decode("utf-8", errors="replace"), oid))
        contents = read_blobs(oid for _, _, oid in candidates)
        for version, name, oid in candidates:
            if oid in contents:
                published.setdefault(version, (tag, name, norm(contents[oid])))
    return published


def norm(text):
    return text.replace("\r\n", "\n").rstrip("\n")


# ---------- 1. 读取本地迁移文件 ----------
versions = {}  # version -> file name
for name in sorted(os.listdir(MIGRATIONS_DIR)):
    m = re.match(r"(\d+)_", name)
    if not m or not name.endswith(".sql"):
        continue
    ver = int(m.group(1))
    if ver in versions:
        errors.append("版本号 %d 出现多次：%s 与 %s" % (ver, versions[ver], name))
    versions[ver] = name

if versions:
    all_vers = sorted(versions)
    expected = list(range(all_vers[0], all_vers[-1] + 1))
    if all_vers != expected:
        missing = [v for v in expected if v not in set(all_vers)]
        errors.append("迁移版本不连续：缺失 %s，现有 %s" % (missing, all_vers))
    notes.append("本地迁移版本 %d..%d，共 %d 个" % (all_vers[0], all_vers[-1], len(all_vers)))

# ---------- 2. SCHEMA_VERSION ----------
with open(DB_FILE, encoding="utf-8") as f:
    db_src = f.read()
m = re.search(r"const val SCHEMA_VERSION = (\d+)", db_src)
schema_ver = int(m.group(1)) if m else None
if schema_ver is None:
    errors.append("在 %s 中找不到 SCHEMA_VERSION" % DB_REL)
elif versions and schema_ver != max(versions):
    errors.append("SCHEMA_VERSION=%d 与最大迁移版本 %d 不一致" % (schema_ver, max(versions)))

# ---------- 3. AutoMigration 与文件式迁移的衔接 ----------
auto_migs = [
    (int(a), int(b))
    for a, b in re.findall(r"@AutoMigration\s*\(\s*from\s*=\s*(\d+)\s*,\s*to\s*=\s*(\d+)", db_src)
]
auto_migs.sort()
for frm, to in auto_migs:
    if to != schema_ver:
        errors.append("@AutoMigration(from=%d, to=%d) 的 to 与 SCHEMA_VERSION=%d 不一致" % (frm, to, schema_ver))
    if to != frm + 1:
        errors.append("@AutoMigration(from=%d, to=%d) 必须满足 to = from + 1" % (frm, to))
max_file = max(versions) if versions else None
if auto_migs and max_file is not None and auto_migs[0][0] != max_file:
    errors.append(
        "@AutoMigration 起始版本 %d 必须衔接文件式迁移最大版本 %d（一个版本只能二选一）"
        % (auto_migs[0][0], max_file)
    )

# ---------- 4. 已发布冻结校验 ----------
tags_out = git("for-each-ref", "--sort=-creatordate", "--format=%(refname:short)", "refs/tags/v*")
tags = tags_out.decode("utf-8", errors="replace").splitlines()
databases, trees = release_objects(tags) if tags else ({}, {})
schemas = []
for content in read_blobs(databases).values():
    m = re.search(r"const val SCHEMA_VERSION = (\d+)", content)
    if m:
        schemas.append(int(m.group(1)))
published_max = max(schemas, default=0)

if tags and not schemas:
    notes.append("找到 v* tag 但未能解析其中的 SCHEMA_VERSION，跳过已发布冻结校验")
elif versions and published_max > 0:
    published_content = published_migrations(trees, {v for v in versions if v <= published_max})
    for ver, name in versions.items():
        if ver in published_content:
            tag, tag_name, tag_content = published_content[ver]
            with open(os.path.join(MIGRATIONS_DIR, name), encoding="utf-8", errors="replace") as f:
                local_content = norm(f.read())
            if local_content != tag_content:
                errors.append(
                    "版本 %d（%s）已发布（最早出现于 tag %s，当时文件 %s），但本地内容与之不同："
                    "已发布迁移不可修改或复用。若是 hotfix 合流后 master 未后移，"
                    "请把该迁移重编号为 %d+1 及之后的连续号再提交。" % (ver, name, tag, tag_name, published_max)
                )
    notes.append("已发布版本号上限（全部 tag 最大 SCHEMA_VERSION）= %d" % published_max)

# ---------- 输出 ----------
if errors:
    print("[FAIL] 迁移版本号对账未通过：")
    for e in errors:
        print("  - %s" % e)
    sys.exit(1)
print("[OK] 迁移版本号对账通过")
for n in notes:
    print("  - %s" % n)