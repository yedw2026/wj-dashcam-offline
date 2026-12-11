package com.wj.dashcam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

/** 设置与手动控制界面；所有配置仅存本机。 */
public class MainActivity extends Activity {
    private static final int REQ = 100;
    /** v2.5：主界面首显版本号与更新日期（与 build.gradle 保持一致） */
    private static final String APP_VERSION = "2.8";
    private static final String APP_DATE = "2026-12-02";
    private Config cfg;
    private TextView tvStatus, tvBanner;
    private boolean bannerAnim = false;

    private Spinner spSegment, spQuality, spKeep, spCrashSens, spTravel, spCompat;
    private CheckBox cbAudio, cbGnss, cbSubtitle, cbScreen;
    private CheckBox cbCrash, cbCrashPrev, cbStab, cbEis, cbAutoExport, cbFocusInf;
    private LinearLayout settingsPanel;   // v1.8：设置改为点击进入后展开
    private Button btnSettings;
    private LinearLayout tipsPanel;       // v1.8.2：说明折叠隐藏
    private Button btnTips;

    /** v1.8.2：免责声明 + 编制环境说明文本 */
    private static final String DISCLAIMER_TEXT =
        "【免责声明】\n"
        + "1. 本程序为个人业余编写、免费、非商业用途，仅供本人及自愿使用者自行测试参考，"
        + "不保证任何机型、任何场景下 100% 可靠运行。\n"
        + "2. 本程序仅作行车过程辅助记录，不得作为交通事故责任认定、保险理赔、司法举证的唯一依据；"
        + "请以行车记录仪专用设备及官方证据为准。\n"
        + "3. 碰撞检测、卫星授时、车速坐标等受传感器精度、遮挡、天气、安装位置影响，"
        + "可能漏记、误触发或存在误差；使用者须自行判断是否适用。\n"
        + "4. 因使用或无法使用本程序导致的任何损失（数据丢失、事故、财产损失、时间成本等），"
        + "作者不承担任何责任。\n"
        + "5. 请遵守道路交通安全法规，行车中不得以任何方式操作手机；"
        + "本程序需固定安装，驾驶期间勿手动干预。\n"
        + "6. 本程序不联网、不上传、不收集任何个人数据；所有视频与轨迹仅存于本机，"
        + "是否导出、导出给谁由使用者自行决定并承担后果。\n"
        + "\n【编制环境说明】\n"
        + "· 开发方式：个人独立编写，非商业、无第三方广告/统计/推送 SDK。\n"
        + "· 编译环境：JDK 17 + Android SDK 34 + Build Tools 34.0.0 + Gradle 8.7。\n"
        + "· 运行要求：Android 8.0（API 26）及以上，需相机、录音、定位权限。\n"
        + "· 核心技术：Camera2 + MediaCodec/MediaMuxer 底层编码 + GPS/北斗 NMEA 授时；"
        + "v1.9 起详细数据写入 MP4 尾部 free box（播放器不可见，需专用工具提取）。\n"
        + "· 网络权限：无（清单未声明 INTERNET），飞行模式/无卡无网均可运行。\n"
        + "· 包名：com.wj.dashcam；版本：v2.8；更新日期：2026-12-02。\n"
        + "· v2.0：相机被系统断开后自动封口重开 + 系统闹钟看门狗（华为熄屏冻结自愈）；"
        + "导出标记改存内部配置，不再生成 .exported 空文件。\n"
        + "· v2.1：无 GPS/北斗信号时每 2 秒写心跳记录，字幕与内嵌数据均标注"
        + "「速度为0或无GPS/北斗信号」，保证时间线连续。\n"
        + "· v2.3：真实出帧状态显示（区分「服务驻留」与「正在录像」）；"
        + "15 分钟未出帧自动退出驻留防耗电；单实例检测防重复运行。\n"
        + "· v2.4：删除「开机自启」「插电自启」两项功能，仅手动点「启动」才录，"
        + "杜绝装新版/开机/插电后自动进入录像。\n"
        + "· v2.5：内嵌数据升级为汽车黑匣子（有符号三轴加速度、线性加速度、角速度、"
        + "冲击变化量，碰撞时导出撞击前高频波形）；主界面首显版本号与更新日期；"
        + "取消「录像画面自检」入口。\n"
        + "· v2.6：黑匣子再补手机方向改变数据（三轴角速度、方向角、方向变化量），共 35 字段；"
        + "碰撞档位只按汽车/电动车/自行车/步行显示，不附其他说明；"
        + "撞击前后录像与数据均封存于事件目录，不自动删除。\n"
        + "· v2.7：碰撞检测新增误报抑制——启动装夹、收车取下、支架松动等持续晃动不触发封存；"
        + "平稳 2.5 秒后自动解锁；剧烈撞击直通不受抑制；"
        + "60 秒内频繁触发达 4 次则自动提高有效阈值（最高 2.8 倍）、90 秒无触发回落；"
        + "冷却提至 12 秒以上。误报不产生事件、不占空间；事件目录超 2GB 只提示不删除。\n"
        + "  注意：持续剧烈晃动环境下检测会被抑制，可能漏记轻微冲击；剧烈撞击仍会被记录。\n"
        + "· v2.8：大幅提高碰撞阈值（默认档 12→30 m/s²，约 2.5 倍）为首选——"
        + "撞击本是小概率事件，装夹、收车取下、颠簸平时连触发条件都够不着，0 触发、0 封存、0 占空间；"
        + "真撞击走固定绝对量级的强冲击直通线，不随阈值抬高，绝不漏记。"
        + "原五层抑制保留作极端情况兜底。\n"
        + "  真撞击后若记录中断，本就不会产生覆盖；若失控续录，撞击前后段已存进独立"
        + "事件目录（不参与循环覆盖、不自动删除），证据同样不会被覆盖。\n"
        + "  注意：阈值提高后，轻微/中等冲击可能不再记录，这是「平时零误报、只保真撞击」的取舍；"
        + "可在设置里选「高」灵敏度降低阈值。\n"
        + "· 源码与维护说明随 APK 一同交付，可自行审阅、修改、重新编译。\n"
        + "\n—— 请完整阅读上述条款。勾选下方选项并点「完全同意」后方可进入使用；"
        + "不同意请点「退出」。";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cfg = new Config(this);

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = 24;
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("离线行车记录仪\n纯本地运行 · 无联网 · 无上传");
        title.setTextSize(20);
        root.addView(title);

        // v2.5：首显位置常驻版本号与更新日期
        TextView ver = new TextView(this);
        ver.setText("版本 v" + APP_VERSION + "  ·  更新日期 " + APP_DATE);
        ver.setTextSize(13);
        ver.setTextColor(0xFF555555);
        ver.setPadding(0, 8, 0, 0);
        root.addView(ver);

        tvBanner = new TextView(this);
        tvBanner.setTextSize(18);
        tvBanner.setTypeface(Typeface.DEFAULT_BOLD);
        tvBanner.setGravity(Gravity.CENTER);
        tvBanner.setPadding(16, 24, 16, 24);
        root.addView(tvBanner);

        tvStatus = new TextView(this);
        tvStatus.setTextSize(14);
        tvStatus.setPadding(0, 20, 0, 20);
        root.addView(tvStatus);

        root.addView(button("启动 / 进入后台录像", v -> startCam()));
        root.addView(button("停止录像", v -> stopCam()));
        btnSettings = button("设置（点击展开预设参数）", v -> toggleSettings());
        root.addView(btnSettings);
        root.addView(button("导出到「下载/Dashcam」（手动点才导出）", v -> exportFiles()));
        root.addView(button("电池优化白名单（防杀后台）", v -> openBatterySettings()));
        root.addView(button("查看录像文件夹", v -> openFolder()));
        root.addView(button("查看碰撞事件（已封存）", v -> showEvents()));
        root.addView(button("读取 .dat 内嵌数据（自检）", v -> showEmbedded()));
        root.addView(button("权限状态自检", v -> checkPerms()));

        // v1.8：设置区独立面板，默认收起，点「设置」才展开
        settingsPanel = new LinearLayout(this);
        settingsPanel.setOrientation(LinearLayout.VERTICAL);
        settingsPanel.setVisibility(android.view.View.GONE);
        root.addView(settingsPanel);

        settingsPanel.addView(label("—— 预设参数 ——"));
        spSegment = spinner(settingsPanel, "单个片段时长", new String[]{"1 分钟", "3 分钟", "5 分钟", "10 分钟"});
        spQuality = spinner(settingsPanel, "画质", new String[]{"1080P / 8Mbps", "720P / 4Mbps"});
        TextView orientTip = new TextView(this);
        orientTip.setTextSize(14);
        orientTip.setText("画面方向：自适应（随手机横放 / 竖放自动切换，无需设置）");
        orientTip.setPadding(0, 8, 0, 8);
        settingsPanel.addView(orientTip);
        spKeep = spinner(settingsPanel, "保留空间上限", new String[]{"4 GB", "8 GB", "16 GB", "32 GB"});
        spCompat = spinner(settingsPanel, "相机兼容模式（华为/荣耀建议强制兼容）",
                new String[]{"自动（华为/荣耀自动兼容）", "强制兼容（720P·无防抖，最稳）", "关闭兼容"});
        spTravel = spinner(settingsPanel, "使用场景（仅影响碰撞检测参数）",
                new String[]{"汽车", "电动车", "自行车", "步行"});
        spCrashSens = spinner(settingsPanel, "碰撞检测灵敏度", new String[]{"高（急刹也可能触发）", "中（推荐）", "低（仅明显撞击）"});
        TextView fmtTip = new TextView(this);
        fmtTip.setTextSize(14);
        fmtTip.setText("输出格式（v1.9）：每个片段仅 .dat（视频+全部内嵌数据）与 .srt（明文仅时间+车速）");
        fmtTip.setPadding(0, 8, 0, 8);
        settingsPanel.addView(fmtTip);

        cbCrash = check(settingsPanel, "碰撞检测 · 紧急提前封存", cfg.crashEnabled());
        cbCrashPrev = check(settingsPanel, "碰撞时连带封存前一段（保留撞击前画面）", cfg.crashKeepPrev());
        cbStab = check(settingsPanel, "OIS 光学防抖（硬件级，安全）", cfg.stabilization());
        cbEis = check(settingsPanel, "EIS 电子防抖（部分华为机型会致无画面，默认关）", cfg.eis());
        cbFocusInf = check(settingsPanel, "锁定无穷远对焦（防挡风玻璃/近物拉焦，推荐）", cfg.focusInfinity());
        cbAutoExport = check(settingsPanel, "录完自动导出（默认关，建议手动点导出按钮）", cfg.autoExport());
        cbAudio = check(settingsPanel, "同步录音", cfg.audio());
        cbGnss = check(settingsPanel, "记录 GPS/北斗数据（写入 .dat 内嵌区）", cfg.gnss());
        cbSubtitle = check(settingsPanel, "生成明文 .srt 字幕（仅时间+车速）", cfg.subtitle());
        cbScreen = check(settingsPanel, "保持屏幕常亮（更稳但耗电）", cfg.keepScreen());

        settingsPanel.addView(button("查看免责声明与编制环境说明", v -> showDisclaimer(true)));
        settingsPanel.addView(button("保存设置", v -> saveConfig()));

        // v1.8.2：说明区默认折叠，点按钮才展开
        btnTips = button("使用说明（点击展开）", v -> toggleTips());
        root.addView(btnTips);
        tipsPanel = new LinearLayout(this);
        tipsPanel.setOrientation(LinearLayout.VERTICAL);
        tipsPanel.setVisibility(android.view.View.GONE);
        root.addView(tipsPanel);

        TextView tips = new TextView(this);
        tips.setTextSize(13);
        tips.setText("\n说明：\n"
                + "1. 视频文件后缀为 .dat（内容仍是标准 MP4，行车记录仪通用做法），"
                + "存在应用私有目录 /Android/data/com.wj.dashcam/files/Movies/Dashcam。\n"
                + "2. 导出默认关闭：需手动点上方「导出」按钮，才复制到「下载/Dashcam」。"
                + "导出的 .dat 仍是 MP4，普通播放器可直接打开；若某播放器不认，把后缀改回 .mp4 即可。\n"
                + "3. v1.9 起每段只有两个文件：.dat（视频，标准 MP4 内容）+ .srt（明文仅时间+车速）。\n"
                + "4. 全部详细数据（车速/坐标/海拔/方位/各星座卫星数/授时源/精度/碰撞标记，"
                + "以及 v2.6 新增的有符号加速度与手机方向等黑匣子字段，共 35 字段）"
                + "已藏进 .dat 尾部 free box，播放器看不见。点主界面「读取 .dat 内嵌数据」可自检；"
                + "电脑上用随附 extract_embedded.py 可导出 CSV/文本（兼容旧 20 字段录像）。\n"
                + "5. 本版已删除「开机自启」「插电自启」，须手动点「启动」才开始录像；"
                + "国产ROM仍需在系统设置中允许本应用「后台运行」，以免录像中被冻结。\n"
                + "6. 熄火断电后手机关机，则不录像；如车机持续供电可长时间监控。\n"
                + "7. 碰撞时立即结束并封存当前段 + 前一段（含字幕/内嵌详细数据/报告），存到 Dashcam/Events，"
                + "不受循环覆盖清理、也不自动删除（需手动导出/清理），随后自动恢复录像；"
                + "撞击后首段封口也会补进同一事件目录。\n"
                + "   v2.8 起碰撞阈值大幅提高（默认 12→30 m/s²）：撞击是小概率事件，"
                + "装夹、收车取下、颠簸平时连触发条件都够不着，不会封存、不占空间；"
                + "真撞击走独立的强冲击直通线，不受高阈值影响，仍会立即封存。"
                + "事件目录超 2GB 会提示但不删除。\n"
                + "8. 碰撞瞬间字幕会显示「⚠ 碰撞冲击 X.Xg」标记，回放可直接定位。\n"
                + "9. 防抖优先用 OIS 光学（不裁画面），其次 EIS 电子（裁掉边缘约 5-10%）；"
                + "顶部红色横幅闪烁 = 正在录像，状态栏通知图标同步变红。\n"
                + "10. 华为/荣耀手机若录出来只有声音没画面：选「强制兼容」并关掉 EIS，再录一段；"
                + "程序每段结束也会自动检测，发现无画面会自行切兼容模式。\n"
                + "11. 画面方向自适应：每段录像开始按手机当前横放/竖放自动决定回放方向，"
                + "无需手动选；换方向后最长一个分段时长生效。使用场景只改碰撞灵敏度阈值，不影响录像参数。\n"
                + "12. 行车时锁无穷远对焦，防止挡风玻璃反光/仪表台把焦点拉到近处使远处路况发虚；"
                + "仅当手机支持手动对焦时生效，固定焦距手机本来全程清晰。若某机型锁焦后画面异常，"
                + "关掉该选项即回退连续对焦。");
        tipsPanel.addView(tips);

        setContentView(sv);
        loadConfig();
        // v1.8.2：首次启动（或条款更新）强制弹免责声明，完全同意后才申请权限；否则退出
        if (cfg.disclaimerAgreed()) requestPermissions();
        else showDisclaimer(false);
    }

    /** v1.8.2：免责声明弹窗。force=true 为设置里主动重看，可关闭；否则强制同意。 */
    private void showDisclaimer(boolean force) {
        if (!force && cfg.disclaimerAgreed()) return;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = 20;
        box.setPadding(p, p, p, p);

        TextView tv = new TextView(this);
        tv.setTextSize(13);
        tv.setText(DISCLAIMER_TEXT);
        box.addView(tv);

        CheckBox cb = new CheckBox(this);
        cb.setText("我已完整阅读并理解上述条款，自愿承担使用风险，完全同意");
        cb.setTextSize(14);
        cb.setPadding(0, 16, 0, 0);
        box.addView(cb);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("免责声明与编制环境说明")
                .setView(sv)
                .setCancelable(force);

        if (force) {
            b.setPositiveButton("关闭", null);
        } else {
            // 强制模式：不允许点外部/返回键取消；不同意则退出程序
            b.setPositiveButton("完全同意 · 进入", (d, w) -> {
                if (cb.isChecked()) {
                    cfg.setDisclaimerAgreed();
                    requestPermissions();   // 同意后才弹权限框，避免覆盖了声明
                } else {
                    Toast.makeText(this, "请先勾选「完全同意」", Toast.LENGTH_SHORT).show();
                    showDisclaimer(false);   // 未勾选则再次弹出
                }
            });
            b.setNegativeButton("不同意 · 退出", (d, w) -> finish());
        }

        AlertDialog dlg = b.create();
        dlg.show();
        if (!force) {
            // 未勾选前禁用同意按钮，杜绝误触直接进入
            android.widget.Button yes = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            yes.setEnabled(false);
            cb.setOnCheckedChangeListener((btn, checked) -> yes.setEnabled(checked));
            dlg.setOnCancelListener(d -> finish());
        }
    }

    /** v1.8.2：使用说明展开 / 收起 */
    private void toggleTips() {
        boolean open = tipsPanel.getVisibility() == android.view.View.VISIBLE;
        tipsPanel.setVisibility(open ? android.view.View.GONE : android.view.View.VISIBLE);
        btnTips.setText(open ? "使用说明（点击展开）" : "收起使用说明");
    }

    @Override protected void onResume() { super.onResume(); refresh(); }

    private Button button(String text, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        return b;
    }

    /** v1.8：设置面板展开 / 收起 */
    private void toggleSettings() {
        boolean open = settingsPanel.getVisibility() == android.view.View.VISIBLE;
        settingsPanel.setVisibility(open ? android.view.View.GONE : android.view.View.VISIBLE);
        btnSettings.setText(open ? "设置（点击展开预设参数）" : "收起设置");
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(16);
        t.setPadding(0, 20, 0, 10);
        return t;
    }

    private Spinner spinner(LinearLayout root, String hint, String[] items) {
        root.addView(label(hint));
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, items));
        root.addView(s);
        return s;
    }

    private CheckBox check(LinearLayout root, String text, boolean on) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setChecked(on);
        root.addView(c);
        return c;
    }

    private void loadConfig() {
        int[] seg = {1, 3, 5, 10};
        int si = 0;
        for (int i = 0; i < seg.length; i++) if (seg[i] == cfg.segmentMinutes()) si = i;
        spSegment.setSelection(si);
        spQuality.setSelection(cfg.quality());
        int[] gb = {4, 8, 16, 32};
        int gi = 1;
        for (int i = 0; i < gb.length; i++) if (gb[i] == cfg.keepGb()) gi = i;
        spKeep.setSelection(gi);
        int cs = cfg.crashSensitivity();
        if (cs < 0 || cs > 2) cs = 1;
        spCrashSens.setSelection(cs);
        spTravel.setSelection(cfg.travelMode());
        spCompat.setSelection(cfg.compatRaw());
    }

    private void saveConfig() {
        int[] seg = {1, 3, 5, 10};
        int[] gb = {4, 8, 16, 32};
        cfg.setSegmentMinutes(seg[spSegment.getSelectedItemPosition()]);
        cfg.setQuality(spQuality.getSelectedItemPosition());
        cfg.setKeepGb(gb[spKeep.getSelectedItemPosition()]);
        cfg.setAudio(cbAudio.isChecked());
        cfg.setGnss(cbGnss.isChecked());
        cfg.setSubtitle(cbSubtitle.isChecked());
        cfg.setKeepScreen(cbScreen.isChecked());
        cfg.setCrashEnabled(cbCrash.isChecked());
        cfg.setCrashSensitivity(spCrashSens.getSelectedItemPosition());
        cfg.setCrashKeepPrev(cbCrashPrev.isChecked());
        cfg.setStabilization(cbStab.isChecked());
        cfg.setEis(cbEis.isChecked());
        cfg.setFocusInfinity(cbFocusInf.isChecked());
        cfg.setTravelMode(spTravel.getSelectedItemPosition());
        cfg.setCompatRaw(spCompat.getSelectedItemPosition());
        cfg.setAutoExport(cbAutoExport.isChecked());
        Toast.makeText(this, "已保存到本机", Toast.LENGTH_SHORT).show();
    }

    private void requestPermissions() {
        String[] p = {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION};
        boolean need = false;
        for (String s : p) {
            if (checkSelfPermission(s) != PackageManager.PERMISSION_GRANTED) need = true;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) need = true;
        if (need) requestPermissions(p, REQ);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] grants) {
        super.onRequestPermissionsResult(req, p, grants);
        checkPerms();
    }

    private void checkPerms() {
        StringBuilder sb = new StringBuilder("权限状态：\n");
        sb.append("相机：").append(ok(Manifest.permission.CAMERA)).append("\n");
        sb.append("录音：").append(ok(Manifest.permission.RECORD_AUDIO)).append("\n");
        sb.append("定位：").append(ok(Manifest.permission.ACCESS_FINE_LOCATION)).append("\n");
        if (Build.VERSION.SDK_INT >= 33) {
            sb.append("通知：").append(ok(Manifest.permission.POST_NOTIFICATIONS)).append("\n");
        }
        sb.append("加速度传感器：")
                .append(CrashDetector.available(this) ? "可用" : "不可用（碰撞检测无效）").append("\n");
        int em = DashcamService.effectiveTravelMode();
        sb.append("碰撞参数：").append(CrashDetector.describe(
                cfg.crashSensitivity(), em < 0 ? cfg.travelMode() : em)).append("\n");
        StabUtil.Info stab = StabUtil.probe(this);
        sb.append("防抖能力：").append(stab.label()).append("\n")
                .append("OIS：").append(cfg.stabilization() ? "开" : "关")
                .append("  EIS：").append(cfg.eis() ? "开（有风险）" : "关（推荐）").append("\n");
        sb.append("对焦能力：").append(FocusUtil.probe(this).label())
                .append(" · 开关：").append(cfg.focusInfinity() ? "锁无穷远" : "连续对焦").append("\n");
        sb.append("画面方向：自适应（横放→横屏 / 竖放→竖屏，随每段生效）\n");
        sb.append("相机兼容模式：").append(cfg.compatMode(this) ? "开启" : "关闭").append("\n");
        sb.append(SatTime.get().describe()).append("\n");
        sb.append("输出：每段 .dat（含黑匣子内嵌数据）+ .srt（时间+车速）\n");
        new AlertDialog.Builder(this).setTitle("自检").setMessage(sb.toString())
                .setPositiveButton("知道了", null).show();
    }
    // v2.5：按用户要求取消「录像画面自检（查是否只有音频）」按钮与方法。
    // 后台每段封口时的 VideoProbe 自动兼容切换仍保留（非自检入口，属录制保护）。

    /** v1.9：读取最新 .dat 尾部 free box，展示元信息与前后各 3 条记录。 */
    private void showEmbedded() {
        Storage s = new Storage(this);
        java.io.File[] arr = s.dir().listFiles();
        java.io.File latest = null;
        if (arr != null) {
            for (java.io.File f : arr) {
                String n = f.getName().toLowerCase();
                if (f.isFile() && n.endsWith(".dat")
                        && (latest == null || f.lastModified() > latest.lastModified())) {
                    latest = f;
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        if (latest == null) {
            sb.append("暂无 .dat 录像。\n");
        } else {
            sb.append("文件：").append(latest.getName()).append("\n");
            sb.append(FreeBox.summary(latest)).append("\n\n");
            FreeBox.Result r = FreeBox.read(latest);
            if (r.error == null) {
                sb.append("—— 参数（meta）——\n").append(r.meta).append("\n");
                int n = r.records.size();
                int[] show = new int[Math.min(6, n)];
                for (int i = 0; i < show.length; i++) {
                    show[i] = i < 3 ? i : n - (show.length - i);
                }
                sb.append("—— 记录样本（前3 / 后3）——\n");
                for (int idx : show) {
                    if (idx >= 0 && idx < n) sb.append(r.records.get(idx)).append("\n");
                }
                sb.append("\n完整提取请用电脑端 extract_embedded.py。\n");
            }
        }
        new AlertDialog.Builder(this).setTitle("读取 .dat 内嵌数据")
                .setMessage(sb.toString()).setPositiveButton("知道了", null).show();
    }

    private String ok(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED ? "已授权" : "未授权";
    }

    private void openBatterySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "请到系统设置中手动关闭电池优化", Toast.LENGTH_LONG).show();
        }
    }

    private void exportFiles() {
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 101);
            return;
        }
        int n = ExportUtil.exportAll(this);
        Toast.makeText(this, "已导出 " + n + " 个文件到 下载/Dashcam", Toast.LENGTH_LONG).show();
    }

    private void showEvents() {
        Storage s = new Storage(this);
        java.io.File root = s.eventRoot();
        java.io.File[] arr = root.listFiles();
        StringBuilder sb = new StringBuilder("碰撞事件：" + s.eventsText()
                + "\n路径：" + root.getAbsolutePath() + "\n\n");
        if (arr == null || arr.length == 0) {
            sb.append("暂无事件。\n");
        } else {
            java.util.Arrays.sort(arr,
                    (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (java.io.File d : arr) {
                if (!d.isDirectory()) continue;
                java.io.File[] inner = d.listFiles();
                int c = 0;
                long bytes = 0;
                if (inner != null) {
                    for (java.io.File f : inner) {
                        if (f.isFile()) { c++; bytes += f.length(); }
                    }
                }
                sb.append("• ").append(d.getName()).append("  ")
                        .append(c).append(" 个文件 / ").append(bytes / 1024 / 1024)
                        .append(" MB\n");
            }
        }
        sb.append("\n点「导出视频+字幕」可同步到 下载/Dashcam/Events。");
        new AlertDialog.Builder(this).setTitle("碰撞事件")
                .setMessage(sb.toString()).setPositiveButton("知道了", null).show();
    }

    private void openFolder() {
        Storage s = new Storage(this);
        new AlertDialog.Builder(this).setTitle("录像目录")
                .setMessage(s.dir().getAbsolutePath() + "\n\n当前：" + s.usageText())
                .setPositiveButton("知道了", null).show();
    }

    private void startCam() {
        // v2.3：已有服务在跑就不重复启动，只刷新界面状态
        if (DashcamService.isRunning() || InstanceGuard.serviceRunning(this)) {
            Toast.makeText(this, "记录仪服务已在运行，未重复启动", Toast.LENGTH_SHORT).show();
            tvStatus.postDelayed(this::refresh, 500);
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions();
            Toast.makeText(this, "请先授权相机", Toast.LENGTH_SHORT).show();
            return;
        }
        saveConfig();
        Intent i = new Intent(this, DashcamService.class)
                .setAction(DashcamService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
        Toast.makeText(this, "已启动，可锁屏/退出界面", Toast.LENGTH_SHORT).show();
        tvStatus.postDelayed(this::refresh, 800);
    }

    private void stopCam() {
        Intent i = new Intent(this, DashcamService.class)
                .setAction(DashcamService.ACTION_STOP);
        startService(i);
        tvStatus.postDelayed(this::refresh, 800);
    }

    private void refresh() {
        Storage s = new Storage(this);
        boolean on = DashcamService.isRunning();
        boolean real = DashcamService.isRealRecording();
        if (real) {
            // v2.3：真正出帧才显示"正在录像"（红色闪烁）
            tvBanner.setText("●  正在录像  ·  " + DashcamService.stabText());
            tvBanner.setBackgroundColor(0xFFC62828);
            tvBanner.setTextColor(0xFFFFFFFF);
            if (!bannerAnim) {
                AlphaAnimation a = new AlphaAnimation(1f, 0.55f);
                a.setDuration(700);
                a.setRepeatMode(Animation.REVERSE);
                a.setRepeatCount(Animation.INFINITE);
                tvBanner.startAnimation(a);
                bannerAnim = true;
            }
        } else if (on) {
            // v2.3：服务驻留但相机未出帧——黄色警示，15 分钟后会自动退出
            tvBanner.clearAnimation();
            bannerAnim = false;
            tvBanner.setText("◐  服务驻留 · 未出帧（15 分钟内自动退出）");
            tvBanner.setBackgroundColor(0xFFF9A825);
            tvBanner.setTextColor(0xFF212121);
        } else {
            tvBanner.clearAnimation();
            bannerAnim = false;
            tvBanner.setText("○  未录像");
            tvBanner.setBackgroundColor(0xFFE0E0E0);
            tvBanner.setTextColor(0xFF333333);
        }
        String state = real ? "正在录像" : (on ? "服务驻留·未出帧" : "未运行");
        int em = DashcamService.effectiveTravelMode();
        tvStatus.setText("录像状态：" + state
                + "\n碰撞模式：" + CrashDetector.modeName(em < 0 ? cfg.travelMode() : em)
                + "\n本地文件：" + s.usageText()
                + "\n视频轨状态：" + DashcamService.healthText()
                + "\n保存位置：" + s.dir().getAbsolutePath());
    }
}
