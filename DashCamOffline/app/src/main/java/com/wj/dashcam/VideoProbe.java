package com.wj.dashcam;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * MP4 视频流自检：
 * ① 确认文件里是否真的有视频编码轨（avc1/hvc1/hev1/vp09）——防"只有音频"；
 * ② 读取 tkhd 里的视频宽高，检测畸形尺寸（如华为 720x720 致彩色竖条纹）。
 * 每段录像封口后检查，发现异常自动切兼容模式，避免整趟白录。
 */
public class VideoProbe {

    public static class Result {
        public boolean hasVideo = false;
        public boolean hasAudio = false;   // v1.7.4：音轨是否含有效 AAC 配置（esds）
        public int width = 0, height = 0;
        public String problem = null;   // null = 正常

        public boolean healthy() { return hasVideo && problem == null; }

        public String describe() {
            if (!hasVideo) return "⚠ 无视频轨（只有音频），请开启兼容模式";
            String size = width > 0 ? width + "x" + height : "未知";
            String audio = hasAudio ? "音轨正常" : "音轨空（无声音）";
            if (problem != null) return "⚠ 画面异常：" + size + " · " + problem;
            return "视频轨正常（" + size + "，标准宽高比）· " + audio;
        }
    }

    /** 综合检查：视频轨存在性 + 尺寸合法性 */
    public static Result check(File f) {
        Result r = new Result();
        if (f == null || !f.isFile()) { r.problem = "文件不存在"; return r; }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len < 1024) { r.problem = "文件过小"; return r; }

            long headLen = Math.min(len, 256L * 1024);
            raf.seek(0);
            byte[] head = new byte[(int) headLen];
            raf.readFully(head);

            // v1.9：moov 后被追加了 free box（内嵌数据），窗口放宽到 4MB，
            // 否则 codec 标记被推出尾部窗口会误判「只有音频」。
            long tailStart = Math.max(headLen, len - 4L * 1024L * 1024);
            byte[] tail = new byte[0];
            if (tailStart < len) {
                raf.seek(tailStart);
                tail = new byte[(int) (len - tailStart)];
                raf.readFully(tail);
            }

            r.hasVideo = containsCodec(head) || containsCodec(tail);
            // v1.7.4：音轨有效 = 有 mp4a 且带 esds（AAC 配置）。只有 mp4a 无 esds 即空轨。
            r.hasAudio = hasAudioTrack(head) || hasAudioTrack(tail);
            if (!r.hasVideo) { r.problem = "只有音频"; return r; }

            byte[] all = new byte[head.length + tail.length];
            System.arraycopy(head, 0, all, 0, head.length);
            System.arraycopy(tail, 0, all, head.length, tail.length);
            readVideoSize(all, r);

            if (r.width > 0 && r.height > 0) {
                float ratio = (float) r.width / r.height;
                boolean std = Math.abs(ratio - 16f / 9f) < 0.03f
                        || Math.abs(ratio - 4f / 3f) < 0.03f;
                if (r.width == r.height) r.problem = "正方形尺寸（条纹根因），请切换兼容模式";
                else if (!std) r.problem = "非标准宽高比，画面可能变形";
            }
            return r;
        } catch (Exception e) {
            r.problem = "读取失败：" + e.getMessage();
            return r;
        }
    }

    /** 文件是否含真实视频编码轨 */
    public static boolean hasVideo(File f) { return check(f).hasVideo; }

    /** 从 moov 的 tkhd box 读视频轨道宽高（16.16 定点数） */
    private static void readVideoSize(byte[] data, Result out) {
        int pos = 0;
        while ((pos = indexOfFrom(data, "tkhd", pos)) >= 0) {
            // tkhd: version(1)+flags(3)+creation(4)+mod(4)+trackId(4)+reserved(4)+duration(4)
            //      +reserved(8)+layer(2)+altgroup(2)+volume(2)+reserved(2)+matrix(36)+width(4)+height(4)
            int q = pos + 4;                       // 指向 version 字节
            if (q + 84 > data.length) break;
            int version = data[q] & 0xFF;
            int fixed = (version == 1) ? q + 88 : q + 76;   // width 相对 version 字节的偏移（真机实测）
            if (fixed + 8 > data.length) { pos += 4; continue; }
            long w = ((long) (data[fixed] & 0xFF) << 24) | ((data[fixed + 1] & 0xFF) << 16)
                    | ((data[fixed + 2] & 0xFF) << 8) | (data[fixed + 3] & 0xFF);
            long h = ((long) (data[fixed + 4] & 0xFF) << 24) | ((data[fixed + 5] & 0xFF) << 16)
                    | ((data[fixed + 6] & 0xFF) << 8) | (data[fixed + 7] & 0xFF);
            int wi = (int) (w >> 16), hi = (int) (h >> 16);
            if (wi > 0 && hi > 0 && wi <= 7680 && hi <= 4320) {
                out.width = wi;
                out.height = hi;
                return;
            }
            pos += 4;
        }
    }

    private static boolean containsCodec(byte[] b) {
        return indexOfFrom(b, "avc1", 0) >= 0 || indexOfFrom(b, "hvc1", 0) >= 0
                || indexOfFrom(b, "hev1", 0) >= 0 || indexOfFrom(b, "vp09", 0) >= 0;
    }

    /** 音轨有效：mp4a + esds（AudioSpecificConfig），两者都出现才算真有声音 */
    private static boolean hasAudioTrack(byte[] b) {
        int mp4a = indexOfFrom(b, "mp4a", 0);
        if (mp4a < 0) return false;
        return indexOfFrom(b, "esds", mp4a) >= 0
                || indexOfFrom(b, "esds", 0) >= 0;
    }

    private static int indexOfFrom(byte[] data, String needle, int from) {
        byte[] n = needle.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        outer:
        for (int i = Math.max(0, from); i <= data.length - n.length; i++) {
            for (int j = 0; j < n.length; j++) {
                if (data[i + j] != n[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** 给自检界面用的一句话结论 */
    public static String checkText(File f) {
        if (f == null || !f.isFile()) return "暂无录像文件可检查";
        if (f.length() < 10 * 1024) return "文件过小（" + f.length() + " 字节），可能只有音频";
        return check(f).describe();
    }
}
