package com.gstar.recorder;

import android.content.Context;

/**
 * 界面主题管理：集中定义多套配色，避免主色散落在各个 View 里。
 * 切换主题后调用 Activity.recreate() 即可让所有自绘 View 用新配色重建。
 *
 * 每套主题字段（顺序见 C_* 常量）：
 *   primary / primaryLight / primaryDark / blob2 / blob3 / blob4
 *   bgStart / bgCenter / bgEnd / statusBar
 */
public final class ThemeManager {

    public static final String[] NAMES = {
            "支付宝蓝", "翡翠绿", "紫罗兰", "珊瑚红", "青碧", "曜石蓝"
    };

    // 每套 10 个颜色
    private static final int[][] T = {
            /* 0 支付宝蓝 */ {0xFF1677FF, 0xFFE8F2FF, 0xFF0958D9, 0x4D36CFC9, 0x4D8E7BFF, 0x40FF9BCB,
                              0xFFF9FCFF, 0xFFEEF5FF, 0xFFF8FAFF, 0xFFF7FAFF},
            /* 1 翡翠绿   */ {0xFF00B42A, 0xFFE8FFEF, 0xFF009A24, 0x4D36CFC9, 0x4D00B42A, 0x409EE8B0,
                              0xFFF6FEF8, 0xFFEBF9EF, 0xFFF7FCF9, 0xFFF5FCF7},
            /* 2 紫罗兰   */ {0xFF722ED1, 0xFFF0E8FF, 0xFF5B1FAF, 0x4D722ED1, 0x4D1677FF, 0x40B37AFF,
                              0xFFFBF8FF, 0xFFF2EBFF, 0xFFFAF7FF, 0xFFF9F5FF},
            /* 3 珊瑚红   */ {0xFFF53F3F, 0xFFFFECE8, 0xFFD32F2F, 0x4DF53F3F, 0x4DFF9BCB, 0x40FFB37A,
                              0xFFFFF9F8, 0xFFFFEFEC, 0xFFFFF8F6, 0xFFFFF7F5},
            /* 4 青碧     */ {0xFF14C9C9, 0xFFE3FAFA, 0xFF0FA3A3, 0x4D14C9C9, 0x4D1677FF, 0x4036CFC9,
                              0xFFF6FEFF, 0xFFEBFAFA, 0xFFF7FCFC, 0xFFF5FCFC},
            /* 5 曜石蓝   */ {0xFF1D2129, 0xFFE5E6EB, 0xFF000000, 0x4D1D2129, 0x4D4E5969, 0x4086909C,
                              0xFFFBFBFC, 0xFFF2F3F5, 0xFFFAFAFB, 0xFFF7F8FA},
    };

    private static final int C_PRIMARY = 0, C_PRIMARY_LIGHT = 1, C_PRIMARY_DARK = 2,
            C_BLOB2 = 3, C_BLOB3 = 4, C_BLOB4 = 5,
            C_BG_START = 6, C_BG_CENTER = 7, C_BG_END = 8, C_STATUS = 9;

    private static volatile int current = -1;

    private ThemeManager() {}

    /** 在 Application/Activity 启动时调用一次，从偏好加载当前主题索引。 */
    public static void init(Context c) {
        if (current < 0) {
            current = Prefs.getTheme(c);
            if (current < 0 || current >= T.length) current = 0;
        }
    }

    public static int index() { return current < 0 ? 0 : current; }
    public static int count() { return T.length; }
    public static String name() { return NAMES[index()]; }

    /** 切换主题（仅保存，调用方负责 recreate()）。 */
    public static void set(Context c, int i) {
        if (i < 0 || i >= T.length) i = 0;
        current = i;
        Prefs.setTheme(c, i);
    }

    private static int[] row() { return T[index()]; }

    public static int primary() { return row()[C_PRIMARY]; }
    public static int primaryLight() { return row()[C_PRIMARY_LIGHT]; }
    public static int primaryDark() { return row()[C_PRIMARY_DARK]; }
    public static int statusBar() { return row()[C_STATUS]; }
    public static int bgStart() { return row()[C_BG_START]; }
    public static int bgCenter() { return row()[C_BG_CENTER]; }
    public static int bgEnd() { return row()[C_BG_END]; }

    /** 液态玻璃背景 4 个光斑颜色：主色 + 主题辅色。 */
    public static int[] blobs() {
        int[] r = row();
        return new int[]{
                (0x00FFFFFF & r[C_PRIMARY]) | 0x66000000,
                r[C_BLOB2], r[C_BLOB3], r[C_BLOB4]
        };
    }

    /** 录制按钮旋转光环 5 个渐变色。 */
    public static int[] sweep() {
        return new int[]{
                primary(), lighten(primary(), 0.35f), lighten(primary(), 0.62f),
                lighten(primary(), 0.45f), primary()
        };
    }

    /** 录制按钮核心渐变的起始色（未录制态）。 */
    public static int coreLight() { return lighten(primary(), 0.25f); }

    private static int lighten(int color, float f) {
        int a = (color >>> 24) & 0xFF;
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        r = Math.round(r + (255 - r) * f);
        g = Math.round(g + (255 - g) * f);
        b = Math.round(b + (255 - b) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
