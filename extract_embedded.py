#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
离线行车记录仪 v1.9 / v2.6 —— 从 .dat 尾部 free box 提取内嵌详细数据。

用法（把脚本和 .dat 放同一目录，或给出路径）：
    python extract_embedded.py                       # 扫描当前目录所有 .dat
    python extract_embedded.py VID_20261130_080000.dat
    python extract_embedded.py "Dashcam 文件夹路径"   # 扫描整个文件夹

输出：每个 .dat 生成同名：
    XXX_内嵌数据.csv   Excel/记事本可打开
    XXX_内嵌数据.txt   原样文本 + meta 参数区
    XXX_碰撞波形.csv   仅当该段含碰撞高频波形（impact_trace）时生成

字段自动按 meta 区的 fields= 行识别：
    v1.9–v2.4 旧录像 = 20 字段；v2.5 = 29 字段（末尾追加 9 个有符号加速度等
    黑匣子字段）；v2.6 = 35 字段（再追加 6 个手机方向字段：gyroX/gyroY/
    azimuth/pitch/roll/oriDelta）。旧录像照常提取，不会错位。

纯本地运行，不联网。无需第三方库。
"""
import os
import struct
import sys
import zlib

MAGIC = b"WJDASH01"
HEADER_LEN = 24
LEGACY_FIELDS = ("seq|relMs|beijingTime|timeSource|systemTime|speedKmh|lat|lon|altM|bearingDeg|"
                 "gpsSats|beidouSats|glonassSats|galileoSats|provider|accuracyM|"
                 "fixTimeMs|vAccM|sAccMps|event").split("|")
BLACKBOX_FIELDS = ["accX", "accY", "accZ", "linX", "linY", "linZ",
                   "gyroZ", "accMag", "impact"]
ORIENT_FIELDS = ["gyroX", "gyroY", "azimuth", "pitch", "roll", "oriDelta"]
# 兼容旧调用：外部脚本可能 from extract_embedded import FIELDS
FIELDS = LEGACY_FIELDS


def fields_from_meta(meta):
    """优先用 meta 的 fields= 行；旧录像没有就回退 20 字段。"""
    for line in meta.splitlines():
        if line.startswith("fields="):
            f = line.split("=", 1)[1].strip().split("|")
            if len(f) >= 20:
                return f
    return LEGACY_FIELDS


def impact_traces(meta):
    """抽出碰撞高频波形行：impact_trace=relMs,ax,ay,az,lx,ly,lz,gz,mag"""
    rows = []
    for line in meta.splitlines():
        if line.startswith("impact_trace="):
            rows.append(line.split("=", 1)[1].split(","))
    return rows


def extract(path):
    size = os.path.getsize(path)
    if size < 64:
        return None, "文件过小"
    with open(path, "rb") as f:
        scan = min(size, 16 * 1024 * 1024)
        f.seek(size - scan)
        tail = f.read(scan)

    pos = tail.rfind(MAGIC)
    if pos < 8:
        return None, "未找到 WJDASH01 标记（非 v1.9 文件）"
    box_start = pos - 8
    box_size = struct.unpack(">I", tail[box_start:box_start + 4])[0]
    box_type = tail[box_start + 4:box_start + 8]
    if box_type != b"free":
        return None, "box 类型不是 free"
    if box_size < 8 + HEADER_LEN or box_start + box_size > len(tail):
        return None, "box 长度异常"

    ver, flags, meta_len, rec_cnt, crc_expect = struct.unpack(">HHIII",
                                                              tail[pos + 8:pos + HEADER_LEN])
    data_at = pos + HEADER_LEN
    data_end = box_start + box_size
    meta_bytes = tail[data_at:data_at + meta_len]
    meta = meta_bytes.decode("utf-8", "replace")

    crc = zlib.crc32(meta_bytes) & 0xFFFFFFFF
    p = data_at + meta_len
    records = []
    for _ in range(rec_cnt):
        if p >= data_end:
            break
        nl = tail.find(b"\n", p, data_end)
        stop = nl if nl >= 0 else data_end
        rec = tail[p:stop]
        crc = zlib.crc32(rec, crc) & 0xFFFFFFFF
        crc = zlib.crc32(b"\n", crc) & 0xFFFFFFFF
        records.append(rec.decode("utf-8", "replace"))
        p = data_end if nl < 0 else nl + 1

    ok = (crc == crc_expect)
    return {
        "version": ver,
        "meta": meta,
        "records": records,
        "count": len(records),
        "crc_ok": ok,
        "declared": rec_cnt,
    }, None


def write_outputs(dat_path, data):
    base = dat_path[:-4] if dat_path.lower().endswith(".dat") else dat_path
    csv_path = base + "_内嵌数据.csv"
    txt_path = base + "_内嵌数据.txt"
    fields = fields_from_meta(data["meta"])

    with open(csv_path, "w", encoding="utf-8-sig", newline="") as f:
        f.write("|".join(fields) + "\n")
        for r in data["records"]:
            f.write(r + "\n")

    with open(txt_path, "w", encoding="utf-8") as f:
        f.write("=== free box meta ===\n")
        f.write(data["meta"])
        f.write("\n=== 数据（%d 条，%d 字段，CRC %s）===\n" %
                (data["count"], len(fields), "通过" if data["crc_ok"] else "失败"))
        f.write("|".join(fields) + "\n")
        for r in data["records"]:
            f.write(r + "\n")

    traces = impact_traces(data["meta"])
    if traces:
        wav_path = base + "_碰撞波形.csv"
        with open(wav_path, "w", encoding="utf-8-sig", newline="") as f:
            f.write("relMs|ax|ay|az|lx|ly|lz|gz|mag\n")
            for row in traces:
                f.write("|".join(row) + "\n")
    return csv_path, txt_path


def main():
    args = sys.argv[1:]
    if not args:
        targets = ["."]
    else:
        targets = args

    files = []
    for t in targets:
        if os.path.isdir(t):
            for root, _dirs, names in os.walk(t):
                for n in names:
                    if n.lower().endswith(".dat"):
                        files.append(os.path.join(root, n))
        elif os.path.isfile(t):
            files.append(t)
        else:
            print("路径不存在：", t)

    if not files:
        print("没有找到 .dat 文件。")
        return

    for path in files:
        data, err = extract(path)
        if err:
            print("跳过 %s：%s" % (os.path.basename(path), err))
            continue
        csv_path, txt_path = write_outputs(path, data)
        print("%s：%d 条记录，CRC %s -> %s / %s" % (
            os.path.basename(path), data["count"],
            "通过" if data["crc_ok"] else "校验失败",
            os.path.basename(csv_path), os.path.basename(txt_path)))


if __name__ == "__main__":
    main()
