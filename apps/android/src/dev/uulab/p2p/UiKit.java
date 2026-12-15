package dev.uulab.p2p;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** 界面组件工厂：一律从当前调色板取色，切主题时整页按新调色板重建。 */
final class UiKit {
    static final int BTN_PRIMARY = 0, BTN_SECONDARY = 1, BTN_DANGER = 2, BTN_GHOST = 3, BTN_DANGER_SOFT = 4;

    final Context c;
    final ThemePalette p;
    final float density;

    UiKit(Context c, ThemePalette p) {
        this.c = c;
        this.p = p;
        this.density = c.getResources().getDisplayMetrics().density;
    }

    int dp(float v) {
        return Math.round(v * density);
    }

    // ---------------- 背景 ----------------

    GradientDrawable round(int fill, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(Math.max(1, dp(1)), strokeColor);
        return d;
    }

    /** 带涟漪的圆角背景：content 为背景，mask 限定涟漪范围 */
    Drawable ripple(Drawable content, int radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(p.ripple), content, round(0xffffffff, radiusDp, 0));
    }

    Drawable rippleRound(int fill, int radiusDp, int stroke) {
        return ripple(round(fill, radiusDp, stroke), radiusDp);
    }

    void clickable(View v, int radiusDp, View.OnClickListener l) {
        Drawable bg = v.getBackground();
        v.setBackground(ripple(bg != null ? bg : round(0x00000000, radiusDp, 0), radiusDp));
        v.setOnClickListener(l);
        v.setClickable(true);
        v.setFocusable(true);
    }

    // ---------------- 文字 ----------------

    TextView text(CharSequence s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    TextView bold(CharSequence s, float sp, int color) {
        TextView t = text(s, sp, color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    TextView mono(CharSequence s, float sp, int color) {
        TextView t = text(s, sp, color);
        t.setTypeface(Typeface.MONOSPACE);
        return t;
    }

    TextView single(TextView t) {
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    /** 小标签胶囊：fg 文字色，bg 底色 */
    TextView badge(CharSequence s, int fg, int bg) {
        TextView t = bold(s, 11.5f, fg);
        t.setSingleLine(true);
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
        t.setBackground(round(bg, 999, 0));
        return t;
    }

    TextView sectionLabel(String s) {
        TextView t = bold(s, 12.5f, p.text3);
        t.setLetterSpacing(0.04f);
        return t;
    }

    // ---------------- 布局 ----------------

    LinearLayout row() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    LinearLayout column() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout card() {
        LinearLayout l = column();
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        l.setBackground(round(p.surface, 16, p.border));
        return l;
    }

    LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    LinearLayout.LayoutParams matchWrap(int topDp) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-1, -2);
        l.topMargin = dp(topDp);
        return l;
    }

    LinearLayout.LayoutParams weight(int leftDp) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -2, 1);
        l.leftMargin = dp(leftDp);
        return l;
    }

    LinearLayout.LayoutParams wrap(int leftDp) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
        l.leftMargin = dp(leftDp);
        return l;
    }

    View space(int dpH) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(dpH)));
        return v;
    }

    View divider() {
        View v = new View(c);
        v.setBackgroundColor(p.border);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(1) / 2)));
        return v;
    }

    // ---------------- 按钮 ----------------

    /** 按钮：最小 48dp 触控高度 */
    TextView button(String s, int kind, View.OnClickListener l) {
        int fg, bg, stroke = 0;
        switch (kind) {
            case BTN_PRIMARY: fg = p.onAccent; bg = p.accent; break;
            case BTN_DANGER: fg = 0xffffffff; bg = p.badBtn; break;
            case BTN_DANGER_SOFT: fg = p.bad; bg = p.badSoft; break;
            case BTN_GHOST: fg = p.text2; bg = 0x00000000; break;
            default: fg = p.text; bg = p.surface2; stroke = p.border2; break;
        }
        TextView b = bold(s, 15, fg);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setBackground(rippleRound(bg, 12, stroke));
        b.setOnClickListener(l);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    /** 紧凑的文字按钮（卡片标题栏里用），仍保证 48dp 触控高度 */
    TextView chip(String s, int fg, int bg, int stroke, View.OnClickListener l) {
        TextView b = bold(s, 13, fg);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setMinHeight(dp(36));
        b.setBackground(rippleRound(bg, 10, stroke));
        b.setOnClickListener(l);
        return b;
    }

    /** 首字头像 */
    TextView avatar(String name, int sizeDp) {
        String s = name == null || name.trim().isEmpty() ? "?" : name.trim().substring(0, name.trim().offsetByCodePoints(0, 1)).toUpperCase();
        TextView t = bold(s, sizeDp * 0.42f, p.avatarFg(name));
        t.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(p.avatarBg(name));
        t.setBackground(d);
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return t;
    }

    /** 实心小圆点（状态指示） */
    View dot(int color, int sizeDp) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        v.setBackground(d);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return v;
    }

    /** 圆角进度条：轨道 + 裁剪填充 */
    ProgressBar progress() {
        ProgressBar bar = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(false);
        setProgressColor(bar, p.accent);
        return bar;
    }

    void setProgressColor(ProgressBar bar, int color) {
        GradientDrawable track = round(p.track, 999, 0);
        ClipDrawable fill = new ClipDrawable(round(color, 999, 0), Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{track, fill});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        int prog = bar.getProgress();
        bar.setProgressDrawable(ld);
        bar.setProgress(prog);
    }

    /** 主题化输入框 */
    EditText input(String hint) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setTextSize(15);
        e.setTextColor(p.text);
        e.setHintTextColor(p.text3);
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setBackground(round(p.surface2, 12, p.border2));
        e.setHighlightColor(p.accentSoft);
        GradientDrawable cursor = new GradientDrawable();
        cursor.setColor(p.accent);
        cursor.setSize(dp(2), dp(20));
        e.setTextCursorDrawable(cursor); // API 29
        e.setOnFocusChangeListener((v, has) -> v.setBackground(round(p.surface2, 12, has ? p.accentLine : p.border2)));
        return e;
    }

    // ---------------- 品牌图形 ----------------

    /** 与 apps/assets/appicon.svg 一致的品牌图标（256 单位画布，按边界缩放）：渐变圆角底 + 墙洞 + 节点 + 穿墙箭头 */
    static final class LogoDrawable extends Drawable {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path arrow = new Path();

        LogoDrawable() {
            arrow.moveTo(70, 128);
            arrow.lineTo(192, 128);
            arrow.moveTo(158, 92);
            arrow.lineTo(195, 128);
            arrow.lineTo(158, 164);
        }

        @Override
        public void draw(Canvas cv) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height()) / 256f;
            cv.save();
            cv.translate(b.left, b.top);
            cv.scale(s, s);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(24, 12, 232, 244, 0xff7067ff, 0xff2c8cf4, Shader.TileMode.CLAMP));
            cv.drawRoundRect(new RectF(0, 0, 256, 256), 58, 58, paint);
            paint.setShader(new LinearGradient(0, 0, 0, 141, 0x29ffffff, 0x00ffffff, Shader.TileMode.CLAMP));
            cv.drawRoundRect(new RectF(0, 0, 256, 256), 58, 58, paint);
            paint.setShader(null);
            paint.setColor(0x66ffffff);
            cv.drawRoundRect(new RectF(121, 36, 147, 98), 13, 13, paint);
            cv.drawRoundRect(new RectF(121, 158, 147, 220), 13, 13, paint);
            paint.setColor(0xffffffff);
            cv.drawCircle(70, 128, 25, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(27);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            cv.drawPath(arrow, paint);
            cv.restore();
        }

        @Override
        public void setAlpha(int a) {
            paint.setAlpha(a);
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            paint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    View logo(int sizeDp) {
        View v = new View(c);
        v.setBackground(new LogoDrawable());
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return v;
    }

    // ---------------- 格式化 ----------------

    static String size(long b) {
        if (b < 1000) return b + " B";
        if (b < 1000_000) return String.format("%.1f KB", b / 1e3);
        if (b < 1000_000_000L) return String.format("%.1f MB", b / 1e6);
        return String.format("%.2f GB", b / 1e9);
    }

    static String speed(double mbps) {
        return String.format("%.1f Mbps · %.2f MB/s", mbps, mbps / 8);
    }

    static String secs(double s) {
        if (s < 60) return String.format("%.1f 秒", s);
        return String.format("%d 分 %d 秒", (int) (s / 60), (int) (s % 60));
    }
}
