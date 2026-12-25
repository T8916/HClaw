"""proot 嵌入式 Linux: 镜像校验 / 解包 / 安装 / 就绪判定 (v0.13.0).

这组测试的定位: 不依赖真机, 用**工程里真实的 Alpine 镜像**跑一遍 PC 端镜像逻辑,
把"装不上/装上了跑不起来"这两类问题挡在打包之前.
"""

import io
import json
import os
import tarfile

import pytest

from hclaw import proot

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = proot.assets_root(ROOT)


def _make_minirootfs(path, *, with_sh=True, exec_bit=True):
    """造一个结构上等价于 minirootfs 的 tar.gz: busybox + bin/sh 软链 + passwd."""
    with tarfile.open(path, "w:gz") as tf:
        for d in ("bin", "etc", "usr/bin"):
            info = tarfile.TarInfo(d)
            info.type = tarfile.DIRTYPE
            info.mode = 0o755
            tf.addfile(info)
        busy = b"\x7fELF fake busybox"
        info = tarfile.TarInfo("bin/busybox")
        info.size = len(busy)
        info.mode = 0o755 if exec_bit else 0o644
        tf.addfile(info, io.BytesIO(busy))
        if with_sh:
            link = tarfile.TarInfo("bin/sh")
            link.type = tarfile.SYMTYPE
            link.linkname = "/bin/busybox"
            tf.addfile(link)
        text = b"root:x:0:0:root:/root:/bin/sh\n"
        info = tarfile.TarInfo("etc/passwd")
        info.size = len(text)
        tf.addfile(info, io.BytesIO(text))


# ---------------------------------------------------------------- 真镜像


@pytest.mark.parametrize("abi", proot.ABIS)
def test_bundled_rootfs_matches_bundle_json(abi):
    ok, msg = proot.verify_asset(ASSETS, abi)
    assert ok, msg


@pytest.mark.parametrize("abi", proot.ABIS)
def test_bundled_rootfs_has_sh_and_busybox(abi):
    path = proot.rootfs_asset(ASSETS, abi)
    with tarfile.open(path, "r:*") as tf:
        names = {n.lstrip("./") for n in tf.getnames()}
        members = {m.name.lstrip("./"): m for m in tf.getmembers()}
    assert "bin/sh" in names
    assert "bin/busybox" in names
    # sh 必须是软链或可执行文件, 否则 proot 起不来
    sh = members["bin/sh"]
    assert sh.issym() or (sh.mode & 0o111)
    assert members["bin/busybox"].mode & 0o111, "busybox 丢了可执行位"


# ---------------------------------------------------------------- 解包


def test_extract_keeps_exec_bit_and_symlink(tmp_path):
    src = tmp_path / "rootfs-arm64-v8a.tar"
    _make_minirootfs(str(src))
    dest = tmp_path / "out"
    st = proot.extract_tar_gz(str(src), str(dest))
    assert st.files >= 2 and st.dirs >= 3
    assert os.path.exists(dest / "bin" / "busybox")
    if os.name != "nt":
        assert os.access(dest / "bin" / "busybox", os.X_OK)


def test_extract_rejects_path_escape(tmp_path):
    src = tmp_path / "evil.tar"
    with tarfile.open(str(src), "w") as tf:
        info = tarfile.TarInfo("../escaped.txt")
        info.size = 3
        tf.addfile(info, io.BytesIO(b"bad"))
    dest = tmp_path / "out"
    st = proot.extract_tar_gz(str(src), str(dest))
    assert st.skipped == 1
    assert not (tmp_path / "escaped.txt").exists()


def test_install_writes_marker_and_net_conf(tmp_path):
    src = tmp_path / "rootfs-arm64-v8a.tar"
    _make_minirootfs(str(src))
    ok, msg, st = proot.install(str(tmp_path), str(tmp_path / "files"), "arm64-v8a")
    assert ok, msg
    rootfs = tmp_path / "files" / "proot" / "rootfs"
    marker = json.loads((rootfs / proot.MARKER_NAME).read_text(encoding="utf-8"))
    assert marker["abi"] == "arm64-v8a"
    assert (rootfs / "etc" / "resolv.conf").is_file()
    assert not (tmp_path / "files" / "proot" / "rootfs.staging").exists()


def test_install_rolls_back_when_sh_missing(tmp_path):
    src = tmp_path / "rootfs-arm64-v8a.tar"
    _make_minirootfs(str(src), with_sh=False)
    ok, msg, _ = proot.install(str(tmp_path), str(tmp_path / "files"), "arm64-v8a")
    assert not ok and "bin/sh" in msg
    assert not (tmp_path / "files" / "proot" / "rootfs").exists()


def test_install_fails_without_asset(tmp_path):
    ok, msg, _ = proot.install(str(tmp_path / "empty"), str(tmp_path / "files"), "arm64-v8a")
    assert not ok and "缺少内置镜像" in msg


def test_absolute_symlinks_become_relative(tmp_path):
    src = tmp_path / "rootfs-arm64-v8a.tar"
    _make_minirootfs(str(src))
    ok, msg, _ = proot.install(str(tmp_path), str(tmp_path / "files"), "arm64-v8a")
    assert ok, msg
    rootfs = tmp_path / "files" / "proot" / "rootfs"
    if os.name != "nt":                       # Windows 建不了软链, 走的是复制退化分支
        assert os.readlink(rootfs / "bin" / "sh") == "busybox"
        assert os.path.isfile(rootfs / "bin" / "sh")   # 相对目标必须能在 host 上解析
        passed, problems = proot.selfcheck_layout(str(rootfs))
        assert passed, problems


@pytest.mark.parametrize("abi", proot.ABIS)
def test_real_rootfs_symlinks_are_relative_and_resolvable(tmp_path, abi):
    """真镜像里 300+ 条软链必须全部改成相对目标, 否则 proot 里 execve(/bin/sh) 会 ENOENT."""
    dest = tmp_path / "out"
    st = proot.extract_tar_gz(proot.rootfs_asset(ASSETS, abi), str(dest))
    assert st.symlinks > 200
    if os.name != "nt":
        broken = []
        for dirpath, _dirnames, filenames in os.walk(dest):
            for name in filenames:
                p = os.path.join(dirpath, name)
                if os.path.islink(p):
                    target = os.readlink(p)
                    if os.path.isabs(target) or not os.path.exists(p):
                        broken.append((p, target))
        assert not broken, f"{len(broken)} 条软链不合格, 例: {broken[:3]}"


# ---------------------------------------------------------------- 状态


def test_rootfs_state_transitions(tmp_path):
    files = str(tmp_path / "files")
    assert not proot.rootfs_state(files, "arm64-v8a").installed
    src = tmp_path / "rootfs-arm64-v8a.tar"
    _make_minirootfs(str(src))
    assert proot.install(str(tmp_path), files, "arm64-v8a")[0]
    ready = proot.rootfs_state(files, "arm64-v8a")
    assert ready.installed and ready.ready
    # ABI 不符 → 未就绪
    assert not proot.rootfs_state(files, "x86_64").installed
    # 没有内置镜像的 ABI
    assert "内置镜像" in proot.rootfs_state(files, None).note


def test_selfcheck_layout_flags_missing_exec_bit(tmp_path):
    src = tmp_path / "rootfs-arm64-v8a.tar"
    _make_minirootfs(str(src), exec_bit=False)
    ok, _, _ = proot.install(str(tmp_path), str(tmp_path / "files"), "arm64-v8a")
    assert ok
    passed, problems = proot.selfcheck_layout(str(tmp_path / "files" / "proot" / "rootfs"))
    if os.name != "nt":
        assert not passed and any("可执行" in p for p in problems)


def test_adb_install_plan_is_honest():
    plan = proot.adb_install_plan()
    assert plan["installed_by_default"] is False
    assert plan["needs_network"] is True
    assert "android-tools-adb" in plan["command"]


def test_adb_inside_detects_binary(tmp_path):
    rootfs = tmp_path / "rootfs"
    (rootfs / "usr" / "bin").mkdir(parents=True)
    assert not proot.adb_inside(str(rootfs))
    (rootfs / "usr" / "bin" / "adb").write_text("#!/bin/sh\n", encoding="utf-8")
    assert proot.adb_inside(str(rootfs))


