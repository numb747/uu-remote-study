package dev.uulab.p2p;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 自绘主题化弹窗：当前表层色、大圆角、柔和描边，主 / 次 / 危险按钮层次分明。替代系统 AlertDialog。 */
final class Dialogs {
    private Dialogs() {
    }

    /** 弹窗骨架：标题 + 正文（可滚动）+ 按钮区 */
    static final class Sheet {
        final Activity a;
        final UiKit k;
        final Dialog d;
        final LinearLayout body;
        final List<TextView> buttons = new ArrayList<>();
        final List<Integer> kinds = new ArrayList<>();
        boolean stackButtons;

        Sheet(Activity a, ThemePalette p, String title) {
            this.a = a;
            this.k = new UiKit(a, p);
            d = new Dialog(a, p.dark ? android.R.style.Theme_Material_Dialog_NoActionBar : android.R.style.Theme_Material_Light_Dialog_NoActionBar);
            d.requestWindowFeature(Window.FEATURE_NO_TITLE);
            body = k.column();
            if (title != null) {
                TextView t = k.bold(title, 18, p.text);
                body.addView(t, k.matchWrap(0));
            }
        }

        Sheet message(CharSequence s) {
            TextView t = k.text(s, 14.5f, k.p.text2);
            t.setLineSpacing(0, 1.3f);
            body.addView(t, k.matchWrap(10));
            return this;
        }

        Sheet view(View v, int topDp) {
            body.addView(v, k.matchWrap(topDp));
            return this;
        }

        Sheet stack() {
            stackButtons = true;
            return this;
        }

        /** 添加按钮；onClick 可为 null（只关闭）。dismiss=false 时点了不关 */
        TextView button(String s, int kind, Runnable onClick, boolean dismiss) {
            TextView b = k.button(s, kind, v -> {
                if (dismiss) d.dismiss();
                if (onClick != null) onClick.run();
            });
            buttons.add(b);
            kinds.add(kind);
            return b;
        }

        TextView button(String s, int kind, Runnable onClick) {
            return button(s, kind, onClick, true);
        }

        Dialog show() {
            ThemePalette p = k.p;
            LinearLayout card = k.column();
            card.setPadding(k.dp(22), k.dp(20), k.dp(22), k.dp(18));
            card.setBackground(k.round(p.dark ? p.surface2 : p.surface, 22, p.border2));
            card.setElevation(k.dp(12));
            ScrollView sv = new ScrollView(a);
            sv.setVerticalScrollBarEnabled(false);
            sv.addView(body);
            // 内容太长时只让正文滚动，按钮区始终可见
            card.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

            if (!buttons.isEmpty()) {
                LinearLayout row = k.column();
                boolean horiz = !stackButtons && buttons.size() <= 2;
                row.setOrientation(horiz ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
                if (horiz) row.setGravity(Gravity.END);
                // 横排：次要在左、主要在右；竖排：主要在上
                List<TextView> order = new ArrayList<>(buttons);
                if (horiz && buttons.size() == 2 && isMain(kinds.get(0)) && !isMain(kinds.get(1))) {
                    order.clear();
                    order.add(buttons.get(1));
                    order.add(buttons.get(0));
                }
                for (int i = 0; i < order.size(); i++) {
                    LinearLayout.LayoutParams lp = horiz ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2);
                    if (i > 0) {
                        if (horiz) lp.leftMargin = k.dp(10);
                        else lp.topMargin = k.dp(8);
                    }
                    row.addView(order.get(i), lp);
                }
                card.addView(row, k.matchWrap(18));
            }

            FrameLayout frame = new FrameLayout(a);
            frame.addView(card, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
            d.setContentView(frame);
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                int screen = a.getResources().getDisplayMetrics().widthPixels;
                w.setLayout(Math.min(screen - k.dp(32), k.dp(440)), WindowManager.LayoutParams.WRAP_CONTENT);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                w.setDimAmount(p.dark ? 0.62f : 0.32f);
            }
            if (!a.isFinishing() && !a.isDestroyed()) d.show();
            return d;
        }

        private static boolean isMain(int kind) {
            return kind == UiKit.BTN_PRIMARY || kind == UiKit.BTN_DANGER;
        }
    }

    // ---------------- 通用 ----------------

    static Dialog confirm(Activity a, ThemePalette p, String title, String msg, String ok, boolean danger, String cancel, Runnable onOk) {
        Sheet s = new Sheet(a, p, title);
        if (msg != null) s.message(msg);
        s.button(cancel, UiKit.BTN_SECONDARY, null);
        s.button(ok, danger ? UiKit.BTN_DANGER : UiKit.BTN_PRIMARY, onOk);
        return s.show();
    }

    static Dialog info(Activity a, ThemePalette p, String title, CharSequence msg) {
        Sheet s = new Sheet(a, p, title);
        s.message(msg);
        s.button("知道了", UiKit.BTN_PRIMARY, null);
        return s.show();
    }

    /** 单行输入（改名）：空串不提交 */
    static Dialog input(Activity a, ThemePalette p, String title, String hint, String init, String ok, Consumer<String> then) {
        Sheet s = new Sheet(a, p, title);
        if (hint != null) s.message(hint);
        EditText in = s.k.input("");
        in.setSingleLine(true);
        in.setText(init);
        in.setSelectAllOnFocus(true);
        s.view(in, 14);
        s.button("取消", UiKit.BTN_SECONDARY, null);
        TextView okBtn = s.button(ok, UiKit.BTN_PRIMARY, () -> {
            String v = in.getText().toString().trim();
            if (!v.isEmpty()) then.accept(v);
        });
        in.addTextChangedListener(new Watcher(t -> okBtn.setAlpha(t.trim().isEmpty() ? 0.5f : 1f)));
        Dialog d = s.show();
        in.requestFocus();
        Window w = d.getWindow();
        if (w != null) w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        return d;
    }

    /** 操作菜单：labels 与 kinds 一一对应，点哪个回调序号 */
    static Dialog actions(Activity a, ThemePalette p, View header, String[] labels, int[] kinds, Consumer<Integer> then) {
        Sheet s = new Sheet(a, p, null);
        if (header != null) s.view(header, 0);
        s.stack();
        for (int i = 0; i < labels.length; i++) {
            int idx = i;
            s.button(labels[i], kinds[i], () -> then.accept(idx));
        }
        s.button("取消", UiKit.BTN_GHOST, null);
        return s.show();
    }

    /** 选好友：每行头像 + 名字 + ID */
    static Dialog chooseFriend(Activity a, ThemePalette p, String title, String subtitle, List<String[]> friends, Consumer<String> then) {
        Sheet s = new Sheet(a, p, title);
        if (subtitle != null) s.message(subtitle);
        LinearLayout list = s.k.column();
        for (String[] f : friends) {
            LinearLayout row = s.k.row();
            row.setPadding(s.k.dp(10), s.k.dp(8), s.k.dp(10), s.k.dp(8));
            row.setMinimumHeight(s.k.dp(56));
            row.addView(s.k.avatar(f[0], 36));
            LinearLayout txt = s.k.column();
            txt.addView(s.k.single(s.k.bold(f[0], 15, p.text)));
            txt.addView(s.k.single(s.k.mono(f[1], 11.5f, p.text3)));
            row.addView(txt, s.k.weight(12));
            row.addView(s.k.text("›", 20, p.text3));
            row.setBackground(s.k.rippleRound(0x00000000, 12, 0));
            row.setOnClickListener(v -> {
                s.d.dismiss();
                then.accept(f[0]);
            });
            list.addView(row, s.k.matchWrap(4));
        }
        s.view(list, 10);
        s.button("取消", UiKit.BTN_SECONDARY, null);
        return s.show();
    }

    // ---------------- 好友邀请 ----------------

    /** 邀请好友：二维码放在纯白圆角静区卡片里，深色模式下也一扫即认 */
    static Dialog invite(Activity a, ThemePalette p, Bitmap qr, String code, Runnable onCopy, Runnable onShare) {
        Sheet s = new Sheet(a, p, "邀请好友");
        UiKit k = s.k;
        s.message("朋友当面就用相机扫码；不在身边就把邀请码发给他，他在 P2P 直传里点「加好友」。");
        if (qr != null) {
            FrameLayout quiet = new FrameLayout(a);
            quiet.setBackground(k.round(0xffffffff, 18, p.dark ? 0 : p.border));
            int pad = k.dp(16);
            quiet.setPadding(pad, pad, pad, pad);
            ImageView img = new ImageView(a);
            BitmapDrawable bd = new BitmapDrawable(a.getResources(), qr);
            bd.setFilterBitmap(false); // 放大时保持模块边缘锐利
            img.setImageDrawable(bd);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setAdjustViewBounds(true);
            int side = k.dp(208);
            quiet.addView(img, new FrameLayout.LayoutParams(side, side, Gravity.CENTER));
            LinearLayout center = k.column();
            center.setGravity(Gravity.CENTER_HORIZONTAL);
            center.addView(quiet, new LinearLayout.LayoutParams(-2, -2));
            s.view(center, 16);
        }
        LinearLayout tags = k.row();
        tags.setGravity(Gravity.CENTER);
        tags.addView(k.badge("24 小时内有效", p.warn, p.warnSoft));
        tags.addView(k.badge("用一次就作废", p.accentText, p.accentSoft), k.wrap(8));
        s.view(tags, 14);
        TextView codeView = k.mono(code, 12, p.text2);
        codeView.setTextIsSelectable(true);
        codeView.setPadding(k.dp(12), k.dp(10), k.dp(12), k.dp(10));
        codeView.setBackground(k.round(p.dark ? p.surface : p.surface2, 12, p.border));
        s.view(codeView, 14);
        s.stack();
        s.button("复制邀请码", UiKit.BTN_PRIMARY, onCopy);
        s.button("分享…", UiKit.BTN_SECONDARY, onShare);
        s.button("关闭", UiKit.BTN_GHOST, null);
        return s.show();
    }

    /** 加好友：剪贴板里有邀请码就预填，用户确认后再加；支持粘贴、清空、合法性提示 */
    static Dialog addFriend(Activity a, ThemePalette p, String prefill, Consumer<String> onJoin) {
        Sheet s = new Sheet(a, p, "加好友");
        UiKit k = s.k;
        s.message(prefill.isEmpty() ? "粘贴朋友发来的邀请码（整段文字也行）。" : "从剪贴板里找到了一个邀请码，确认一下就能加上。");
        EditText in = k.input("p2pcp://join/…");
        in.setMinLines(3);
        in.setGravity(Gravity.TOP | Gravity.START);
        in.setTextSize(13);
        in.setText(prefill);
        s.view(in, 14);
        TextView hint = k.text("", 12.5f, p.text3);
        LinearLayout tools = k.row();
        tools.addView(hint, k.weight(2));
        tools.addView(k.chip("粘贴", p.accentText, p.accentSoft, 0, v -> {
            ClipData c = a.getSystemService(ClipboardManager.class).getPrimaryClip();
            if (c != null && c.getItemCount() > 0 && c.getItemAt(0).getText() != null) in.setText(c.getItemAt(0).getText());
        }), k.wrap(8));
        tools.addView(k.chip("清空", p.text2, p.muteSoft, 0, v -> in.setText("")), k.wrap(6));
        s.view(tools, 8);
        s.button("取消", UiKit.BTN_SECONDARY, null);
        TextView ok = s.button("加好友", UiKit.BTN_PRIMARY, null, false);
        ok.setOnClickListener(v -> {
            String t = in.getText().toString().trim();
            if (!t.contains("p2pcp://join/")) return;
            s.d.dismiss();
            onJoin.accept(t);
        });
        Consumer<String> check = t -> {
            boolean valid = t.contains("p2pcp://join/");
            if (t.trim().isEmpty()) {
                hint.setText("邀请码以 p2pcp://join/ 开头");
                hint.setTextColor(p.text3);
            } else if (valid) {
                hint.setText("✓ 识别到邀请码");
                hint.setTextColor(p.ok);
            } else {
                hint.setText("没找到 p2pcp://join/ 开头的邀请码");
                hint.setTextColor(p.bad);
            }
            ok.setAlpha(valid ? 1f : 0.5f);
        };
        in.addTextChangedListener(new Watcher(check));
        check.accept(prefill);
        return s.show();
    }

    // ---------------- 诊断 ----------------

    /** 失败详情：人话 + 原始错误 + 原因码，直达生成诊断报告 */
    static Dialog errorDetail(Activity a, ThemePalette p, String title, String action, String raw, String code, Runnable onReport) {
        Sheet s = new Sheet(a, p, title);
        UiKit k = s.k;
        if (action != null && !action.isEmpty()) s.message(action);
        TextView rawView = k.mono(raw.isEmpty() ? "（没有更多信息）" : raw, 12, p.text2);
        rawView.setTextIsSelectable(true);
        rawView.setPadding(k.dp(12), k.dp(10), k.dp(12), k.dp(10));
        rawView.setBackground(k.round(p.badSoft, 12, 0));
        s.view(rawView, 14);
        if (code != null && !code.isEmpty()) {
            LinearLayout r = k.row();
            r.addView(k.text("原因码", 12.5f, p.text3));
            r.addView(k.badge(code, p.text2, p.muteSoft), k.wrap(8));
            s.view(r, 12);
        }
        s.message("还是不行的话，生成诊断报告发给我。");
        s.button("知道了", UiKit.BTN_SECONDARY, null);
        s.button("生成诊断报告", UiKit.BTN_PRIMARY, onReport);
        return s.show();
    }

    static final class Watcher implements TextWatcher {
        final Consumer<String> f;

        Watcher(Consumer<String> f) {
            this.f = f;
        }

        @Override
        public void beforeTextChanged(CharSequence s, int st, int c, int a) {
        }

        @Override
        public void onTextChanged(CharSequence s, int st, int b, int c) {
        }

        @Override
        public void afterTextChanged(Editable s) {
            f.accept(s.toString());
        }
    }
}
