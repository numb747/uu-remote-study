package dev.uulab.p2p;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * P2P 直传：界面只是外壳，真正干活的是打包在 APK 里的 Go 程序 p2pcp（P2p.java 负责启动）。
 *
 *   通讯录：每台设备有自己的设备密钥；「邀请好友」出一次性邀请码（二维码 / 文字，发微信），朋友在 App 里「加好友」粘贴，
 *           或者用系统相机扫码直接跳进来（p2pcp://join/…）。两边互相加上之后，选好友就能发
 *   发送：选好友 → 选文件（或在相册里「分享 → P2P 直传」）→ 复制到缓存目录 → p2pcp send -to 好友
 *   接收：后台服务 P2PService 常驻 p2pcp serve，收完挪进「下载/P2P直传/好友名」
 *   诊断：失败时显示原因码对应的人话和动作（@REASON），「生成诊断报告」（p2pcp report）存进「下载/P2P直传」再分享；
 *         诊断数据上报默认开，第一次打开时说明传了什么，底下可以关（p2pcp -upload on|off，记在 settings.json）
 *
 * 界面由代码搭建：调色板 ThemePalette、组件 UiKit、弹窗 Dialogs、传输卡片 TransferCard、收发记录 TransferHistory。
 * 页面状态（好友、本机、记录、卡片模型）与视图分开，切主题时 buildUi() 整页按新调色板重建。
 */
public class MainActivity extends Activity implements TransferCard.Host {
    static final int HISTORY_PREVIEW = 4;

    final Handler ui = new Handler(Looper.getMainLooper());
    ThemePalette pal;
    UiKit k;

    // ---- 页面状态 ----
    TransferCard sendCard, recvCard;
    final List<String[]> friends = new ArrayList<>(); // {名字, ID}
    boolean friendsLoaded;
    String meName = "", meId = "";
    Boolean uploadOn;   // null：还没读出来
    List<TransferHistory.Entry> history = new ArrayList<>();
    boolean historyExpanded, logsExpanded, reportBusy;
    String pendingFriend; // 选文件之前选好的好友
    volatile Process sendProc;     // 正在跑的 p2pcp send（取消时往它的 stdin 写 cancel）
    volatile boolean sendAborted;  // 还在复制到缓存时就点了取消
    Dialog inviteDlg;
    final List<Dialog> dialogs = new ArrayList<>();
    final P2p.Lines serviceListener = this::onService;

    // ---- 视图 ----
    ScrollView scroller;
    LinearLayout friendsBox, historyBox, logBody;
    TextView meNameView, meIdView, meStatusView, friendCount, historyCount, historyToggle, historyClear;
    TextView logCount, logSummary, logView, logChevron, reportBtn;
    View meStatusDot;
    LinearLayout meAvatarBox;
    Switch uploadSwitch;

    @Override
    protected void onCreate(Bundle b) {
        setTheme(ThemePalette.styleRes(this)); // 冷启动样式先就位，不闪屏
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // 发送时熄屏会被冻结

        sendCard = new TransferCard(false, this, "选一个好友，或在相册里「分享 → P2P 直传」");
        recvCard = new TransferCard(true, this, P2PService.lastState);
        for (String l : P2PService.replay()) recvCard.handle(l); // 重开时恢复进度 / 连接方式 / 刚完成
        buildUi();

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
        askIgnoreBattery();
        uploadNotice();
        P2PService.listener = serviceListener;
        bg(() -> {
            ensureName();
            refreshMe();
            refreshFriends();
            loadUpload();
            loadHistory();
            startForegroundService(new Intent(this, P2PService.class)); // 身份有了再起 serve
        });
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderMe();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        // 跟随系统时，系统深浅切换要即时换色；强制浅 / 深色时不受影响
        if (ThemePalette.resolve(this) != pal) buildUi();
    }

    @Override
    protected void onDestroy() {
        if (P2PService.listener == serviceListener) P2PService.listener = null;
        ui.removeCallbacksAndMessages(null);
        for (Dialog d : dialogs) if (d.isShowing()) d.dismiss();
        dialogs.clear();
        super.onDestroy();
    }

    Dialog keep(Dialog d) {
        dialogs.removeIf(x -> !x.isShowing());
        dialogs.add(d);
        return d;
    }

    /** 标准安卓的「忽略电池优化」：没有的话熄屏一阵子后系统会断掉后台联网（vivo 等还要另外放行，见保活提示） */
    void askIgnoreBattery() {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {
        }
    }

    /** 后台服务（serve）的输出：# 开头是日志（服务已存进环形缓冲），其余是机器行 */
    void onService(String l) {
        post(() -> {
            if (l.startsWith("#")) {
                renderLogs();
            } else if (l.startsWith("@CRASH ")) {
                log("后台接收上次崩溃了，现场会放进诊断报告");
            } else if (l.startsWith("@PAIRED ")) {
                toast("加上新好友了");
                if (inviteDlg != null) inviteDlg.dismiss();
                bg(this::refreshFriends);
            } else {
                recvCard.handle(l);
                // 服务在转发之前已经写好记录
                if (l.startsWith("@DONE ") || l.startsWith("@ERROR ") || l.startsWith("@CANCELED ")) bg(this::loadHistory);
            }
            renderMeStatus();
        });
    }

    // ================= 界面搭建 =================

    void buildUi() {
        int y = scroller != null ? scroller.getScrollY() : 0;
        pal = ThemePalette.resolve(this);
        k = new UiKit(this, pal);

        LinearLayout root = k.column();
        root.setPadding(k.dp(16), k.dp(10), k.dp(16), k.dp(28));
        root.addView(topBar(), k.matchWrap(0));
        root.addView(meCard(), k.matchWrap(10));
        root.addView(actions(), k.matchWrap(12));

        root.addView(sectionHead("好友", friendCount = k.badge("", pal.text2, pal.muteSoft), null), k.matchWrap(22));
        friendsBox = k.card();
        friendsBox.setPadding(k.dp(6), k.dp(4), k.dp(6), k.dp(4));
        root.addView(friendsBox, k.matchWrap(8));

        root.addView(sectionHead("传输", null, null), k.matchWrap(22));
        root.addView(sendCard.build(k), k.matchWrap(8));
        root.addView(recvCard.build(k), k.matchWrap(10));
        root.addView(keepAliveTip(), k.matchWrap(10));

        historyClear = k.chip("清空", pal.text3, 0x00000000, 0, v -> clearHistory());
        root.addView(sectionHead("最近收发", historyCount = k.badge("", pal.text2, pal.muteSoft), historyClear), k.matchWrap(22));
        LinearLayout hc = k.card();
        hc.setPadding(k.dp(6), k.dp(4), k.dp(6), k.dp(4));
        historyBox = k.column();
        hc.addView(historyBox);
        historyToggle = k.chip("", pal.accentText, 0x00000000, 0, v -> {
            historyExpanded = !historyExpanded;
            renderHistory();
        });
        hc.addView(historyToggle, k.matchWrap(0));
        root.addView(hc, k.matchWrap(8));

        root.addView(sectionHead("诊断与日志", null, null), k.matchWrap(22));
        root.addView(logsCard(), k.matchWrap(8));
        root.addView(diagCard(), k.matchWrap(10));

        TextView foot = k.text("P2P 直传 · 点对点直传，文件不经过任何云盘", 11.5f, pal.text3);
        foot.setGravity(Gravity.CENTER);
        root.addView(foot, k.matchWrap(22));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(pal.bg);
        sv.addView(root);
        scroller = sv;
        setContentView(sv);
        ThemePalette.applyWindow(this, pal);
        if (y > 0) sv.post(() -> sv.scrollTo(0, y));

        renderMe();
        renderFriends();
        renderHistory();
        renderLogs();
        renderUpload();
        renderReport();
    }

    View topBar() {
        LinearLayout bar = k.row();
        bar.setMinimumHeight(k.dp(56));
        bar.addView(k.logo(30));
        bar.addView(k.bold("P2P 直传", 19, pal.text), k.wrap(10));
        bar.addView(k.badge(versionName(), pal.text3, pal.muteSoft), k.wrap(8));
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        int m = ThemePalette.mode(this);
        String icon = m == ThemePalette.MODE_LIGHT ? "☀" : m == ThemePalette.MODE_DARK ? "☾" : "◐";
        TextView theme = k.chip(icon + "  " + ThemePalette.modeLabel(m), pal.text2, pal.surface, pal.border, v -> {
            ThemePalette.setMode(this, (ThemePalette.mode(this) + 1) % 3);
            buildUi();
        });
        theme.setMinHeight(k.dp(40));
        theme.setContentDescription("主题：" + ThemePalette.modeLabel(m) + "，点一下切换");
        bar.addView(theme);
        return bar;
    }

    @SuppressWarnings("deprecation")
    String versionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : "v" + v;
        } catch (Exception e) {
            return "";
        }
    }

    View meCard() {
        LinearLayout card = k.row();
        card.setPadding(k.dp(14), k.dp(12), k.dp(10), k.dp(12));
        card.setBackground(k.round(pal.surface, 16, pal.border));
        meAvatarBox = k.row();
        card.addView(meAvatarBox);
        LinearLayout txt = k.column();
        meNameView = k.single(k.bold("", 16, pal.text));
        txt.addView(meNameView);
        meIdView = k.single(k.mono("", 11.5f, pal.text3));
        txt.addView(meIdView);
        LinearLayout st = k.row();
        meStatusDot = k.dot(pal.text3, 7);
        st.addView(meStatusDot);
        meStatusView = k.single(k.text("", 12, pal.text2));
        st.addView(meStatusView, k.weight(6));
        txt.addView(st, k.matchWrap(3));
        card.addView(txt, k.weight(12));
        card.addView(k.chip("改名", pal.accentText, pal.accentSoft, 0, v -> renameMe()), k.wrap(8));
        k.clickable(card, 16, v -> renameMe());
        return card;
    }

    View actions() {
        LinearLayout row = k.row();
        TextView inv = k.button("邀请好友", UiKit.BTN_PRIMARY, v -> invite());
        inv.setMinHeight(k.dp(52));
        TextView add = k.button("加好友", UiKit.BTN_SECONDARY, v -> addFriend());
        add.setMinHeight(k.dp(52));
        row.addView(inv, k.weight(0));
        row.addView(add, k.weight(10));
        return row;
    }

    View sectionHead(String title, TextView count, View right) {
        LinearLayout r = k.row();
        r.setPadding(k.dp(4), 0, 0, 0);
        r.addView(k.sectionLabel(title));
        if (count != null) r.addView(count, k.wrap(8));
        r.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        if (right != null) r.addView(right);
        return r;
    }

    /** 国产安卓熄屏后会冻结后台 App（vivo 实测：前台服务、电池白名单都挡不住），要用户在系统设置里放行 */
    View keepAliveTip() {
        LinearLayout tip = k.row();
        tip.setPadding(k.dp(14), k.dp(12), k.dp(10), k.dp(12));
        tip.setBackground(k.round(pal.warnSoft, 14, 0));
        LinearLayout txt = k.column();
        txt.addView(k.bold("熄屏后收不到？", 14, pal.warn));
        TextView d = k.text("在系统设置的「电池」里打开「允许后台高耗电」（不同手机叫法不同：后台运行、自启动、不限制）", 12.5f, pal.text2);
        txt.addView(d, k.matchWrap(2));
        tip.addView(txt, k.weight(0));
        tip.addView(k.bold("去设置 ›", 13, pal.warn), k.wrap(10));
        k.clickable(tip, 14, v -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
        });
        return tip;
    }

    View logsCard() {
        LinearLayout card = k.card();
        card.setPadding(k.dp(14), k.dp(6), k.dp(14), k.dp(6));
        LinearLayout head = k.row();
        head.setMinimumHeight(k.dp(48));
        head.addView(k.bold("日志", 14.5f, pal.text));
        logCount = k.badge("", pal.text2, pal.muteSoft);
        head.addView(logCount, k.wrap(8));
        logSummary = k.single(k.mono("", 11, pal.text3));
        head.addView(logSummary, k.weight(10));
        logChevron = k.bold("", 12.5f, pal.accentText);
        head.addView(logChevron, k.wrap(8));
        k.clickable(head, 10, v -> {
            logsExpanded = !logsExpanded;
            renderLogs();
        });
        card.addView(head);

        logBody = k.column();
        logView = k.mono("", 10.5f, pal.text2);
        logView.setTextIsSelectable(true);
        logView.setLineSpacing(0, 1.2f);
        logView.setPadding(k.dp(12), k.dp(10), k.dp(12), k.dp(10));
        logView.setBackground(k.round(pal.dark ? pal.bg : pal.surface2, 12, pal.border));
        logBody.addView(logView, k.matchWrap(2));
        LinearLayout btns = k.row();
        btns.setGravity(Gravity.END);
        btns.addView(k.chip("复制日志", pal.accentText, pal.accentSoft, 0, v -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("P2P 直传日志", String.join("\n", P2PService.logs())));
            toast("日志已复制");
        }));
        btns.addView(k.chip("清空", pal.text2, pal.muteSoft, 0, v -> {
            P2PService.clearLogs();
            renderLogs();
        }), k.wrap(8));
        logBody.addView(btns, k.matchWrap(8));
        card.addView(logBody, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    View diagCard() {
        LinearLayout card = k.card();
        card.setPadding(k.dp(6), k.dp(4), k.dp(6), k.dp(4));

        LinearLayout rep = k.row();
        rep.setPadding(k.dp(10), k.dp(12), k.dp(10), k.dp(12));
        LinearLayout rt = k.column();
        rt.addView(k.bold("生成诊断报告", 14.5f, pal.text));
        rt.addView(k.text("打不通、收不到时用：现测一次网络，加上最近的连接记录和日志，好友名、文件名换成代号，可以直接发微信", 12.5f, pal.text3), k.matchWrap(2));
        rep.addView(rt, k.weight(0));
        reportBtn = k.chip("生成", pal.accentText, pal.accentSoft, 0, v -> makeReport());
        rep.addView(reportBtn, k.wrap(10));
        card.addView(rep);
        card.addView(k.divider());

        LinearLayout up = k.row();
        up.setPadding(k.dp(10), k.dp(12), k.dp(10), k.dp(12));
        LinearLayout ut = k.column();
        ut.addView(k.bold("诊断数据上报", 14.5f, pal.text));
        ut.addView(k.text("连接结束后把网络类型、是否直连、失败原因发给会合服务器，用来改进打洞；不含文件名、好友名和密钥", 12.5f, pal.text3), k.matchWrap(2));
        up.addView(ut, k.weight(0));
        uploadSwitch = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        uploadSwitch.setThumbTintList(new ColorStateList(states, new int[]{0xffffffff, pal.dark ? pal.text2 : 0xffffffff}));
        uploadSwitch.setTrackTintList(new ColorStateList(states, new int[]{pal.accent, pal.border2}));
        uploadSwitch.setMinHeight(k.dp(48));
        up.addView(uploadSwitch, k.wrap(10));
        card.addView(up);
        card.addView(k.divider());

        LinearLayout stop = k.row();
        stop.setPadding(k.dp(10), k.dp(12), k.dp(10), k.dp(12));
        stop.setMinimumHeight(k.dp(48));
        LinearLayout st = k.column();
        st.addView(k.bold("停止后台接收并退出", 14.5f, pal.bad));
        st.addView(k.text("退出后好友发来的文件收不到，直到再次打开 P2P 直传", 12.5f, pal.text3), k.matchWrap(2));
        stop.addView(st, k.weight(0));
        k.clickable(stop, 12, v -> keep(Dialogs.confirm(this, pal, "停止后台接收并退出？",
                "退出后好友发来的文件收不到，直到再次打开 P2P 直传。", "停止并退出", true, "再想想", () -> {
                    stopService(new Intent(this, P2PService.class));
                    finishAndRemoveTask();
                })));
        card.addView(stop);
        return card;
    }

    // ================= 渲染 =================

    void renderMe() {
        if (meNameView == null) return;
        meAvatarBox.removeAllViews();
        meAvatarBox.addView(k.avatar(meName.isEmpty() ? "我" : meName, 44));
        meNameView.setText(meName.isEmpty() ? "本机" : meName);
        meIdView.setText(meId.isEmpty() ? "正在读取身份…" : "ID " + meId);
        renderMeStatus();
    }

    void renderMeStatus() {
        if (meStatusView == null) return;
        boolean on = P2PService.instance != null;
        meStatusView.setText(on ? "后台接收中 · " + P2PService.lastState : "后台接收启动中…");
        meStatusDot.setBackground(k.round(on ? pal.ok : pal.warn, 99, 0));
    }

    void renderFriends() {
        if (friendsBox == null) return;
        friendsBox.removeAllViews();
        friendCount.setText(String.valueOf(friends.size()));
        friendCount.setVisibility(friends.isEmpty() ? View.GONE : View.VISIBLE);
        if (!friendsLoaded) {
            TextView t = k.text("正在读取通讯录…", 13.5f, pal.text3);
            t.setPadding(k.dp(10), k.dp(14), k.dp(10), k.dp(14));
            friendsBox.addView(t);
            return;
        }
        if (friends.isEmpty()) {
            LinearLayout e = k.column();
            e.setGravity(Gravity.CENTER_HORIZONTAL);
            e.setPadding(k.dp(14), k.dp(18), k.dp(14), k.dp(16));
            e.addView(k.bold("还没有好友", 15, pal.text));
            TextView d = k.text("点「邀请好友」把邀请码发给朋友，或者点「加好友」粘贴朋友给你的邀请码。两边加上之后，点好友就能发文件。", 13, pal.text3);
            d.setGravity(Gravity.CENTER);
            e.addView(d, k.matchWrap(6));
            LinearLayout r = k.row();
            r.setGravity(Gravity.CENTER);
            r.addView(k.chip("邀请好友", pal.onAccent, pal.accent, 0, v -> invite()));
            r.addView(k.chip("加好友", pal.text, pal.surface2, pal.border2, v -> addFriend()), k.wrap(8));
            e.addView(r, k.matchWrap(14));
            friendsBox.addView(e);
            return;
        }
        for (int i = 0; i < friends.size(); i++) {
            String[] f = friends.get(i);
            if (i > 0) {
                View dv = k.divider();
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) dv.getLayoutParams();
                lp.leftMargin = k.dp(62);
                lp.rightMargin = k.dp(10);
                friendsBox.addView(dv, lp);
            }
            LinearLayout item = k.row();
            item.setPadding(k.dp(10), k.dp(8), k.dp(2), k.dp(8));
            item.setMinimumHeight(k.dp(64));
            item.addView(k.avatar(f[0], 40));
            LinearLayout txt = k.column();
            txt.addView(k.single(k.bold(f[0], 15.5f, pal.text)));
            txt.addView(k.single(k.mono(f[1], 11.5f, pal.text3)), k.matchWrap(1));
            item.addView(txt, k.weight(12));
            TextView send = k.bold("发文件", 12.5f, pal.accentText);
            send.setPadding(k.dp(10), k.dp(5), k.dp(10), k.dp(5));
            send.setBackground(k.round(pal.accentSoft, 999, 0));
            item.addView(send, k.wrap(8));
            TextView more = k.bold("⋯", 18, pal.text2);
            more.setGravity(Gravity.CENTER);
            more.setContentDescription("「" + f[0] + "」的更多操作");
            more.setBackground(k.rippleRound(0x00000000, 24, 0));
            more.setOnClickListener(v -> friendMenu(f[0], f[1]));
            item.addView(more, new LinearLayout.LayoutParams(k.dp(48), k.dp(48)));
            item.setBackground(k.rippleRound(0x00000000, 12, 0));
            item.setOnClickListener(v -> pickFor(f[0]));
            item.setOnLongClickListener(v -> {
                friendMenu(f[0], f[1]);
                return true;
            });
            friendsBox.addView(item);
        }
    }

    void renderHistory() {
        if (historyBox == null) return;
        historyBox.removeAllViews();
        historyCount.setText(String.valueOf(history.size()));
        historyCount.setVisibility(history.isEmpty() ? View.GONE : View.VISIBLE);
        historyClear.setVisibility(history.isEmpty() ? View.GONE : View.VISIBLE);
        if (history.isEmpty()) {
            TextView t = k.text("还没有收发记录。发出和收到的文件会出现在这里，包括存到了哪、走的直连还是中继。", 13, pal.text3);
            t.setPadding(k.dp(10), k.dp(14), k.dp(10), k.dp(14));
            historyBox.addView(t);
            historyToggle.setVisibility(View.GONE);
            return;
        }
        int n = historyExpanded ? history.size() : Math.min(HISTORY_PREVIEW, history.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                View dv = k.divider();
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) dv.getLayoutParams();
                lp.leftMargin = k.dp(56);
                lp.rightMargin = k.dp(10);
                historyBox.addView(dv, lp);
            }
            historyBox.addView(historyRow(history.get(i)));
        }
        if (history.size() > HISTORY_PREVIEW) {
            historyToggle.setVisibility(View.VISIBLE);
            historyToggle.setText(historyExpanded ? "收起" : "展开全部 " + history.size() + " 条");
        } else {
            historyToggle.setVisibility(View.GONE);
        }
    }

    View historyRow(TransferHistory.Entry e) {
        LinearLayout row = k.row();
        row.setPadding(k.dp(10), k.dp(10), k.dp(10), k.dp(10));
        row.setMinimumHeight(k.dp(60));
        boolean r = e.recv();
        TextView icon = k.bold(r ? "↓" : "↑", 15, r ? pal.teal : pal.accentText);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(k.round(r ? pal.tealSoft : pal.accentSoft, 10, 0));
        row.addView(icon, new LinearLayout.LayoutParams(k.dp(34), k.dp(34)));
        LinearLayout txt = k.column();
        txt.addView(k.single(k.bold(e.name.isEmpty() ? "（未知文件）" : e.name, 14.5f, pal.text)));
        StringBuilder sub = new StringBuilder();
        if (!e.friend.isEmpty()) sub.append(r ? "来自 " : "发给 ").append(e.friend).append(" · ");
        if (e.size > 0) sub.append(UiKit.size(e.size)).append(" · ");
        sub.append(when(e.at));
        txt.addView(k.single(k.text(sub, 12, pal.text3)), k.matchWrap(2));
        row.addView(txt, k.weight(12));
        LinearLayout tags = k.column();
        tags.setGravity(Gravity.END);
        int[] sc = statusColors(e.status);
        tags.addView(k.badge(statusLabel(e.status, r), sc[0], sc[1]));
        if (!e.link.isEmpty()) {
            int[] lc = TransferCard.linkColors(pal, e.link);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.topMargin = k.dp(4);
            tags.addView(k.badge(TransferCard.linkLabel(e.link), lc[0], lc[1]), lp);
        }
        row.addView(tags, k.wrap(8));
        row.setBackground(k.rippleRound(0x00000000, 12, 0));
        row.setOnClickListener(v -> historyDetail(e));
        return row;
    }

    void renderLogs() {
        if (logView == null) return;
        List<String> ls = P2PService.logs();
        logCount.setText(String.valueOf(ls.size()));
        logCount.setVisibility(ls.isEmpty() ? View.GONE : View.VISIBLE);
        logSummary.setText(logsExpanded || ls.isEmpty() ? "" : ls.get(ls.size() - 1));
        logChevron.setText(logsExpanded ? "收起 ▴" : "展开 ▾");
        logBody.setVisibility(logsExpanded ? View.VISIBLE : View.GONE);
        if (logsExpanded) logView.setText(ls.isEmpty() ? "（暂无日志）" : String.join("\n", ls));
    }

    void renderUpload() {
        if (uploadSwitch == null) return;
        uploadSwitch.setOnCheckedChangeListener(null);
        uploadSwitch.setEnabled(uploadOn != null);
        uploadSwitch.setChecked(uploadOn == null || uploadOn);
        uploadSwitch.setOnCheckedChangeListener((b, on) -> setUpload(on));
    }

    void renderReport() {
        if (reportBtn == null) return;
        reportBtn.setText(reportBusy ? "生成中…" : "生成");
        reportBtn.setEnabled(!reportBusy);
        reportBtn.setAlpha(reportBusy ? 0.6f : 1f);
    }

    // ================= 传输卡片回调 =================

    @Override
    public void onCancel(TransferCard c) {
        if (!c.recv) {
            sendAborted = true; // 还在复制的话，复制循环看到它就停
            c.prep("正在取消…");
            Process sp = sendProc;
            bg(() -> P2p.command(sp, "cancel"));
            return;
        }
        keep(Dialogs.confirm(this, pal, "取消接收？", "收了一半的部分会删掉，对方要重新发。", "取消接收", true, "继续收", () -> {
            c.prep("正在取消…");
            bg(P2PService::cancelRecv);
        }));
    }

    @Override
    public void onErrorDetail(TransferCard c) {
        keep(Dialogs.errorDetail(this, pal, c.errTitle, c.errAction, c.errRaw, c.errCode, this::makeReport));
    }

    // ================= 通讯录 =================

    /** 第一次用：设备名默认取系统里的「设备名称」（比型号好认），之后可以点本机名改 */
    void ensureName() {
        if (new File(P2p.configDir(this), "identity.json").exists()) return;
        String name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        if (name == null || name.isEmpty()) name = Build.MODEL;
        P2p.run(this, l -> {
        }, this::log, "id", "-name", name);
    }

    void refreshMe() {
        P2p.run(this, l -> {
            if (!l.startsWith("@ID ")) return;
            try {
                JSONObject o = new JSONObject(l.substring(4));
                String n = o.optString("name"), id = o.optString("id");
                post(() -> {
                    meName = n;
                    meId = id;
                    renderMe();
                });
            } catch (Exception ignored) {
            }
        }, this::log, "id");
    }

    void refreshFriends() {
        List<String[]> rows = new ArrayList<>();
        P2p.run(this, l -> {
            if (!l.startsWith("@CONTACTS ")) return;
            try {
                JSONArray a = new JSONArray(l.substring(10).equals("null") ? "[]" : l.substring(10));
                for (int i = 0; i < a.length(); i++) rows.add(new String[]{a.getJSONObject(i).getString("name"), a.getJSONObject(i).getString("id")});
            } catch (Exception ignored) {
            }
        }, this::log, "contacts");
        post(() -> {
            friends.clear();
            friends.addAll(rows);
            friendsLoaded = true;
            renderFriends();
        });
    }

    void invite() {
        File png = new File(getCacheDir(), "invite.png");
        toast("正在生成邀请码…");
        bg(() -> {
            String[] code = {null};
            P2p.run(this, l -> {
                if (l.startsWith("@INVITE ")) code[0] = l.substring(8);
            }, this::log, "invite", "-qr", png.getPath());
            if (code[0] == null) {
                post(() -> toast("生成邀请码失败，看日志"));
                return;
            }
            Bitmap qr = BitmapFactory.decodeFile(png.getPath());
            post(() -> showInvite(code[0], qr));
        });
    }

    void showInvite(String code, Bitmap qr) {
        String msg = "加我 P2P 直传好友：" + code;
        inviteDlg = keep(Dialogs.invite(this, pal, qr, code, () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("P2P 直传邀请码", msg));
            toast("已复制，去微信里粘贴发给朋友");
        }, () -> {
            Intent s = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, msg);
            startActivity(Intent.createChooser(s, "发送邀请码"));
        }));
    }

    /** 加好友：剪贴板里有邀请码就预填，确认后加；没有就让用户粘贴 */
    void addFriend() {
        String clip = "";
        try {
            ClipData c = getSystemService(ClipboardManager.class).getPrimaryClip();
            if (c != null && c.getItemCount() > 0 && c.getItemAt(0).getText() != null) clip = c.getItemAt(0).getText().toString();
        } catch (Exception ignored) {
        }
        keep(Dialogs.addFriend(this, pal, clip.contains("p2pcp://join/") ? clip.trim() : "", this::join));
    }

    void join(String text) {
        sendCard.prep("正在加好友…");
        bg(() -> {
            int rc = P2p.run(this, l -> post(() -> sendCard.handle(l)), this::log, "join", text);
            if (rc == 0) {
                post(() -> {
                    toast("加上好友了");
                    sendCard.idle("加上好友了，点好友就能发文件");
                });
                refreshFriends();
            }
        });
    }

    void friendMenu(String name, String id) {
        LinearLayout head = k.row();
        head.setPadding(0, 0, 0, k.dp(6));
        head.addView(k.avatar(name, 44));
        LinearLayout t = k.column();
        t.addView(k.single(k.bold(name, 17, pal.text)));
        t.addView(k.single(k.mono(id, 11.5f, pal.text3)));
        head.addView(t, k.weight(12));
        keep(Dialogs.actions(this, pal, head, new String[]{"发文件", "改名", "删除好友"},
                new int[]{UiKit.BTN_PRIMARY, UiKit.BTN_SECONDARY, UiKit.BTN_DANGER_SOFT}, which -> {
                    if (which == 0) {
                        pickFor(name);
                    } else if (which == 1) {
                        keep(Dialogs.input(this, pal, "给「" + name + "」改名", "只改你这边看到的名字。", name, "保存", n -> bg(() -> {
                            P2p.run(this, l -> {
                            }, this::log, "contacts", "rename", name, n);
                            refreshFriends();
                        })));
                    } else {
                        keep(Dialogs.confirm(this, pal, "删除好友「" + name + "」？",
                                "删了之后他发来的文件这边不再接收，要重新加好友才行。", "删除", true, "取消", () -> bg(() -> {
                                    P2p.run(this, l -> {
                                    }, this::log, "contacts", "rm", name);
                                    refreshFriends();
                                })));
                    }
                }));
    }

    void renameMe() {
        keep(Dialogs.input(this, pal, "本机名称", "好友看到的就是这个名字。", meName, "保存", n -> bg(() -> {
            P2p.run(this, l -> {
            }, this::log, "id", "-name", n);
            refreshMe();
            toast2("改好了；已经加了的好友那边显示的还是旧名字，他们可以长按改名");
        })));
    }

    // ================= 最近收发 =================

    /** 后台线程里读 */
    void loadHistory() {
        List<TransferHistory.Entry> h = TransferHistory.load(this);
        post(() -> {
            history = h;
            renderHistory();
        });
    }

    void clearHistory() {
        keep(Dialogs.confirm(this, pal, "清空最近收发记录？", "只清空这里的记录，已收到的文件不受影响。", "清空", true, "取消", () -> bg(() -> {
            TransferHistory.clear(this);
            loadHistory();
        })));
    }

    void historyDetail(TransferHistory.Entry e) {
        boolean r = e.recv();
        Dialogs.Sheet s = new Dialogs.Sheet(this, pal, e.name.isEmpty() ? "（未知文件）" : e.name);
        LinearLayout box = s.k.column();
        detailRow(s.k, box, "方向", r ? "接收" : "发送");
        if (!e.friend.isEmpty()) detailRow(s.k, box, "好友", e.friend);
        detailRow(s.k, box, "状态", statusLabel(e.status, r));
        if (e.size > 0) detailRow(s.k, box, "大小", UiKit.size(e.size));
        if (e.sec > 0) detailRow(s.k, box, "用时", UiKit.secs(e.sec));
        if (e.mbps > 0) detailRow(s.k, box, "平均速度", UiKit.speed(e.mbps));
        if (!e.link.isEmpty()) {
            String v = TransferCard.compactVia(e.via);
            detailRow(s.k, box, "连接方式", TransferCard.linkLabel(e.link) + (v.isEmpty() ? "" : "（" + v + "）"));
        }
        if (!e.path.isEmpty()) detailRow(s.k, box, "存到", e.path);
        detailRow(s.k, box, "时间", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(e.at)));
        if (!e.reason.isEmpty()) detailRow(s.k, box, "原因码", e.reason);
        s.view(box, 12);
        if (!e.detail.isEmpty()) {
            TextView d = s.k.mono(e.detail, 12, pal.text2);
            d.setTextIsSelectable(true);
            d.setPadding(s.k.dp(12), s.k.dp(10), s.k.dp(12), s.k.dp(10));
            d.setBackground(s.k.round("fail".equals(e.status) ? pal.badSoft : pal.muteSoft, 12, 0));
            s.view(d, 12);
        }
        if ("fail".equals(e.status)) {
            s.button("知道了", UiKit.BTN_SECONDARY, null);
            s.button("生成诊断报告", UiKit.BTN_PRIMARY, this::makeReport);
        } else {
            s.button("知道了", UiKit.BTN_PRIMARY, null);
        }
        keep(s.show());
    }

    static void detailRow(UiKit k, LinearLayout box, String label, String value) {
        LinearLayout row = k.row();
        row.setGravity(Gravity.TOP);
        TextView l = k.text(label, 13, k.p.text3);
        row.addView(l, new LinearLayout.LayoutParams(k.dp(72), -2));
        TextView v = k.text(value, 13.5f, k.p.text);
        v.setTextIsSelectable(true);
        row.addView(v, k.weight(8));
        box.addView(row, k.matchWrap(6));
    }

    String statusLabel(String st, boolean recv) {
        switch (st) {
            case "ok": return recv ? "已收到" : "已发送";
            case "fail": return "失败";
            case "canceled": return "已取消";
            case "peer_canceled": return "对方取消";
            default: return st;
        }
    }

    int[] statusColors(String st) {
        switch (st) {
            case "ok": return new int[]{pal.ok, pal.okSoft};
            case "fail": return new int[]{pal.bad, pal.badSoft};
            case "canceled":
            case "peer_canceled": return new int[]{pal.warn, pal.warnSoft};
            default: return new int[]{pal.text2, pal.muteSoft};
        }
    }

    static String when(long at) {
        long d = System.currentTimeMillis() - at;
        if (d < 60_000) return "刚刚";
        if (d < 3600_000) return (d / 60_000) + " 分钟前";
        SimpleDateFormat day = new SimpleDateFormat("yyyyMMdd", Locale.getDefault());
        Date then = new Date(at);
        if (day.format(then).equals(day.format(new Date()))) return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(then);
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(then);
    }

    // ================= 诊断 =================

    /** 诊断报告：p2pcp report 写在缓存目录，复制进「下载/P2P直传」（MediaStore 的 Uri 可以直接分享，不用 FileProvider） */
    void makeReport() {
        if (reportBusy) return;
        reportBusy = true;
        renderReport();
        toast("正在生成诊断报告，要现测一次网络，十几秒……");
        bg(() -> {
            try {
                String[] path = {null};
                P2p.run(this, l -> {
                    if (l.startsWith("@REPORT ")) path[0] = l.substring(8);
                }, this::log, "report");
                if (path[0] == null) {
                    post(() -> toast("生成失败，看日志"));
                    return;
                }
                File f = new File(path[0]);
                Uri u;
                try {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, "P2P直传诊断报告-" + f.getName().replaceFirst("^report-", ""));
                    v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                    v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/P2P直传");
                    u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    try (InputStream is = new java.io.FileInputStream(f); OutputStream os = getContentResolver().openOutputStream(u)) {
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    }
                } catch (Exception e) {
                    log("保存诊断报告失败：" + e.getMessage());
                    post(() -> toast("保存诊断报告失败，看日志"));
                    return;
                }
                Uri share = u;
                post(() -> {
                    toast2("诊断报告已存到「下载/P2P直传」");
                    Intent s = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, share)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(s, "发送诊断报告"));
                });
            } finally {
                post(() -> {
                    reportBusy = false;
                    renderReport();
                });
            }
        });
    }

    /** 上报开关存在 p2pcp 的 settings.json（{"upload": false}），没有这个字段 = 默认开。后台线程里读 */
    boolean readUpload() {
        try {
            byte[] b = java.nio.file.Files.readAllBytes(new File(P2p.configDir(this), "settings.json").toPath());
            return new JSONObject(new String(b, java.nio.charset.StandardCharsets.UTF_8)).optBoolean("upload", true);
        } catch (Exception e) {
            return true;
        }
    }

    void loadUpload() {
        boolean on = readUpload();
        post(() -> {
            uploadOn = on;
            renderUpload();
        });
    }

    void setUpload(boolean on) {
        uploadOn = null; // 写完重读之前先禁用开关
        renderUpload();
        bg(() -> {
            P2p.run(this, l -> {
            }, this::log, "id", "-upload", on ? "on" : "off");
            loadUpload();
        });
    }

    /** 第一次打开：一句话说清上报了什么（DESIGN 决策 22）。键名 uploadNotice 不变，老用户不重复弹 */
    void uploadNotice() {
        SharedPreferences sp = getSharedPreferences("p2p", MODE_PRIVATE);
        if (sp.getBoolean("uploadNotice", false)) return;
        sp.edit().putBoolean("uploadNotice", true).apply();
        Dialogs.Sheet s = new Dialogs.Sheet(this, pal, "诊断数据上报");
        s.message("每次连接结束后，P2P 直传会把这次连接的结果发给会合服务器，用来改进打洞：两边的网络类型和公网 IP、"
                + "有没有直连、用了多久、失败原因。不含文件名、好友名和任何密钥。\n\n可以随时在下面「诊断与日志」里关掉。");
        s.button("关掉上报", UiKit.BTN_SECONDARY, () -> setUpload(false));
        s.button("知道了", UiKit.BTN_PRIMARY, null);
        keep(s.show());
    }

    // ================= 发送 =================

    void handleIntent(Intent in) {
        if (in == null) return;
        if (Intent.ACTION_VIEW.equals(in.getAction()) && in.getData() != null) { // 相机扫码打开的 p2pcp://join/…
            String code = in.getData().toString();
            in.setAction(null);
            Dialogs.Sheet s = new Dialogs.Sheet(this, pal, "用这个邀请码加好友？");
            s.message("扫到了一个 P2P 直传邀请码，加上之后两边就能互相发文件。");
            TextView c = s.k.mono(code, 12, pal.text2);
            c.setPadding(s.k.dp(12), s.k.dp(10), s.k.dp(12), s.k.dp(10));
            c.setBackground(s.k.round(pal.dark ? pal.surface : pal.surface2, 12, pal.border));
            s.view(c, 12);
            s.button("取消", UiKit.BTN_SECONDARY, null);
            s.button("加好友", UiKit.BTN_PRIMARY, () -> join(code));
            keep(s.show());
            return;
        }
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(in.getAction())) {
            Uri u = streamExtra(in);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
            uris.addAll(streamListExtra(in));
        }
        in.setAction(null); // 转屏重建时别再发一遍
        if (!uris.isEmpty()) bg(() -> {
            refreshFriends(); // 分享直接拉起 App 时好友列表可能还没读出来
            post(() -> chooseFriend(uris.size(), f -> sendUris(uris, f)));
        });
    }

    /** API 33 才有带 Class 的 getParcelableExtra；29–32 回退旧签名 */
    @SuppressWarnings("deprecation")
    static Uri streamExtra(Intent in) {
        if (Build.VERSION.SDK_INT >= 33) return in.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        Parcelable p = in.getParcelableExtra(Intent.EXTRA_STREAM);
        return p instanceof Uri ? (Uri) p : null;
    }

    @SuppressWarnings("deprecation")
    static List<Uri> streamListExtra(Intent in) {
        List<Uri> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (l != null) out.addAll(l);
        } else {
            ArrayList<Parcelable> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) for (Parcelable p : l) if (p instanceof Uri) out.add((Uri) p);
        }
        return out;
    }

    void chooseFriend(int count, Consumer<String> then) {
        if (friends.isEmpty()) {
            Dialogs.Sheet s = new Dialogs.Sheet(this, pal, "先加好友");
            s.message("还没有好友，文件没地方发。先邀请朋友，或者粘贴朋友给你的邀请码。");
            s.button("加好友", UiKit.BTN_SECONDARY, this::addFriend);
            s.button("邀请好友", UiKit.BTN_PRIMARY, this::invite);
            keep(s.show());
        } else if (friends.size() == 1) {
            then.accept(friends.get(0)[0]);
        } else {
            keep(Dialogs.chooseFriend(this, pal, "发给谁", "共 " + count + " 个文件", friends, then));
        }
    }

    void pickFor(String friend) {
        pendingFriend = friend;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, 1);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != 1 || res != RESULT_OK || data == null || pendingFriend == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        sendUris(uris, pendingFriend);
    }

    void sendUris(List<Uri> uris, String friend) {
        sendAborted = false;
        sendCard.showCancel(true);
        bg(() -> {
            File outbox = new File(getCacheDir(), "outbox");
            outbox.mkdirs();
            // p2pcp 要真实路径（多条连接各读一段），所以先从 content:// 复制到缓存，本机复制很快。
            // 全部复制完再一次交给 p2pcp：一次打洞发完所有文件，中途断了它自己重连续传
            List<String> args = new ArrayList<>(List.of("send", "-to", friend));
            List<File> tmps = new ArrayList<>();
            for (Uri u : uris) {
                if (sendAborted) break;
                String name = displayName(u);
                post(() -> sendCard.prep("准备 " + name + "（发给 " + friend + "）"));
                File tmp = new File(outbox, name);
                try (InputStream is = getContentResolver().openInputStream(u); OutputStream os = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[1 << 20];
                    int n;
                    while (!sendAborted && (n = is.read(buf)) > 0) os.write(buf, 0, n);
                } catch (Exception e) {
                    post(() -> sendCard.handle("@ERROR 读取文件失败：" + e.getMessage()));
                    continue;
                }
                if (sendAborted) {
                    tmp.delete();
                    break;
                }
                tmps.add(tmp);
                args.add(tmp.getAbsolutePath());
            }
            if (sendAborted) {
                post(() -> sendCard.handle("@CANCELED me 已取消"));
            } else if (!tmps.isEmpty()) {
                TransferHistory.Tracker tr = new TransferHistory.Tracker("send");
                tr.friend = friend;
                P2p.run(this, l -> {
                    TransferHistory.Entry e = tr.feed(l);
                    if (e != null) {
                        TransferHistory.add(this, e);
                        loadHistory();
                    }
                    post(() -> sendCard.handle(l));
                }, this::log, p -> {
                    sendProc = p;
                    if (sendAborted) P2p.command(p, "cancel"); // 进程刚起来时点的取消
                }, args.toArray(new String[0]));
                sendProc = null;
            }
            for (File f : tmps) f.delete();
            post(() -> sendCard.showCancel(false));
        });
    }

    // ================= 小工具 =================

    void log(String l) {
        P2PService.appendLog(l);
        post(this::renderLogs);
    }

    String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0).replace('/', '_');
        } catch (Exception ignored) {
        }
        return "file-" + System.currentTimeMillis();
    }

    void bg(Runnable r) {
        new Thread(r).start();
    }

    void post(Runnable r) {
        ui.post(r);
    }

    void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    void toast2(String s) {
        post(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show());
    }
}
