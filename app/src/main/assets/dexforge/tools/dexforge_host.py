#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DEXFORGE host helper
在 Termux / PC 上配合内置 Frida 脚本使用：接收脚本回传的 DEX / SO，
校验并修复 DEX 头（SHA-1 + Adler32），然后落盘。

依赖：与 frida-server 同版本的 Python frida 绑定；Termux 用 devkit 本地生成，不要在 Termux 内安装 frida-tools。

示例：
  python3 dexforge_host.py -f com.example.app -l 01_universal_dexdump.js
  python3 dexforge_host.py -p 12345 -l 02_loader_hook.js -o ./out
  python3 dexforge_host.py -n com.example.app -l 03_packer_360.js --seconds 30
"""
import argparse
import hashlib
import os
import struct
import sys
import time
import zlib

try:
    import frida
except ImportError:
    print("!! 需要与 frida-server 同版本的 Python frida 绑定；Termux 按向导用 devkit 本地生成", file=sys.stderr)
    sys.exit(1)


SEEN = set()
INDEX = [0]
SO_INDEX = [0]


def log(msg):
    print(msg, flush=True)


def repair_dex(data):
    if not data or len(data) < 112:
        return None, "数据过短"
    if data[:4] != b"dex\n":
        return None, "magic 不是 dex"
    ver = data[4:7]
    try:
        file_size, header_size, endian = struct.unpack_from("<III", data, 32)
    except struct.error:
        return None, "头部不完整"
    if endian != 0x12345678 or header_size < 112:
        return None, "endian/header 异常"
    if file_size < 112 or file_size > len(data):
        return None, "file_size 越界 (%d/%d)" % (file_size, len(data))
    dex = bytearray(data[:file_size])
    dex[12:32] = hashlib.sha1(bytes(dex[32:file_size])).digest()
    dex[8:12] = struct.pack("<I", zlib.adler32(bytes(dex[12:file_size])) & 0xFFFFFFFF)
    return bytes(dex), None


def save_dex(outdir, name, data):
    fixed, err = repair_dex(data)
    if fixed is None:
        log("!! %s 修复失败: %s" % (name, err))
        return
    sha = hashlib.sha256(fixed).hexdigest()
    if sha in SEEN:
        return
    SEEN.add(sha)
    INDEX[0] += 1
    classes = struct.unpack_from("<I", fixed, 96)[0]
    path = os.path.join(outdir, "classes_%02d_%s.dex" % (INDEX[0], sha[:8]))
    with open(path, "wb") as f:
        f.write(fixed)
    log("++ %s  %d bytes · %d 类 · %s" % (os.path.basename(path), len(fixed), classes, name))


def save_so(outdir, payload, data):
    if not data or len(data) < 4 or data[:4] != b"\x7fELF":
        log("!! %s 不是有效 ELF，跳过" % payload.get("name"))
        return
    SO_INDEX[0] += 1
    name = "%02d_%s" % (SO_INDEX[0], os.path.basename(payload.get("name", "lib.so")))
    path = os.path.join(outdir, name)
    with open(path, "wb") as f:
        f.write(data)
    log("++ SO %s  %d KB" % (name, len(data) // 1024))


def on_message(message, data):
    if message.get("type") == "error":
        log("!! [script] " + str(message.get("description")))
        return
    if message.get("type") != "send":
        return
    payload = message.get("payload") or {}
    kind = payload.get("type") if isinstance(payload, dict) else None
    if kind == "log":
        log(payload.get("msg", ""))
    elif kind == "dex":
        if data:
            save_dex(OUT_DIR[0], payload.get("name", "dex"), data)
    elif kind == "so":
        if data:
            save_so(SO_DIR[0], payload, data)
    else:
        log(str(payload))


OUT_DIR = ["./dexforge_out"]
SO_DIR = ["./dexforge_out/so"]


def get_device():
    for fn in ("get_usb_device", "get_local_device"):
        try:
            return getattr(frida, fn)(timeout=6)
        except Exception:
            pass
    dm = frida.get_device_manager()
    return dm.add_remote_device("127.0.0.1:27042")


def main():
    ap = argparse.ArgumentParser(description="DEXFORGE frida host")
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("-f", "--spawn", help="spawn 并注入的包名")
    g.add_argument("-p", "--pid", type=int, help="attach 到指定 pid")
    g.add_argument("-n", "--name", help="attach 到进程名")
    ap.add_argument("-l", "--script", required=True, help="脚本路径")
    ap.add_argument("-o", "--out", default="./dexforge_out", help="输出目录")
    ap.add_argument("--seconds", type=int, default=25, help="运行时长（秒）")
    args = ap.parse_args()

    os.makedirs(args.out, exist_ok=True)
    OUT_DIR[0] = args.out
    SO_DIR[0] = os.path.join(args.out, "so")
    os.makedirs(SO_DIR[0], exist_ok=True)

    with open(args.script, "r", encoding="utf-8") as f:
        source = f.read()

    dev = get_device()
    spawned = False
    if args.pid:
        session = dev.attach(args.pid)
    elif args.name:
        session = dev.attach(args.name)
    else:
        pid = dev.spawn([args.spawn])
        spawned = True
        session = dev.attach(pid)

    script = session.create_script(source)
    script.on("message", on_message)
    log("== 注入 %s" % (args.spawn or args.name or args.pid))
    script.load()
    if spawned:
        dev.resume(pid)

    end = time.time() + args.seconds
    try:
        while time.time() < end:
            time.sleep(0.5)
    except KeyboardInterrupt:
        pass
    try:
        session.detach()
    except Exception:
        pass
    log("== 完成 · %d 个 DEX · 输出 %s" % (INDEX[0], os.path.abspath(args.out)))


if __name__ == "__main__":
    main()
