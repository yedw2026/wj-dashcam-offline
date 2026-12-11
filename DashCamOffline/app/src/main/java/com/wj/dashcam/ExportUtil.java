package com.wj.dashcam;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把 MP4 + SRT + CSV 复制到公共「下载/Dashcam」目录，供外部播放器读取字幕。
 * 碰撞事件另放「下载/Dashcam/Events/事件名」，避免与普通录像同名覆盖。
 */
public class ExportUtil {
    public static final String PUBLIC_DIR = "Dashcam";
    /** v2.0：导出标记改用 SharedPreferences，不再在录像目录生成 .exported 空文件。 */
    private static final String PREF = "dashcam_exported";

    public static int exportAll(Context ctx) {
        Storage s = new Storage(ctx);
        int n = exportDir(ctx, s.dir(), "", false);
        File[] events = s.eventRoot().listFiles();
        if (events != null) {
            for (File ev : events) {
                if (ev.isDirectory()) n += exportDir(ctx, ev, "Events/" + ev.getName(), false);
            }
        }
        return n;
    }

    /** 自动导出：只处理尚未导出的新文件，用同目录 .exported 标记避免重复复制。 */
    public static int exportNew(Context ctx) {
        Storage s = new Storage(ctx);
        int n = exportDir(ctx, s.dir(), "", true);
        File[] events = s.eventRoot().listFiles();
        if (events != null) {
            for (File ev : events) {
                if (ev.isDirectory()) n += exportDir(ctx, ev, "Events/" + ev.getName(), true);
            }
        }
        return n;
    }

    private static int exportDir(Context ctx, File dir, String sub, boolean onlyNew) {
        File[] files = dir.listFiles();
        if (files == null) return 0;
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        int n = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName().toLowerCase();
            // v1.9：只导出 .dat（内含全部数据）+ .srt（时间+车速）；.txt 仅事件报告
            if (!(name.endsWith(".dat") || name.endsWith(".mp4")
                    || name.endsWith(".srt") || name.endsWith(".txt"))) continue;
            // v2.0：顺手清理历史遗留的 .exported 空文件（用户路测反馈的 0 长度多余文件）
            File legacyMark = new File(dir, f.getName() + ".exported");
            if (legacyMark.exists() && legacyMark.length() == 0) {
                try { legacyMark.delete(); } catch (Exception ignored) { }
            }
            // 用 路径+文件名+大小+修改时间 作指纹：同一文件被重写后仍会重新导出
            String key = sub + "|" + f.getName() + "|" + f.length() + "|" + f.lastModified();
            if (onlyNew && sp.getBoolean(key, false)) continue;
            boolean ok = Build.VERSION.SDK_INT >= 29
                    ? copyToMediaStore(ctx, f, sub) : copyToPublicLegacy(f, sub);
            if (ok) {
                sp.edit().putBoolean(key, true).apply();
                n++;
            }
        }
        return n;
    }

    private static boolean copyToMediaStore(Context ctx, File src, String sub) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, src.getName());
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime(src.getName()));
            v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + PUBLIC_DIR
                            + (sub.isEmpty() ? "" : "/" + sub));
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = ctx.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return false;
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                byte[] buf = new byte[64 * 1024];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, v, null, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean copyToPublicLegacy(File src, String sub) {
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), PUBLIC_DIR);
            if (!sub.isEmpty()) dir = new File(dir, sub);
            if (!dir.exists() && !dir.mkdirs()) return false;
            File dst = new File(dir, src.getName());
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String mime(String name) {
        // v1.8.1：MediaStore 会按 MIME 自动补后缀。若 .dat 写 video/mp4，
        // 系统会改名成 .dat.mp4；为保持纯 .dat 后缀，用 octet-stream 阻止补后缀。
        // 代价：下载目录里点 .dat 不会自动用播放器打开，需手动选播放器或改回 .mp4。
        if (name.endsWith(".dat")) return "application/octet-stream";
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".srt")) return "application/x-subrip";
        if (name.endsWith(".txt")) return "text/plain";
        return "text/csv";
    }
}
