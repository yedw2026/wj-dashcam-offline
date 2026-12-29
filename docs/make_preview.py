from PIL import Image, ImageDraw, ImageFont
from pathlib import Path
import shutil

BASE = Path(__file__).parent
FONT = "C:/Windows/Fonts/msyh.ttc"
FONT_B = "C:/Windows/Fonts/msyhbd.ttc"
def f(sz, bold=False): return ImageFont.truetype(FONT_B if bold else FONT, sz)

W, H = 1280, 720
INK = "#1f2733"; BLUE = "#1a7f9e"; ORANGE = "#e8641a"; GRAY = "#5b6b7b"
im = Image.new("RGB", (W, H), "#f4f8fb"); d = ImageDraw.Draw(im)
# 顶栏
d.rectangle((0,0,W,112), fill=BLUE)
d.text((48,16), "离线行车记录仪  WJ DashCam", font=f(38,True), fill="white")
d.text((48,74), "一台闲置安卓手机 + 自研 APK，真正不联网、不上传", font=f(17), fill="#dff2f8")
d.text((1060,38), "v2.8", font=f(34,True), fill="#ffe3c4")

# 左侧图标
icon = Image.open(BASE/"DashCamOffline/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png").convert("RGBA")
icon = icon.resize((180,180), Image.LANCZOS)
d.rounded_rectangle((48,140,288,380), radius=20, fill="white", outline="#d8e6ee", width=2)
im.paste(icon, (78,170), icon)
d.text((60,352), "纯离线 · 无联网权限", font=f(16,True), fill=ORANGE)

# 右侧 6 个卖点卡片
cards = [
    ("卫星授时", "GPS / 北斗取真实北京时间，无网无卡也写对", BLUE),
    ("黑匣子内嵌", "35 字段写进 MP4 尾部 free box，跟着视频走", ORANGE),
    ("碰撞封存", "撞击前后单独存进 Events/，不参与循环覆盖", BLUE),
    ("误报抑制", "五层抑制 + 双机路测，平时零误报", ORANGE),
    ("静默选参", "按实测车速自动选档位，界面不打扰", BLUE),
    ("国产机型兼容", "华为 Mate 30 等，Camera2 + MediaCodec 底层编码", ORANGE),
]
for i,(t,desc,c) in enumerate(cards):
    col = i % 2; row = i // 2
    x = 320 + col*460; y = 140 + row*130
    d.rounded_rectangle((x,y,x+435,y+114), radius=14, fill="white", outline="#d8e6ee", width=2)
    d.rectangle((x,y,x+8,y+114), fill=c)
    d.text((x+26,y+16), t, font=f(24,True), fill=c)
    # 自动换行
    line=""; yy=y+56
    for ch in desc:
        if d.textlength(line+ch, font=f(18)) > 390:
            d.text((x+26,yy), line, font=f(18), fill=INK); yy+=26; line=ch
        else: line+=ch
    if line: d.text((x+26,yy), line, font=f(18), fill=INK)

# 底部条
d.rounded_rectangle((48,545,1232,672), radius=16, fill="#e7f3f8", outline="#bcdbe8", width=2)
d.text((76,565), "下载现成 APK", font=f(26,True), fill=BLUE)
d.text((76,605), "Releases 直接下载通用版 v2.8 APK（约 273 KB），无需自己编译；源码可自行构建。", font=f(19), fill=INK)
d.text((76,638), "跨平台解析脚本：extract_embedded.py 读取内嵌黑匣子数据，导出 CSV / TXT / 碰撞波形。", font=f(18), fill=GRAY)

out = BASE/"docs"; out.mkdir(exist_ok=True)
im.save(out/"preview.png")
print("preview.png 生成完成", im.size)
