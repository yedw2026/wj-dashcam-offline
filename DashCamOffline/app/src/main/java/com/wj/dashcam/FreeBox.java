package com.wj.dashcam;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * v1.9：把全部详细数据藏进 MP4 尾部的标准 free box。
 *
 * 原理：MP4 由一串 [4字节长度][4字节类型][数据] 的 box 组成，播放器遇到 top-level
 * 的 free box 会直接跳过；追加在文件末尾不改变前面任何字节，故 mdat/stco 里的
 * 绝对偏移全部有效，moov 索引也不受影响 —— 视频照常播放，数据看不见。
 * 需要时用 PC 端提取工具（extract_embedded.py）或界面「读取内嵌数据」按钮取出。
 *
 * payload 布局（全部大端，BOX 类型 = ASCII "free"）：
 *   MAGIC    8 字节  "WJDASH01"  版本标识，便于从尾部反查
 *   VER      2 字节  = 1
 *   FLAGS    2 字节  保留
 *   META_LEN 4 字节  meta 文本 UTF-8 字节数
 *   REC_CNT  4 字节  记录条数
 *   CRC32    4 字节  CRC32(meta 字节 + 每条记录字节 + 每条末尾的 \n)
 *   META     UTF-8 文本：参数说明 + 字段表头
 *   RECORDS  N 条 UTF-8 文本，竖线分隔，字段顺序见 FIELD_LINE
 */
public class FreeBox {
    private static final byte[] MAGIC = "WJDASH01".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TYPE = "free".getBytes(StandardCharsets.US_ASCII);
    private static final int VER = 1;
    private static final int HEADER_LEN = 24;   // 8+2+2+4+4+4

    /**
     * v2.5：在原 20 字段末尾追加 9 个黑匣子字段（共 29）。
     * v2.6：再在末尾追加 6 个「手机方向改变」字段（共 35）：
     *   gyroX|gyroY 三轴角速度补全；azimuth|pitch|roll 方向角（度）；
     *   oriDelta 相对上一条记录的方向变化量（度）。
     * 前 29 字段顺序完全不变；旧录像（20/29 字段）仍由 PC 工具按 fields= 行识别，
     * 不会错位。新增字段全部保留符号，撞击/急刹时可为负值。
     */
    public static final String FIELD_LINE =
            "seq|relMs|beijingTime|timeSource|systemTime|speedKmh|lat|lon|altM|bearingDeg|"
                    + "gpsSats|beidouSats|glonassSats|galileoSats|provider|accuracyM|"
                    + "fixTimeMs|vAccM|sAccMps|event|"
                    + "accX|accY|accZ|linX|linY|linZ|gyroZ|accMag|impact|"
                    + "gyroX|gyroY|azimuth|pitch|roll|oriDelta";

    /** 旧格式字段数（v1.9–v2.4）；PC 端据此区分新旧。 */
    public static final int LEGACY_FIELD_COUNT = 20;

    /** 提取结果；error != null 表示未找到或数据损坏。 */
    public static class Result {
        public String meta = "";
        public List<String> records = new ArrayList<>();
        public boolean crcOk = false;
        public int version = 0;
        public String error = null;
        public int count() { return records.size(); }
    }

    /** 兼容旧调用：无黑匣子数据时 9 个新字段填 0。 */
    public static String buildRecord(int seq, long relMs, String beijingTime, String timeSource,
                                     String systemTime, float speedKmh, double lat, double lon,
                                     double altM, float bearingDeg,
                                     int gps, int beidou, int glonass, int galileo,
                                     String provider, float accuracyM, long fixTimeMs,
                                     float vAccM, float sAccMps, String event) {
        return buildRecord(seq, relMs, beijingTime, timeSource, systemTime, speedKmh,
                lat, lon, altM, bearingDeg, gps, beidou, glonass, galileo,
                provider, accuracyM, fixTimeMs, vAccM, sAccMps, event, null);
    }

    /**
     * 拼一条记录；字段顺序与 FIELD_LINE 严格一致（20 基础 + 9 黑匣子 + 6 方向 = 35）。
     * bb 可为 null（旧路径/无传感器），此时 15 个新字段写 0 / 方位角写 ORI_NA。
     */
    public static String buildRecord(int seq, long relMs, String beijingTime, String timeSource,
                                     String systemTime, float speedKmh, double lat, double lon,
                                     double altM, float bearingDeg,
                                     int gps, int beidou, int glonass, int galileo,
                                     String provider, float accuracyM, long fixTimeMs,
                                     float vAccM, float sAccMps, String event,
                                     BlackBox.Snap bb) {
        String ev = event == null ? "" : event.replace('|', '/').replace('\n', ' ');
        float ax = 0, ay = 0, az = 0, lx = 0, ly = 0, lz = 0, gz = 0, mag = 0, imp = 0;
        float gx = 0, gy = 0, azimuth = BlackBox.ORI_NA, pitch = 0, roll = 0, oriDelta = 0;
        if (bb != null) {
            ax = bb.ax; ay = bb.ay; az = bb.az;
            lx = bb.lx; ly = bb.ly; lz = bb.lz;
            gz = bb.gz; mag = bb.mag; imp = bb.impact;
            gx = bb.gx; gy = bb.gy;
            azimuth = bb.azimuth; pitch = bb.pitch; roll = bb.roll;
            oriDelta = bb.oriDelta;
        }
        return String.format(Locale.US,
                "%d|%d|%s|%s|%s|%.2f|%.7f|%.7f|%.1f|%.1f|%d|%d|%d|%d|%s|%.1f|%d|%.2f|%.2f|%s"
                        + "|%.3f|%.3f|%.3f|%.3f|%.3f|%.3f|%.3f|%.3f|%.3f"
                        + "|%.3f|%.3f|%.1f|%.1f|%.1f|%.1f",
                seq, relMs, beijingTime, timeSource, systemTime, speedKmh, lat, lon,
                altM, bearingDeg, gps, beidou, glonass, galileo,
                provider, accuracyM, fixTimeMs, vAccM, sAccMps, ev,
                ax, ay, az, lx, ly, lz, gz, mag, imp,
                gx, gy, azimuth, pitch, roll, oriDelta);
    }

    /** 在完整 MP4 末尾追加一个 free box。返回是否成功。 */
    public static boolean append(File file, String meta, List<String> records) {
        if (file == null || !file.isFile()) return false;
        byte[] metaBytes = (meta == null ? "" : meta).getBytes(StandardCharsets.UTF_8);
        if (records == null) records = Collections.emptyList();

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        CRC32 crc = new CRC32();
        try {
            body.write(metaBytes);
            crc.update(metaBytes);
            for (String r : records) {
                if (r == null) continue;
                byte[] b = r.getBytes(StandardCharsets.UTF_8);
                body.write(b);
                body.write('\n');
                crc.update(b);
                crc.update('\n');
            }
        } catch (Exception e) {
            return false;
        }
        byte[] bodyBytes = body.toByteArray();

        ByteBuffer h = ByteBuffer.allocate(HEADER_LEN).order(ByteOrder.BIG_ENDIAN);
        h.put(MAGIC);
        h.putShort((short) VER);
        h.putShort((short) 0);
        h.putInt(metaBytes.length);
        h.putInt(records.size());
        h.putInt((int) crc.getValue());

        long boxSize = 8L + HEADER_LEN + bodyBytes.length;
        if (boxSize > 0xFFFFFFFFL) return false;   // 单 box 超过 4GB，不追加

        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.seek(raf.length());
            ByteBuffer boxHead = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN);
            boxHead.putInt((int) boxSize);
            boxHead.put(TYPE);
            raf.write(boxHead.array());
            raf.write(h.array());
            raf.write(bodyBytes);
            raf.getFD().sync();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 从文件尾部反查 MAGIC 并解析；供界面自检与 PC 工具对照。 */
    public static Result read(File file) {
        Result r = new Result();
        if (file == null || !file.isFile()) { r.error = "文件不存在"; return r; }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            if (len < 64) { r.error = "文件过小"; return r; }
            long scan = Math.min(len, 16L * 1024 * 1024);
            raf.seek(len - scan);
            byte[] tail = new byte[(int) scan];
            raf.readFully(tail);

            int magicAt = -1;
            outer:
            for (int i = tail.length - MAGIC.length; i >= 0; i--) {
                for (int j = 0; j < MAGIC.length; j++) {
                    if (tail[i + j] != MAGIC[j]) continue outer;
                }
                magicAt = i;
                break;
            }
            if (magicAt < 8) { r.error = "未找到内嵌数据"; return r; }

            int boxStart = magicAt - 8;
            ByteBuffer bb = ByteBuffer.wrap(tail, boxStart, Math.min(tail.length - boxStart, 8))
                    .order(ByteOrder.BIG_ENDIAN);
            long boxSize = bb.getInt() & 0xFFFFFFFFL;
            for (int j = 0; j < 4; j++) if (tail[boxStart + 4 + j] != TYPE[j]) {
                r.error = "box 类型不符"; return r;
            }
            long boxEnd = (len - scan) + boxStart + boxSize;
            if (boxSize < 8L + HEADER_LEN || boxEnd > len) {
                r.error = "box 长度异常"; return r;
            }

            ByteBuffer h = ByteBuffer.wrap(tail, magicAt, HEADER_LEN).order(ByteOrder.BIG_ENDIAN);
            byte[] magic = new byte[8]; h.get(magic);
            r.version = h.getShort() & 0xFFFF;
            h.getShort();                       // flags
            int metaLen = h.getInt();
            int recCnt = h.getInt();
            int expectCrc = h.getInt();
            if (metaLen < 0 || recCnt < 0 || metaLen > boxSize) {
                r.error = "头部字段异常"; return r;
            }

            int dataAt = magicAt + HEADER_LEN;
            int dataLen = (int) (boxSize - 8 - HEADER_LEN);
            if (dataAt + dataLen > tail.length) { r.error = "数据越界"; return r; }
            byte[] metaBytes = new byte[metaLen];
            System.arraycopy(tail, dataAt, metaBytes, 0, metaLen);
            r.meta = new String(metaBytes, StandardCharsets.UTF_8);

            CRC32 crc = new CRC32();
            crc.update(metaBytes);

            int p = dataAt + metaLen;
            int end = dataAt + dataLen;
            for (int i = 0; i < recCnt && p < end; i++) {
                int nl = -1;
                for (int q = p; q < end; q++) if (tail[q] == '\n') { nl = q; break; }
                int stop = nl < 0 ? end : nl;
                byte[] rec = new byte[stop - p];
                System.arraycopy(tail, p, rec, 0, rec.length);
                crc.update(rec);
                crc.update('\n');
                r.records.add(new String(rec, StandardCharsets.UTF_8));
                p = nl < 0 ? end : nl + 1;
            }
            r.crcOk = ((int) crc.getValue()) == expectCrc;
            if (r.records.size() != recCnt) r.error = "记录数不符";
            return r;
        } catch (Exception e) {
            r.error = "读取失败：" + e.getMessage();
            return r;
        }
    }

    /** 一句话摘要，给界面自检用。 */
    public static String summary(File file) {
        Result r = read(file);
        if (r.error != null) return "内嵌数据：" + r.error;
        return "内嵌数据：" + r.count() + " 条 · CRC " + (r.crcOk ? "通过" : "校验失败")
                + (r.count() > 0 ? " · 末条 " + abbreviate(r.records.get(r.count() - 1)) : "");
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() <= 60 ? s : s.substring(0, 60) + "…";
    }
}
