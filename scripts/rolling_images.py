"""Arch 与 Manjaro 精简包的上游查询、发布及历史附件修复。"""

import json
import os
from pathlib import Path
import re
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

from preinstalled_publish import PublishError, verify_remote

MANJARO_ARM_API = "https://api.github.com/repos/manjaro-arm/rootfs/releases/latest"


def manjaro_release(user_agent):
    # 不把 GitHub 授权放进通用下载器，也不随重定向发给其他主机。
    request = urllib.request.Request(MANJARO_ARM_API, headers={
        "User-Agent": user_agent, "Accept": "application/vnd.github+json",
    })
    token = os.environ.get("GITHUB_TOKEN")
    if token:
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    for attempt in range(3):
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            headers = error.headers or {}
            with error:
                limited = error.code == 429 or (error.code == 403 and (
                    headers.get("X-RateLimit-Remaining") == "0" or "Retry-After" in headers
                    or b"rate limit" in error.read(4096).lower()))
            if limited:
                retry = headers.get("Retry-After", "")
                reset = headers.get("X-RateLimit-Reset", "")
                if retry.isdecimal():
                    wait = max(1, int(retry))
                elif headers.get("X-RateLimit-Remaining") == "0" and reset.isdecimal():
                    wait = max(1, int(reset) - int(time.time()) + 1)
                else:
                    wait = 60 * (attempt + 1)
                if attempt == 2 or wait > 120:
                    raise RuntimeError(f"GitHub API 限流 HTTP {error.code}，请在 {wait} 秒后再试") from None
                print(f"[manjaro-lite] GitHub API 限流，等待 {wait} 秒后重试")
                time.sleep(wait)
                continue
            if error.code < 500 or attempt == 2:
                raise RuntimeError(f"GitHub 版本查询 HTTP {error.code}") from None
        except (OSError, ValueError) as error:
            if attempt == 2:
                raise RuntimeError(f"GitHub 版本查询失败：{type(error).__name__}") from None
        time.sleep(attempt + 1)


def _asset(release, name):
    matches = [a for a in release["assets"] if a.get("name") == name]
    if len(matches) > 1:
        raise PublishError("DuplicateAsset")
    return matches[0] if matches else None


def _identity(asset):
    # CNB 返回的下载链接可变，不能用整条记录判断下载期间是否换包。
    if asset is None:
        return None
    return tuple(asset.get(key) for key in ("id", "name", "size", "hash_algo", "hash_value"))


def _matches(asset, size, digest):
    return bool(asset and size > 0 and asset.get("size") == size
                and str(asset.get("hash_algo")).lower().replace("-", "") == "sha256"
                and re.fullmatch(r"[0-9a-f]{64}", digest)
                and str(asset.get("hash_value")).lower() == digest)


def _url(sync, name):
    tag = urllib.parse.quote(sync.CNB_TAG, safe="")
    return (f"https://cnb.cool/{sync.CNB_OWNER}/{sync.CNB_REPO}/-/releases/download/"
            f"{tag}/{urllib.parse.quote(name, safe='')}")


def _publish(sync, release, path, size, digest):
    if _matches(_asset(release, path.name), size, digest):
        print(f"  {path.name} 远端大小和 SHA-256 一致，跳过上传")
        return
    if not sync.upload(str(release["id"]), str(path)):
        raise PublishError("RollingUploadFailed")
    # 上传回调成功不代表下载地址已经切换到新内容。只重试验收，不重复覆盖。
    for attempt in range(3):
        try:
            verify_remote(sync, _url(sync, path.name), digest, size)
            return
        except (OSError, PublishError, RuntimeError):
            if attempt == 2:
                raise PublishError("RollingDownloadVerificationFailed") from None
            time.sleep(2 ** (attempt + 1))


def publish_rolling(sync, release, entry, info):
    # upload 以本地 basename 作为附件名，临时前缀只能加在原包上。
    name = sync.asset_name(entry, "arm64")
    if name != entry["distro"] + "-lite-aarch64.tar.gz":
        raise PublishError("UnexpectedRollingAssetName")
    with tempfile.TemporaryDirectory(prefix="cimg-rolling-") as temp:
        original = Path(temp) / ("upstream-" + name)
        slim = Path(temp) / name
        if not sync.download(info["urls"]["arm64"], str(original)):
            raise PublishError("UpstreamDownloadFailed")
        sync.slim_rootfs(str(original), str(slim), entry["distro"])
        size = slim.stat().st_size
        if not size:
            raise PublishError("EmptyRollingImage")
        digest = sync.sha256_file(str(slim))
        _publish(sync, release, slim, size, digest)
        info["hashes"] = {"arm64": digest}
        info["slimSizes"] = {"arm64": size}
        print(f"  [成功] {name}，{size} 字节，SHA-256 {digest[:16]}…")


def repair_manjaro(sync, entry):
    """同版本不重新精简。只恢复清单已经认证的旧附件，不改清单或删除旧名。"""
    if not sync.CNB_TOKEN:
        raise PublishError("MissingCnbToken")
    name = sync.asset_name(entry, "arm64")
    if name != "manjaro-lite-aarch64.tar.gz":
        raise PublishError("UnexpectedManjaroAssetName")
    size = entry["sizeBytes"]
    digest = entry["sha256ByAbi"]["arm64"]
    release = sync.get_release()
    if not release or release.get("tag_name") != sync.CNB_TAG:
        raise PublishError("ReleaseUnavailable")
    current = _asset(release, name)
    if _matches(current, size, digest):
        print(f"  {name} 正名附件与清单一致，无需修复")
        return
    legacy = "slim-" + name
    if not _matches(_asset(release, legacy), size, digest):
        raise PublishError("LegacyAssetMissingOrMismatch")
    with tempfile.TemporaryDirectory(prefix="cimg-repair-") as temp:
        target = Path(temp) / name
        if not sync.download(_url(sync, legacy), str(target)):
            raise PublishError("LegacyDownloadFailed")
        if target.stat().st_size != size or sync.sha256_file(str(target)) != digest:
            raise PublishError("LegacyBytesMismatch")
        # 大文件下载期间若别人刚发布了新包，不能把它回退到旧版本。
        fresh = sync.get_release()
        if not fresh or fresh.get("tag_name") != sync.CNB_TAG or fresh.get("id") != release["id"]:
            raise PublishError("ReleaseChanged")
        latest = _asset(fresh, name)
        if _matches(latest, size, digest):
            return
        if _identity(latest) != _identity(current):
            raise PublishError("DestinationChanged")
        _publish(sync, fresh, target, size, digest)
        print(f"  [已修复] {name}，正名下载内容与现有清单一致")
