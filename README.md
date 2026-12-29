# 离线行车记录仪（WJ DashCam）

![功能一览](docs/preview.png)

一台闲置安卓手机 + 自研 APK，做成真正**不联网、不上传**的行车记录仪。当前版本 v2.8（2026-12-02）。

> **不想自己编译？** 到 [Releases](../../releases) 直接下载通用版 `WJ-DashCam-v2.8-offline.apk`（约 273 KB，无 INTERNET 权限），装到安卓 8.0+ 手机即可使用。专机版（针对特定机型调优）另见 Release 说明。

An offline dashcam built from a spare Android phone + self-developed APK. No Internet permission, no uploads. GPS/BeiDou satellite time, 35-field black-box data embedded in MP4, collision event preservation.

> 这是个人业余非商业作品，面向愿意自己动手折腾的人。如果你只是想要一台稳定、有售后的记录仪，请优先选择正规商品。

## 它解决的两个具体问题

**1. 手机没网没卡、时钟丢了，录像时间就写错**

从 GNSS 的 NMEA `ZDA` / `RMC` / `GGA` 报文取 UTC 转北京时间写入录像，不依赖手机系统时钟。取不到卫星时用系统时间并明确标注来源，同时每 2 秒写 `NO_GNSS` 心跳。

**2. 视频和行车数据散在不同文件，对不上**

35 字段黑匣子数据（车速、经纬度、卫星数、加速度、角速度、方向角等）内嵌在 MP4 尾部 `free` box 中，跟着视频走，不依赖外部数据库。碰撞瞬间把前后两段录像复制进独立 `Events/` 目录，不参与循环覆盖、不自动删除。

## 功能

- **纯离线**：通用版无 `INTERNET` 权限；所有数据只在本机
- **卫星授时**：GPS / 北斗取真实北京时间，无网无卡也能写对
- **黑匣子内嵌**：35 字段写进 MP4 尾部 `free` box，含加速度、角速度、方向改变
- **碰撞封存**：撞击前后 + 撞击后首段一起存进 `Events/`，录像不中断
- **误报抑制**：大幅提高基础阈值 + 五层抑制（稳定门控、200ms 确认窗、启动等待、强冲击直通、自适应钝化），经双机路测验证
- **静默选参**：按实测车速自动选汽车/电动车/自行车档位，界面不提示、不打扰
- **国产机型兼容**：华为 Mate 30 等机型采用 Camera2 + MediaCodec 底层编码方案
- **目录洁净**：只生成 `.dat` + `.srt` 两种文件

## 目录结构

```
DashCamOffline/                 Android 工程（Java，无第三方库依赖）
  app/src/main/java/.../        17 个 Java 源文件
  app/src/main/res/             LOGO 与主题资源
  build-apk.bat                 作者本机一键编译脚本（见下方说明）
extract_embedded.py             读取 .dat 尾部内嵌数据，导出 CSV / TXT / 碰撞波形
analyze_dashcam.py              MP4 box 完整性检查
碰撞误报抑制-仿真验证.py        用同参数复现 Java 判定逻辑，可做空跑验证
碰撞误报抑制说明.txt / 阈值上调说明.txt
模块与流程说明.txt              完整开发记录（约 75 KB）
```

## 编译

**环境**：JDK 17、Android SDK 34、Gradle 8.7 或更高。

```bash
cd DashCamOffline
gradle assembleDebug --no-daemon
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

也可以用 Android Studio 直接打开 `DashCamOffline/` 构建。

`build-apk.bat` 是作者在固定机器上用的一键脚本，依赖同级的 `buildtools/` 目录；其他人请直接用上面的标准命令，或改成自己的 JDK / Gradle 路径。

> `local.properties` 已加入 `.gitignore`，不要提交本机 SDK 路径。

## 使用

1. 安卓 8.0 以上，允许安装「未知来源」应用。
2. 首次打开会弹出免责声明，需同意后进入。
3. **手动点「开始录像」**——通用版不含开机自启、插电自启。
4. 录像目录只生成 `.dat` 与同名 `.srt`；碰撞事件另存于 `Events/`。
5. 想看字幕：把 `.dat` 改成 `.mp4`（内容不变），与 `.srt` 放同一目录，用 MX Player / VLC 手动加载字幕。字幕正文只有车速，时间轴是本段相对时长。
6. 想看真实时间 / 坐标 / 黑匣子：运行 `python extract_embedded.py 文件名.dat`。

## 内嵌数据格式

MP4 尾部 `free` box 结构：

```
WJDASH01 魔术头 + version / flag / metaLen / recCount / CRC32 + meta 文本 + records
```

字段数写在 meta 的 `fields=` 里，解析脚本按它动态识别：旧版 20 字段、v2.5 为 29、v2.6 起为 35。旧录像仍可正常读取。

## 已知边界（如实说明）

- 字幕是外挂 `.srt`，**没有烧进画面**；手机自带播放器通常不加载。
- 轻微 / 中等冲击（约低于 20～30 m/s²）可能不再记录，这是换取「平时零误报」的明确取舍。
- 极端连续剧烈冲击下，仍会先封存约 2 次才被钝化压住，不是绝对零误报。
- 误报抑制脚本是同参数逻辑复现，**不是真机字节码执行**；真机表现仍需实测。
- 国产 ROM 可能需要手动允许后台运行，否则熄屏后会被系统停录。
- `Events/` 不自动删除，空间需自行导出后清理。

## 关键词 / Keywords

离线行车记录仪、安卓行车记录仪、不联网记录仪、GPS 授时、北斗授时、黑匣子、碰撞检测、误报抑制、Camera2、MediaCodec、本地视频分析
offline dashcam, Android dashcam, no-internet recorder, GPS time, BeiDou, black box, collision detection, embedded MP4 metadata, Camera2, MediaCodec

## 许可

本项目采用 **Apache License 2.0**，详见仓库根目录 `LICENSE`。
允许个人与商业使用、修改、二次分发，但须保留版权声明与免责声明。

## 免责声明

本程序为个人业余编写、免费、非商业用途，仅供本人及自愿使用者自行测试参考。行车记录涉及个人隐私与交通安全，使用者应自行确认所在地区法律法规、确保安装不遮挡视线、不影响安全驾驶。因使用本程序造成的任何损失、争议或法律责任，作者不承担任何责任。
