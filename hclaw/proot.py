"""proot 嵌入式 Linux 的 PC 端镜像 (与 Android `TarGz.kt` / `ProotInstaller.kt` / `ProotSandbox.kt` 同口径).

为什么要有这个文件: 手机上那段解包/校验逻辑是 Kotlin 写的, 在 PC 上跑不了;
一旦它出错, 用户看到的是"装了半天, 一跑就 not found", 排查成本极高。
所以这里给出**同一套判定**的 Python 版: 解包规则一致、就绪判定一致、安装标记格式一致,
可以直接在 CI 里用真镜像跑一遍, 不必等真机。

只做四件事:
  1. `extract_tar_gz`: 解 minirootfs (普通文件/目录/软链/硬链/ustar 前缀/PAX);
  2. `install`: 模拟机内安装 (临时目录 → 换入 → 写标记), 标记文件与 Kotlin 同结构;
  3. `rootfs_state` / `selfcheck_layout`: 判断"到底能不能跑", 而不是"文件在不在";
  4. `bundle_info`: 读 APK 内置的 `assets/proot/BUNDLE.json`, 核对 sha256 与文件是否对得上。

红线不变: 这里不提供"任意命令进 rootfs"的入口, adb 动词白名单在 [hclaw.adb] 与 Android 侧各自兜底。
"""

from __future__ import annotations

import hashlib
import json
import os
import posixpath
import shutil
import tarfile
from dataclasses import dataclass

#: 打进 APK 的 ABI ↔ rootfs asset
ABIS = ("arm64-v8a", "x86_64")

BUNDLE_NAME = "BUNDLE.json"
MARKER_NAME = ".hclaw-rootfs.json"


# ---------------------------------------------------------------- asset / bundle


def assets_root(project_root: str) -> str:
    return os.path.join(project_root, "android", "app", "src", "main", "assets", "proot")


def rootfs_asset(assets_dir: str, abi: str) -> str:
    return os.path.join(assets_dir, f"rootfs-{abi}.tar")


def bundle_info(assets_dir: str, abi: str) -> dict | None:
    try:
        with open(os.path.join(assets_dir, BUNDLE_NAME), encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError):
        return None
    return (data.get("abis") or {}).get(abi)


def verify_asset(assets_dir: str, abi: str) -> tuple[bool, str]:
    """核对 asset 与 BUNDLE.json 登记的 sha256/大小是否一致 (发布前必跑)."""
    info = bundle_info(assets_dir, abi)
    if not info or "rootfs" not in info:
        return False, f"BUNDLE.json 缺少 {abi} 条目"
    meta = info["rootfs"]
    path = rootfs_asset(assets_dir, abi)
    if not os.path.isfile(path):
        return False, f"缺少镜像文件 {os.path.basename(path)}"
    size = os.path.getsize(path)
    if meta.get("bytes") and size != meta["bytes"]:
        return False, f"大小不符: 实际 {size} != 登记 {meta['bytes']}"
    digest = hashlib.sha256(open(path, "rb").read()).hexdigest()
    if meta.get("sha256") and digest != meta["sha256"]:
        return False, f"sha256 不符: {digest[:12]} != {meta['sha256'][:12]}"
    return True, f"{abi} 镜像校验通过 ({size / 1048576:.1f}MB · {digest[:12]}…)"


# ---------------------------------------------------------------- 解包


@dataclass
class ExtractStats:
    files: int = 0
    dirs: int = 0
    symlinks: int = 0
    hardlinks: int = 0
    skipped: int = 0
    link_fallbacks: int = 0
    bytes: int = 0

    def line(self) -> str:
        return (f"文件 {self.files} · 目录 {self.dirs} · 软链 {self.symlinks} · "
                f"解出 {self.bytes / 1048576:.1f}MB")


def extract_tar_gz(path: str, dest: str) -> ExtractStats:
    """解 tar.gz 到 dest, 保留可执行位与软链; 与 Kotlin `TarGz` 行为一致.

    平台差异: Windows 上创建软链需要特权, 失败时退化为复制目标文件(仅小文件),
    并把次数记在 `link_fallbacks` —— 在 Android 上这个值应当接近 0。
    """
    os.makedirs(dest, exist_ok=True)
    root = os.path.realpath(dest)
    st = ExtractStats()
    with tarfile.open(path, "r:*") as tf:
        for m in tf:
            target = _resolve(root, m.name)
            if target is None:
                st.skipped += 1
                continue
            if m.isdir():
                os.makedirs(target, exist_ok=True)
                st.dirs += 1
            elif m.issym():
                os.makedirs(os.path.dirname(target), exist_ok=True)
                _drop(target)
                # 绝对目标 (/bin/busybox) 改写成相对目标, 与 Kotlin TarGz 同规则:
                # host 视角下绝对软链是悬空的, proot 里也不该赌它会翻译
                rel = _rel_link(m.name, m.linkname)
                made = False
                if os.name != "nt":                    # Windows 建软链要特权, 直接走退化分支
                    try:
                        os.symlink(rel, target)
                        made = True
                    except (OSError, NotImplementedError):
                        made = False
                if not made:
                    src = _resolve_link(root, rel, os.path.dirname(target))
                    if src and os.path.isfile(src) and os.path.getsize(src) < 8 * 1048576:
                        _drop(target)
                        shutil.copyfile(src, target)
                        st.link_fallbacks += 1
                    else:
                        st.skipped += 1
                st.symlinks += 1
            elif m.islnk():
                src = _resolve(root, m.linkname)
                if src and os.path.isfile(src):
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    _drop(target)
                    shutil.copyfile(src, target)
                    st.hardlinks += 1
                else:
                    st.skipped += 1
            elif m.isfile():
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with tf.extractfile(m) as src, open(target, "wb") as out:
                    data = src.read()
                    out.write(data)
                    st.bytes += len(data)
                if m.mode & 0o111:
                    os.chmod(target, 0o755)
                else:
                    os.chmod(target, 0o644)
                st.files += 1
            else:
                st.skipped += 1
    return st


def _resolve(root: str, name: str) -> str | None:
    """成员路径 → 绝对路径; 绝对路径被剥成相对 rootfs 的路径, 含 `..` 的一律拒绝."""
    raw = name.replace("\\", "/").lstrip("/")
    if not raw:
        return None
    if ".." in raw.split("/"):
        return None
    full = os.path.realpath(os.path.join(root, posixpath.normpath(raw)))
    if full != root and not full.startswith(root + os.sep):
        return None
    return full


def _rel_link(link_path: str, link_target: str) -> str:
    """把绝对软链目标改写成相对目标 (与 Kotlin `TarGz.relLink` 同规则)."""
    if not link_target.startswith("/"):
        return link_target
    p = link_path.replace("\\", "/")
    while p.startswith("./"):
        p = p[2:]
    p = p.lstrip("/")
    link_dir = posixpath.dirname(p)
    tgt = link_target.lstrip("/")
    return posixpath.relpath("/" + tgt, ("/" + link_dir) if link_dir else "/")


def _resolve_link(root: str, linkname: str, base_dir: str) -> str | None:
    """软链目标 → rootfs 内的真实路径 (绝对目标按 rootfs 根解析)."""
    if linkname.startswith("/"):
        candidate = os.path.join(root, linkname.lstrip("/"))
    else:
        candidate = os.path.join(base_dir, linkname)
    full = os.path.realpath(candidate)
    return full if full == root or full.startswith(root + os.sep) else None


def _drop(path: str) -> None:
    if os.path.lexists(path):
        try:
            os.remove(path)
        except OSError:
            shutil.rmtree(path, ignore_errors=True)


# ---------------------------------------------------------------- 安装 / 状态


def install(assets_dir: str, files_dir: str, abi: str) -> tuple[bool, str, ExtractStats]:
    """模拟机内安装: 解到 staging → 校验 → 换入 → 写标记 (与 Kotlin 同一顺序)."""
    src = rootfs_asset(assets_dir, abi)
    if not os.path.isfile(src):
        return False, f"缺少内置镜像 {os.path.basename(src)}", ExtractStats()
    base = os.path.join(files_dir, "proot")
    staging = os.path.join(base, "rootfs.staging")
    final = os.path.join(base, "rootfs")
    os.makedirs(base, exist_ok=True)
    if os.path.isdir(staging):
        shutil.rmtree(staging)
    st = extract_tar_gz(src, staging)

    if not (os.path.exists(os.path.join(staging, "bin", "sh"))
            or os.path.exists(os.path.join(staging, "usr", "bin", "sh"))):
        shutil.rmtree(staging, ignore_errors=True)
        return False, "镜像不完整: 缺 bin/sh, 已回滚", st
    if not os.path.exists(os.path.join(staging, "bin", "busybox")):
        shutil.rmtree(staging, ignore_errors=True)
        return False, "镜像不完整: 缺 busybox, 已回滚", st

    if os.path.isdir(final):
        shutil.rmtree(final)
    shutil.move(staging, final)

    meta = (bundle_info(assets_dir, abi) or {}).get("rootfs") or {}
    marker = {
        "abi": abi,
        "file": meta.get("file", os.path.basename(src)),
        "sha256": meta.get("sha256", ""),
        "installedAt": 0,          # PC 侧不写真实时间, 只校验结构
    }
    with open(os.path.join(final, MARKER_NAME), "w", encoding="utf-8") as f:
        json.dump(marker, f, ensure_ascii=False, indent=2)
    _ensure_net_conf(final)
    return True, f"rootfs 安装完成 ({abi}): {st.line()}", st


def _ensure_net_conf(rootfs: str) -> None:
    resolv = os.path.join(rootfs, "etc", "resolv.conf")
    if not os.path.exists(resolv):
        os.makedirs(os.path.dirname(resolv), exist_ok=True)
        with open(resolv, "w", encoding="utf-8") as f:
            f.write("nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n")


@dataclass
class RootfsState:
    abi: str | None
    installed: bool
    version: str | None
    note: str

    @property
    def ready(self) -> bool:
        return self.installed


def rootfs_state(files_dir: str, abi: str | None) -> RootfsState:
    if abi is None:
        return RootfsState(None, False, None, "该 ABI 没有内置镜像 (只有 arm64-v8a / x86_64)")
    rootfs = os.path.join(files_dir, "proot", "rootfs")
    marker = os.path.join(rootfs, MARKER_NAME)
    has_sh = os.path.exists(os.path.join(rootfs, "bin", "sh"))
    if not os.path.isfile(marker):
        note = "rootfs 目录存在但缺安装标记(旧版本), 建议重装" if has_sh else "尚未安装 rootfs"
        return RootfsState(abi, False, None, note)
    try:
        with open(marker, encoding="utf-8") as f:
            info = json.load(f)
    except (OSError, ValueError):
        return RootfsState(abi, False, None, "安装标记损坏, 建议重装")
    if info.get("abi") != abi:
        return RootfsState(abi, False, info.get("file"), f"已装 ABI={info.get('abi')} 与当前 {abi} 不符")
    if not has_sh:
        return RootfsState(abi, False, info.get("file"), "rootfs 缺 bin/sh, 安装不完整")
    return RootfsState(abi, True, info.get("file"), f"rootfs 已安装 ({abi} · {info.get('file')})")


def selfcheck_layout(rootfs: str) -> tuple[bool, list[str]]:
    """静态自检: 真机 `proot --version` 之外能提前发现的问题都在这里."""
    problems: list[str] = []
    sh = os.path.join(rootfs, "bin", "sh")
    busybox = os.path.join(rootfs, "bin", "busybox")
    if not (os.path.exists(sh) or os.path.exists(os.path.join(rootfs, "usr", "bin", "sh"))):
        problems.append("缺 /bin/sh")
    if not os.path.exists(busybox):
        problems.append("缺 /bin/busybox")
    elif os.name != "nt" and not os.access(busybox, os.X_OK):
        problems.append("/bin/busybox 不可执行(丢可执行位)")
    if not os.path.isfile(os.path.join(rootfs, "etc", "passwd")):
        problems.append("缺 /etc/passwd")
    return (not problems), problems


# ---------------------------------------------------------------- adb 客户端


def adb_inside(rootfs: str) -> bool:
    return any(os.path.exists(os.path.join(rootfs, p)) for p in
               ("usr/bin/adb", "usr/local/bin/adb", "bin/adb", "usr/bin/adb.bin"))


def adb_install_plan(installed_by_default: bool = False) -> dict:
    """rootfs 内 adb 客户端从哪来 —— 这是"自包含"的最后一块.

    结论(实测包信息): Alpine 的 `android-tools-adb` 闭包约 34MB(含 python3),
    直接预烘会把 APK 从 ~38MB 推到 ~70MB+, 因此默认不预烘:
      默认 = 设备端 `apk add --no-cache android-tools-adb`(需联网);
      离线 = 由用户在 rootfs 里放静态 adb(或自行改用 `--no-depends` 装最小集).
    """
    return {
        "installed_by_default": installed_by_default,
        "asset_bytes": 0 if not installed_by_default else 34 * 1048576,
        "command": "apk add --no-cache android-tools-adb",
        "needs_network": True,
        "note": "默认不预烘(闭包含 python3 ≈34MB); 无网环境请自行放置 adb 二进制后重启回环",
    }


