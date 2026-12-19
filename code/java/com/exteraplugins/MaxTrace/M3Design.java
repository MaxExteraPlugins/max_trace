package com.exteraplugins.MaxTrace;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;

import java.lang.reflect.Method;

/**
 * Pure Material Design 3 (Material You) design system for MaxTrace.
 * Enforces M3 semantic tokens, 5-tier surfaceContainer hierarchy, dynamic color (Android 12+),
 * zero-elevation cards, capsule controls, MaterialSwitch widget, and clean M3 typography.
 */
public final class M3Design {

    private static volatile boolean sThemeMethodChecked = false;
    private static volatile Method sThemeIsDarkMethod = null;

    private M3Design() {}

    public static int dp(Context ctx, float dp) {
        if (ctx != null) {
            return Math.round(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics()));
        }
        return AndroidUtilities.dp(dp);
    }

    public static int withAlpha(int color, int alpha0to255) {
        return (color & 0x00FFFFFF) | ((alpha0to255 & 0xFF) << 24);
    }

    public static boolean isDarkTheme(Context ctx) {
        if (!sThemeMethodChecked) {
            sThemeMethodChecked = true;
            try {
                Method m = Theme.class.getMethod("isCurrentThemeDark");
                m.setAccessible(true);
                sThemeIsDarkMethod = m;
            } catch (Throwable ignored) {}
        }
        Method m = sThemeIsDarkMethod;
        if (m != null) {
            try {
                Object res = m.invoke(null);
                if (res instanceof Boolean) {
                    return ((Boolean) res).booleanValue();
                }
            } catch (Throwable ignored) {}
        }
        if (ctx != null) {
            try {
                int mask = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                return mask == Configuration.UI_MODE_NIGHT_YES;
            } catch (Throwable ignored) {}
        }
        return true;
    }

    public static final class Palette {
        public final boolean dark;

        // 5 tonal surface levels (depth without shadows)
        public final int surface;
        public final int surfaceContainerLow;
        public final int surfaceContainer;
        public final int surfaceContainerHigh;
        public final int surfaceContainerHighest;

        // Key roles
        public final int primary;
        public final int onPrimary;
        public final int primaryContainer;
        public final int onPrimaryContainer;

        public final int secondary;
        public final int secondaryContainer;
        public final int onSecondaryContainer;

        public final int tertiary;
        public final int tertiaryContainer;
        public final int onTertiaryContainer;

        public final int error;
        public final int onError;
        public final int errorContainer;
        public final int onErrorContainer;

        public final int onSurface;
        public final int onSurfaceVariant;
        public final int outline;
        public final int outlineVariant;

        // Harmonized diagnostic semantic tokens
        public final int okFg;
        public final int okBg;
        public final int warnFg;
        public final int warnBg;
        public final int alarmFg;
        public final int alarmBg;
        public final int infoFg;
        public final int infoBg;

        private static int sysColor(Context ctx, String name, int fallback) {
            if (ctx != null && Build.VERSION.SDK_INT >= 31) {
                try {
                    int id = ctx.getResources().getIdentifier(name, "color", "android");
                    if (id != 0) {
                        return ctx.getColor(id);
                    }
                } catch (Throwable ignored) {}
            }
            return fallback;
        }

        private static int blend(int c1, int c2, float ratio) {
            float inv = 1.0f - ratio;
            int r = (int) (Color.red(c1) * inv + Color.red(c2) * ratio);
            int g = (int) (Color.green(c1) * inv + Color.green(c2) * ratio);
            int b = (int) (Color.blue(c1) * inv + Color.blue(c2) * ratio);
            return Color.rgb(
                    Math.min(255, Math.max(0, r)),
                    Math.min(255, Math.max(0, g)),
                    Math.min(255, Math.max(0, b)));
        }

        public static Palette resolve(Context ctx) {
            return new Palette(ctx, isDarkTheme(ctx));
        }

        private Palette(Context ctx, boolean dark) {
            this.dark = dark;
            if (dark) {
                int n900 = sysColor(ctx, "system_neutral1_900", 0xFF1A1C22);
                int n800 = sysColor(ctx, "system_neutral1_800", 0xFF2D3038);
                int n1000 = sysColor(ctx, "system_neutral1_1000", 0xFF0E1015);
                int n100 = sysColor(ctx, "system_neutral1_100", 0xFFE3E4EC);
                int nv200 = sysColor(ctx, "system_neutral2_200", 0xFFC5C7D2);
                int nv400 = sysColor(ctx, "system_neutral2_400", 0xFF8F919C);
                int nv700 = sysColor(ctx, "system_neutral2_700", 0xFF444750);

                this.surface = blend(n900, n1000, 0.58f);
                this.surfaceContainerLow = blend(n900, n1000, 0.25f);
                this.surfaceContainer = n900;
                this.surfaceContainerHigh = blend(n900, n800, 0.45f);
                this.surfaceContainerHighest = blend(n900, n800, 0.85f);

                this.primary = sysColor(ctx, "system_accent1_200", 0xFFAFC6FF);
                this.onPrimary = sysColor(ctx, "system_accent1_800", 0xFF002E6E);
                this.primaryContainer = sysColor(ctx, "system_accent1_700", 0xFF2A4582);
                this.onPrimaryContainer = sysColor(ctx, "system_accent1_100", 0xFFD9E2FF);

                this.secondary = sysColor(ctx, "system_accent2_200", 0xFFBFC6DC);
                this.secondaryContainer = sysColor(ctx, "system_accent2_700", 0xFF3F4759);
                this.onSecondaryContainer = sysColor(ctx, "system_accent2_100", 0xFFDBE2F9);

                this.tertiary = sysColor(ctx, "system_accent3_200", 0xFFDFBBE0);
                this.tertiaryContainer = sysColor(ctx, "system_accent3_700", 0xFF583E5B);
                this.onTertiaryContainer = sysColor(ctx, "system_accent3_100", 0xFFFBD7FC);

                this.error = 0xFFFFB4AB;
                this.onError = 0xFF690005;
                this.errorContainer = 0xFF93000A;
                this.onErrorContainer = 0xFFFFDAD6;

                this.onSurface = n100;
                this.onSurfaceVariant = nv200;
                this.outline = nv400;
                this.outlineVariant = nv700;

                this.okFg = 0xFF6EE7AC;
                this.okBg = withAlpha(0xFF34D399, 0x2B);
                this.warnFg = 0xFFFFBE64;
                this.warnBg = withAlpha(0xFFFF9F1C, 0x2E);
                this.alarmFg = 0xFFFF897D;
                this.alarmBg = withAlpha(this.errorContainer, 0x99);
                this.infoFg = this.primary;
                this.infoBg = withAlpha(this.primary, 0x28);
            } else {
                int n10 = sysColor(ctx, "system_neutral1_10", 0xFFFAF9FE);
                int n50 = sysColor(ctx, "system_neutral1_50", 0xFFEFEFF6);
                int n100 = sysColor(ctx, "system_neutral1_100", 0xFFE3E4EC);
                int n900 = sysColor(ctx, "system_neutral1_900", 0xFF1A1B21);
                int nv700 = sysColor(ctx, "system_neutral2_700", 0xFF45464F);
                int nv500 = sysColor(ctx, "system_neutral2_500", 0xFF757780);
                int nv200 = sysColor(ctx, "system_neutral2_200", 0xFFC5C6D0);

                this.surface = blend(n10, n50, 0.25f);
                this.surfaceContainerLow = blend(n10, n50, 0.58f);
                this.surfaceContainer = n50;
                this.surfaceContainerHigh = blend(n50, n100, 0.50f);
                this.surfaceContainerHighest = n100;

                this.primary = sysColor(ctx, "system_accent1_600", 0xFF3D5BA9);
                this.onPrimary = sysColor(ctx, "system_neutral1_10", 0xFFFAF9FE);
                this.primaryContainer = sysColor(ctx, "system_accent1_100", 0xFFD9E2FF);
                this.onPrimaryContainer = sysColor(ctx, "system_accent1_900", 0xFF001946);

                this.secondary = sysColor(ctx, "system_accent2_600", 0xFF565E71);
                this.secondaryContainer = sysColor(ctx, "system_accent2_100", 0xFFDBE2F9);
                this.onSecondaryContainer = sysColor(ctx, "system_accent2_900", 0xFF131C2B);

                this.tertiary = sysColor(ctx, "system_accent3_600", 0xFF715574);
                this.tertiaryContainer = sysColor(ctx, "system_accent3_100", 0xFFFBD7FC);
                this.onTertiaryContainer = sysColor(ctx, "system_accent3_900", 0xFF29132D);

                this.error = 0xFFBA1A1A;
                this.onError = sysColor(ctx, "system_neutral1_10", 0xFFFAF9FE);
                this.errorContainer = 0xFFFFDAD6;
                this.onErrorContainer = 0xFF410002;

                this.onSurface = n900;
                this.onSurfaceVariant = nv700;
                this.outline = nv500;
                this.outlineVariant = nv200;

                this.okFg = 0xFF147A4B;
                this.okBg = withAlpha(0xFF10B981, 0x20);
                this.warnFg = 0xFFB85D00;
                this.warnBg = withAlpha(0xFFED6C02, 0x22);
                this.alarmFg = this.error;
                this.alarmBg = withAlpha(this.errorContainer, 0xD0);
                this.infoFg = this.primary;
                this.infoBg = withAlpha(this.primary, 0x1E);
            }
        }
    }

    // ------------------------------------------------------------------
    // M3 Shapes & Ripples (Elevation = 0dp)
    // ------------------------------------------------------------------

    public static GradientDrawable shape(Context ctx, int bgColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = dp(ctx, topRadiusDp);
        float bR = dp(ctx, bottomRadiusDp);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadii(new float[]{tR, tR, tR, tR, bR, bR, bR, bR});
        if (strokeColor != 0) {
            gd.setStroke(dp(ctx, 1), strokeColor);
        }
        return gd;
    }

    public static Drawable ripple(Context ctx, int bgColor, int rippleBaseColor,
                                  float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = dp(ctx, topRadiusDp);
        float bR = dp(ctx, bottomRadiusDp);
        float[] radii = new float[]{tR, tR, tR, tR, bR, bR, bR, bR};

        GradientDrawable content = new GradientDrawable();
        content.setColor(bgColor);
        content.setCornerRadii(radii);
        if (strokeColor != 0) {
            content.setStroke(dp(ctx, 1), strokeColor);
        }

        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFF1E2025);
        mask.setCornerRadii(radii);

        return new RippleDrawable(ColorStateList.valueOf(withAlpha(rippleBaseColor, 0x24)), content, mask);
    }

    public static float groupTopRadius(int index) {
        return index == 0 ? 22f : 5f;
    }

    public static float groupBottomRadius(int index, int count) {
        return index == count - 1 ? 22f : 5f;
    }

    public static int groupBottomMarginDp(int index, int count) {
        return index == count - 1 ? 10 : 2;
    }

    // ------------------------------------------------------------------
    // Clean M3 Typography Factories
    // ------------------------------------------------------------------

    public static TextView headlineSmall(Context ctx, Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(pal.onSurface);
        return tv;
    }

    public static TextView sectionHeader(Context ctx, Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(pal.primary);
        tv.setPadding(dp(ctx, 4), dp(ctx, 14), dp(ctx, 4), dp(ctx, 8));
        return tv;
    }

    public static TextView titleMedium(Context ctx, Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(pal.onSurface);
        return tv;
    }

    public static TextView bodyMedium(Context ctx, Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        tv.setTextColor(pal.onSurfaceVariant);
        tv.setLineSpacing(dp(ctx, 2), 1.0f);
        return tv;
    }

    public static TextView labelMedium(Context ctx, Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        tv.setTextColor(pal.outline);
        return tv;
    }

    public static TextView pillBadge(Context ctx, String text, int fgColor, int bgColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setAllCaps(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(fgColor);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setBackground(shape(ctx, bgColor, 999f, 999f, 0));
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        return tv;
    }

    public static TextView pillButton(Context ctx, String text, int bgColor, int fgColor, int strokeColor, View.OnClickListener onClick) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setTextColor(fgColor);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setMinHeight(dp(ctx, 40));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setElevation(0f);
        btn.setBackground(ripple(ctx, bgColor, fgColor, 999f, 999f, strokeColor));
        btn.setPadding(dp(ctx, 16), dp(ctx, 9), dp(ctx, 16), dp(ctx, 9));
        btn.setOnClickListener(onClick);
        return btn;
    }

    public static TextView filterChip(Context ctx, Palette pal, String text, boolean selected, View.OnClickListener onClick) {
        TextView chip = new TextView(ctx);
        chip.setText(text);
        chip.setAllCaps(false);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        chip.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        chip.setTextColor(selected ? pal.onSecondaryContainer : pal.onSurfaceVariant);
        int bg = selected ? pal.secondaryContainer : pal.surfaceContainerLow;
        int stroke = selected ? 0 : pal.outlineVariant;
        int rip = selected ? pal.onSecondaryContainer : pal.onSurface;
        chip.setBackground(ripple(ctx, bg, rip, 999f, 999f, stroke));
        chip.setMinHeight(dp(ctx, 36));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(ctx, 16), dp(ctx, 7), dp(ctx, 16), dp(ctx, 7));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setOnClickListener(onClick);
        return chip;
    }

    public static LinearLayout metricTile(Context ctx, Palette pal, String label, String value, int valueColor, String sub) {
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(shape(ctx, pal.surfaceContainer, 20f, 20f, 0));
        tile.setElevation(0f);
        tile.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));

        TextView lblTv = new TextView(ctx);
        lblTv.setText(label);
        lblTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        lblTv.setTextColor(pal.onSurfaceVariant);
        lblTv.setSingleLine(true);
        lblTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(lblTv);

        TextView valTv = new TextView(ctx);
        valTv.setText(value);
        valTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f);
        valTv.setTypeface(Typeface.DEFAULT_BOLD);
        valTv.setTextColor(valueColor);
        valTv.setSingleLine(true);
        valTv.setEllipsize(TextUtils.TruncateAt.END);
        valTv.setPadding(0, dp(ctx, 3), 0, dp(ctx, 2));
        tile.addView(valTv);

        TextView subTv = new TextView(ctx);
        subTv.setText(sub);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        subTv.setTextColor(pal.onSurfaceVariant);
        subTv.setMaxLines(2);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(subTv);

        return tile;
    }

    public static View emptyCard(Context ctx, Palette pal, String badgeText, String titleText, String subText) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(shape(ctx, pal.surfaceContainer, 24f, 24f, 0));
        card.setElevation(0f);
        card.setPadding(dp(ctx, 24), dp(ctx, 24), dp(ctx, 24), dp(ctx, 24));

        TextView badge = pillBadge(ctx, badgeText, pal.okFg, pal.okBg);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.bottomMargin = dp(ctx, 10);
        card.addView(badge, bLp);

        TextView title = titleMedium(ctx, pal, titleText);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(ctx, 6);
        card.addView(title, tLp);

        TextView sub = bodyMedium(ctx, pal, subText);
        sub.setGravity(Gravity.CENTER);
        card.addView(sub);
        return card;
    }

    public static View monospaceInset(Context ctx, Palette pal, String codeText) {
        TextView tv = new TextView(ctx);
        tv.setText(codeText);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(pal.onSurface);
        tv.setTextIsSelectable(true);
        tv.setBackground(shape(ctx, pal.surfaceContainerLow, 14f, 14f, pal.outlineVariant));
        tv.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        tv.setLineSpacing(dp(ctx, 2f), 1.0f);
        return tv;
    }

    /**
     * Custom Material Design 3 Switch (52x32dp pill track + animated scaling thumb).
     */
    public static final class MaterialSwitchView extends View {
        private boolean checked;
        private float animProgress;
        private final Palette pal;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private ValueAnimator animator;

        public MaterialSwitchView(Context ctx, Palette pal, boolean initialChecked) {
            super(ctx);
            this.pal = pal;
            this.checked = initialChecked;
            this.animProgress = initialChecked ? 1f : 0f;
        }

        public boolean isChecked() {
            return checked;
        }

        public void setChecked(boolean newChecked, boolean animate) {
            if (this.checked == newChecked) return;
            this.checked = newChecked;
            if (animator != null) {
                animator.cancel();
            }
            if (!animate) {
                animProgress = newChecked ? 1f : 0f;
                invalidate();
                return;
            }
            animator = ValueAnimator.ofFloat(animProgress, newChecked ? 1f : 0f);
            animator.setDuration(180);
            animator.setInterpolator(new DecelerateInterpolator());
            animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    animProgress = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            animator.start();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(dp(getContext(), 52), dp(getContext(), 32));
        }

        private int lerpColor(int c1, int c2, float t) {
            int a = Math.round(Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * t);
            int r = Math.round(Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t);
            int g = Math.round(Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t);
            int b = Math.round(Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t);
            return Color.argb(a, r, g, b);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            Context ctx = getContext();
            float w = getWidth();
            float h = getHeight();
            float radius = h / 2f;

            // Track
            int trackOff = pal.surfaceContainerHighest;
            int trackOn = pal.primary;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(lerpColor(trackOff, trackOn, animProgress));
            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, radius, radius, paint);

            // Track outline when unchecked
            if (animProgress < 0.99f) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(ctx, 2));
                paint.setColor(withAlpha(pal.outline, Math.round(255 * (1f - animProgress))));
                float halfStroke = dp(ctx, 1);
                rect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke);
                canvas.drawRoundRect(rect, radius, radius, paint);
            }

            // Thumb (16dp off -> 24dp on)
            float thumbR = dp(ctx, 8f + 4f * animProgress);
            float startCx = dp(ctx, 16);
            float endCx = w - dp(ctx, 16);
            float cx = startCx + (endCx - startCx) * animProgress;
            float cy = h / 2f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(lerpColor(pal.outline, pal.onPrimary, animProgress));
            canvas.drawCircle(cx, cy, thumbR, paint);

            // Small checkmark inside active thumb
            if (animProgress > 0.55f) {
                float alpha = (animProgress - 0.55f) / 0.45f;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(ctx, 2));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(withAlpha(pal.primary, Math.round(255 * alpha)));
                Path p = new Path();
                p.moveTo(cx - dp(ctx, 4.5f), cy + dp(ctx, 0.3f));
                p.lineTo(cx - dp(ctx, 1.3f), cy + dp(ctx, 3.5f));
                p.lineTo(cx + dp(ctx, 4.5f), cy - dp(ctx, 3.0f));
                canvas.drawPath(p, paint);
            }
        }
    }

    /**
     * Programmatic crisp 24dp Material Symbols vector Drawables (no external font or emojis needed).
     */
    public static final int ICON_OVERVIEW = 1;
    public static final int ICON_INCIDENTS = 2;
    public static final int ICON_LOAD = 3;
    public static final int ICON_MEMORY = 4;
    public static final int ICON_SETTINGS = 5;
    public static final int ICON_SHARE = 6;
    public static final int ICON_REFRESH = 7;

    public static Drawable createM3VectorIcon(final Context ctx, final int kind, final int color) {
        return new Drawable() {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG);
            private int tintColor = color;

            {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                fillP.setStyle(Paint.Style.FILL);
            }

            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                int size = Math.min(b.width(), b.height());
                if (size <= 0) size = dp(ctx, 24);
                float s = size / 24f;
                p.setColor(tintColor);
                p.setStrokeWidth(2.0f * s);
                fillP.setColor(tintColor);

                canvas.save();
                canvas.translate(b.left + (b.width() - size) / 2f, b.top + (b.height() - size) / 2f);

                if (kind == ICON_OVERVIEW) {
                    // Dashboard 4 rounded tiles
                    canvas.drawRoundRect(3 * s, 3 * s, 10.5f * s, 12.5f * s, 2.2f * s, 2.2f * s, p);
                    canvas.drawRoundRect(13.5f * s, 3 * s, 21 * s, 9.5f * s, 2.2f * s, 2.2f * s, p);
                    canvas.drawRoundRect(13.5f * s, 12.5f * s, 21 * s, 21 * s, 2.2f * s, 2.2f * s, p);
                    canvas.drawRoundRect(3 * s, 15.5f * s, 10.5f * s, 21 * s, 2.2f * s, 2.2f * s, p);
                } else if (kind == ICON_INCIDENTS) {
                    // Bug / Report Shield / Alert hexagon
                    Path path = new Path();
                    path.moveTo(12 * s, 2.8f * s);
                    path.lineTo(20.2f * s, 7.2f * s);
                    path.lineTo(20.2f * s, 16.8f * s);
                    path.lineTo(12 * s, 21.2f * s);
                    path.lineTo(3.8f * s, 16.8f * s);
                    path.lineTo(3.8f * s, 7.2f * s);
                    path.close();
                    canvas.drawPath(path, p);
                    canvas.drawLine(12 * s, 7.5f * s, 12 * s, 13.5f * s, p);
                    canvas.drawCircle(12 * s, 16.8f * s, 1.1f * s, fillP);
                } else if (kind == ICON_LOAD) {
                    // Speedometer / Activity pulse wave
                    Path path = new Path();
                    path.moveTo(2.5f * s, 12.5f * s);
                    path.lineTo(6.5f * s, 12.5f * s);
                    path.lineTo(9.5f * s, 5.5f * s);
                    path.lineTo(14.0f * s, 18.5f * s);
                    path.lineTo(17.5f * s, 10.5f * s);
                    path.lineTo(21.5f * s, 10.5f * s);
                    canvas.drawPath(path, p);
                } else if (kind == ICON_MEMORY) {
                    // Memory chip
                    canvas.drawRoundRect(6 * s, 6 * s, 18 * s, 18 * s, 2.4f * s, 2.4f * s, p);
                    canvas.drawRoundRect(9.5f * s, 9.5f * s, 14.5f * s, 14.5f * s, 1.0f * s, 1.0f * s, p);
                    canvas.drawLine(9 * s, 3 * s, 9 * s, 6 * s, p);
                    canvas.drawLine(15 * s, 3 * s, 15 * s, 6 * s, p);
                    canvas.drawLine(9 * s, 18 * s, 9 * s, 21 * s, p);
                    canvas.drawLine(15 * s, 18 * s, 15 * s, 21 * s, p);
                    canvas.drawLine(3 * s, 9 * s, 6 * s, 9 * s, p);
                    canvas.drawLine(3 * s, 15 * s, 6 * s, 15 * s, p);
                    canvas.drawLine(18 * s, 9 * s, 21 * s, 9 * s, p);
                    canvas.drawLine(18 * s, 15 * s, 21 * s, 15 * s, p);
                } else if (kind == ICON_SETTINGS) {
                    // Tuners / Sliders
                    canvas.drawLine(4 * s, 7 * s, 20 * s, 7 * s, p);
                    canvas.drawLine(4 * s, 17 * s, 20 * s, 17 * s, p);
                    canvas.drawCircle(9 * s, 7 * s, 2.2f * s, fillP);
                    canvas.drawCircle(15 * s, 17 * s, 2.2f * s, fillP);
                } else if (kind == ICON_REFRESH) {
                    RectF arc = new RectF(4.5f * s, 4.5f * s, 19.5f * s, 19.5f * s);
                    canvas.drawArc(arc, -40, 290, false, p);
                    Path arrow = new Path();
                    arrow.moveTo(19.5f * s, 5 * s);
                    arrow.lineTo(19.5f * s, 9.8f * s);
                    arrow.lineTo(14.8f * s, 9.8f * s);
                    canvas.drawPath(arrow, p);
                } else if (kind == ICON_SHARE) {
                    Path box = new Path();
                    box.moveTo(12 * s, 15 * s);
                    box.lineTo(12 * s, 4 * s);
                    box.moveTo(8 * s, 8 * s);
                    box.lineTo(12 * s, 4 * s);
                    box.lineTo(16 * s, 8 * s);
                    box.moveTo(5 * s, 13 * s);
                    box.lineTo(5 * s, 19.5f * s);
                    box.lineTo(19 * s, 19.5f * s);
                    box.lineTo(19 * s, 13 * s);
                    canvas.drawPath(box, p);
                }
                canvas.restore();
            }

            @Override
            public void setAlpha(int alpha) {
                p.setAlpha(alpha);
                fillP.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(ColorFilter colorFilter) {
                if (colorFilter instanceof PorterDuffColorFilter) {
                    p.setColorFilter(colorFilter);
                    fillP.setColorFilter(colorFilter);
                }
            }

            @Override
            public int getOpacity() {
                return PixelFormat.TRANSLUCENT;
            }

            @Override
            public int getIntrinsicWidth() {
                return dp(ctx, 24);
            }

            @Override
            public int getIntrinsicHeight() {
                return dp(ctx, 24);
            }
        };
    }

    public static ImageView iconView(Context ctx, int kind, int tintColor, float sizeDp) {
        ImageView iv = new ImageView(ctx);
        iv.setImageDrawable(createM3VectorIcon(ctx, kind, tintColor));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int px = dp(ctx, sizeDp);
        iv.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        return iv;
    }

    public static final class MaxHeightScrollView extends ScrollView {
        private final int maxHeightPx;

        public MaxHeightScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, maxSpec);
        }
    }

    public static AlertDialog showDialog(Activity act, View contentView) {
        AlertDialog dialog = new AlertDialog.Builder(act).setView(contentView).create();
        dialog.show();
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setDimAmount(0.45f);
            DisplayMetrics dm = act.getResources().getDisplayMetrics();
            int maxW = Math.min(dm.widthPixels - dp(act, 28), dp(act, 480));
            win.setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return dialog;
    }

    public static void triggerHaptic(View v) {
        if (v != null) {
            try {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            } catch (Throwable ignored) {}
        }
    }
}
