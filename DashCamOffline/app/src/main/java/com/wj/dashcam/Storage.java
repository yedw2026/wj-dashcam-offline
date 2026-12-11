package com.wj.dashcam;

import android.content.Context;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

/**
 * 录像写入应用私有目录，无需存储权限；普通录像按容量上限循环覆盖。
 * 碰撞事件单独放 Events 子目录：既不参与普通录像的循环覆盖，也不自动删除，
 * 需使用者手动导出/清理（v2.6 起取消原「最多 20 个事件、超限删最旧」策略）。
 * v2.7：碰撞判定层新增误报抑制，误报根本不产生事件目录（从源头省空间）；
 *       此处只在占用超 2GB 时给出「建议手动清理」提示，仍不删除任何文件。
 */
public class Storage {
    private final Context ctx;

    public Storage(Context ctx) { this.ctx = ctx; }

    public File dir() {
        File base = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (base == null) base = ctx.getFilesDir();
        File d = new File(base, "Dashcam");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** v1.8：内部仍是标准 MP4 封装，仅后缀改为 .dat（行车记录仪通用做法） */
    public File nextVideo() {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File f = new File(dir(), "VID_" + ts + ".dat");
        int n = 1;
        while (f.exists()) {
            f = new File(dir(), "VID_" + ts + "_" + (n++) + ".dat");
        }
        return f;
    }

    /** v1.9：明文简字幕（仅时间+车速），与 .dat 同名同目录。 */
    public File srtFileFor(File video) {
        return video == null ? null : new File(dir(), stripExt(video.getName()) + ".srt");
    }

    // v1.9 起不再生成 .gps.csv / .wj：全部详细数据已内嵌 .dat 尾部 free box，
    // Dashcam 目录只保留 .dat 与 .srt 两类文件。

    private static String stripExt(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    /** 删除普通目录中最旧的文件，直到占用空间低于上限（单位 GB）。Events 子目录不受影响。 */
    public long enforceLimit(int maxGb) {
        File[] files = dir().listFiles();
        if (files == null || files.length == 0) return 0;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        long total = 0;
        for (File f : files) if (f.isFile()) total += f.length();
        long limit = (long) maxGb * 1024L * 1024L * 1024L;
        int deleted = 0;
        for (File f : files) {
            if (total <= limit) break;
            if (!f.isFile()) continue;
            long len = f.length();
            if (f.delete()) { total -= len; deleted++; }
        }
        return deleted;
    }

    // ---------------- 碰撞事件封存 ----------------

    /**
     * v1.8.3：判断视频是否封装完成（moov 索引已写入）。
     * MediaMuxer 把 moov 写在文件尾部；无 moov 的文件无法播放，不能进事件目录。
     */
    public static boolean isCompleteVideo(File f) {
        if (f == null || !f.isFile() || f.length() < 1024) return false;
        String n = f.getName().toLowerCase();
        if (!(n.endsWith(".dat") || n.endsWith(".mp4"))) return true; // 非视频文件不检查
        try {
            long len = f.length();
            // v1.9：尾部追加了 free box，moov 被后移；窗口由 1MB 放宽到 4MB，
            // 避免内嵌数据较大时误判为「无 moov 半成品」。
            long tail = Math.min(4L * 1024L * 1024L, len);
            java.io.RandomAccessFile in = new java.io.RandomAccessFile(f, "r");
            in.seek(len - tail);
            byte[] buf = new byte[(int) tail];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            in.close();
            for (int i = 0; i + 4 <= off; i++) {
                if (buf[i] == 'm' && buf[i+1] == 'o' && buf[i+2] == 'o' && buf[i+3] == 'v') return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    public File eventRoot() {
        File d = new File(dir(), "Events");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /**
     * 把碰撞相关的视频/字幕/轨迹复制进独立事件目录，并写事件报告。
     * 事件目录不参与普通循环覆盖；v2.6 起也不再自动删除任何事件。
     */
    public File saveCrashEvent(String report, File... files) {
        File root = eventRoot();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File ev = new File(root, "EVT_" + ts);
        int n = 1;
        while (ev.exists()) ev = new File(root, "EVT_" + ts + "_" + (n++));
        if (!ev.mkdirs()) return ev;

        for (File f : files) {
            if (f == null || !f.isFile() || f.length() == 0) continue;
            // v1.8.3：视频必须已封装完成（含 moov），否则跳过 —— 避免半成品充数
            if (!isCompleteVideo(f)) continue;
            copyFile(f, new File(ev, f.getName()));
        }
        if (report != null) {
            try {
                Writer w = new OutputStreamWriter(
                        new FileOutputStream(new File(ev, "事件报告.txt")), "UTF-8");
                w.write(report);
                w.flush();
                w.close();
            } catch (Exception ignored) { }
        }
        // v2.6：不再调用 enforceEventLimit，事件目录永久保留，避免证据被自动删除
        return ev;
    }

    /**
     * v2.6：把「撞击后恢复录像的首段」补进已存在的事件目录。
     * 与 saveCrashEvent 共用完整性检查；不新建目录、不写报告、不覆盖同名文件、不删任何文件。
     */
    public void copyIntoEvent(File ev, File... files) {
        if (ev == null || !ev.isDirectory()) return;
        for (File f : files) {
            if (f == null || !f.isFile() || f.length() == 0) continue;
            if (!isCompleteVideo(f)) continue;
            File dst = new File(ev, f.getName());
            if (dst.exists()) continue;
            copyFile(f, dst);
        }
    }

    private static void copyFile(File src, File dst) {
        try {
            FileInputStream in = new FileInputStream(src);
            FileOutputStream out = new FileOutputStream(dst);
            byte[] buf = new byte[64 * 1024];
            int len;
            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
            out.flush();
            out.close();
            in.close();
        } catch (Exception ignored) { }
    }

    public String eventsText() {
        File[] arr = eventRoot().listFiles();
        int count = 0;
        long bytes = 0;
        if (arr != null) {
            for (File d : arr) {
                if (!d.isDirectory()) continue;
                count++;
                File[] inner = d.listFiles();
                if (inner != null) for (File f : inner) if (f.isFile()) bytes += f.length();
            }
        }
        String s = count + " 个事件 / " + (bytes / 1024 / 1024) + " MB";
        // v2.7：只提示、绝不自动删除。事件目录不参与循环覆盖，超 2GB 时提醒
        //       使用者导出后手动清理，避免误报把存储吃满而无感知。
        if (bytes >= 2L * 1024L * 1024L * 1024L) {
            s += " · 事件目录已超 2GB，建议导出后手动清理";
        }
        return s;
    }

    public String usageText() {
        File[] files = dir().listFiles();
        if (files == null) return "0 个文件 / 0 MB";
        long bytes = 0; int count = 0;
        for (File f : files) if (f.isFile()) { bytes += f.length(); count++; }
        return count + " 个文件 / " + (bytes / 1024 / 1024) + " MB · " + eventsText();
    }
}
