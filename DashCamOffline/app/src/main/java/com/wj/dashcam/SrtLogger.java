package com.wj.dashcam;

import android.location.Location;

import java.io.File;
import java.io.FileWriter;
import java.util.Locale;

/**
 * 外挂字幕记录器：与 MP4 同名的 .srt 文件。
 * 时间轴以「本段录像开始」为 0 点，播放器加载后即可与画面同步显示。
 * 不修改视频文件，是否显示由播放器字幕开关决定。
 */
public class SrtLogger {
    private static final long LAST_ENTRY_MS = 2000L;

    private final File file;
    private FileWriter writer;
    private int index = 1;
    private long pendingStart = -1L;
    private String pendingText = null;

    public SrtLogger(File file) {
        this.file = file;
    }

    public void start() {
        try {
            writer = new FileWriter(file, false);   // 每段录像独立文件，直接覆盖
            index = 1;
            pendingStart = -1L;
            pendingText = null;
        } catch (Exception e) {
            writer = null;
        }
    }

    /** elapsedMs：相对本段录像开始的毫秒数。 */
    public synchronized void add(long elapsedMs, String text) {
        if (writer == null || text == null) return;
        if (elapsedMs < 0) elapsedMs = 0;
        if (pendingStart >= 0) {
            long end = Math.max(elapsedMs, pendingStart + 1);
            writeBlock(pendingStart, end, pendingText);
        }
        pendingStart = elapsedMs;
        pendingText = text;
    }

    public synchronized void stop() {
        if (writer == null) return;
        if (pendingStart >= 0) {
            writeBlock(pendingStart, pendingStart + LAST_ENTRY_MS, pendingText);
            pendingStart = -1;
            pendingText = null;
        }
        try { writer.flush(); writer.close(); } catch (Exception ignored) { }
        writer = null;
    }

    private void writeBlock(long startMs, long endMs, String text) {
        if (writer == null) return;
        try {
            writer.write(String.valueOf(index++));
            writer.write("\n");
            writer.write(fmt(startMs) + " --> " + fmt(endMs) + "\n");
            writer.write(text + "\n\n");
            writer.flush();
        } catch (Exception ignored) { }
    }

    /** SRT 时间格式：HH:MM:SS,mmm */
    public static String fmt(long ms) {
        if (ms < 0) ms = 0;
        long h = ms / 3_600_000L;
        long m = (ms / 60_000L) % 60;
        long s = (ms / 1_000L) % 60;
        long milli = ms % 1_000L;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli);
    }

    /**
     * v1.8 简单字幕：仅时间（SRT 时间轴本身）+ 车速，正文只有一行车速，干净不遮挡画面。
     */
    public static String buildSimpleText(Location l) {
        float kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : 0f;
        return String.format(Locale.US, "车速 %03.0f km/h", kmh);
    }

    /** 单行字幕内容：车速 + 经纬度 + 星座卫星数 + 海拔（旧签名，保留兼容）。 */
    public static String buildText(Location l, int gps, int beiDou, int glonass, int galileo) {
        return buildText(l, gps, beiDou, glonass, galileo, null, null);
    }

    /**
     * v1.7：增加卫星北京时间。无网无卡、关机丢时钟时，字幕首行仍显示真实北京时间。
     * 时间轴本身仍是「相对本段录像开始」的毫秒数，保证与视频同步，不受影响。
     */
    public static String buildText(Location l, int gps, int beiDou, int glonass, int galileo,
                                   String beijingTime, String timeSource) {
        float kmh = l.hasSpeed() ? l.getSpeed() * 3.6f : 0f;
        String head = beijingTime != null
                ? "北京时 " + beijingTime + " (" + timeSource + ")\n"
                : "北京时 -- 无卫星授时\n";
        return head + String.format(Locale.US,
                "车速 %03.0f km/h | 纬度 %.7f 经度 %.7f | 北斗 %d 星 GPS %d 星 GLONASS %d 星 Galileo %d 星 | 海拔 %.0f m",
                kmh, l.getLatitude(), l.getLongitude(), beiDou, gps, glonass, galileo,
                l.hasAltitude() ? l.getAltitude() : 0.0);
    }
}
