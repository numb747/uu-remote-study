package dev.uulab.p2p;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;

/**
 * 发送 / 接收卡片：状态模型与视图分开，切主题时只重建视图、模型原样保留。
 * 状态：空闲 / 准备中 / 传输中 / 刚完成 / 取消 / 失败；解析 @STATE @LINK @PROGRESS @DONE @REASON @ERROR @CANCELED。
 */
final class TransferCard {
    static final int IDLE = 0, PREP = 1, ACTIVE = 2, DONE = 3, CANCELED = 4, FAILED = 5;

    interface Host {
        void onCancel(TransferCard c);

        void onErrorDetail(TransferCard c);
    }

    final boolean recv;
    final Host host;

    // 模型
    int phase = IDLE;
    String title, detail = "", meta = "", pct = "";
    int progress;
    boolean showBar;
    String link = "", via = "";
    boolean cancelVisible;
    boolean justDone;   // 刚显示完成 / 取消 / 失败：serve 紧接着报的「等待好友发送」不要盖掉它
    String[] reason;    // 紧跟着 @ERROR 的那条 @REASON：{原因码, 人话, 动作}
    String errTitle = "", errAction = "", errRaw = "", errCode = "";

    // 视图
    UiKit k;
    LinearLayout root;
    TextView phaseBadge, linkBadge, cancelBtn, titleView, detailView, pctView, metaView;
    ProgressBar bar;
    int barColor;
    LinearLayout metaRow;

    TransferCard(boolean recv, Host host, String idleTitle) {
        this.recv = recv;
        this.host = host;
        this.title = idleTitle;
    }

    View build(UiKit k) {
        this.k = k;
        ThemePalette p = k.p;
        root = k.card();

        LinearLayout head = k.row();
        TextView icon = k.bold(recv ? "↓" : "↑", 16, recv ? p.teal : p.accentText);
        icon.setGravity(android.view.Gravity.CENTER);
        icon.setBackground(k.round(recv ? p.tealSoft : p.accentSoft, 10, 0));
        head.addView(icon, new LinearLayout.LayoutParams(k.dp(32), k.dp(32)));
        LinearLayout names = k.column();
        names.addView(k.bold(recv ? "接收" : "发送", 15, p.text));
        names.addView(k.single(k.text(recv ? "后台常驻 · 存到「下载/P2P直传/好友名」" : "选好友发文件，或在相册里「分享 → P2P 直传」", 12, p.text3)));
        head.addView(names, k.weight(12));
        linkBadge = k.badge("", p.ok, p.okSoft);
        head.addView(linkBadge, k.wrap(8));
        cancelBtn = k.chip(recv ? "取消接收" : "取消", p.bad, p.badSoft, 0, v -> host.onCancel(this));
        cancelBtn.setMinHeight(k.dp(40));
        head.addView(cancelBtn, k.wrap(8));
        root.addView(head);

        LinearLayout st = k.row();
        phaseBadge = k.badge("", p.text3, p.muteSoft);
        st.addView(phaseBadge);
        titleView = k.text("", 15, p.text);
        titleView.setMaxLines(2);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        st.addView(titleView, k.weight(10));
        root.addView(st, k.matchWrap(14));

        bar = k.progress();
        barColor = p.accent;
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, k.dp(6));
        blp.topMargin = k.dp(12);
        root.addView(bar, blp);

        metaRow = k.row();
        pctView = k.mono("", 12, p.text2);
        metaRow.addView(pctView);
        metaView = k.single(k.text("", 12, p.text3));
        metaView.setGravity(android.view.Gravity.END);
        metaRow.addView(metaView, k.weight(10));
        root.addView(metaRow, k.matchWrap(6));

        detailView = k.text("", 13, p.text2);
        detailView.setPadding(0, k.dp(4), 0, k.dp(4));
        root.addView(detailView, k.matchWrap(6));
        render();
        return root;
    }

    void render() {
        if (k == null) return;
        ThemePalette p = k.p;
        int stroke;
        int bfg, bbg;
        String plabel;
        switch (phase) {
            case PREP: plabel = "准备中"; bfg = p.accentText; bbg = p.accentSoft; stroke = p.border2; break;
            case ACTIVE: plabel = "传输中"; bfg = p.accentText; bbg = p.accentSoft; stroke = p.accentLine; break;
            case DONE: plabel = "已完成"; bfg = p.ok; bbg = p.okSoft; stroke = withAlpha(p.ok, 0x66); break;
            case CANCELED: plabel = "已取消"; bfg = p.warn; bbg = p.warnSoft; stroke = p.border2; break;
            case FAILED: plabel = "失败"; bfg = p.bad; bbg = p.badSoft; stroke = withAlpha(p.bad, 0x73); break;
            default: plabel = recv ? "待命" : "空闲"; bfg = p.text3; bbg = p.muteSoft; stroke = p.border; break;
        }
        root.setBackground(k.round(p.surface, 16, stroke));
        phaseBadge.setText(plabel);
        phaseBadge.setTextColor(bfg);
        phaseBadge.setBackground(k.round(bbg, 999, 0));
        titleView.setText(title);
        titleView.setTextColor(phase == FAILED ? p.bad : phase == IDLE ? p.text2 : p.text);

        if (link.isEmpty()) {
            linkBadge.setVisibility(View.GONE);
        } else {
            int[] lc = linkColors(p, link);
            String v = compactVia(via);
            linkBadge.setText(linkLabel(link) + (v.isEmpty() ? "" : " " + v));
            linkBadge.setTextColor(lc[0]);
            linkBadge.setBackground(k.round(lc[1], 999, 0));
            linkBadge.setVisibility(View.VISIBLE);
        }
        cancelBtn.setVisibility(cancelVisible ? View.VISIBLE : View.GONE);

        boolean barOn = showBar && (phase == ACTIVE || phase == DONE || phase == PREP);
        this.bar.setVisibility(barOn ? View.VISIBLE : View.GONE);
        int bc = phase == DONE ? p.ok : p.accent;
        if (bc != barColor) {
            k.setProgressColor(this.bar, bc);
            barColor = bc;
        }
        this.bar.setProgress(progress);
        metaRow.setVisibility(meta.isEmpty() && pct.isEmpty() ? View.GONE : View.VISIBLE);
        pctView.setText(pct);
        metaView.setText(meta);

        if (phase == FAILED) {
            String d = errAction.isEmpty() ? "" : errAction + "\n";
            detailView.setText(d + "查看详情 / 生成诊断报告 ›");
            detailView.setTextColor(p.accentText);
            detailView.setBackground(null);
            k.clickable(detailView, 8, v -> host.onErrorDetail(this));
            detailView.setVisibility(View.VISIBLE);
        } else {
            detailView.setOnClickListener(null);
            detailView.setClickable(false);
            detailView.setBackground(null);
            detailView.setText(detail);
            detailView.setTextColor(phase == DONE ? p.text2 : p.text3);
            detailView.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    // ---------------- 状态 ----------------

    /** 本地发起的准备态（复制到缓存、加好友） */
    void prep(String t) {
        if (isTerminal()) clearTransfer();
        phase = PREP;
        title = t;
        justDone = false;
        render();
    }

    /** 回到空闲（加好友成功之类），附一句提示 */
    void idle(String t) {
        clearTransfer();
        phase = IDLE;
        title = t;
        justDone = false;
        reason = null;
        render();
    }

    void showCancel(boolean on) {
        cancelVisible = on;
        render();
    }

    boolean isTerminal() {
        return phase == DONE || phase == CANCELED || phase == FAILED;
    }

    private void clearTransfer() {
        link = via = "";
        progress = 0;
        showBar = false;
        meta = pct = detail = "";
    }

    void handle(String line) {
        String[] f = line.split(" ", 6);
        switch (f[0]) {
            case "@STATE": {
                String s = line.length() > 7 ? line.substring(7) : "";
                boolean waiting = recv && s.startsWith("等待好友发送");
                if (waiting) cancelVisible = false;
                if (justDone && waiting) {
                    render();
                    return;
                }
                justDone = false;
                if (isTerminal()) clearTransfer();
                title = s;
                if (waiting) {
                    phase = IDLE;
                    clearTransfer();
                } else if (phase != ACTIVE) {
                    phase = PREP;
                }
                break;
            }
            case "@LINK":
                link = f.length >= 2 ? f[1] : "";
                via = f.length >= 3 ? f[2] : "";
                break;
            case "@PROGRESS": { // @PROGRESS dir done total mbps name
                if (f.length < 6) return;
                if (recv) cancelVisible = true;
                if (isTerminal()) {
                    String l = link, v = via;
                    clearTransfer();
                    link = l; // 同一批下一个文件，连接方式不变
                    via = v;
                }
                justDone = false;
                phase = ACTIVE;
                try {
                    long done = Long.parseLong(f[2]), total = Long.parseLong(f[3]);
                    double mbps = Double.parseDouble(f[4]);
                    progress = total > 0 ? (int) (done * 1000 / total) : 0;
                    pct = (progress / 10) + "%";
                    meta = UiKit.size(done) + " / " + UiKit.size(total) + " · " + UiKit.speed(mbps);
                } catch (Exception ignored) {
                }
                showBar = true;
                title = (recv ? "正在接收 " : "正在发送 ") + f[5];
                detail = "";
                break;
            }
            case "@DONE": { // @DONE dir bytes secs mbps path[\t存到哪]
                if (f.length < 6) return;
                String[] tail = f[5].split("\t", 2);
                phase = DONE;
                progress = 1000;
                showBar = true;
                pct = "100%";
                title = (f[1].equals("send") ? "已发送 " : "已收到 ") + new File(tail[0]).getName();
                try {
                    meta = UiKit.size(Long.parseLong(f[2])) + " · 用时 " + UiKit.secs(Double.parseDouble(f[3])) + " · 平均 " + UiKit.speed(Double.parseDouble(f[4]));
                } catch (Exception ignored) {
                    meta = "";
                }
                detail = tail.length > 1 ? "已存到 " + tail[1] : "";
                justDone = true;
                if (recv) cancelVisible = false;
                break;
            }
            case "@CANCELED": { // @CANCELED me|peer 文字
                boolean peer = line.startsWith("@CANCELED peer");
                phase = CANCELED;
                title = peer ? "对方取消了" : "已取消";
                detail = recv && !peer ? "收了一半的部分已删掉" : peer ? "要的话请对方重新发" : "";
                showBar = false;
                meta = pct = "";
                justDone = true;
                cancelVisible = false;
                break;
            }
            case "@REASON": { // @REASON <码> <人话>。<动作>
                String[] r = line.split(" ", 3);
                if (r.length < 3) return;
                int dot = r[2].indexOf('。');
                reason = dot < 0 ? new String[]{r[1], r[2], ""} : new String[]{r[1], r[2].substring(0, dot), r[2].substring(dot + 1)};
                return;
            }
            case "@ERROR": {
                String err = line.length() > 7 ? line.substring(7) : "";
                if (recv) cancelVisible = false;
                phase = FAILED;
                showBar = false;
                meta = pct = "";
                errRaw = err;
                if (reason == null) { // 旧版 p2pcp，或者 App 自己报的错
                    title = "失败：" + err;
                    errTitle = "出错了";
                    errAction = "";
                    errCode = "";
                } else {
                    String[] r = reason;
                    reason = null;
                    title = "失败：" + r[1];
                    errTitle = r[1];
                    errAction = r[2];
                    errCode = r[0];
                }
                justDone = true;
                break;
            }
            default:
                return;
        }
        render();
    }

    // ---------------- 连接方式徽章 ----------------

    static String linkLabel(String mode) {
        switch (mode) {
            case "direct": return "直连";
            case "ipv6": return "IPv6 直连";
            case "relay": return "中继";
            case "upgraded": return "已升级直连";
            default: return mode;
        }
    }

    /** {文字色, 底色} */
    static int[] linkColors(ThemePalette p, String mode) {
        switch (mode) {
            case "direct": return new int[]{p.ok, p.okSoft};
            case "ipv6": return new int[]{p.teal, p.tealSoft};
            case "relay": return new int[]{p.warn, p.warnSoft};
            case "upgraded": return new int[]{p.accentText, p.accentSoft};
            default: return new int[]{p.text2, p.muteSoft};
        }
    }

    /** 只露对端端口（:41641），不在界面上铺开完整地址 */
    static String compactVia(String via) {
        if (via == null || via.isEmpty()) return "";
        int i = via.lastIndexOf(':');
        if (i >= 0 && i < via.length() - 1) {
            String port = via.substring(i + 1);
            boolean digits = true;
            for (int j = 0; j < port.length(); j++) if (!Character.isDigit(port.charAt(j))) digits = false;
            if (digits) return ":" + port;
        }
        return via.length() > 14 ? via.substring(0, 14) + "…" : via;
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00ffffff) | (alpha << 24);
    }
}
