package com.hirosi.fpbrowser;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Appearance system (v0.5.1): dark-mode preference (system/light/dark)
 * orthogonal to four colour themes, each with light + dark colour sets.
 * Pure Java so palette completeness is unit-testable on a desktop JVM.
 * Platform colours (Muse/Gemini/ChatGPT) intentionally live outside the
 * themes so they stay recognisable in every theme.
 */
public final class Appearance {
    public static final String MODE_SYSTEM = "system";
    public static final String MODE_LIGHT = "light";
    public static final String MODE_DARK = "dark";
    public static final String[] MODES = {MODE_SYSTEM, MODE_LIGHT, MODE_DARK};

    public static final String LANG_ZH = "zh";
    public static final String LANG_EN = "en";
    public static final String[] LANGS = {LANG_ZH, LANG_EN};

    private Appearance() {}

    public static String normalizeMode(String mode) {
        if (MODE_LIGHT.equals(mode) || MODE_DARK.equals(mode)) return mode;
        return MODE_SYSTEM;
    }

    public static String normalizeLang(String lang) {
        return LANG_EN.equals(lang) ? LANG_EN : LANG_ZH;
    }

    /** Resolve the effective night flag from preference + system state. */
    public static boolean resolveNight(String mode, boolean systemNight) {
        String m = normalizeMode(mode);
        if (MODE_DARK.equals(m)) return true;
        if (MODE_LIGHT.equals(m)) return false;
        return systemNight;
    }

    public static class Palette {
        public final String id;
        public final String nameZh;
        public final String nameEn;
        // brand gradient stops (same in light/dark: headers stay rich)
        public final int brand1, brand2, brand3;
        // accent for primary buttons / badges / icons / progress emphasis
        public final int accentLight, accentDark;
        // soft header gradient
        public final int soft1Light, soft2Light, soft1Dark, soft2Dark;
        // surfaces
        public final int bgLight, cardLight, textLight, mutedLight, borderLight;
        public final int bgDark, cardDark, textDark, mutedDark, borderDark;
        // group-card / tile fill inside sheets
        public final int tileLight, tileDark;

        Palette(String id, String nameZh, String nameEn,
                int brand1, int brand2, int brand3,
                int accentLight, int accentDark,
                int soft1Light, int soft2Light, int soft1Dark, int soft2Dark,
                int bgLight, int cardLight, int textLight, int mutedLight,
                int borderLight,
                int bgDark, int cardDark, int textDark, int mutedDark,
                int borderDark,
                int tileLight, int tileDark) {
            this.id = id; this.nameZh = nameZh; this.nameEn = nameEn;
            this.brand1 = brand1; this.brand2 = brand2; this.brand3 = brand3;
            this.accentLight = accentLight; this.accentDark = accentDark;
            this.soft1Light = soft1Light; this.soft2Light = soft2Light;
            this.soft1Dark = soft1Dark; this.soft2Dark = soft2Dark;
            this.bgLight = bgLight; this.cardLight = cardLight;
            this.textLight = textLight; this.mutedLight = mutedLight;
            this.borderLight = borderLight;
            this.bgDark = bgDark; this.cardDark = cardDark;
            this.textDark = textDark; this.mutedDark = mutedDark;
            this.borderDark = borderDark;
            this.tileLight = tileLight; this.tileDark = tileDark;
        }

        public String name(String lang) {
            return LANG_EN.equals(lang) ? nameEn : nameZh;
        }
        public int accent(boolean night) { return night ? accentDark : accentLight; }
        public int bg(boolean night) { return night ? bgDark : bgLight; }
        public int card(boolean night) { return night ? cardDark : cardLight; }
        public int text(boolean night) { return night ? textDark : textLight; }
        public int muted(boolean night) { return night ? mutedDark : mutedLight; }
        public int border(boolean night) { return night ? borderDark : borderLight; }
        public int tile(boolean night) { return night ? tileDark : tileLight; }
        public int soft1(boolean night) { return night ? soft1Dark : soft1Light; }
        public int soft2(boolean night) { return night ? soft2Dark : soft2Light; }

        /** All colour slots; used by tests to assert completeness. */
        public int[] allColors() {
            return new int[]{brand1, brand2, brand3, accentLight, accentDark,
                    soft1Light, soft2Light, soft1Dark, soft2Dark,
                    bgLight, cardLight, textLight, mutedLight, borderLight,
                    bgDark, cardDark, textDark, mutedDark, borderDark,
                    tileLight, tileDark};
        }
    }

    public static final String DEFAULT_THEME = "deep-space";

    private static final Map<String, Palette> THEMES = new LinkedHashMap<>();
    static {
        // 深空紫 Deep Space (default, v0.5.0 brand)
        THEMES.put("deep-space", new Palette(
                "deep-space", "深空紫", "Deep Space",
                0xFF2B1055, 0xFF6C5CE7, 0xFF3D5AFE,
                0xFF6C5CE7, 0xFF8B7CF0,
                0xFFEFEBFF, 0xFFE3F2FF, 0xFF241B4D, 0xFF171A2E,
                0xFFF4F4FA, 0xFFFFFFFF, 0xFF17191C, 0xFF6B7280, 0xFFE4E4F0,
                0xFF0E0F1A, 0xFF1A1C2B, 0xFFF2F3F5, 0xFF9AA3AF, 0xFF2C2F45,
                0xFFF7F7FB, 0xFF1B1E2A));
        // 墨黑金 Ink & Gold
        THEMES.put("ink-gold", new Palette(
                "ink-gold", "墨黑金", "Ink & Gold",
                0xFF14100A, 0xFF3A2E18, 0xFFB8860B,
                0xFF9A7418, 0xFFD4AF37,
                0xFFFBF3DF, 0xFFF5EAD0, 0xFF2A2113, 0xFF171310,
                0xFFF7F3EA, 0xFFFFFFFF, 0xFF1C1811, 0xFF7A6F5C, 0xFFE7DCC4,
                0xFF100E0A, 0xFF1D1A14, 0xFFF5EFE2, 0xFFA79B84, 0xFF38301F,
                0xFFFAF6EC, 0xFF211C13));
        // 海洋蓝 Ocean
        THEMES.put("ocean", new Palette(
                "ocean", "海洋蓝", "Ocean",
                0xFF032A4A, 0xFF0277BD, 0xFF00B4D8,
                0xFF0277BD, 0xFF38BDF8,
                0xFFE1F2FB, 0xFFD9F6F3, 0xFF0A2E44, 0xFF0B1C2A,
                0xFFF0F7FB, 0xFFFFFFFF, 0xFF10222E, 0xFF5F7A8A, 0xFFD3E6F0,
                0xFF07141F, 0xFF10222F, 0xFFEDF7FC, 0xFF93AEC0, 0xFF1F3A4D,
                0xFFF4FAFD, 0xFF122837));
        // 樱花粉 Sakura
        THEMES.put("sakura", new Palette(
                "sakura", "樱花粉", "Sakura",
                0xFF5B1030, 0xFFD6336C, 0xFFF06595,
                0xFFD6336C, 0xFFF783AC,
                0xFFFFE9F1, 0xFFFFF0E6, 0xFF3D1730, 0xFF24121E,
                0xFFFFF6F8, 0xFFFFFFFF, 0xFF2B1720, 0xFF8A6B76, 0xFFF3D9E2,
                0xFF1A0F16, 0xFF291A24, 0xFFFBF0F4, 0xFFB79AA6, 0xFF452A3A,
                0xFFFFF8FA, 0xFF2E1E2A));
    }

    public static Palette theme(String id) {
        Palette p = id == null ? null : THEMES.get(id);
        return p != null ? p : THEMES.get(DEFAULT_THEME);
    }

    public static String normalizeThemeId(String id) {
        return id != null && THEMES.containsKey(id) ? id : DEFAULT_THEME;
    }

    public static Palette[] themes() {
        return THEMES.values().toArray(new Palette[0]);
    }
}
