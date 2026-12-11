# -*- coding: utf-8 -*-
"""离线行车记录仪路测文件精确测定：解析 MP4 box，输出时长/分辨率/码率/音轨/内嵌数据/完整性。
无需 ffprobe，纯 Python 解析 MP4 容器。用法: python analyze_dashcam.py <目录> [更多目录...]
"""
import os, sys, struct, glob

def read_boxes(f, start, end, depth=0, maxdepth=3):
    """遍历 [start,end) 内的 box，返回扁平列表 (type, offset, size, depth)。"""
    out = []
    p = start
    f.seek(start)
    while p + 8 <= end:
        f.seek(p)
        h = f.read(16)
        if len(h) < 8:
            break
        sz = struct.unpack('>I', h[:4])[0]
        typ = h[4:8].decode('latin1', 'replace')
        hdr = 8
        if sz == 1:
            if len(h) < 16: break
            sz = struct.unpack('>Q', h[8:16])[0]; hdr = 16
        elif sz == 0:
            sz = end - p
        if sz < hdr or p + sz > end:
            out.append((typ + '!BAD', p, sz, depth)); break
        out.append((typ, p, sz, depth))
        if depth < maxdepth and typ in ('moov', 'trak', 'mdia', 'minf', 'stbl', 'edts', 'udta'):
            out.extend(read_boxes(f, p + hdr, p + sz, depth + 1, maxdepth))
        p += sz
    return out

def parse_mvhd(f, off, hdr):
    f.seek(off + hdr)
    d = f.read(32)
    if len(d) < 32: return None
    ver = d[0]
    if ver == 0:
        ts, dur = struct.unpack('>II', d[12:20])
    else:
        ts, dur = struct.unpack('>IQ', d[20:32])
    return (ts, dur)

def find_val(boxes, typ):
    for b in boxes:
        if b[0] == typ: return b
    return None

def probe(path):
    r = {'name': os.path.basename(path), 'size': os.path.getsize(path)}
    with open(path, 'rb') as f:
        total = os.path.getsize(path)
        boxes = read_boxes(f, 0, total, 0, 4)
        top = [b for b in boxes if b[3] == 0]
        r['top'] = [(b[0], b[2]) for b in top]
        # 完整性：moov 是否存在且完整
        r['moov'] = any(b[0] == 'moov' and not b[0].endswith('BAD') for b in boxes)
        r['mdat'] = any(b[0] == 'mdat' for b in boxes)
        # 时长
        for b in boxes:
            if b[0] == 'mvhd':
                d = parse_mvhd(f, b[1], 8 if b[2] < 0xFFFFFFFF else 16)
                if d and d[0]:
                    r['dur_s'] = round(d[1] / d[0], 2)
                break
        # 轨道：在 moov 范围内按 magic 检索（比逐层偏移解析更稳）
        r['tracks'] = []
        moov = find_val(boxes, 'moov')
        if moov:
            f.seek(moov[1])
            md = f.read(min(moov[2], 2 * 1024 * 1024))
            w = h = 0
            for codec in (b'avc1', b'hev1', b'hvc1'):
                i = md.find(codec)
                if i >= 0:
                    if i + 32 <= len(md):
                        w, h = struct.unpack('>HH', md[i + 28:i + 32])
                    r['tracks'].append(('vide', codec.decode(), w, h))
                    break
            if b'mp4a' in md:
                r['tracks'].append(('soun', 'mp4a', 0, 0))
            r['handler_vide'] = md.count(b'vide')
            r['handler_soun'] = md.count(b'soun')
        # free box 内嵌数据
        r['free'] = 0
        r['embedded'] = False
        r['embedded_bytes'] = 0
        for b in top:
            if b[0] == 'free':
                r['free'] += 1
                f.seek(b[1] + 8)
                magic = f.read(8)
                if magic == b'WJDASH01':
                    r['embedded'] = True
                    r['embedded_bytes'] = b[2]
    # 码率
    if r.get('dur_s'):
        r['mbps'] = round(r['size'] * 8 / r['dur_s'] / 1e6, 2)
    return r

def srt_info(path):
    if not os.path.exists(path): return None
    with open(path, 'rb') as f:
        data = f.read()
    txt = data.decode('utf-8', 'replace')
    import re
    times = re.findall(r'(\d\d):(\d\d):(\d\d),(\d\d\d)', txt)
    if not times: return (0, None)
    def sec(t):
        h, m, s, ms = map(int, t)
        return h * 3600 + m * 60 + s + ms / 1000
    return (len(times) // 2, round(sec(times[-1]), 2))

def main():
    dirs = sys.argv[1:]
    if not dirs:
        print('用法: python analyze_dashcam.py <目录> [更多目录...]'); return
    for d in dirs:
        print('\n' + '=' * 90)
        print('目录:', d)
        print('=' * 90)
        vids = sorted(glob.glob(os.path.join(d, '*.dat')) + glob.glob(os.path.join(d, '*.mp4')))
        print(f"{'文件':34} {'大小MB':>9} {'时长s':>8} {'Mbps':>6} {'视频轨':>18} {'音轨':>6} {'moov':>5} {'内嵌':>14} {'字幕条/末s':>12}")
        print('-' * 130)
        for v in vids:
            r = probe(v)
            srt = srt_info(os.path.splitext(v)[0] + '.srt')
            vt = [t for t in r['tracks'] if t[0] in ('vide', 'Video')]
            at = [t for t in r['tracks'] if t[0] in ('soun', 'Sound')]
            vdesc = ','.join(f"{t[1]} {t[2]}x{t[3]}" for t in vt) if vt else 'NONE'
            adesc = ','.join(t[1] for t in at) if at else 'NONE'
            emb = f"{r['embedded_bytes']}B" if r['embedded'] else ('freeOnly' if r['free'] else '-')
            srtx = f"{srt[0]}/{srt[1]}" if srt else '-'
            print(f"{r['name']:34} {r['size']/1e6:9.2f} {r.get('dur_s',0):8.2f} {r.get('mbps',0):6.2f} {vdesc:>18} {adesc:>6} "
                  f"{'OK' if r['moov'] else 'MISS':>5} {emb:>14} {srtx:>12}")
        # 顶层 box 结构（每段）
        for v in vids:
            r = probe(v)
            print(f"  {r['name']} 顶层box: {r['top']}")

if __name__ == '__main__':
    main()
