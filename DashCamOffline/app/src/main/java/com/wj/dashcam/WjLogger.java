package com.wj.dashcam;

import android.location.Location;

import java.io.File;
import java.io.FileWriter;
import java.util.Locale;

/**
 * v1.8 详细数据记录器：后缀 .wj 的纯文本文件，尽可能完整保存每次定位的全部参数。
 * 与 .dat 视频同名同目录；每行一条记录，字段固定顺序，可用记事本/Excel 打开。
 *
 * 字段顺序（13 列，竖线分隔）：
 *   序号 | 相对时间 | 北京时 | 授时源 | 系统时间 | 车速km/h | 纬度 | 经度 | 海拔m
 *        | 方位° | GPS星 | 北斗星 | GLONASS星 | Galileo星 | 定位源 | 精度m | 定位时间
 */
public class WjLogger {
    private final File file;
    private FileWriter writer;
    private int seq = 0;

    public WjLogger(File file) { this.file = file; }

    public void start(String header) {
        try {
            writer = new FileWriter(file, false);
            if (header != null && !header.isEmpty()) {
                writer.write(header);
                writer.write("\n");
            }
            writer.write("序号|相对时间|北京时|授时源|系统时间|车速km_h|纬度|经度|海拔m|方位度|GPS星|北斗星|GLONASS星|Galileo星|定位源|精度m|定位时间\n");
            writer.flush();
            seq = 0;
        } catch (Exception e) {
            writer = null;
        }
    }

    /** elapsedMs 相对本段录像开始；其它参数来自 Location 与 GnssStatus 统计。 */
    public synchronized void add(long elapsedMs, Location l, int gps, int beiDou,
                                 int glonass, int galileo, String beijingTime,
                                 String timeSource, String systemTime) {
        if (writer == null || l == null) return;
        try {
            float kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : 0f;
            float acc = l.hasAccuracy() ? l.getAccuracy() : 0f;
            String rel = SrtLogger.fmt(Math.max(0L, elapsedMs));
            String bj = beijingTime != null ? beijingTime : "--";
            String src = timeSource != null ? timeSource : "system";
            String sys = systemTime != null ? systemTime : "--";
            writer.write(String.format(Locale.US,
                    "%d|%s|%s|%s|%s|%.1f|%.7f|%.7f|%.1f|%.1f|%d|%d|%d|%d|%s|%.1f|%d\n",
                    ++seq, rel, bj, src, sys, kmh,
                    l.getLatitude(), l.getLongitude(),
                    l.hasAltitude() ? l.getAltitude() : 0.0,
                    l.hasBearing() ? l.getBearing() : 0.0,
                    gps, beiDou, glonass, galileo,
                    l.getProvider(), acc, l.getTime()));
            writer.flush();
        } catch (Exception ignored) { }
    }

    /** 在数据流中插入事件标记（碰撞等），便于回放定位。 */
    public synchronized void mark(String text) {
        if (writer == null) return;
        try {
            writer.write("# 事件 " + SrtLogger.fmt(System.currentTimeMillis() % 3_600_000L)
                    + " | " + text + "\n");
            writer.flush();
        } catch (Exception ignored) { }
    }

    public synchronized void stop() {
        if (writer == null) return;
        try { writer.flush(); writer.close(); } catch (Exception ignored) { }
        writer = null;
    }
}
