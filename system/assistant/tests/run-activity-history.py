#!/usr/bin/env python3
"""Exercise P0/P1 on one unlocked USB test phone. No ROM, broker or permission changes.

Use --temporary-update only on a test device. A replacement restarts Assistant
and affects all profiles. Rollback reinstalls the saved APK, not an app data
snapshot. On a ROM-only install this may leave an identical data-partition APK.
"""
import argparse
import contextlib
import fcntl
import io
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
OUT = ROOT / "out" / "activity-history"
L3 = runpy.run_path(str(ROOT / "scripts" / "push-l3-apk.py"))
PACKAGE = L3["COMPONENTS"]["assistant"].package
APK = ROOT / L3["COMPONENTS"]["assistant"].artifact


def require(ok, reason):
    if not ok:
        raise SystemExit(reason)


def mac_usb_port(model):
    """Identify the local adb already holding this phone's USB interface."""
    if sys.platform != "darwin":
        return None
    try:
        tree = subprocess.run(["/usr/sbin/ioreg", "-r", "-n", model, "-l", "-w", "0"],
                              capture_output=True, text=True, errors="replace", timeout=5, check=True).stdout
        owners = re.findall(r'"IOUserClientCreator" = "pid (\d+), adb"', tree)
        if len(owners) != 1 or "ADB Interface@" not in tree:
            return None
        listeners = subprocess.run(["/usr/sbin/lsof", "-nP", "-a", "-p", owners[0],
                                    "-iTCP", "-sTCP:LISTEN", "-Fpcn"], capture_output=True,
                                   text=True, timeout=5, check=True).stdout
        ports = re.findall(r"^n127\.0\.0\.1:(\d+)$", listeners, re.M)
        if "cadb" in listeners.splitlines() and len(ports) == 1:
            return int(ports[0])
    except (OSError, subprocess.SubprocessError):
        pass
    return None


def output(stage, *argv):
    try:
        process = subprocess.run(argv, capture_output=True, text=True, timeout=20)
    except subprocess.TimeoutExpired:
        raise SystemExit(f"{stage}超时。请检查 USB 连接。") from None
    if process.returncode:
        error = process.stderr.lower()
        for marker, reason in (
            ("unauthorized", "请在测试手机上确认这台 Mac 的 USB 调试授权。"),
            ("operation not permitted", "当前进程无权连接 ADB。"),
            ("offline", "设备处于 offline 状态，请解锁后重新插拔 USB 线。"),
            ("more than one", "存在多个 USB 目标，请只保留测试手机。"),
            ("no devices", "此 ADB 服务未发现 USB 手机，请检查 USB 调试和数据线。"),
            ("not found", "此 ADB 服务找不到目标手机，请检查连接。"),
            ("cannot connect", "无法连接目标 ADB 服务。"),
            ("permission denied", "ADB 拒绝了此操作。"),
        ):
            if marker in error:
                raise SystemExit(f"{stage}失败，{reason}")
        raise SystemExit(f"{stage}失败，ADB 退出码 {process.returncode}。")
    return process.stdout.strip()


def verify_unlocked(adb):
    require(output("读取当前用户", *adb, "shell", "am", "get-current-user") == "0", "请切换到手机主用户。")
    policy = output("读取锁屏状态", *adb, "shell", "dumpsys", "window", "policy")
    state = re.search(r"KeyguardServiceDelegate.*?^\s*showing=(true|false)\s*$", policy, re.M | re.S)
    if not state:
        state = re.search(r"\bmKeyguardShowing=(true|false)\b", policy)
    require(state and state[1] == "false", "无法确认屏幕已解锁。请点亮并解锁手机后再运行。")


def run_checks(adb, args, note):
    verify_unlocked(adb)
    note("正在切换设置和桌面，请暂时不要操作手机。")
    cmd = [sys.executable, "-B", str(HERE / "activity-history-device.py"), "--serial", adb[-1], "--exercise-switch"]
    if args.check_recorder:
        cmd.append("--check-recorder")
    result = subprocess.run(cmd, env=dict(os.environ, ADB=adb[0]), timeout=180, capture_output=True, text=True)
    if "P0 session checks passed" in result.stdout.splitlines():
        note("P0 应用轨迹通过")
    if result.returncode:
        # The test emits short diagnostics, never the returned history.
        error = result.stderr.strip()
        if re.fullmatch(r"[A-Za-z][a-zA-Z0-9 ._:,-]{1,148}", error):
            raise SystemExit(error)
        raise SystemExit("验收未通过，设备或接口返回异常。")
    require("P1 timeline checks passed" in result.stdout.splitlines(), "未收到 P1 结果。")
    note("P1 时间线通过")


def exercise(args, note):
    # Confine the selection to this runner and its subprocesses, including the
    # installer, device checks and rollback. Never restart a shared adb server.
    port = args.adb_port or mac_usb_port(args.model)
    if port is not None:
        os.environ["ADB_SERVER_SOCKET"] = f"tcp:127.0.0.1:{port}"
        note(f"使用本机 ADB 端口 {port}")
    else:
        note("未识别到 USB 所属进程，使用当前终端的 ADB 配置。")
    adb_path, tools = L3["android_tools"]()
    serial = output("查找 USB 手机", adb_path, "-d", "get-serialno")
    require(re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.-]*", serial) and serial != "unknown", "USB 设备不唯一或未授权。")
    adb = (adb_path, "-s", serial)
    require(output("核对设备型号", *adb, "shell", "getprop", "ro.product.model") == args.model, "手机型号不匹配，已停止。")
    verify_unlocked(adb)
    note("手机型号和解锁状态已确认，正在核对 Assistant 安装包。")
    require(APK.is_file(), "请先构建本地 Assistant APK。")
    candidate = L3["inspect"](APK, PACKAGE, tools)
    with tempfile.TemporaryDirectory(prefix="taku-activity-") as tmp:
        current = Path(tmp) / "current.apk"
        L3["pull"](adb, PACKAGE, current)
        installed = L3["inspect"](current, PACKAGE, tools)
        if installed == candidate:
            note("手机已安装匹配的测试包，无需更新。")
            run_checks(adb, args, note)
            return
        require(args.temporary_update, "手机与本地测试包不同。未指定 --temporary-update，已停止。")
        require(installed["signers"] == candidate["signers"], "签名不匹配，未安装。")
        require(installed["versionCode"] == candidate["versionCode"], "版本号不同，无法保证原包可回装，未安装。")
        backup = Path(tempfile.mkdtemp(prefix="run-", dir=OUT)) / "backup"
        deploy = argparse.Namespace(component="assistant", serial=serial, backup_dir=backup,
                                    no_build=True, restore_system=False, rollback=False, dry_run=False)
        note("签名和版本一致，正在备份并临时更新 Assistant。")
        note("备份目录 " + str(backup))
        try:
            with contextlib.redirect_stdout(io.StringIO()):
                L3["deploy"](deploy, time.monotonic())
            require(L3["checksum"](backup / "previous.apk") == installed["sha256"], "备份与预检不符。")
            run_checks(adb, args, note)
        finally:
            if (backup / "backup.json").is_file():
                try:
                    L3["pull"](adb, PACKAGE, current)
                    observed = L3["checksum"](current)
                    if observed == candidate["sha256"]:
                        deploy.rollback = True
                        with contextlib.redirect_stdout(io.StringIO()):
                            L3["deploy"](deploy, time.monotonic())
                    elif observed != installed["sha256"]:
                        raise ValueError("Unexpected installed package")
                    L3["pull"](adb, PACKAGE, current)
                    require(L3["checksum"](current) == installed["sha256"], "原包回读不匹配，请保留备份。")
                    note("原 APK 已回读核对，文件一致。")
                except (OSError, ValueError, subprocess.SubprocessError, KeyboardInterrupt):
                    raise SystemExit("原 APK 未能确认恢复，请保留备份并检查设备连接。") from None


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--model", default="Pixel 9", help="expected ro.product.model")
    cli.add_argument("--adb-port", type=int, help="local adb server port (default: detect the USB owner on macOS)")
    cli.add_argument("--temporary-update", action="store_true", help="back up, install an equal-version build and restore")
    cli.add_argument("--check-recorder", action="store_true", help="only for a build including the native Recorder")
    args = cli.parse_args()
    if args.adb_port is not None and not 1 <= args.adb_port <= 65535:
        cli.error("--adb-port must be between 1 and 65535")
    OUT.mkdir(parents=True, exist_ok=True)
    with (ROOT / "out/l3-apk.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit("另一个安装任务正在运行。") from None
        with (OUT / "device-status.txt").open("w", encoding="utf-8") as log:
            def note(line):
                print(line, flush=True)
                print(line, file=log, flush=True)
            note(time.strftime("%Y-%m-%d %H:%M:%S") + " 开始本机验收")
            try:
                exercise(args, note)
            except SystemExit as failure:
                note("中止 " + str(failure))
                raise SystemExit(1) from None
            except (OSError, subprocess.SubprocessError, ValueError, KeyboardInterrupt):
                note("中止，请检查 SDK、USB 授权及手机上已安装的 Taku Assistant。")
                raise SystemExit(1) from None
            note("完成，仅覆盖原生查询接口。")


if __name__ == "__main__":
    main()
