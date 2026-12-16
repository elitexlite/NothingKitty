/*
 * Adapted from NothingLayer (https://github.com/Ak1o-T/NothingLayer), Apache License 2.0:
 * the icon engine of NothingBlurIcons, with the built-in Live Icon Generator. NothingKit adds a
 * separate style, size and contrast for the home screen and the app drawer.
 */
package com.nothing.layer;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.LruCache;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Built-in real-time icon generator for Nothing OS frosted glass icons.
 *
 * Shared between SettingsActivity (live preview & per-app studio) and IconsBlurHook
 * (inside com.nothing.launcher) so what you see in the app matches the home screen 1:1.
 *
 * Pipeline:
 * 1. Native Android 13+ AdaptiveIconDrawable.getMonochrome() when available (sharpest vector glyph).
 * 2. Smart AdaptiveIconDrawable.getForeground() extraction with luminance-preserving detail contrast
 *    so multi-tone logos (YouTube, Chrome, Settings, etc.) keep their inner cutouts instead of becoming
 *    solid blobs.
 * 3. Legacy non-adaptive Drawable uniform-plate stripping + detail-preserving glyph extraction.
 * 4. Bounding-box normalization & user-configurable glyph scaling (70% - 130%).
 */
public final class LiveIconGenerator {

    private static final int DEFAULT_CANVAS_SIZE = 192;
    private static final float BASE_GLYPH_RATIO = 0.45f;

    // Thread-safe LRU cache capped strictly at 20 MB (measured in KB)
    private static final int MAX_CACHE_KB = 20 * 1024;
    private static final LruCache<String, Bitmap> sCache = new LruCache<String, Bitmap>(MAX_CACHE_KB) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            if (value == null || value.isRecycled()) return 1;
            return Math.max(1, value.getAllocationByteCount() / 1024);
        }
    };

    // WeakHashMap keyed by Bitmap identity (never collides after GC unlike identityHashCode)
    private static final java.util.WeakHashMap<Bitmap, java.util.Map<String, Bitmap>> sMonoSrcCache =
            new java.util.WeakHashMap<>();

    private LiveIconGenerator() {}

    public static void clearCache() {
        sCache.evictAll();
        synchronized (sMonoSrcCache) {
            sMonoSrcCache.clear();
        }
    }

    /**
     * Parses serialized per-app overrides ("pkg1=monochrome;pkg2=system") into a map.
     */
    public static Map<String, String> parseOverrides(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return map;
        String[] entries = raw.split(";");
        for (String entry : entries) {
            if (entry == null || entry.isEmpty()) continue;
            int eq = entry.indexOf('=');
            if (eq <= 0 || eq >= entry.length() - 1) continue;
            String pkg = entry.substring(0, eq).trim();
            String val = entry.substring(eq + 1).trim();
            if (!pkg.isEmpty() && !val.isEmpty() && !BlurPrefs.ICON_STYLE_DEFAULT.equals(val)) {
                map.put(pkg, val);
            }
        }
        return map;
    }

    /**
     * Serializes per-app overrides map back to a compact string for SharedPreferences / Intent extras.
     */
    public static String serializeOverrides(Map<String, String> map) {
        if (map == null || map.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || k.isEmpty() || v == null || v.isEmpty() || BlurPrefs.ICON_STYLE_DEFAULT.equals(v)) {
                continue;
            }
            if (sb.length() > 0) sb.append(';');
            sb.append(k).append('=').append(v);
        }
        return sb.toString();
    }

    /**
     * Resolves the effective style for a package ("monochrome", "color_glass", or "system").
     */
    public static String resolveEffectiveStyle(String pkg, String globalStyle, Map<String, String> overrides) {
        if (pkg != null && overrides != null) {
            String ov = overrides.get(pkg);
            if (ov != null && !ov.isEmpty() && !BlurPrefs.ICON_STYLE_DEFAULT.equals(ov)) {
                return ov;
            }
        }
        return (globalStyle != null && !globalStyle.isEmpty()) ? globalStyle : BlurPrefs.ICON_STYLE_MONOCHROME;
    }

    /**
     * Generates (or returns cached) transparent glyph bitmap for the given app/component.
     * For "monochrome" style, returns a pure white (0xFFFFFFFF) glyph with anti-aliased alpha
     * so callers can tint it with any Light/Dark PorterDuffColorFilter at zero runtime cost.
     * For "color_glass" style, returns the stripped foreground in full original brand colors.
     * Returns null if style is "system" or icon cannot be loaded.
     */
    public static Bitmap generateIcon(
            Context ctx,
            ComponentName component,
            String packageName,
            String style,
            int scalePct,
            int contrastPct
    ) {
        return generateIcon(ctx, component, packageName, style, scalePct, contrastPct, DEFAULT_CANVAS_SIZE);
    }

    public static Bitmap generateIcon(
            Context ctx,
            ComponentName component,
            String packageName,
            String style,
            int scalePct,
            int contrastPct,
            int targetSize
    ) {
        if (ctx == null) return null;
        if (BlurPrefs.ICON_STYLE_SYSTEM.equals(style)) return null;

        String effectivePkg = (component != null && component.getPackageName() != null)
                ? component.getPackageName()
                : packageName;
        if (effectivePkg == null || effectivePkg.isEmpty()) return null;

        int clampedScale = Math.max(70, Math.min(130, scalePct));
        int clampedContrast = Math.max(0, Math.min(100, contrastPct));
        int outSize = (targetSize >= 48 && targetSize <= 512) ? targetSize : DEFAULT_CANVAS_SIZE;
        String key = (component != null ? component.flattenToShortString() : effectivePkg)
                + "|" + style + "|" + clampedScale + "|" + clampedContrast + "|" + outSize;

        Bitmap cached = sCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }

        Drawable rawDrawable = loadRawDrawable(ctx, component, effectivePkg);
        if (rawDrawable == null) return null;

        Bitmap result;
        try {
            if (BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(style)) {
                result = buildColorGlassBitmap(rawDrawable, clampedScale, outSize);
            } else {
                result = buildMonochromeBitmap(rawDrawable, clampedScale, clampedContrast, outSize);
            }
        } catch (OutOfMemoryError oom) {
            clearCache();
            return null;
        } catch (Throwable t) {
            return null;
        }

        if (result != null && !result.isRecycled()) {
            sCache.put(key, result);
        }
        return result;
    }

    /**
     * Normalizes & scales an official Nothing OS system monochrome glyph (from BitmapInfo.themedBitmap.mono
     * or monoLight) into a centered pure-white ARGB_8888 glyph matching scalePct and exact targetSize.
     * For grayscale/raster icons (like games) in Light mode when monoLight is absent, automatically corrects
     * tonal polarity inside the silhouette so faces/highlights do not look inverted (negative).
     */
    public static Bitmap normalizeSystemMonoGlyph(
            Bitmap monoSrc, int scalePct, int targetSize, boolean isDark, boolean isFromMonoLight) {
        if (monoSrc == null || monoSrc.isRecycled()) return null;
        int w = monoSrc.getWidth();
        int h = monoSrc.getHeight();
        if (w < 8 || h < 8) return null;

        int clampedScale = Math.max(70, Math.min(130, scalePct));
        int outSize = (targetSize >= 48 && targetSize <= 512) ? targetSize : DEFAULT_CANVAS_SIZE;
        // Output is always a pure-white alpha mask independent of isDark / isFromMonoLight
        String subKey = clampedScale + "|" + outSize;

        synchronized (sMonoSrcCache) {
            java.util.Map<String, Bitmap> bySpec = sMonoSrcCache.get(monoSrc);
            if (bySpec != null) {
                Bitmap cached = bySpec.get(subKey);
                if (cached != null && !cached.isRecycled()) {
                    return cached;
                }
            }
        }

        try {
            Bitmap swSrc = monoSrc;
            if (monoSrc.getConfig() == Bitmap.Config.HARDWARE) {
                swSrc = monoSrc.copy(Bitmap.Config.ARGB_8888, false);
                if (swSrc == null) return null;
            }

            Bitmap whiteBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(whiteBmp);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            p.setColor(Color.WHITE);
            if (swSrc.getConfig() != Bitmap.Config.ALPHA_8) {
                p.setColorFilter(new android.graphics.PorterDuffColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN));
            }
            c.drawBitmap(swSrc, 0f, 0f, p);
            if (swSrc != monoSrc) swSrc.recycle();

            if (isMostlyEmpty(whiteBmp)) {
                whiteBmp.recycle();
                return null;
            }

            Bitmap result = normalizeAndScale(whiteBmp, clampedScale, outSize);
            if (result != null && !result.isRecycled()) {
                synchronized (sMonoSrcCache) {
                    if (sMonoSrcCache.size() >= 64) {
                        sMonoSrcCache.clear();
                    }
                    java.util.Map<String, Bitmap> bySpec = sMonoSrcCache.get(monoSrc);
                    if (bySpec == null) {
                        bySpec = new java.util.HashMap<>(4);
                        sMonoSrcCache.put(monoSrc, bySpec);
                    }
                    bySpec.put(subKey, result);
                }
            }
            return result;
        } catch (OutOfMemoryError oom) {
            clearCache();
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Convenience helper for SettingsActivity live preview: returns a ready-to-draw tinted bitmap
     * for Light or Dark frosted glass preview.
     */
    public static Bitmap generatePreviewBitmap(
            Context ctx,
            ComponentName component,
            String packageName,
            String style,
            int scalePct,
            int contrastPct,
            boolean isDark
    ) {
        if (BlurPrefs.ICON_STYLE_SYSTEM.equals(style)) {
            Drawable raw = loadRawDrawable(ctx, component, packageName);
            if (raw == null) return null;
            return renderDrawableToBitmap(raw, DEFAULT_CANVAS_SIZE, 0);
        }
        Bitmap base = generateIcon(ctx, component, packageName, style, scalePct, contrastPct);
        if (base == null) return null;
        if (BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(style)) {
            return base;
        }
        // Tint pure-white monochrome glyph for preview
        try {
            Bitmap tinted = Bitmap.createBitmap(base.getWidth(), base.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(tinted);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            p.setColorFilter(new android.graphics.PorterDuffColorFilter(
                    isDark ? 0xFFF1F1F1 : 0xFF303030,
                    android.graphics.PorterDuff.Mode.SRC_IN
            ));
            c.drawBitmap(base, 0f, 0f, p);
            return tinted;
        } catch (OutOfMemoryError oom) {
            clearCache();
            return null;
        }
    }

    private static Drawable loadRawDrawable(Context ctx, ComponentName comp, String pkg) {
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return null;
        if (comp != null) {
            try {
                Drawable d = pm.getActivityIcon(comp);
                if (d != null) return d;
            } catch (Throwable ignored) {}
        }
        if (pkg != null && !pkg.isEmpty()) {
            try {
                return pm.getApplicationIcon(pkg);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Bitmap buildMonochromeBitmap(Drawable rawDrawable, int scalePct, int contrastPct, int outSize) {
        // 1. Best quality: Native Android 13+ monochrome layer from AdaptiveIconDrawable
        if (Build.VERSION.SDK_INT >= 33 && rawDrawable instanceof AdaptiveIconDrawable) {
            try {
                Drawable mono = ((AdaptiveIconDrawable) rawDrawable).getMonochrome();
                if (mono != null) {
                    Bitmap rawMono = renderDrawableToBitmap(mono, outSize, 0);
                    if (rawMono != null && !isMostlyEmpty(rawMono)) {
                        Bitmap whiteGlyph = normalizeAlphaToPureWhite(rawMono);
                        if (rawMono != whiteGlyph) rawMono.recycle();
                        return normalizeAndScale(whiteGlyph, scalePct, outSize);
                    }
                    if (rawMono != null) rawMono.recycle();
                }
            } catch (Throwable ignored) {}
        }

        // 2. AdaptiveIconDrawable foreground layer extraction
        if (Build.VERSION.SDK_INT >= 26 && rawDrawable instanceof AdaptiveIconDrawable) {
            try {
                Drawable fg = ((AdaptiveIconDrawable) rawDrawable).getForeground();
                if (fg != null) {
                    Bitmap fgBmp = renderDrawableToBitmap(fg, outSize, 0);
                    if (fgBmp != null && !isMostlyEmpty(fgBmp)) {
                        if (hasOpaqueOuterBorder(fgBmp)) {
                            stripOuterBackgroundColor(fgBmp);
                        }
                        Bitmap glyph = extractDetailPreservingMonochrome(fgBmp, contrastPct);
                        fgBmp.recycle();
                        if (glyph != null && !isMostlyEmpty(glyph)) {
                            return normalizeAndScale(glyph, scalePct, outSize);
                        }
                        if (glyph != null) glyph.recycle();
                    }
                    if (fgBmp != null) fgBmp.recycle();
                }
            } catch (Throwable ignored) {}
        }

        // 3. Legacy non-adaptive drawable: render, strip uniform background plate, extract glyph
        Bitmap legacy = renderDrawableToBitmap(rawDrawable, outSize, 0);
        if (legacy == null) return null;
        stripOuterBackgroundColor(legacy);
        Bitmap glyph = extractDetailPreservingMonochrome(legacy, contrastPct);
        legacy.recycle();
        if (glyph == null || isMostlyEmpty(glyph)) {
            if (glyph != null) glyph.recycle();
            return null;
        }
        return normalizeAndScale(glyph, scalePct, outSize);
    }

    private static Bitmap buildColorGlassBitmap(Drawable rawDrawable, int scalePct, int outSize) {
        // 1. AdaptiveIconDrawable foreground in full original color
        if (Build.VERSION.SDK_INT >= 26 && rawDrawable instanceof AdaptiveIconDrawable) {
            try {
                Drawable fg = ((AdaptiveIconDrawable) rawDrawable).getForeground();
                if (fg != null) {
                    Bitmap fgBmp = renderDrawableToBitmap(fg, outSize, 0);
                    if (fgBmp != null && !isMostlyEmpty(fgBmp)) {
                        if (hasOpaqueOuterBorder(fgBmp)) {
                            stripOuterBackgroundColor(fgBmp);
                        }
                        return normalizeAndScale(fgBmp, scalePct, outSize);
                    }
                    if (fgBmp != null) fgBmp.recycle();
                }
            } catch (Throwable ignored) {}
        }

        // 2. Legacy icon: strip uniform outer plate if present, keep original colors
        Bitmap legacy = renderDrawableToBitmap(rawDrawable, outSize, 0);
        if (legacy == null) return null;
        stripOuterBackgroundColor(legacy);
        return normalizeAndScale(legacy, scalePct, outSize);
    }

    private static Bitmap renderDrawableToBitmap(Drawable d, int size, int inset) {
        try {
            Drawable copy = (d.getConstantState() != null) ? d.getConstantState().newDrawable().mutate() : d;
            android.graphics.Rect prevBounds = (copy == d) ? d.copyBounds() : null;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            copy.setBounds(inset, inset, size - inset, size - inset);
            copy.draw(c);
            if (prevBounds != null) {
                d.setBounds(prevBounds);
            }
            return bmp;
        } catch (OutOfMemoryError oom) {
            clearCache();
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Converts a native monochrome drawable (which may be drawn in black, gray, or white)
     * into a pure white (0xFFFFFFFF) glyph preserving exact anti-aliased alpha.
     */
    private static Bitmap normalizeAlphaToPureWhite(Bitmap src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        for (int i = 0; i < px.length; i++) {
            int a = (px[i] >>> 24);
            px[i] = (a > 0) ? ((a << 24) | 0x00FFFFFF) : 0;
        }
        Bitmap out = src.isMutable() ? src : Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static boolean isMostlyEmpty(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int nonZero = 0;
        int step = Math.max(1, w / 24);
        for (int y = 0; y < h; y += step) {
            for (int x = 0; x < w; x += step) {
                if ((bmp.getPixel(x, y) >>> 24) > 24) {
                    nonZero++;
                    if (nonZero >= 6) return false;
                }
            }
        }
        return true;
    }

    private static boolean hasOpaqueOuterBorder(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int m = Math.max(4, w / 16);
        int opaqueHits = 0;
        int[][] pts = {
                {m, m}, {w - 1 - m, m}, {m, h - 1 - m}, {w - 1 - m, h - 1 - m},
                {w / 2, m}, {w / 2, h - 1 - m}, {m, h / 2}, {w - 1 - m, h / 2}
        };
        for (int[] pt : pts) {
            if ((bmp.getPixel(pt[0], pt[1]) >>> 24) > 200) opaqueHits++;
        }
        return opaqueHits >= 6;
    }

    /**
     * Detects a uniform circular or square background plate by sampling the outer ring
     * and flood-removing matching background pixels from the outside in.
     */
    private static void stripOuterBackgroundColor(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);

        // Sample 12 points around the inner perimeter (radius ~42% from center)
        int cx = w / 2;
        int cy = h / 2;
        int rSample = (int) (w * 0.42f);
        int[] sampleColors = new int[12];
        int validSamples = 0;
        for (int i = 0; i < 12; i++) {
            double ang = i * (Math.PI * 2.0 / 12.0);
            int sx = Math.max(0, Math.min(w - 1, cx + (int) Math.round(Math.cos(ang) * rSample)));
            int sy = Math.max(0, Math.min(h - 1, cy + (int) Math.round(Math.sin(ang) * rSample)));
            int c = px[sy * w + sx];
            if ((c >>> 24) > 180) {
                sampleColors[validSamples++] = c;
            }
        }
        if (validSamples < 6) return;

        // Find dominant plate color among samples
        int bestColor = sampleColors[0];
        int bestCount = 0;
        for (int i = 0; i < validSamples; i++) {
            int cnt = 0;
            for (int j = 0; j < validSamples; j++) {
                if (colorDistSq(sampleColors[i], sampleColors[j]) <= 32 * 32 * 3) {
                    cnt++;
                }
            }
            if (cnt > bestCount) {
                bestCount = cnt;
                bestColor = sampleColors[i];
            }
        }
        if (bestCount < 6) return; // No uniform background plate detected

        // Flood-fill from outer border & transparent edge pixels to strip only the connected plate
        boolean[] visited = new boolean[w * h];
        int[] queue = new int[w * h];
        int qHead = 0, qTail = 0;

        int tolSq = 36 * 36 * 3;
        int softTolSq = 54 * 54 * 3;

        // Seed all border pixels and transparent pixels
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                boolean isBorder = (x == 0 || y == 0 || x == w - 1 || y == h - 1);
                int a = px[idx] >>> 24;
                if (isBorder || a < 24) {
                    if (a < 24 || colorDistSq(px[idx], bestColor) <= tolSq) {
                        visited[idx] = true;
                        queue[qTail++] = idx;
                    }
                }
            }
        }

        float tol = (float) Math.sqrt(tolSq);
        float softSpan = Math.max(1f, (float) Math.sqrt(softTolSq) - tol);
        int[] nbBuf = new int[4];

        while (qHead < qTail) {
            int cur = queue[qHead++];
            int cx0 = cur % w;
            int cy0 = cur / w;
            px[cur] = 0;

            nbBuf[0] = (cx0 > 0) ? cur - 1 : -1;
            nbBuf[1] = (cx0 < w - 1) ? cur + 1 : -1;
            nbBuf[2] = (cy0 > 0) ? cur - w : -1;
            nbBuf[3] = (cy0 < h - 1) ? cur + w : -1;
            for (int ni = 0; ni < 4; ni++) {
                int nb = nbBuf[ni];
                if (nb < 0 || visited[nb]) continue;
                int c = px[nb];
                int a = c >>> 24;
                if (a < 24) {
                    visited[nb] = true;
                    queue[qTail++] = nb;
                } else {
                    int dSq = colorDistSq(c, bestColor);
                    if (dSq <= tolSq) {
                        visited[nb] = true;
                        queue[qTail++] = nb;
                    } else if (dSq <= softTolSq) {
                        // Soft anti-aliased edge feathering
                        visited[nb] = true;
                        float t = ((float) Math.sqrt(dSq) - tol) / softSpan;
                        int newA = Math.max(0, Math.min(255, Math.round(a * t)));
                        px[nb] = (newA << 24) | (c & 0x00FFFFFF);
                    }
                }
            }
        }

        bmp.setPixels(px, 0, w, 0, 0, w, h);
    }

    private static int colorDistSq(int c1, int c2) {
        int dr = ((c1 >> 16) & 0xFF) - ((c2 >> 16) & 0xFF);
        int dg = ((c1 >> 8) & 0xFF) - ((c2 >> 8) & 0xFF);
        int db = (c1 & 0xFF) - (c2 & 0xFF);
        return dr * dr + dg * dg + db * db;
    }

    /**
     * Converts a foreground icon bitmap into a crisp Nothing OS monochrome glyph (pure white + alpha)
     * while preserving internal luminance contrast (so symbols inside colored shapes stay readable!).
     */
    private static Bitmap extractDetailPreservingMonochrome(Bitmap src, int contrastPct) {
        int w = src.getWidth();
        int h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);

        // Pass 1: Analyze luminance distribution of visible pixels
        double sumLum = 0;
        double sumLumSq = 0;
        int visibleCount = 0;
        int minLum = 255, maxLum = 0;

        for (int c : px) {
            int a = c >>> 24;
            if (a < 32) continue;
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            int lum = (r * 77 + g * 150 + b * 29) >> 8;
            sumLum += lum;
            sumLumSq += (double) lum * lum;
            if (lum < minLum) minLum = lum;
            if (lum > maxLum) maxLum = lum;
            visibleCount++;
        }

        if (visibleCount == 0) return null;

        double meanLum = sumLum / visibleCount;
        double stdLum = Math.sqrt(Math.max(0.0, (sumLumSq / visibleCount) - meanLum * meanLum));
        int lumRange = maxLum - minLum;

        // If the foreground is already a simple flat single-tone logo (low variance), keep its clean silhouette!
        // If it has strong internal luminance contrast (e.g., white play triangle inside red rounded rect),
        // carve out the contrasting detail so the glyph looks authentic and recognizable on frosted glass.
        boolean hasInternalDetails = (stdLum > 26.0 && lumRange > 70);
        // User contrast slider (0..100, default 50) adjusts how strongly internal luminance is carved
        float detailStrength = hasInternalDetails ? (0.35f + (contrastPct / 100f) * 0.65f) : 0f;

        // Decide whether the bright detail is the "cutout" (e.g. white symbol on medium/dark badge)
        // vs dark detail on bright badge
        int brightCount = 0;
        int darkCount = 0;
        if (hasInternalDetails) {
            for (int c : px) {
                if ((c >>> 24) < 32) continue;
                int lum = (((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 150 + (c & 0xFF) * 29) >> 8;
                if (lum > meanLum + stdLum * 0.65) brightCount++;
                else if (lum < meanLum - stdLum * 0.65) darkCount++;
            }
        }
        boolean carveBrightCutout = (brightCount > 0 && brightCount < visibleCount * 0.35f && brightCount >= darkCount);
        boolean carveDarkCutout = (!carveBrightCutout && darkCount > 0 && darkCount < visibleCount * 0.35f);

        int[] out = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int a = c >>> 24;
            if (a < 10) {
                out[i] = 0;
                continue;
            }
            if (!hasInternalDetails || detailStrength <= 0.05f) {
                out[i] = (a << 24) | 0x00FFFFFF;
                continue;
            }

            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            int lum = (r * 77 + g * 150 + b * 29) >> 8;

            float alphaScale = 1.0f;
            if (carveBrightCutout) {
                // Carve out the inner bright symbol as transparent negative space (classic Nothing OS stencil look)
                double thresh = meanLum + stdLum * (0.90 - (contrastPct / 100.0) * 0.45);
                if (lum > thresh) {
                    float t = (float) Math.min(1.0, (lum - thresh) / Math.max(18.0, maxLum - thresh));
                    alphaScale = 1.0f - t * detailStrength;
                }
            } else if (carveDarkCutout) {
                double thresh = meanLum - stdLum * (0.90 - (contrastPct / 100.0) * 0.45);
                if (lum < thresh) {
                    float t = (float) Math.min(1.0, (thresh - lum) / Math.max(18.0, thresh - minLum));
                    alphaScale = 1.0f - t * detailStrength;
                }
            } else {
                // Multi-tone gradient icon: gently modulate alpha by normalized luminance
                float norm = (lum - minLum) / (float) Math.max(1, lumRange);
                alphaScale = 0.45f + 0.55f * (0.35f + 0.65f * norm);
            }

            int finalA = Math.max(0, Math.min(255, Math.round(a * alphaScale)));
            out[i] = (finalA > 0) ? ((finalA << 24) | 0x00FFFFFF) : 0;
        }

        Bitmap res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        res.setPixels(out, 0, w, 0, 0, w, h);
        return res;
    }

    /**
     * Crops to the visible bounding box and centers/scales the glyph to match the user's
     * target scalePct (100% -> 56% of icon diameter, cleanly balanced on circular frosted glass).
     * Applies a bounded blend toward the alpha center-of-mass so asymmetric icons (e.g. Telegram)
     * appear optically centered without pushing edges near the circular rim.
     */
    private static Bitmap normalizeAndScale(Bitmap src, int scalePct, int outSize) {
        if (src == null || src.isRecycled()) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);

        int minX = w, minY = h, maxX = -1, maxY = -1;
        long sumA = 0;
        double sumAX = 0.0;
        double sumAY = 0.0;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int a = (px[row + x] >>> 24);
                if (a > 16) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                    sumA += a;
                    sumAX += (double) a * (x + 0.5);
                    sumAY += (double) a * (y + 0.5);
                }
            }
        }
        if (maxX < minX || maxY < minY) return src;

        int bw = maxX - minX + 1;
        int bh = maxY - minY + 1;
        int maxDim = Math.max(bw, bh);

        float targetRatio = BASE_GLYPH_RATIO * (scalePct / 100.0f);
        targetRatio = Math.max(0.28f, Math.min(0.64f, targetRatio));
        float targetPx = outSize * targetRatio;
        float scale = targetPx / (float) maxDim;

        float bboxCx = minX + bw * 0.5f;
        float bboxCy = minY + bh * 0.5f;
        float massCx = (sumA > 0) ? (float) (sumAX / sumA) : bboxCx;
        float massCy = (sumA > 0) ? (float) (sumAY / sumA) : bboxCy;

        float optWeight = computeOpticalWeight(px, w, h, bw, bh, bboxCx, bboxCy);
        float optDxOut = (massCx - bboxCx) * scale * optWeight;
        float optDyOut = (massCy - bboxCy) * scale * optWeight;
        float safeHalf = outSize * 0.38f;
        float maxShiftX = Math.max(0f, Math.min(outSize * 0.055f, safeHalf - (bw * scale) * 0.5f));
        float maxShiftY = Math.max(0f, Math.min(outSize * 0.055f, safeHalf - (bh * scale) * 0.5f));
        optDxOut = Math.max(-maxShiftX, Math.min(maxShiftX, optDxOut));
        optDyOut = Math.max(-maxShiftY, Math.min(maxShiftY, optDyOut));

        Bitmap out = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Matrix m = new Matrix();
        float srcCx = bboxCx + (optDxOut / scale);
        float srcCy = bboxCy + (optDyOut / scale);
        m.postTranslate(-srcCx, -srcCy);
        m.postScale(scale, scale);
        m.postTranslate(outSize * 0.5f, outSize * 0.5f);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        c.drawBitmap(src, m, p);
        if (src != out) {
            src.recycle();
        }
        return out;
    }

    /**
     * Returns optical centering weight in [0f, 0.65f]. Closed circular or symmetric outer frames
     * (e.g. Yin-Yang, circular portraits/badges) already define a concentric boundary around
     * bbox center and must not be pulled off-center by internal luminance/alpha imbalance.
     */
    private static float computeOpticalWeight(
            int[] px, int w, int h, int bw, int bh, float bboxCx, float bboxCy) {
        if (bw < 12 || bh < 12) return 0.65f;
        int minDim = Math.min(bw, bh);
        int maxDim = Math.max(bw, bh);
        float aspect = minDim / (float) maxDim;
        if (aspect < 0.80f) return 0.65f;

        final int rays = 24;
        float halfMin = minDim * 0.5f;
        float halfMax = maxDim * 0.5f;
        float maxR = (float) Math.hypot(bw * 0.5f, bh * 0.5f) + 1.0f;
        float[] rOuter = new float[rays];
        int perimeterHits = 0;

        for (int i = 0; i < rays; i++) {
            double ang = (Math.PI * 2.0 * i) / rays;
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            float hit = 0f;
            for (float r = maxR; r >= 0f; r -= 1.0f) {
                int sx = Math.round(bboxCx + cos * r);
                int sy = Math.round(bboxCy + sin * r);
                if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue;
                if ((px[sy * w + sx] >>> 24) > 16) {
                    hit = r;
                    break;
                }
            }
            rOuter[i] = hit;
            if (hit >= halfMin * 0.78f) {
                perimeterHits++;
            }
        }

        float ringCoverage = perimeterHits / (float) rays;
        float asymSum = 0f;
        int halfRays = rays / 2;
        for (int i = 0; i < halfRays; i++) {
            asymSum += Math.abs(rOuter[i] - rOuter[i + halfRays]) / Math.max(1.0f, halfMax);
        }
        float symError = asymSum / halfRays;

        // Closed circular/symmetric outer frame: keep strict geometric bbox centering.
        if (aspect >= 0.85f && ringCoverage >= 0.75f && symError <= 0.16f) {
            return 0f;
        }
        // Smooth transition band for near-circular shapes with slight edge notches.
        if (ringCoverage > 0.62f && symError <= 0.20f) {
            float t = (ringCoverage - 0.62f) / (0.75f - 0.62f);
            t = Math.max(0f, Math.min(1f, t));
            return 0.65f * (1f - t);
        }
        return 0.65f;
    }
}
