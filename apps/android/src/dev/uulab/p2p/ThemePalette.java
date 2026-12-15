package dev.uulab.p2p;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;

/**
 * 三态主题（跟随系统 / 浅色 / 深色）与两套调色板，色值与桌面端 reference/app_theme_tokens.css.html 同源。
 * 选择存在 SharedPreferences("p2p") 的 "theme"（0 跟随系统，1 浅色，2 深色）。
 */
final class ThemePalette {
    static final int MODE_SYSTEM = 0, MODE_LIGHT = 1, MODE_DARK = 2;
    static final String PREF = "p2p", KEY = "theme";

    final boolean dark;
    final int bg, surface, surface2, surface3, border, border2;
    final int text, text2, text3;
    final int accent, accentPressed, accentText, accentSoft, accentLine, onAccent;
    final int ok, okSoft, warn, warnSoft, bad, badSoft, badBtn, teal, tealSoft;
    final int muteSoft, track, overlay, ripple;

    private ThemePalette(boolean dark) {
        this.dark = dark;
        if (dark) {
            bg = 0xff101115; surface = 0xff17181d; surface2 = 0xff1e2026; surface3 = 0xff25272e;
            border = 0xff24262d; border2 = 0xff31343c;
            text = 0xffecedf0; text2 = 0xffa9acb6; text3 = 0xff8a8d98;
            accent = 0xff5267f2; accentPressed = 0xff6176ff; accentText = 0xff98a6ff;
            accentSoft = 0x266e80ff; accentLine = 0x73788aff; onAccent = 0xffffffff;
            ok = 0xff4ade80; okSoft = 0x1f4ade80; warn = 0xfffbbf24; warnSoft = 0x1ffbbf24;
            bad = 0xfff87171; badSoft = 0x1ff87171; badBtn = 0xffe5484d;
            teal = 0xff2dd4bf; tealSoft = 0x1f2dd4bf;
            muteSoft = 0x0fffffff; track = 0xff272a32; overlay = 0x9e040508; ripple = 0x1fffffff;
        } else {
            bg = 0xfffafafb; surface = 0xffffffff; surface2 = 0xfff4f4f6; surface3 = 0xffececf0;
            border = 0xffe5e5ea; border2 = 0xffd6d7dd;
            text = 0xff17181c; text2 = 0xff52555f; text3 = 0xff6c6f7b;
            accent = 0xff4a5cf0; accentPressed = 0xff3c4ee2; accentText = 0xff3a4bdc;
            accentSoft = 0x174a5cf0; accentLine = 0x614a5cf0; onAccent = 0xffffffff;
            ok = 0xff15803d; okSoft = 0x1a16a34a; warn = 0xffb45309; warnSoft = 0x1cd97706;
            bad = 0xffc81e1e; badSoft = 0x14dc2626; badBtn = 0xffdc2626;
            teal = 0xff0f766e; tealSoft = 0x1a0d9488;
            muteSoft = 0x0e0f1119; track = 0xffebebef; overlay = 0x52161820; ripple = 0x140f1119;
        }
    }

    static final ThemePalette LIGHT = new ThemePalette(false), DARK = new ThemePalette(true);

    static int mode(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(KEY, MODE_SYSTEM);
    }

    static void setMode(Context c, int m) {
        SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        sp.edit().putInt(KEY, m).apply();
    }

    static String modeLabel(int m) {
        return m == MODE_LIGHT ? "浅色" : m == MODE_DARK ? "深色" : "跟随系统";
    }

    static boolean systemDark(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    static ThemePalette resolve(Context c) {
        int m = mode(c);
        boolean d = m == MODE_DARK || (m == MODE_SYSTEM && systemDark(c));
        return d ? DARK : LIGHT;
    }

    /** setTheme 用的启动样式：跟随系统交给 values-night 去选 */
    static int styleRes(Context c) {
        int m = mode(c);
        return m == MODE_LIGHT ? R.style.AppTheme_Light : m == MODE_DARK ? R.style.AppTheme_Dark : R.style.AppTheme;
    }

    /** 窗口底色、状态栏 / 导航栏颜色与图标明暗：API 30+ 用 WindowInsetsController，29 回退 systemUiVisibility */
    static void applyWindow(Activity a, ThemePalette p) {
        Window w = a.getWindow();
        w.getDecorView().setBackgroundColor(p.bg);
        w.setStatusBarColor(p.bg);
        w.setNavigationBarColor(p.bg);
        applyBarIcons(w, !p.dark);
    }

    static void applyBarIcons(Window w, boolean lightBars) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ic = w.getInsetsController();
            if (ic != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ic.setSystemBarsAppearance(lightBars ? mask : 0, mask);
            }
        } else {
            applyBarIconsLegacy(w, lightBars);
        }
    }

    @SuppressWarnings("deprecation")
    private static void applyBarIconsLegacy(Window w, boolean lightBars) {
        View d = w.getDecorView();
        int f = d.getSystemUiVisibility();
        int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        d.setSystemUiVisibility(lightBars ? (f | mask) : (f & ~mask));
    }

    /** 好友头像的柔和底色：按名字哈希挑一种，深浅两套 */
    int avatarBg(String key) {
        int[] light = {0xffe0e4ff, 0xffd9f3ec, 0xfffde8cf, 0xfff3dcf5, 0xffdcefff, 0xffffe0e0};
        int[] dark = {0xff2a2f55, 0xff173b36, 0xff3d2e16, 0xff38233d, 0xff1a3248, 0xff40222a};
        int i = Math.floorMod(key == null ? 0 : key.hashCode(), light.length);
        return this.dark ? dark[i] : light[i];
    }

    int avatarFg(String key) {
        int[] light = {0xff3a4bdc, 0xff0f766e, 0xffb45309, 0xff8e3fa0, 0xff1d6fb8, 0xffc0303a};
        int[] dark = {0xff98a6ff, 0xff5eead4, 0xfffcd34d, 0xffe0a6ec, 0xff8cc8ff, 0xfffca5a5};
        int i = Math.floorMod(key == null ? 0 : key.hashCode(), light.length);
        return this.dark ? dark[i] : light[i];
    }
}
