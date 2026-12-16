/*
 * Adapted from NothingLayer (https://github.com/Ak1o-T/NothingLayer), Apache License 2.0:
 * the icon engine of NothingBlurIcons, with the built-in Live Icon Generator. NothingKit adds a
 * separate style, size and contrast for the home screen and the app drawer.
 */
package com.nothing.layer;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ValueAnimator;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.kev1nweng.nothingkit.legacy.XC_MethodHook;
import io.github.kev1nweng.nothingkit.legacy.XposedBridge;
import io.github.kev1nweng.nothingkit.legacy.XposedHelpers;
import io.github.kev1nweng.nothingkit.legacy.XC_LoadPackage;

public class IconsBlurHook {

    private static final String TAG = "NothingBlurIcons";
    private static volatile boolean sLauncherHooked = false;

    // Live user-configurable flags synced from XposedInit
    private static volatile boolean sPrefWorkspaceBlur = true;
    private static volatile boolean sPrefFolderBlur = true;
    private static volatile boolean sPrefDragBlur = true;
    private static volatile boolean sPrefAllAppsMono = true;
    private static volatile boolean sPrefIconGenEnabled = true;
    private static volatile String sPrefIconGenStyle = BlurPrefs.ICON_STYLE_MONOCHROME;
    private static volatile int sPrefIconGenScale = BlurPrefs.DEFAULT_ICON_GEN_SCALE;
    private static volatile int sPrefIconGenContrast = BlurPrefs.DEFAULT_ICON_GEN_CONTRAST;
    private static volatile Map<String, String> sIconOverrides = Collections.emptyMap();
    private static volatile boolean sPendingIconRefresh = false;
    private static final Map<Object, Bitmap> originalInfoBitmaps = Collections.synchronizedMap(new WeakHashMap<Object, Bitmap>());
    private static final Map<Object, Boolean> generatedColorGlassInfos = Collections.synchronizedMap(new WeakHashMap<Object, Boolean>());
    private static final Map<View, FloatingAnimState> floatingAnimStates = Collections.synchronizedMap(new WeakHashMap<View, FloatingAnimState>());
    private static final Map<View, View> floatingOrigIconMap = Collections.synchronizedMap(new WeakHashMap<View, View>());
    private static final Set<View> activeAnimatingOrigIcons = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<View, Boolean>()));
    private static final Map<View, Drawable> floatingFrostedDrawables = Collections.synchronizedMap(new WeakHashMap<View, Drawable>());
    private static final int[] floatingScreenLoc = new int[2];
    private static final RectF floatingGlyphDstRectF = new RectF();
    private static final RectF floatingClipRectF = new RectF();
    private static final Path floatingClipPath = new Path();
    private static Field btvIsIconVisibleField;

    private static final class FloatingAnimState {
        final Bitmap glyph;
        final boolean isColorGlass;
        final boolean isDark;

        FloatingAnimState(Bitmap glyph, boolean isColorGlass, boolean isDark) {
            this.glyph = glyph;
            this.isColorGlass = isColorGlass;
            this.isDark = isDark;
        }
    }

    public static void updatePrefs(
            boolean workspaceBlur,
            boolean folderBlur,
            boolean dragBlur,
            boolean allAppsMono,
            String homeStyle,
            int homeScale,
            int homeContrast,
            String drawerStyle,
            int drawerScale,
            int drawerContrast
    ) {
        sPrefWorkspaceBlur = workspaceBlur;
        sPrefFolderBlur = folderBlur;
        sPrefDragBlur = dragBlur;
        sPrefAllAppsMono = allAppsMono;
        // The generator makes the glyphs for every surface: it runs while any of them is on.
        sPrefIconGenEnabled = workspaceBlur || folderBlur || dragBlur || allAppsMono;
        sPrefIconGenStyle = (homeStyle != null && !homeStyle.isEmpty())
                ? homeStyle : BlurPrefs.ICON_STYLE_MONOCHROME;
        sPrefIconGenScale = homeScale;
        sPrefIconGenContrast = homeContrast;
        sDrawerIconGenStyle = (drawerStyle != null && !drawerStyle.isEmpty())
                ? drawerStyle : BlurPrefs.ICON_STYLE_MONOCHROME;
        sDrawerIconGenScale = drawerScale;
        sDrawerIconGenContrast = drawerContrast;
        sIconOverrides = LiveIconGenerator.parseOverrides(null);
        if (activeLauncherInstance != null) {
            sPendingIconRefresh = true;
        }

        clearIconCaches();

        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    forceRefreshAllLauncherIcons(activeLauncherInstance);
                }
            });
        } catch (Throwable ignored) {}
    }

    private static void releaseFloatingOrigIcon(View clipView) {
        if (clipView == null) return;
        View orig = floatingOrigIconMap.remove(clipView);
        if (orig != null) {
            activeAnimatingOrigIcons.remove(orig);
            try { orig.invalidate(); } catch (Throwable ignored) {}
        }
    }

    private static void clearIconCaches() {
        LiveIconGenerator.clearCache();
        try { cleanedDrawableUiMode.clear(); } catch (Throwable ignored) {}
        try { processedDrawables.clear(); } catch (Throwable ignored) {}
        try { themedViewTags.clear(); } catch (Throwable ignored) {}
        try { generatedColorGlassInfos.clear(); } catch (Throwable ignored) {}
        try { dragStates.clear(); } catch (Throwable ignored) {}
        try { floatingAnimStates.clear(); } catch (Throwable ignored) {}
        try { floatingFrostedDrawables.clear(); } catch (Throwable ignored) {}
        synchronized (compositePlateCacheLight) {
            compositePlateCacheLight.clear();
        }
        synchronized (compositePlateCacheDark) {
            compositePlateCacheDark.clear();
        }
        synchronized (cleanedBitmapsDark) {
            cleanedBitmapsDark.clear();
        }
    }

    private static void forceRefreshAllLauncherIcons(Object launcherObj) {
        if (launcherObj == null) return;
        try {
            if (launcherObj instanceof Activity) {
                View decor = ((Activity) launcherObj).getWindow() != null
                        ? ((Activity) launcherObj).getWindow().getDecorView() : null;
                if (decor instanceof ViewGroup) {
                    forceRefreshIconsRecursive((ViewGroup) decor);
                    decor.invalidate();
                }
            }
            Object ws = XposedHelpers.callMethod(launcherObj, "getWorkspace");
            if (ws instanceof ViewGroup) {
                invalidateAllWorkspaceAndHotseatIcons((ViewGroup) ws);
            }
        } catch (Throwable ignored) {}
    }

    private static void forceRefreshIconsRecursive(ViewGroup vg) {
        if (vg == null) return;
        int count = vg.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            if (child == null) continue;
            String cn = child.getClass().getName();
            if (child instanceof TextView && cn.contains("BubbleTextView")) {
                try {
                    Object iconObj = null;
                    try {
                        iconObj = XposedHelpers.callMethod(child, "getIcon");
                    } catch (Throwable ignored) {}
                    if (iconObj instanceof Drawable) {
                        cleanDrawableIcon(iconObj);
                        ((Drawable) iconObj).invalidateSelf();
                    }
                    Drawable[] cds = ((TextView) child).getCompoundDrawables();
                    if (cds != null && cds.length > 1 && cds[1] != null && cds[1] != iconObj) {
                        cleanDrawableIcon(cds[1]);
                        cds[1].invalidateSelf();
                    }
                } catch (Throwable ignored) {}
                child.invalidate();
            } else if (cn.contains("FolderIcon")) {
                child.invalidate();
            } else if (child instanceof ViewGroup) {
                forceRefreshIconsRecursive((ViewGroup) child);
            }
        }
    }
    private static Class<?> providerClass;
    private static Object providerInstance;

    private static Class<?> drawableClass;
    private static Method setClipRadiusMethod;
    private static Method updateOffsetMethod;
    private static Method setAnimateEntranceMethod;
    private static Method completeTransitionNowMethod;
    private static Method onThemeChangedMethod;
    private static Method getWallpaperOffsetXPxMethod;
    private static Method getBlurredWallpaperMethod;

    private static long lastFolderAnimInvalidateUptime = 0;
    private static long lastFolderScrollInvalidateUptime = 0;
    private static long lastWallpaperCheckUptime = -1;
    private static float cachedWallpaperOffsetX = 0f;
    private static Bitmap cachedBlurredWallpaper = null;
    private static volatile int lastSeenUiMode = -1;
    private static volatile Object activeLauncherInstance = null;

    // The app drawer's own style, size and contrast; the sPrefIconGen* ones are the home screen's.
    private static volatile String sDrawerIconGenStyle = BlurPrefs.ICON_STYLE_MONOCHROME;
    private static volatile int sDrawerIconGenScale = BlurPrefs.DEFAULT_ICON_GEN_SCALE;
    private static volatile int sDrawerIconGenContrast = BlurPrefs.DEFAULT_ICON_GEN_CONTRAST;

    private static String styleFor(int viewType) {
        return viewType == VIEW_TYPE_ALL_APPS ? sDrawerIconGenStyle : sPrefIconGenStyle;
    }

    private static int scaleFor(int viewType) {
        return viewType == VIEW_TYPE_ALL_APPS ? sDrawerIconGenScale : sPrefIconGenScale;
    }

    private static int contrastFor(int viewType) {
        return viewType == VIEW_TYPE_ALL_APPS ? sDrawerIconGenContrast : sPrefIconGenContrast;
    }

    /** The drawer lists AppInfo items; everything else that gets an icon lives on the home screen. */
    private static int surfaceOf(Object itemInfo) {
        return itemInfo != null && "AppInfo".equals(itemInfo.getClass().getSimpleName())
                ? VIEW_TYPE_ALL_APPS : VIEW_TYPE_WORKSPACE;
    }

    private static final int VIEW_TYPE_UNKNOWN = 0;
    private static final int VIEW_TYPE_ALL_APPS = 1;
    private static final int VIEW_TYPE_FOLDER = 2;
    private static final int VIEW_TYPE_WORKSPACE = 3;
    private static final int VIEW_TYPE_WIDGET = 4;
    private static final Map<View, Integer> viewTypeCache = new WeakHashMap<>();
    private static final Map<View, Object> themedViewTags = new WeakHashMap<>();

    // Pre-allocated color filters (zero per-frame GC pressure; transparent placeholders are created per-View)
    private static final PorterDuffColorFilter DARK_GLYPH_FILTER = new PorterDuffColorFilter(0xFFF1F1F1, PorterDuff.Mode.SRC_IN);
    private static final PorterDuffColorFilter LIGHT_GLYPH_FILTER = new PorterDuffColorFilter(0xFF303030, PorterDuff.Mode.SRC_IN);

    private static boolean isTransparentPlaceholder(Object d) {
        return (d instanceof ColorDrawable) && ((ColorDrawable) d).getColor() == 0;
    }

    // Cached reflection fields/methods for 120 FPS hot paths
    private static Field fbdPaintField;
    private static Field fbdDelegateField;
    private static Field fbdBitmapInfoField;
    private static Field bitmapInfoIconField;
    private static Method btvGetIconBoundsMethod;
    private static Method btvGetIconSizeMethod;
    private static Field dragViewFrostedDrawableField;
    private static Field dragViewBgSpringField;
    private static Field dragViewFgSpringField;
    private static Field dragViewHasDrawnField;
    private static Field dragViewScaledMaskPathField;
    private static Field dragViewTranslateXField;
    private static Field dragViewTranslateYField;
    private static Field dragViewBadgeField;
    private static Field dragViewContentField;
    private static Field dragViewTempLocField;
    private static Field springValueField;
    private static long lastWorkspaceScrollInvalidateUptime = 0;

    private static class DragState {
        final boolean isAppIcon;
        Rect blurBounds;
        float radius;
        int lastWidth = -1;
        int lastHeight = -1;
        Drawable frostedDrawable;
        Bitmap glyph;
        boolean isColorGlass;
        boolean isDark;
        Object itemInfo;

        DragState(boolean isAppIcon) {
            this.isAppIcon = isAppIcon;
        }
    }

    private static final Map<View, DragState> dragStates = new WeakHashMap<>();
    private static final Map<Object, Integer> cleanedDrawableUiMode = new WeakHashMap<>();

    private static class CachedIconBounds {
        final Rect blurBounds;
        final int viewW;
        final int viewH;
        final int paddingTop;
        final int paddingLeft;

        CachedIconBounds(Rect blurBounds, int viewW, int viewH, int paddingTop, int paddingLeft) {
            this.blurBounds = blurBounds;
            this.viewW = viewW;
            this.viewH = viewH;
            this.paddingTop = paddingTop;
            this.paddingLeft = paddingLeft;
        }
    }

    private static class BackdropState {
        final Drawable drawable;
        float lastTargetX = Float.NaN;
        float lastTargetY = Float.NaN;
        float lastRadius = Float.NaN;
        float lastWpOffsetX = Float.NaN;
        Bitmap lastBitmap = null;
        int lastUiMode = -1;

        // For folder icons: always force a re-sync on the first draw after folder open.
        boolean forceUpdateOnNextDraw = false;

        BackdropState(Drawable drawable) {
            this.drawable = drawable;
        }
    }

    private static final Map<View, BackdropState> backdropStates = new WeakHashMap<>();
    private static final Map<View, CachedIconBounds> iconBoundsCache = new WeakHashMap<>();
    private static final Map<Bitmap, Bitmap> rawBitmaps = new WeakHashMap<>();
    private static final Map<Bitmap, java.lang.ref.WeakReference<Bitmap>> cleanedBitmapsDark = new WeakHashMap<>();
    private static final Map<Bitmap, Bitmap> cleanedBitmapsLight = new WeakHashMap<>();
    private static final Set<Object> processedDrawables = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<View, float[]> cachedRestOffsets = new WeakHashMap<>();

    private static final Map<String, Bitmap> appIconsByComponent = new ConcurrentHashMap<>();
    private static final Map<String, Bitmap> appIconsByPackage = new ConcurrentHashMap<>();
    private static final Map<String, Bitmap> appIconsByTitle = new ConcurrentHashMap<>();
    private static final Map<Bitmap, Bitmap> compositePlateCacheLight = new WeakHashMap<>();
    private static final Map<Bitmap, Bitmap> compositePlateCacheDark = new WeakHashMap<>();
    private static ClassLoader launcherClassLoader;
    private static volatile Object allAppsStoreInstance;

    private static final Paint allAppsPlatePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint folderPlateHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint liveIconDrawPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private static final int[] screenLocation = new int[2];

    public static synchronized void initLauncher(ClassLoader cl) {
        if (sLauncherHooked || cl == null) return;
        sLauncherHooked = true;

        launcherClassLoader = cl;
        Log.i(TAG, "Initializing Unified Nothing OS Icon Blur & Live Icon Generator in com.nothing.launcher");

        try {
            providerClass = XposedHelpers.findClass("com.nothing.cardhost.frosted.FrostedBackdropProvider", cl);
            XposedBridge.hookAllConstructors(providerClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    providerInstance = param.thisObject;
                }
            });
            // Hook wallpaper & parallax offset updates to refresh icons immediately like native widgets
            XC_MethodHook wallpaperUpdateHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    long now = SystemClock.uptimeMillis();
                    if (now - lastWorkspaceScrollInvalidateUptime >= 8) {
                        lastWorkspaceScrollInvalidateUptime = now;
                        invalidateActiveLauncherDrawOnly();
                    }
                }
            };
            for (Method m : providerClass.getDeclaredMethods()) {
                String mName = m.getName().toLowerCase();
                if ((mName.contains("wallpaper") || mName.contains("offset")) && m.getParameterTypes().length > 0) {
                    try {
                        XposedBridge.hookMethod(m, wallpaperUpdateHook);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Could not hook FrostedBackdropProvider: " + t.getMessage());
        }

        // Pre-cache reflection fields/methods for FastBitmapDrawable, BubbleTextView, and DragView
        initHotPathReflection(cl);

        try {
            drawableClass = XposedHelpers.findClass("com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable", cl);
            if (drawableClass != null) {
                setClipRadiusMethod = drawableClass.getMethod("setClipRadius", float.class);
                setClipRadiusMethod.setAccessible(true);
                updateOffsetMethod = drawableClass.getMethod("updateOffset", float.class, float.class);
                updateOffsetMethod.setAccessible(true);
                setAnimateEntranceMethod = drawableClass.getMethod("setAnimateEntrance", boolean.class);
                setAnimateEntranceMethod.setAccessible(true);
                completeTransitionNowMethod = drawableClass.getMethod("completeTransitionNow");
                completeTransitionNowMethod.setAccessible(true);
                try {
                    onThemeChangedMethod = drawableClass.getMethod("onThemeChanged");
                    onThemeChangedMethod.setAccessible(true);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Log.e(TAG, "Could not hook FrostedBackdropDrawable methods: " + t.getMessage());
        }

        try {
            Class<?> hostViewClass = XposedHelpers.findClass("com.nothing.cardhost.FrostedCardWidgetHostView", cl);
            XposedBridge.hookAllMethods(hostViewClass, "provideFrostedBackdrop", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.getResult() != null && providerInstance == null) {
                        providerInstance = param.getResult();
                    }
                }
            });
        } catch (Throwable ignored) {}

        // 1. Hook Launcher lifecycle & configuration change for instant seamless blur & theme sync
        XC_MethodHook configChangedHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                activeLauncherInstance = param.thisObject;
                if (param.args != null && param.args.length > 0 && param.args[0] instanceof Configuration) {
                    Configuration newConfig = (Configuration) param.args[0];
                    int newUiMode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
                    handleThemeTransition(param.thisObject, newUiMode);
                }
            }
        };

        XC_MethodHook createHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                activeLauncherInstance = param.thisObject;
                if (param.thisObject instanceof Context) {
                    int currentUiMode = ((Context) param.thisObject).getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                    lastSeenUiMode = currentUiMode;
                }
            }
        };

        XC_MethodHook resumeHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                activeLauncherInstance = param.thisObject;
                if (param.thisObject instanceof Context) {
                    int currentUiMode = ((Context) param.thisObject).getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                    handleThemeTransition(param.thisObject, currentUiMode);
                }
                if (sPendingIconRefresh) {
                    sPendingIconRefresh = false;
                    clearIconCaches();
                    final Object launcherRef = param.thisObject;
                    forceRefreshAllLauncherIcons(launcherRef);
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            forceRefreshAllLauncherIcons(launcherRef);
                        }
                    }, 80);
                }
                scheduleLauncherRefresh(param.thisObject);
            }
        };

        try {
            Class<?> ntLauncherClass = XposedHelpers.findClass("com.nothing.launcher.NTLauncher", cl);
            XposedBridge.hookAllMethods(ntLauncherClass, "onConfigurationChanged", configChangedHook);
            XposedBridge.hookAllMethods(ntLauncherClass, "onCreate", createHook);
            XposedBridge.hookAllMethods(ntLauncherClass, "onResume", resumeHook);
        } catch (Throwable ignored) {}

        try {
            Class<?> launcherClass = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedBridge.hookAllMethods(launcherClass, "onConfigurationChanged", configChangedHook);
            XposedBridge.hookAllMethods(launcherClass, "onCreate", createHook);
            XposedBridge.hookAllMethods(launcherClass, "onResume", resumeHook);
            XposedBridge.hookAllMethods(launcherClass, "onWindowFocusChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    activeLauncherInstance = param.thisObject;
                    if (param.args != null && param.args.length > 0 && Boolean.TRUE.equals(param.args[0])) {
                        if (sPendingIconRefresh) {
                            sPendingIconRefresh = false;
                            clearIconCaches();
                            forceRefreshAllLauncherIcons(param.thisObject);
                        }
                        scheduleLauncherRefresh(param.thisObject);
                    }
                }
            });
            Log.i(TAG, "Successfully hooked Launcher lifecycle for instant blur sync on app return!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Launcher lifecycle: " + t.getMessage());
        }

        // 2. Sync blur refresh with Nothing OS's native folder backdrop cadence & page transitions
        try {
            Class<?> workspaceClass = XposedHelpers.findClass("com.android.launcher3.Workspace", cl);
            XposedBridge.hookAllMethods(workspaceClass, "invalidateFolderIconBackdropsOnLayout", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof ViewGroup) {
                        invalidateIconsInLayout((ViewGroup) param.args[0]);
                    }
                }
            });

            XposedBridge.hookAllMethods(workspaceClass, "syncFrostedBackdropOffsets", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ViewGroup) {
                        invalidateAllWorkspaceAndHotseatIcons((ViewGroup) param.thisObject);
                    }
                }
            });

            Log.i(TAG, "Successfully synced with Nothing OS folder backdrop & workspace refresh!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Workspace: " + t.getMessage());
        }

        // 3. Hook PagedView and FolderPagedView scrolling & transitions for 120 FPS continuous swiping (Workspace + Folders)
        try {
            Class<?> pagedViewClass = XposedHelpers.findClass("com.android.launcher3.PagedView", cl);
            XposedBridge.hookAllMethods(pagedViewClass, "onScrollChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ViewGroup) {
                        String name = param.thisObject.getClass().getName();
                        if (name.contains("FolderPagedView") || (name.contains("Folder") && !name.contains("FolderIcon"))) {
                            long now = SystemClock.uptimeMillis();
                            if (now - lastFolderScrollInvalidateUptime >= 8) {
                                lastFolderScrollInvalidateUptime = now;
                                invalidateIconsDrawOnly((ViewGroup) param.thisObject);
                            }
                        } else if (name.contains("Workspace")) {
                            long now = SystemClock.uptimeMillis();
                            if (now - lastWorkspaceScrollInvalidateUptime >= 8) {
                                lastWorkspaceScrollInvalidateUptime = now;
                                invalidateIconsDrawOnly((ViewGroup) param.thisObject);
                            }
                        }
                    }
                }
            });

            XposedBridge.hookAllMethods(pagedViewClass, "onPageEndTransition", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ViewGroup) {
                        invalidateIconsInLayout((ViewGroup) param.thisObject);
                    }
                }
            });
            Log.i(TAG, "Successfully hooked PagedView onScrollChanged & onPageEndTransition!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook PagedView: " + t.getMessage());
        }

        try {
            Class<?> folderPagedViewClass = XposedHelpers.findClass("com.android.launcher3.folder.FolderPagedView", cl);
            XposedBridge.hookAllMethods(folderPagedViewClass, "onScrollChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ViewGroup) {
                        long now = SystemClock.uptimeMillis();
                        if (now - lastFolderScrollInvalidateUptime >= 8) {
                            lastFolderScrollInvalidateUptime = now;
                            invalidateIconsDrawOnly((ViewGroup) param.thisObject);
                        }
                    }
                }
            });
            Log.i(TAG, "Successfully hooked FolderPagedView.onScrollChanged for 120 FPS smooth swiping!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook FolderPagedView: " + t.getMessage());
        }

        // 3b. Hook Folder opening lifecycle, state transitions, and animations
        // to achieve 100% seamless, real-time dynamic glass tracking on open & swipe.
        try {
            Class<?> folderClass = XposedHelpers.findClass("com.android.launcher3.folder.Folder", cl);

            // Hook setState: STATE_OPEN (2) is reached when folder finishes its opening transition
            XposedBridge.hookAllMethods(folderClass, "setState", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args != null && param.args.length > 0 && Integer.valueOf(2).equals(param.args[0])) {
                        if (param.thisObject instanceof ViewGroup) {
                            final ViewGroup folder = (ViewGroup) param.thisObject;
                            resetFolderIconBackdrops(folder);
                            invalidateIconsInLayout(folder);
                            folder.post(new Runnable() {
                                @Override
                                public void run() {
                                    resetFolderIconBackdrops(folder);
                                    invalidateIconsInLayout(folder);
                                }
                            });
                        }
                    }
                }
            });

            XC_MethodHook folderOpenHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ViewGroup) {
                        resetFolderIconBackdrops((ViewGroup) param.thisObject);
                    }
                }
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ViewGroup) {
                        final ViewGroup folder = (ViewGroup) param.thisObject;
                        invalidateIconsInLayout(folder);
                        folder.post(new Runnable() {
                            @Override
                            public void run() {
                                resetFolderIconBackdrops(folder);
                                invalidateIconsInLayout(folder);
                            }
                        });
                    }
                }
            };
            XposedBridge.hookAllMethods(folderClass, "animateOpen", folderOpenHook);
            XposedBridge.hookAllMethods(folderClass, "prepareToOpenFolder", folderOpenHook);
            Log.i(TAG, "Successfully hooked Folder lifecycle & setState for seamless opening!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Folder lifecycle: " + t.getMessage());
        }

        // Hook Folder$4 (mOpenListener) onAnimationEnd
        try {
            Class<?> f4Class = XposedHelpers.findClass("com.android.launcher3.folder.Folder$4", cl);
            XposedBridge.hookAllMethods(f4Class, "onAnimationEnd", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object folder = XposedHelpers.getObjectField(param.thisObject, "this$0");
                    if (folder instanceof ViewGroup) {
                        final ViewGroup vg = (ViewGroup) folder;
                        resetFolderIconBackdrops(vg);
                        invalidateIconsInLayout(vg);
                        vg.post(new Runnable() {
                            @Override
                            public void run() {
                                resetFolderIconBackdrops(vg);
                                invalidateIconsInLayout(vg);
                            }
                        });
                    }
                }
            });
            Log.i(TAG, "Successfully hooked Folder$4.onAnimationEnd!");
        } catch (Throwable ignored) {}

        // Hook NTFolderAnimationManager and FolderAnimationManager to update backdrops on EVERY FRAME (120 FPS throttled)
        for (String animMgrClassName : new String[]{
                "com.android.launcher3.folder.NTFolderAnimationManager",
                "com.android.launcher3.folder.FolderAnimationManager"
        }) {
            try {
                Class<?> animMgrClass = XposedHelpers.findClass(animMgrClassName, cl);
                XposedBridge.hookAllMethods(animMgrClass, "getAnimator", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Object result = param.getResult();
                        if (!(result instanceof Animator)) return;
                        Animator anim = (Animator) result;

                        Object folderObj = null;
                        try {
                            folderObj = XposedHelpers.getObjectField(param.thisObject, "folder");
                        } catch (Throwable ignored) {}
                        if (folderObj == null) {
                            try {
                                folderObj = XposedHelpers.getObjectField(param.thisObject, "mFolder");
                            } catch (Throwable ignored) {}
                        }
                        if (!(folderObj instanceof ViewGroup)) return;
                        final ViewGroup folder = (ViewGroup) folderObj;

                        anim.addListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator animation) {
                                resetFolderIconBackdrops(folder);
                                invalidateIconsInLayout(folder);
                                folder.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        resetFolderIconBackdrops(folder);
                                        invalidateIconsInLayout(folder);
                                    }
                                });
                            }
                        });

                        ValueAnimator.AnimatorUpdateListener throttledUpdateListener = new ValueAnimator.AnimatorUpdateListener() {
                            @Override
                            public void onAnimationUpdate(ValueAnimator animation) {
                                long now = SystemClock.uptimeMillis();
                                if (now - lastFolderAnimInvalidateUptime >= 8) {
                                    lastFolderAnimInvalidateUptime = now;
                                    invalidateIconsDrawOnly(folder);
                                }
                            }
                        };

                        if (anim instanceof AnimatorSet) {
                            ArrayList<Animator> children = ((AnimatorSet) anim).getChildAnimations();
                            if (children != null) {
                                for (Animator childAnim : children) {
                                    if (childAnim instanceof ValueAnimator) {
                                        ((ValueAnimator) childAnim).addUpdateListener(throttledUpdateListener);
                                    }
                                }
                            }
                        } else if (anim instanceof ValueAnimator) {
                            ((ValueAnimator) anim).addUpdateListener(throttledUpdateListener);
                        }
                    }
                });
                Log.i(TAG, "Successfully hooked " + animMgrClassName + ".getAnimator for 120 FPS dynamic glass opening!");
            } catch (Throwable ignored) {}
        }

        // --- REAL-TIME DRAG & DROP DYNAMIC WALLPAPER BLUR ---
        try {
            Class<?> dragViewClass = XposedHelpers.findClass("com.android.launcher3.dragndrop.DragView", cl);
            if (dragViewClass != null) {
                XC_MethodHook dragViewInitHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        final View dragView = (View) param.thisObject;
                        DragState ds = getOrCreateDragState(dragView);
                        if (ds != null) {
                            if (param.args != null && param.args.length > 0 && param.args[0] != null) {
                                String argCls = param.args[0].getClass().getName();
                                if (argCls.contains("ItemInfo") || argCls.contains("AppInfo") || argCls.contains("WorkspaceItem")) {
                                    ds.itemInfo = param.args[0];
                                }
                            }
                            if (ds.isAppIcon) {
                                setupDragViewFrostedLayer(dragView, ds);
                            }
                        }
                    }
                };

                // Do NOT hook constructors: wait until setItemInfo and show so dragInfo and itemType are fully initialized
                XposedBridge.hookAllMethods(dragViewClass, "setItemInfo", dragViewInitHook);
                XposedBridge.hookAllMethods(dragViewClass, "show", dragViewInitHook);
                XposedBridge.hookAllMethods(dragViewClass, "onAttachedToWindow", dragViewInitHook);

                XposedBridge.hookAllMethods(dragViewClass, "drawFolderFrostedLayer", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        final View dragView = (View) param.thisObject;
                        if (dragView == null) return;

                        DragState ds = getOrCreateDragState(dragView);
                        if (ds != null && ds.isAppIcon) {
                            // Cancel native drawFolderFrostedLayer because draw hook manages the frosted layer
                            param.setResult(null);
                        }
                    }
                });

                XposedBridge.hookAllMethods(dragViewClass, "draw", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (!sPrefDragBlur || !sPrefIconGenEnabled) return;
                        final View dragView = (View) param.thisObject;
                        if (dragView == null) return;
                        DragState ds = getOrCreateDragState(dragView);
                        if (ds == null || !ds.isAppIcon) return;

                        Canvas canvas = (Canvas) param.args[0];
                        if (canvas == null) return;

                        // 1. Ensure DragState frostedDrawable & glyph are initialized BEFORE applying live mScaledMaskPath bounds
                        if (ds.frostedDrawable == null || ds.blurBounds == null
                                || ds.lastWidth != dragView.getWidth() || ds.lastHeight != dragView.getHeight()) {
                            setupDragViewFrostedLayer(dragView, ds);
                        }

                        // 2. Inspect mScaledMaskPath so frosted circle & glyph always match exact live icon bounds from frame 1
                        Path scaledMask = null;
                        try {
                            Object m = (dragViewScaledMaskPathField != null)
                                    ? dragViewScaledMaskPathField.get(dragView)
                                    : XposedHelpers.getObjectField(dragView, "mScaledMaskPath");
                            if (m instanceof Path) scaledMask = (Path) m;
                        } catch (Throwable ignored) {}

                        if (scaledMask != null) {
                            scaledMask.computeBounds(floatingClipRectF, true);
                            if (floatingClipRectF.width() > 10f && floatingClipRectF.height() > 10f) {
                                int ml = Math.round(floatingClipRectF.left);
                                int mt = Math.round(floatingClipRectF.top);
                                int mr = Math.round(floatingClipRectF.right);
                                int mb = Math.round(floatingClipRectF.bottom);
                                if (ds.blurBounds == null) {
                                    ds.blurBounds = new Rect(ml, mt, mr, mb);
                                } else {
                                    ds.blurBounds.set(ml, mt, mr, mb);
                                }
                                ds.radius = Math.min(ds.blurBounds.width(), ds.blurBounds.height()) / 2.0f;
                                if (ds.frostedDrawable != null && setClipRadiusMethod != null) {
                                    try {
                                        setClipRadiusMethod.invoke(ds.frostedDrawable, ds.radius);
                                    } catch (Throwable ignored) {}
                                }
                            }
                        }

                        // 3. Build a single unified circular clip path from ds.blurBounds so frosted circle & glyph NEVER split or clip each other (fixes drop-frame clipping!)
                        boolean hasUnifiedBounds = (ds.blurBounds != null && !ds.blurBounds.isEmpty());
                        if (hasUnifiedBounds) {
                            floatingClipRectF.set(ds.blurBounds);
                            floatingClipPath.rewind();
                            floatingClipPath.addRoundRect(floatingClipRectF, ds.radius, ds.radius, Path.Direction.CW);
                        }

                        int blurSave = canvas.save();
                        if (hasUnifiedBounds) {
                            canvas.clipPath(floatingClipPath);
                        } else if (scaledMask != null) {
                            canvas.clipPath(scaledMask);
                        }
                        drawAppIconFrostedLayer(dragView, ds, canvas);
                        canvas.restoreToCount(blurSave);

                        // 4. Mark mHasDrawn = true
                        try {
                            if (dragViewHasDrawnField != null) {
                                dragViewHasDrawnField.set(dragView, Boolean.TRUE);
                            } else {
                                XposedHelpers.setObjectField(dragView, "mHasDrawn", Boolean.TRUE);
                            }
                        } catch (Throwable ignored) {}

                        if (ds.glyph != null && !ds.glyph.isRecycled()) {
                            // Anchor glyph strictly to ds.blurBounds center & exact 1:1 icon diameter (zero jump & zero drop clipping!)
                            Rect bRect = ds.blurBounds;
                            float cx, cy, half;
                            if (bRect != null && !bRect.isEmpty()) {
                                cx = bRect.exactCenterX();
                                cy = bRect.exactCenterY();
                                // Reverse the 4.4% circular inset so glyph size is 1:1 with desktop icon
                                float fullIconDiameter = Math.min(bRect.width(), bRect.height()) / 0.912f;
                                half = fullIconDiameter * 0.5f;
                            } else {
                                cx = dragView.getWidth() * 0.5f;
                                cy = dragView.getHeight() * 0.5f;
                                half = Math.min(dragView.getWidth(), dragView.getHeight()) * 0.5f;
                            }
                            if (half > 0f) {
                                int save = canvas.save();
                                if (hasUnifiedBounds) {
                                    canvas.clipPath(floatingClipPath);
                                }
                                floatingGlyphDstRectF.set(cx - half, cy - half, cx + half, cy + half);
                                if (ds.isColorGlass) {
                                    liveIconDrawPaint.setColorFilter(null);
                                } else {
                                    boolean dragDark = (lastSeenUiMode != -1)
                                            ? (lastSeenUiMode == Configuration.UI_MODE_NIGHT_YES)
                                            : ds.isDark;
                                    liveIconDrawPaint.setColorFilter(dragDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER);
                                }
                                liveIconDrawPaint.setAlpha(255);
                                canvas.drawBitmap(ds.glyph, null, floatingGlyphDstRectF, liveIconDrawPaint);
                                canvas.restoreToCount(save);
                            }
                            try {
                                Object badge = (dragViewBadgeField != null)
                                        ? dragViewBadgeField.get(dragView)
                                        : XposedHelpers.getObjectField(dragView, "mBadge");
                                if (badge instanceof Drawable) {
                                    ((Drawable) badge).draw(canvas);
                                }
                            } catch (Throwable ignored) {}
                        } else if (scaledMask != null) {
                            int save = canvas.save();
                            canvas.clipPath(scaledMask);
                            try {
                                Object fg = (dragViewFgSpringField != null)
                                        ? dragViewFgSpringField.get(dragView)
                                        : XposedHelpers.getObjectField(dragView, "mFgSpringDrawable");
                                if (fg instanceof Drawable) {
                                    ((Drawable) fg).draw(canvas);
                                }
                            } catch (Throwable ignored) {}
                            canvas.restoreToCount(save);
                            try {
                                Object badge = (dragViewBadgeField != null)
                                        ? dragViewBadgeField.get(dragView)
                                        : XposedHelpers.getObjectField(dragView, "mBadge");
                                if (badge instanceof Drawable) {
                                    ((Drawable) badge).draw(canvas);
                                }
                            } catch (Throwable ignored) {}
                        } else {
                            // If mScaledMaskPath is not ready yet, render content view
                            try {
                                Object content = (dragViewContentField != null)
                                        ? dragViewContentField.get(dragView)
                                        : XposedHelpers.getObjectField(dragView, "mContent");
                                if (content instanceof View) {
                                    ((View) content).draw(canvas);
                                }
                            } catch (Throwable ignored) {}
                        }

                        // CANCEL native draw method so mBgSpringDrawable is NEVER drawn!
                        param.setResult(null);
                    }
                });

                Log.i(TAG, "Successfully hooked DragView for 120 FPS dynamic Drag & Drop wallpaper blur!");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook DragView: " + t.getMessage());
        }

        // --- AUTHENTIC FROSTED BLUR ON LONG-PRESS POPUP HIGHLIGHT ---
        try {
            Class<?> ntArrowPopupClass = XposedHelpers.findClass("com.nothing.launcher.popup.NTArrowPopup", cl);
            if (ntArrowPopupClass != null) {
                XposedBridge.hookAllMethods(ntArrowPopupClass, "createHighlightView", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        final View highlightView = (View) param.getResult();
                        if (highlightView == null) return;

                        Object arg0 = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                        int iconSize = 0;
                        if (arg0 != null) {
                            try {
                                iconSize = ((Integer) XposedHelpers.callMethod(arg0, "getIconSize")).intValue();
                            } catch (Throwable ignored) {}
                        }
                        if (iconSize <= 0) {
                            iconSize = highlightView.getWidth();
                        }
                        if (iconSize <= 0) {
                            ViewGroup.LayoutParams lp = highlightView.getLayoutParams();
                            if (lp != null && lp.width > 0) iconSize = lp.width;
                        }
                        if (iconSize <= 0) iconSize = 192;

                        final Drawable bg = highlightView.getBackground();
                        if (!sPrefIconGenEnabled || !sPrefWorkspaceBlur) return;

                        Context ctx = highlightView.getContext();
                        int uiMode = (lastSeenUiMode != -1)
                                ? lastSeenUiMode
                                : (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK);
                        boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);

                        Drawable glyphDrawable = bg;
                        Object itemTag = null;
                        if (param.args != null) {
                            for (Object arg : param.args) {
                                if (arg instanceof View && ((View) arg).getTag() != null) {
                                    itemTag = ((View) arg).getTag();
                                    break;
                                }
                            }
                        }
                        if (itemTag == null && param.thisObject != null) {
                            for (String fn : new String[]{"mOriginalIcon", "mIconView", "originalIcon"}) {
                                try {
                                    Object ov = XposedHelpers.getObjectField(param.thisObject, fn);
                                    if (ov instanceof View && ((View) ov).getTag() != null) {
                                        itemTag = ((View) ov).getTag();
                                        break;
                                    }
                                } catch (Throwable ignored) {}
                            }
                        }
                        if (itemTag != null) {
                            boolean[] isColor = new boolean[1];
                            Bitmap popupGlyph = resolveGlyphForItemInfo(ctx, itemTag, iconSize, isDark, isColor);
                            if (popupGlyph != null && !popupGlyph.isRecycled()) {
                                BitmapDrawable bd = new BitmapDrawable(ctx.getResources(), popupGlyph);
                                bd.setColorFilter(isColor[0] ? null : (isDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER));
                                glyphDrawable = bd;
                            } else if (bg != null) {
                                sanitizeDragIconDrawable(bg);
                            }
                        } else if (bg != null) {
                            sanitizeDragIconDrawable(bg);
                        }

                        GlassStyleConfig.disableForceDark(highlightView);
                        Object provider = getFrostedProvider(ctx, highlightView.getClass().getClassLoader());
                        if (provider != null && drawableClass != null) {
                            final Drawable frostedDrawable = (Drawable) XposedHelpers.newInstance(drawableClass, ctx, provider);
                            if (frostedDrawable != null) {
                                frostedDrawable.setCallback(null);
                                if (setAnimateEntranceMethod != null) {
                                    setAnimateEntranceMethod.invoke(frostedDrawable, false);
                                }
                                if (completeTransitionNowMethod != null) {
                                    completeTransitionNowMethod.invoke(frostedDrawable);
                                }
                                if (onThemeChangedMethod != null) {
                                    try { onThemeChangedMethod.invoke(frostedDrawable); } catch (Throwable ignored) {}
                                }

                                final int inset = Math.round(iconSize * 0.044f);
                                final int blurSize = Math.max(1, iconSize - inset * 2);
                                final float radius = blurSize / 2.0f;
                                frostedDrawable.setBounds(0, 0, blurSize, blurSize);
                                if (setClipRadiusMethod != null) {
                                    setClipRadiusMethod.invoke(frostedDrawable, radius);
                                }

                                if (glyphDrawable != null) {
                                    final Drawable finalGlyphDrawable = glyphDrawable;
                                    final int fallbackIconSize = iconSize;
                                    finalGlyphDrawable.setBounds(0, 0, fallbackIconSize, fallbackIconSize);
                                    final int[] popupLoc = new int[2];
                                    LayerDrawable layer = new LayerDrawable(new Drawable[]{ frostedDrawable, finalGlyphDrawable }) {
                                        @Override
                                        public void draw(Canvas canvas) {
                                            int curW = highlightView.getWidth();
                                            int curH = highlightView.getHeight();
                                            int curSize = (curW > 0 && curH > 0) ? Math.min(curW, curH) : fallbackIconSize;
                                            int curInset = Math.round(curSize * 0.044f);
                                            int curBlurSize = Math.max(1, curSize - curInset * 2);
                                            float curRadius = curBlurSize / 2.0f;
                                            try {
                                                highlightView.getLocationOnScreen(popupLoc);
                                                if (setClipRadiusMethod != null) {
                                                    setClipRadiusMethod.invoke(frostedDrawable, curRadius);
                                                }
                                                if (updateOffsetMethod != null) {
                                                    updateOffsetMethod.invoke(frostedDrawable, (float) (popupLoc[0] + curInset), (float) (popupLoc[1] + curInset));
                                                }
                                                if (completeTransitionNowMethod != null) {
                                                    completeTransitionNowMethod.invoke(frostedDrawable);
                                                }
                                            } catch (Throwable ignored) {}
                                            canvas.save();
                                            canvas.translate(curInset, curInset);
                                            frostedDrawable.setBounds(0, 0, curBlurSize, curBlurSize);
                                            frostedDrawable.draw(canvas);
                                            canvas.restore();
                                            finalGlyphDrawable.setBounds(0, 0, curSize, curSize);
                                            finalGlyphDrawable.draw(canvas);
                                        }
                                    };
                                    layer.setLayerInset(0, inset, inset, inset, inset);
                                    highlightView.setBackground(layer);
                                }
                            }
                        }
                    }
                });
                Log.i(TAG, "Successfully hooked NTArrowPopup.createHighlightView for frosted popup highlight!");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook NTArrowPopup: " + t.getMessage());
        }

        // 4. Hook FastBitmapDrawable.draw and delegates to sanitize plates and enforce theme colors
        try {
            Class<?> fbdClass = XposedHelpers.findClass("com.android.launcher3.icons.FastBitmapDrawable", cl);
            XC_MethodHook cleanHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    cleanDrawableIcon(param.thisObject);
                }
            };
            XposedBridge.hookAllMethods(fbdClass, "draw", cleanHook);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook FastBitmapDrawable: " + t.getMessage());
        }

        // 4b. Hook ThemedIconDelegate.drawContent so Built-in Live Icon Generator renders
        // our 100%-centered generated bitmap directly into full bounds (fixes top-left offset in Home & App Drawer!)
        try {
            Class<?> themedDelCls = XposedHelpers.findClass("com.android.launcher3.icons.mono.ThemedIconDelegate", cl);
            XposedBridge.hookAllMethods(themedDelCls, "drawContent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!sPrefIconGenEnabled) return;
                    if (param.args == null || param.args.length < 5) return;
                    Object bitmapInfo = param.args[0];
                    Boolean isColorGlass = (bitmapInfo != null) ? generatedColorGlassInfos.get(bitmapInfo) : null;
                    if (isColorGlass == null) return;
                    Canvas canvas = (Canvas) param.args[2];
                    Rect bounds = (Rect) param.args[3];
                    if (canvas == null || bounds == null) return;
                    Bitmap bmp = (Bitmap) ((bitmapInfoIconField != null)
                            ? bitmapInfoIconField.get(bitmapInfo)
                            : XposedHelpers.getObjectField(bitmapInfo, "icon"));
                    if (bmp != null && !bmp.isRecycled()) {
                        if (isColorGlass) {
                            liveIconDrawPaint.setColorFilter(null);
                        } else {
                            boolean isDark = (lastSeenUiMode == Configuration.UI_MODE_NIGHT_YES);
                            liveIconDrawPaint.setColorFilter(isDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER);
                        }
                        liveIconDrawPaint.setAlpha(255);
                        canvas.drawBitmap(bmp, null, bounds, liveIconDrawPaint);
                        param.setResult(null);
                    }
                }
            });
            Log.i(TAG, "Successfully hooked ThemedIconDelegate.drawContent for centered Live Icon rendering!");
        } catch (Throwable t) {
            Log.w(TAG, "Could not hook ThemedIconDelegate.drawContent: " + t.getMessage());
        }

        // 4c. Hook ClipIconView & FloatingIconView for live frosted glass open/close app animation
        // (hides desktop icon backdrop during flight + sub-pixel float glyph rendering with zero jitter!)
        try {
            final Class<?> clipIconCls = XposedHelpers.findClass("com.android.launcher3.views.ClipIconView", cl);
            final Class<?> floatingIconCls = XposedHelpers.findClass("com.android.launcher3.views.FloatingIconView", cl);
            final Field civBgField = findFieldRecursive(clipIconCls, "mBackground");
            final Field civFgField = findFieldRecursive(clipIconCls, "mForeground");
            final Field civIsFolderField = findFieldRecursive(clipIconCls, "mIsFolderIcon");
            final Field civOutlineField = findFieldRecursive(clipIconCls, "mOutline");
            final Field civCornerRadiusField = findFieldRecursive(clipIconCls, "mTaskCornerRadius");
            final Field civFinalBoundsField = findFieldRecursive(clipIconCls, "mFinalDrawableBounds");
            final Field fivOrigIconField = findFieldRecursive(floatingIconCls, "mOriginalIcon");
            final Field fivClipViewField = findFieldRecursive(floatingIconCls, "mClipIconView");

            XposedBridge.hookAllMethods(clipIconCls, "setIcon", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    View clipView = (View) param.thisObject;
                    if (clipView == null) return;
                    releaseFloatingOrigIcon(clipView);
                    floatingAnimStates.remove(clipView);

                    // Leave folder open/close animations to Nothing OS's native mFolderFrostedDrawable
                    try {
                        if (civIsFolderField != null && Boolean.TRUE.equals(civIsFolderField.get(clipView))) {
                            return;
                        }
                    } catch (Throwable ignored) {}

                    // When built-in generator is OFF, keep 100% stock white/dark launch animation
                    if (!sPrefIconGenEnabled) return;

                    // Resolve original icon view from parent FloatingIconView
                    View origView = null;
                    try {
                        ViewParent vp = clipView.getParent();
                        if (vp != null && fivOrigIconField != null
                                && vp.getClass().getName().contains("FloatingIconView")) {
                            Object ov = fivOrigIconField.get(vp);
                            if (ov instanceof View) origView = (View) ov;
                        }
                    } catch (Throwable ignored) {}
                    if (origView == null) return;

                    // Respect workspace / folder / all-apps blur toggles
                    int vt = getViewType(origView);
                    if (vt == VIEW_TYPE_WORKSPACE && !sPrefWorkspaceBlur) return;
                    if (vt == VIEW_TYPE_FOLDER && !sPrefFolderBlur) return;
                    if (vt == VIEW_TYPE_ALL_APPS && !sPrefAllAppsMono) return;
                    if (vt != VIEW_TYPE_WORKSPACE && vt != VIEW_TYPE_FOLDER && vt != VIEW_TYPE_ALL_APPS) return;

                    ComponentName comp = extractComponentFromView(origView);
                    String pkg = (comp != null) ? comp.getPackageName() : extractPackageFromView(origView);
                    if (comp == null && pkg == null) return;

                    String effStyle = LiveIconGenerator.resolveEffectiveStyle(pkg, styleFor(vt), sIconOverrides);
                    if (BlurPrefs.ICON_STYLE_SYSTEM.equals(effStyle)) return;

                    Context ctx = clipView.getContext();
                    if (ctx == null) return;
                    int uiMode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                    boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);

                    int targetSize = 259;
                    try {
                        if (civFinalBoundsField != null) {
                            Rect fb = (Rect) civFinalBoundsField.get(clipView);
                            if (fb != null && fb.width() > 48 && fb.width() <= 384) {
                                targetSize = Math.max(fb.width(), fb.height());
                            }
                        }
                    } catch (Throwable ignored) {}

                    Bitmap glyph = null;
                    if (!BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(effStyle)) {
                        try {
                            Object origIconObj = XposedHelpers.callMethod(origView, "getIcon");
                            if (origIconObj != null) {
                                Object origInfo = (fbdBitmapInfoField != null)
                                        ? fbdBitmapInfoField.get(origIconObj)
                                        : XposedHelpers.getObjectField(origIconObj, "bitmapInfo");
                                boolean[] fromLight = new boolean[1];
                                Bitmap sysMono = extractSystemMonoBitmap(origInfo, isDark, fromLight);
                                if (sysMono != null) {
                                    glyph = LiveIconGenerator.normalizeSystemMonoGlyph(
                                            sysMono, scaleFor(vt), targetSize, isDark, fromLight[0]);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (glyph == null) {
                        glyph = LiveIconGenerator.generateIcon(
                                ctx, comp, pkg, effStyle, scaleFor(vt), contrastFor(vt), targetSize);
                    }
                    if (glyph == null || glyph.isRecycled()) return;

                    try {
                        // Silence both adaptive layers with independent instances so ClipIconView bounds never leak into DragView!
                        if (civBgField != null) {
                            civBgField.set(clipView, new ColorDrawable(0));
                        }
                        if (civFgField != null) {
                            civFgField.set(clipView, new ColorDrawable(0));
                        }
                        floatingAnimStates.put(clipView, new FloatingAnimState(
                                glyph, BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(effStyle), isDark));
                        floatingOrigIconMap.put(clipView, origView);
                        activeAnimatingOrigIcons.add(origView);
                        origView.invalidate();
                    } catch (Throwable ignored) {}
                }
            });

            XposedBridge.hookAllMethods(clipIconCls, "draw", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    View clipView = (View) param.thisObject;
                    if (clipView == null || !sPrefIconGenEnabled) return;
                    FloatingAnimState st = floatingAnimStates.get(clipView);
                    if (st == null || st.glyph == null || st.glyph.isRecycled()) return;
                    Canvas canvas = (Canvas) param.args[0];
                    if (canvas == null || !canvas.isHardwareAccelerated()) return;

                    Context ctx = clipView.getContext();
                    Object provider = getFrostedProvider(ctx, clipView.getClass().getClassLoader());
                    if (provider == null || drawableClass == null || setClipRadiusMethod == null || updateOffsetMethod == null) {
                        return;
                    }

                    Rect outline = null;
                    float cornerRadius = 0f;
                    try {
                        if (civOutlineField != null) outline = (Rect) civOutlineField.get(clipView);
                        if (civCornerRadiusField != null) cornerRadius = civCornerRadiusField.getFloat(clipView);
                    } catch (Throwable ignored) {}

                    int rawLeft, rawTop, rawW, rawH;
                    if (outline != null && !outline.isEmpty()) {
                        rawLeft = outline.left;
                        rawTop = outline.top;
                        rawW = outline.width();
                        rawH = outline.height();
                    } else {
                        rawLeft = 0;
                        rawTop = 0;
                        rawW = clipView.getWidth();
                        rawH = clipView.getHeight();
                    }
                    if (rawW <= 0 || rawH <= 0) return;
                    if (cornerRadius <= 0f) {
                        cornerRadius = Math.min(rawW, rawH) / 2.0f;
                    }

                    // Smoothly match the desktop icon's 4.4% circular inset when near-circular,
                    // fading to 0 inset as the icon expands into the full app window rectangle.
                    float minDim = Math.min(rawW, rawH);
                    float maxDim = Math.max(rawW, rawH);
                    float squareness = minDim / maxDim;
                    float roundness = Math.min(1.0f, cornerRadius / (minDim * 0.5f));
                    float iconPhase = Math.max(0f, Math.min(1f, (squareness - 0.75f) / 0.25f)) * roundness;
                    int insetPx = Math.round(minDim * 0.044f * iconPhase);

                    int blurLeft = rawLeft + insetPx;
                    int blurTop = rawTop + insetPx;
                    int blurW = rawW - insetPx * 2;
                    int blurH = rawH - insetPx * 2;
                    float blurRadius = Math.max(1f, cornerRadius - insetPx);
                    if (blurW <= 0 || blurH <= 0) return;

                    try {
                        Drawable fd = floatingFrostedDrawables.get(clipView);
                        if (fd == null) {
                            fd = (Drawable) XposedHelpers.newInstance(drawableClass, ctx, provider);
                            if (fd != null) {
                                fd.setCallback(null);
                                if (setAnimateEntranceMethod != null) {
                                    setAnimateEntranceMethod.invoke(fd, false);
                                }
                                if (completeTransitionNowMethod != null) {
                                    completeTransitionNowMethod.invoke(fd);
                                }
                                floatingFrostedDrawables.put(clipView, fd);
                            }
                        }
                        if (fd != null) {
                            clipView.getLocationOnScreen(floatingScreenLoc);
                            fd.setBounds(0, 0, blurW, blurH);
                            setClipRadiusMethod.invoke(fd, blurRadius);
                            updateOffsetMethod.invoke(fd, (float) (floatingScreenLoc[0] + blurLeft), (float) (floatingScreenLoc[1] + blurTop));
                            canvas.save();
                            canvas.translate(blurLeft, blurTop);
                            fd.draw(canvas);
                            canvas.restore();
                        }

                        // Sub-pixel float glyph rendering centered on the outline (zero integer-rounding jitter!)
                        float cx = rawLeft + rawW * 0.5f;
                        float cy = rawTop + rawH * 0.5f;
                        float halfGlyph = minDim * 0.5f;
                        floatingGlyphDstRectF.set(cx - halfGlyph, cy - halfGlyph, cx + halfGlyph, cy + halfGlyph);
                        floatingClipRectF.set(blurLeft, blurTop, blurLeft + blurW, blurTop + blurH);
                        floatingClipPath.rewind();
                        floatingClipPath.addRoundRect(floatingClipRectF, blurRadius, blurRadius, Path.Direction.CW);

                        if (st.isColorGlass) {
                            liveIconDrawPaint.setColorFilter(null);
                        } else {
                            liveIconDrawPaint.setColorFilter(st.isDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER);
                        }
                        liveIconDrawPaint.setAlpha(255);

                        int save = canvas.save();
                        canvas.clipPath(floatingClipPath);
                        canvas.drawBitmap(st.glyph, null, floatingGlyphDstRectF, liveIconDrawPaint);
                        canvas.restoreToCount(save);
                    } catch (Throwable ignored) {}
                }
            });

            XposedBridge.hookAllMethods(clipIconCls, "recycle", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    View clipView = (View) param.thisObject;
                    if (clipView != null) {
                        releaseFloatingOrigIcon(clipView);
                        floatingAnimStates.remove(clipView);
                    }
                }
            });

            // Also release desktop icon immediately when FloatingIconView.finish() runs (seamless last-frame swap!)
            XposedBridge.hookAllMethods(floatingIconCls, "finish", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object fiv = param.thisObject;
                    if (fiv == null) return;
                    try {
                        if (fivClipViewField != null) {
                            Object cv = fivClipViewField.get(fiv);
                            if (cv instanceof View) {
                                releaseFloatingOrigIcon((View) cv);
                                floatingAnimStates.remove(cv);
                            }
                        }
                        if (fivOrigIconField != null) {
                            Object ov = fivOrigIconField.get(fiv);
                            if (ov instanceof View && activeAnimatingOrigIcons.remove(ov)) {
                                ((View) ov).invalidate();
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            Log.i(TAG, "Successfully hooked ClipIconView & FloatingIconView for seamless 120 FPS frosted launch animation!");
        } catch (Throwable t) {
            Log.w(TAG, "Could not hook ClipIconView: " + t.getMessage());
        }

        // 5. Hook TextView.onDraw with fast Class.isInstance(BubbleTextView) check
        // (immune to ART AOT inlining of BubbleTextView.onDraw into DoubleShadowBubbleTextView):
        try {
            Class<?> btvCls = null;
            try {
                btvCls = XposedHelpers.findClass("com.android.launcher3.BubbleTextView", cl);
            } catch (Throwable ignored) {}
            final Class<?> btvClassRef = btvCls;

            XC_MethodHook iconOnDrawHook = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        Object obj = param.thisObject;
                        if (obj == null) return;
                        if (btvClassRef != null) {
                            if (!btvClassRef.isInstance(obj)) return;
                        } else if (!obj.getClass().getName().contains("BubbleTextView")) {
                            return;
                        }

                        TextView view = (TextView) obj;
                        Canvas canvas = (Canvas) param.args[0];
                        if (canvas == null) return;

                        // Never render frosted backdrop into software canvas (used by Launcher for drag bitmap capture & snapshots)
                        if (!canvas.isHardwareAccelerated()) {
                            return;
                        }

                        // Hide desktop icon backdrop while FloatingIconView is animating this icon (or when icon is hidden)
                        if (view.getAlpha() < 0.05f || activeAnimatingOrigIcons.contains(view)) {
                            return;
                        }
                        if (btvIsIconVisibleField != null) {
                            try {
                                if (!btvIsIconVisibleField.getBoolean(view)) {
                                    return;
                                }
                            } catch (Throwable ignored) {}
                        }

                        // Never render a backdrop for BubbleTextView inside FolderIcon (desktop closed folder preview)
                        ViewParent parent = view.getParent();
                        if (parent != null && parent.getClass().getName().contains("FolderIcon")) {
                            return;
                        }

                        // Fast-path cached icon bounds validated against current view dimensions & padding
                        // (prevents stale off-center plates when RecyclerView recycles or re-layouts BubbleTextView)
                        int viewW = view.getWidth();
                        int viewH = view.getHeight();
                        if (viewW <= 0 || viewH <= 0) {
                            return;
                        }
                        int padTop = view.getPaddingTop();
                        int padLeft = view.getPaddingLeft();
                        CachedIconBounds cachedBounds = iconBoundsCache.get(view);
                        Rect blurBounds = (cachedBounds != null && cachedBounds.viewW == viewW && cachedBounds.viewH == viewH
                                && cachedBounds.paddingTop == padTop && cachedBounds.paddingLeft == padLeft)
                                ? cachedBounds.blurBounds : null;

                        if (blurBounds == null) {
                            Rect iconBounds = new Rect();
                            try {
                                if (btvGetIconBoundsMethod != null) {
                                    btvGetIconBoundsMethod.invoke(view, iconBounds);
                                } else {
                                    XposedHelpers.callMethod(view, "getIconBounds", iconBounds);
                                }
                            } catch (Throwable ignored) {}

                            int iconSize = 0;
                            try {
                                Object sz = (btvGetIconSizeMethod != null)
                                        ? btvGetIconSizeMethod.invoke(view)
                                        : XposedHelpers.callMethod(view, "getIconSize");
                                if (sz instanceof Integer) {
                                    iconSize = (Integer) sz;
                                }
                            } catch (Throwable ignored) {}

                            if (iconBounds.isEmpty()) {
                                if (iconSize > 0) {
                                    int left = (viewW - iconSize) / 2;
                                    int top = padTop;
                                    iconBounds.set(left, top, left + iconSize, top + iconSize);
                                } else {
                                    Drawable[] cds = view.getCompoundDrawables();
                                    if (cds != null && cds.length > 1 && cds[1] != null) {
                                        Rect b = cds[1].getBounds();
                                        if (b != null && !b.isEmpty()) {
                                            int bWidth = b.width();
                                            int left = (viewW - bWidth) / 2;
                                            int top = padTop;
                                            iconBounds.set(left, top, left + bWidth, top + bWidth);
                                        }
                                    }
                                }
                            }

                            if (iconBounds.isEmpty() || iconBounds.width() <= 0 || iconBounds.height() <= 0) {
                                return;
                            }

                            int inset = Math.round(iconBounds.width() * 0.044f);
                            blurBounds = new Rect(iconBounds);
                            blurBounds.inset(inset, inset);
                            iconBoundsCache.put(view, new CachedIconBounds(blurBounds, viewW, viewH, padTop, padLeft));
                        }

                        Context context = view.getContext();
                        float cornerRadius = blurBounds.width() / 2.0f;

                        int viewType = getViewType(view);

                        if (viewType == VIEW_TYPE_ALL_APPS) {
                            if (!sPrefAllAppsMono || !sPrefIconGenEnabled) return;
                            // If this app is overridden to "system", keep stock icon untouched
                            ComponentName appComp = extractComponentFromView(view);
                            String appPkg = (appComp != null) ? appComp.getPackageName() : extractPackageFromView(view);
                            if (appPkg != null && BlurPrefs.ICON_STYLE_SYSTEM.equals(
                                    LiveIconGenerator.resolveEffectiveStyle(appPkg, styleFor(viewType), sIconOverrides))) {
                                return;
                            }

                            int uiMode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                            if (lastSeenUiMode != -1 && uiMode != lastSeenUiMode) {
                                handleThemeTransition(context, uiMode);
                            } else if (lastSeenUiMode == -1) {
                                lastSeenUiMode = uiMode;
                            }
                            boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
                            int plateColor;
                            try {
                                plateColor = context.getColor(isDark ? android.R.color.system_neutral1_900 : android.R.color.system_neutral1_50);
                            } catch (Throwable t) {
                                plateColor = isDark ? 0xFF1B1B1B : 0xFFF1F1F1;
                            }
                            allAppsPlatePaint.setColor(plateColor);

                            canvas.save();
                            canvas.translate(blurBounds.left, blurBounds.top);
                            canvas.drawRoundRect(0, 0, blurBounds.width(), blurBounds.height(), cornerRadius, cornerRadius, allAppsPlatePaint);
                            canvas.restore();
                            return;
                        }

                        // If not Workspace or Folder (e.g. inside a widget sheet or popup), DO NOT DRAW BACKDROP!
                        if (viewType != VIEW_TYPE_WORKSPACE && viewType != VIEW_TYPE_FOLDER) {
                            return;
                        }

                        // When Built-in Icon Generator is OFF, return 100% stock system icons (white/grey plates)
                        if (!sPrefIconGenEnabled) {
                            return;
                        }

                        // Respect live workspace / folder blur toggles
                        if (viewType == VIEW_TYPE_WORKSPACE && !sPrefWorkspaceBlur) {
                            return;
                        }
                        if (viewType == VIEW_TYPE_FOLDER && !sPrefFolderBlur) {
                            return;
                        }

                        // If this specific app is overridden to "system", skip drawing frosted backdrop behind it
                        ComponentName viewComp = extractComponentFromView(view);
                        String viewPkg = (viewComp != null) ? viewComp.getPackageName() : extractPackageFromView(view);
                        if (viewPkg != null && BlurPrefs.ICON_STYLE_SYSTEM.equals(
                                LiveIconGenerator.resolveEffectiveStyle(viewPkg, styleFor(viewType), sIconOverrides))) {
                            return;
                        }

                        Object provider = getFrostedProvider(context, view.getClass().getClassLoader());
                        if (provider == null) {
                            return;
                        }

                        if (drawableClass == null || setClipRadiusMethod == null || updateOffsetMethod == null) {
                            return;
                        }

                        boolean inFolder = (viewType == VIEW_TYPE_FOLDER);
                        float targetX;
                        float targetY;

                        if (inFolder) {
                            // --- FOLDER ICONS ---
                            // Always use live screen location so that backdrop is 100% anchored to the wallpaper behind the folder.
                            view.getLocationOnScreen(screenLocation);
                            targetX = screenLocation[0] + blurBounds.left;
                            targetY = screenLocation[1] + blurBounds.top;
                        } else {
                            // --- WORKSPACE & HOTSEAT ICONS ---
                            // Live 120 FPS tracking during horizontal page swipes (matching native Nothing OS widgets),
                            // while holding resting coordinates only during app launch/close scale animations.
                            float[] cached = cachedRestOffsets.get(view);
                            boolean scaling = isViewScaling(view);

                            if (!scaling) {
                                view.getLocationOnScreen(screenLocation);
                                targetX = screenLocation[0] + blurBounds.left;
                                targetY = screenLocation[1] + blurBounds.top;
                                if (cached == null) {
                                    cached = new float[]{targetX, targetY};
                                    cachedRestOffsets.put(view, cached);
                                } else {
                                    cached[0] = targetX;
                                    cached[1] = targetY;
                                }
                            } else {
                                if (cached != null) {
                                    targetX = cached[0];
                                    targetY = cached[1];
                                } else {
                                    computeRestingLocation(view, screenLocation);
                                    targetX = screenLocation[0] + blurBounds.left;
                                    targetY = screenLocation[1] + blurBounds.top;
                                    cachedRestOffsets.put(view, new float[]{targetX, targetY});
                                }
                            }
                        }

                        try {
                            GlassStyleConfig.disableForceDark(view);
                            BackdropState state = backdropStates.get(view);
                            if (state == null) {
                                Drawable frostedDrawable = (Drawable) XposedHelpers.newInstance(drawableClass, context, provider);
                                if (frostedDrawable != null) {
                                    frostedDrawable.setCallback(null);
                                    if (setAnimateEntranceMethod != null) {
                                        setAnimateEntranceMethod.invoke(frostedDrawable, false);
                                    }
                                    if (completeTransitionNowMethod != null) {
                                        completeTransitionNowMethod.invoke(frostedDrawable);
                                    }
                                    if (onThemeChangedMethod != null) {
                                        try { onThemeChangedMethod.invoke(frostedDrawable); } catch (Throwable ignored) {}
                                    }
                                    state = new BackdropState(frostedDrawable);
                                    backdropStates.put(view, state);
                                }
                            }

                            if (state != null && state.drawable != null) {
                                state.drawable.setCallback(null);

                                int currentUiMode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                                if (lastSeenUiMode != -1 && currentUiMode != lastSeenUiMode) {
                                    handleThemeTransition(context, currentUiMode);
                                } else if (lastSeenUiMode == -1) {
                                    lastSeenUiMode = currentUiMode;
                                }

                                boolean uiModeChanged = (state.lastUiMode != currentUiMode);
                                if (uiModeChanged) {
                                    if (onThemeChangedMethod != null) {
                                        try {
                                            onThemeChangedMethod.invoke(state.drawable);
                                        } catch (Throwable ignored) {}
                                    }
                                    state.lastUiMode = currentUiMode;
                                    state.forceUpdateOnNextDraw = true;
                                }

                                updateWallpaperCache(provider);

                                boolean needsUpdate = uiModeChanged || state.forceUpdateOnNextDraw ||
                                        (Math.abs(state.lastTargetX - targetX) > 0.1f) ||
                                        (Math.abs(state.lastTargetY - targetY) > 0.1f) ||
                                        (Math.abs(state.lastRadius - cornerRadius) > 0.1f) ||
                                        (Math.abs(state.lastWpOffsetX - cachedWallpaperOffsetX) > 0.1f) ||
                                        (state.lastBitmap != cachedBlurredWallpaper);

                                if (needsUpdate) {
                                    if (setAnimateEntranceMethod != null) {
                                        setAnimateEntranceMethod.invoke(state.drawable, false);
                                    }
                                    setClipRadiusMethod.invoke(state.drawable, cornerRadius);
                                    updateOffsetMethod.invoke(state.drawable, targetX, targetY);
                                    if (completeTransitionNowMethod != null) {
                                        completeTransitionNowMethod.invoke(state.drawable);
                                    }
                                    state.lastTargetX = targetX;
                                    state.lastTargetY = targetY;
                                    state.lastRadius = cornerRadius;
                                    state.lastWpOffsetX = cachedWallpaperOffsetX;
                                    state.lastBitmap = cachedBlurredWallpaper;
                                    state.forceUpdateOnNextDraw = false;
                                }

                                canvas.save();
                                canvas.translate(blurBounds.left, blurBounds.top);
                                state.drawable.setBounds(0, 0, blurBounds.width(), blurBounds.height());
                                state.drawable.draw(canvas);

                                if (inFolder) {
                                    // Highlight icons inside folders:
                                    // In light mode: soft milky white overlay (lighter tone).
                                    // In dark mode: soft dark smoked glass overlay (darker tone) so it matches
                                    // dark style while staying distinct from the folder background.
                                    boolean isDark = (currentUiMode == Configuration.UI_MODE_NIGHT_YES);
                                    int highlightColor = isDark ? 0x44000000 : 0x48FFFFFF;
                                    folderPlateHighlightPaint.setColor(highlightColor);
                                    canvas.drawRoundRect(0, 0, blurBounds.width(), blurBounds.height(), cornerRadius, cornerRadius, folderPlateHighlightPaint);
                                }

                                canvas.restore();
                            }
                        } catch (Throwable ignored) {}
                    }
            };

            XposedHelpers.findAndHookMethod(TextView.class, "onDraw", Canvas.class, iconOnDrawHook);
            Log.i(TAG, "Successfully hooked TextView.onDraw (fast isInstance BubbleTextView check) for Nothing OS Launcher!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook BubbleTextView onDraw: " + t.getMessage(), t);
        }

        // 6. Hook AllAppsStore and Launcher callbacks to collect authentic Nothing OS themed app icons
        try {
            Class<?> aasClass = XposedHelpers.findClass("com.android.launcher3.allapps.AllAppsStore", cl);
            XposedBridge.hookAllConstructors(aasClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    allAppsStoreInstance = param.thisObject;
                    populateFromAllAppsStore(param.thisObject);
                }
            });
            XposedBridge.hookAllMethods(aasClass, "setApps", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    allAppsStoreInstance = param.thisObject;
                    populateFromAllAppsStore(param.thisObject);
                }
            });
            Log.i(TAG, "Successfully hooked AllAppsStore!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook AllAppsStore: " + t.getMessage());
        }

        try {
            Class<?> aacvClass = XposedHelpers.findClass("com.android.launcher3.allapps.ActivityAllAppsContainerView", cl);
            XposedBridge.hookAllConstructors(aacvClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        Object store = XposedHelpers.getObjectField(param.thisObject, "mAllAppsStore");
                        if (store != null) {
                            allAppsStoreInstance = store;
                            populateFromAllAppsStore(store);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}

        try {
            Class<?> launcherClass = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedBridge.hookAllMethods(launcherClass, "bindAllApplications", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Object[]) {
                        Object[] apps = (Object[]) param.args[0];
                        for (Object app : apps) {
                            cacheThemedAppIcon(app);
                        }
                        Log.i(TAG, "Cached " + appIconsByPackage.size() + " themed app icons from Launcher.bindAllApplications");
                    }
                }
            });
        } catch (Throwable ignored) {}

        try {
            Class<?> ntLauncherClass = XposedHelpers.findClass("com.nothing.launcher.NTLauncher", cl);
            XposedBridge.hookAllMethods(ntLauncherClass, "bindAllApplications", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Object[]) {
                        Object[] apps = (Object[]) param.args[0];
                        for (Object app : apps) {
                            cacheThemedAppIcon(app);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {}

        // Obfuscated SearchResult.getIcon() classes are resolved dynamically via DexScanner
        // and hooked through hookDynamicSearchIconClasses(cl, csvClasses).

        // 7. Hook SuggestItemView, BubbleTextView, and search models to ensure authentic Nothing OS classic theme in drawer search
        try {
            Class<?> sivClass = XposedHelpers.findClass("com.nothing.launcher.search.ui.components.app.SuggestItemView", cl);
            XC_MethodHook suggestHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!sPrefAllAppsMono || sPrefIconGenEnabled) return;
                    if (param.args != null) {
                        for (Object arg : param.args) {
                            if (arg instanceof List) {
                                for (Object item : (List<?>) arg) {
                                    ensureItemInfoHasThemedIcon(item);
                                }
                            } else {
                                ensureItemInfoHasThemedIcon(arg);
                            }
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(sivClass, "createBubbleTextView", suggestHook);
            XposedBridge.hookAllMethods(sivClass, "setupViews", suggestHook);
            XposedBridge.hookAllMethods(sivClass, "setSuggestion", suggestHook);
            Log.i(TAG, "Successfully hooked SuggestItemView!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook SuggestItemView: " + t.getMessage());
        }

        try {
            Class<?> btvClass = XposedHelpers.findClass("com.android.launcher3.BubbleTextView", cl);
            XC_MethodHook btvApplyHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof View) {
                        View v = (View) param.thisObject;
                        themedViewTags.remove(v);
                        iconBoundsCache.remove(v);
                        viewTypeCache.remove(v);
                    }
                }
            };
            XposedBridge.hookAllMethods(btvClass, "applyFromApplicationInfo", btvApplyHook);
            XposedBridge.hookAllMethods(btvClass, "applyFromWorkspaceItem", btvApplyHook);
            XposedBridge.hookAllMethods(btvClass, "applyIconAndLabel", btvApplyHook);
        } catch (Throwable ignored) {}

        try {
            Class<?> ntBtvClass = XposedHelpers.findClass("com.nothing.launcher.views.NTBubbleTextView", cl);
            XC_MethodHook ntBtvApplyHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof View) {
                        View v = (View) param.thisObject;
                        themedViewTags.remove(v);
                        iconBoundsCache.remove(v);
                        viewTypeCache.remove(v);
                    }
                }
            };
            XposedBridge.hookAllMethods(ntBtvClass, "applyFromApplicationInfo", ntBtvApplyHook);
            XposedBridge.hookAllMethods(ntBtvClass, "applyFromWorkspaceItem", ntBtvApplyHook);
            XposedBridge.hookAllMethods(ntBtvClass, "applyIconAndLabel", ntBtvApplyHook);
        } catch (Throwable ignored) {}

        try {
            Class<?> sarClass = XposedHelpers.findClass("com.nothing.essential.search.data.model.SearchableAppResult", cl);
            XC_MethodHook sarGetIconHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!sPrefAllAppsMono || !sPrefIconGenEnabled) return;
                    Bitmap themed = resolveSearchIconWithPlate(param.thisObject, getApplicationContext());
                    if (themed != null) {
                        param.setResult(themed);
                    }
                }
            };
            XposedBridge.hookAllMethods(sarClass, "getIcon", sarGetIconHook);
            XposedBridge.hookAllConstructors(sarClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!sPrefAllAppsMono || !sPrefIconGenEnabled) return;
                    Bitmap themed = resolveSearchIconWithPlate(param.thisObject, getApplicationContext());
                    if (themed != null) {
                        XposedHelpers.setObjectField(param.thisObject, "icon", themed);
                    }
                }
            });
            Log.i(TAG, "Successfully hooked SearchableAppResult!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook SearchableAppResult: " + t.getMessage());
        }

        // Dynamic obfuscated SearchResult.getIcon() hooks are attached by DexScanner -> hookDynamicSearchIconClasses.
    }

    private static int getViewType(View view) {
        if (view == null) return VIEW_TYPE_UNKNOWN;
        Integer type = viewTypeCache.get(view);
        if (type != null) {
            return type;
        }
        int computed = computeViewType(view);
        if (computed != VIEW_TYPE_UNKNOWN) {
            viewTypeCache.put(view, computed);
        }
        return computed;
    }

    private static int computeViewType(View view) {
        if (view == null) return VIEW_TYPE_UNKNOWN;

        // Check view itself
        String selfName = view.getClass().getName().toLowerCase();
        if (selfName.contains("widgetpicker") || selfName.contains("widgetslist") ||
            selfName.contains("widgetfullsheet") || selfName.contains("widgetbottomsheet") ||
            selfName.contains("widgetcell") || selfName.contains("preview_container") ||
            selfName.contains("widget_picker_detail") || selfName.contains("widget_preview_page")) {
            return VIEW_TYPE_WIDGET;
        }

        ViewParent p = view.getParent();
        while (p instanceof View) {
            View pv = (View) p;
            String name = pv.getClass().getName();
            String nameLower = name.toLowerCase();

            // 1. Check for Widgets Picker / Sheet / Details
            if (nameLower.contains("widgetpicker") || nameLower.contains("widgetslist") ||
                nameLower.contains("widgetfullsheet") || nameLower.contains("widgetbottomsheet") ||
                nameLower.contains("widgetcell") || nameLower.contains("preview_container") ||
                nameLower.contains("widget_picker_detail") || nameLower.contains("widget_preview_page")) {
                return VIEW_TYPE_WIDGET;
            }
            try {
                int id = pv.getId();
                if (id != View.NO_ID && pv.getResources() != null) {
                    String resName = pv.getResources().getResourceEntryName(id);
                    if (resName != null) {
                        String resLower = resName.toLowerCase();
                        if (resLower.contains("widget_picker") || resLower.contains("widget_preview") ||
                            resLower.contains("widget_cell") || resLower.contains("widgets_full_sheet") ||
                            resLower.contains("widgets_bottom_sheet") || resLower.contains("preview_container")) {
                            return VIEW_TYPE_WIDGET;
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // 2. Check for All Apps Drawer & Search
            if (nameLower.contains("allapps") || nameLower.contains("all_apps") ||
                nameLower.contains("smartfolder") || nameLower.contains("smartfullsheet") ||
                nameLower.contains("category") || nameLower.contains("search") ||
                nameLower.contains("apps_view") || nameLower.contains("hidden") ||
                nameLower.contains("suggest") || nameLower.contains("compose") ||
                nameLower.contains("viewfactory")) {
                return VIEW_TYPE_ALL_APPS;
            }
            try {
                int id = pv.getId();
                if (id != View.NO_ID && pv.getResources() != null) {
                    String resName = pv.getResources().getResourceEntryName(id);
                    if (resName != null) {
                        String resLower = resName.toLowerCase();
                        if (resLower.contains("allapps") || resLower.contains("all_apps") ||
                            resLower.contains("search") || resLower.contains("apps_view") ||
                            resLower.contains("hidden")) {
                            return VIEW_TYPE_ALL_APPS;
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // 3. Check for Folder
            if (name.contains("FolderPagedView") || (name.contains("Folder") && !name.contains("FolderIcon"))) {
                return VIEW_TYPE_FOLDER;
            }

            // 4. Check for Workspace / Hotseat
            if (name.contains("Workspace") || name.contains("Hotseat")) {
                return VIEW_TYPE_WORKSPACE;
            }

            p = pv.getParent();
        }
        return VIEW_TYPE_UNKNOWN;
    }

    private static boolean isInsideFolder(View view) {
        return getViewType(view) == VIEW_TYPE_FOLDER;
    }

    private static boolean isInsideAllApps(View view) {
        return getViewType(view) == VIEW_TYPE_ALL_APPS;
    }

    private static void initHotPathReflection(ClassLoader cl) {
        if (cl == null) return;
        try {
            Class<?> fbdClass = XposedHelpers.findClass("com.android.launcher3.icons.FastBitmapDrawable", cl);
            if (fbdClass != null) {
                fbdPaintField = findFieldRecursive(fbdClass, "paint");
                fbdDelegateField = findFieldRecursive(fbdClass, "delegate");
                fbdBitmapInfoField = findFieldRecursive(fbdClass, "bitmapInfo");
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> biClass = XposedHelpers.findClass("com.android.launcher3.icons.BitmapInfo", cl);
            if (biClass != null) {
                bitmapInfoIconField = findFieldRecursive(biClass, "icon");
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> btvClass = XposedHelpers.findClass("com.android.launcher3.BubbleTextView", cl);
            if (btvClass != null) {
                try {
                    btvGetIconBoundsMethod = btvClass.getMethod("getIconBounds", Rect.class);
                    btvGetIconBoundsMethod.setAccessible(true);
                } catch (Throwable ignored) {}
                try {
                    btvGetIconSizeMethod = btvClass.getMethod("getIconSize");
                    btvGetIconSizeMethod.setAccessible(true);
                } catch (Throwable ignored) {}
                btvIsIconVisibleField = findFieldRecursive(btvClass, "mIsIconVisible");
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> dvClass = XposedHelpers.findClass("com.android.launcher3.dragndrop.DragView", cl);
            if (dvClass != null) {
                dragViewFrostedDrawableField = findFieldRecursive(dvClass, "mFolderFrostedDrawable");
                dragViewBgSpringField = findFieldRecursive(dvClass, "mBgSpringDrawable");
                dragViewFgSpringField = findFieldRecursive(dvClass, "mFgSpringDrawable");
                dragViewHasDrawnField = findFieldRecursive(dvClass, "mHasDrawn");
                dragViewScaledMaskPathField = findFieldRecursive(dvClass, "mScaledMaskPath");
                dragViewTranslateXField = findFieldRecursive(dvClass, "mTranslateX");
                dragViewTranslateYField = findFieldRecursive(dvClass, "mTranslateY");
                dragViewBadgeField = findFieldRecursive(dvClass, "mBadge");
                dragViewContentField = findFieldRecursive(dvClass, "mContent");
                dragViewTempLocField = findFieldRecursive(dvClass, "mTempLoc");
            }
        } catch (Throwable ignored) {}
    }

    private static Field findFieldRecursive(Class<?> clazz, String name) {
        Class<?> c = clazz;
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static float getSpringValue(Object springObj) {
        if (springObj == null) return 0f;
        try {
            if (springValueField == null) {
                springValueField = findFieldRecursive(springObj.getClass(), "mValue");
            }
            Object v = (springValueField != null)
                    ? springValueField.get(springObj)
                    : XposedHelpers.getObjectField(springObj, "mValue");
            if (v instanceof Number) return ((Number) v).floatValue();
        } catch (Throwable ignored) {}
        return 0f;
    }

    private static DragState getOrCreateDragState(View dragView) {
        if (dragView == null) return null;
        DragState ds = dragStates.get(dragView);
        if (ds == null) {
            ds = new DragState(isAppIconDrag(dragView));
            dragStates.put(dragView, ds);
        }
        return ds;
    }

    private static void invalidateActiveLauncherDrawOnly() {
        Object target = activeLauncherInstance;
        if (!(target instanceof Activity)) return;
        try {
            ViewGroup workspace = (ViewGroup) XposedHelpers.callMethod(target, "getWorkspace");
            if (workspace != null) {
                invalidateIconsDrawOnly(workspace);
            }
        } catch (Throwable ignored) {}
        try {
            ViewGroup hotseat = (ViewGroup) XposedHelpers.callMethod(target, "getHotseat");
            if (hotseat != null) {
                invalidateIconsDrawOnly(hotseat);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isViewScaling(View view) {
        if (view == null) return false;
        if (Math.abs(view.getScaleX() - 1.0f) > 0.01f || Math.abs(view.getScaleY() - 1.0f) > 0.01f) {
            return true;
        }
        ViewParent parent = view.getParent();
        while (parent instanceof View) {
            View pv = (View) parent;
            if (Math.abs(pv.getScaleX() - 1.0f) > 0.01f || Math.abs(pv.getScaleY() - 1.0f) > 0.01f) {
                return true;
            }
            String pName = pv.getClass().getName();
            if (pName.contains("DragLayer") || pName.contains("LauncherRootView")) {
                break;
            }
            parent = pv.getParent();
        }
        return false;
    }

    private static boolean isViewAtRest(View view) {
        if (view == null) return false;
        if (Math.abs(view.getScaleX() - 1.0f) > 0.01f || Math.abs(view.getScaleY() - 1.0f) > 0.01f) {
            return false;
        }
        if (Math.abs(view.getTranslationX()) > 0.5f || Math.abs(view.getTranslationY()) > 0.5f) {
            return false;
        }

        ViewParent parent = view.getParent();
        while (parent instanceof View) {
            View pv = (View) parent;
            if (Math.abs(pv.getScaleX() - 1.0f) > 0.01f || Math.abs(pv.getScaleY() - 1.0f) > 0.01f) {
                return false;
            }
            if (Math.abs(pv.getTranslationX()) > 0.5f || Math.abs(pv.getTranslationY()) > 0.5f) {
                return false;
            }
            String pName = pv.getClass().getName();
            if (pName.contains("DragLayer") || pName.contains("LauncherRootView")) {
                break;
            }
            parent = pv.getParent();
        }
        return true;
    }

    private static void computeRestingLocation(View view, int[] outLoc) {
        int x = view.getLeft();
        int y = view.getTop();
        ViewParent parent = view.getParent();
        while (parent instanceof View) {
            View pv = (View) parent;
            String pName = pv.getClass().getName();
            if (pName.contains("Workspace") || pName.contains("FolderPagedView") || pName.contains("PagedView")) {
                x += (pv.getLeft() - pv.getScrollX());
                y += (pv.getTop() - pv.getScrollY());
            } else {
                x += pv.getLeft();
                y += pv.getTop();
            }
            if (pName.contains("DragLayer") || pName.contains("LauncherRootView")) {
                break;
            }
            parent = pv.getParent();
        }
        outLoc[0] = x;
        outLoc[1] = y;
    }

    private static void sanitizeDelegate(Object delegate, boolean isDark) {
        if (delegate == null) return;
        int targetFg = isDark ? 0xFFF1F1F1 : 0xFF303030;
        String cName = delegate.getClass().getName();

        // 1. AutomatedIconDelegate: neutralize artificial plates/glow
        if (cName.contains("AutomatedIconDelegate")) {
            try {
                Paint pp = (Paint) XposedHelpers.getObjectField(delegate, "platePaint");
                if (pp != null && pp.getAlpha() != 0) pp.setAlpha(0);
            } catch (Throwable ignored) {}
            try {
                Paint gp = (Paint) XposedHelpers.getObjectField(delegate, "glowPaint");
                if (gp != null && gp.getAlpha() != 0) gp.setAlpha(0);
            } catch (Throwable ignored) {}

            try {
                Object parent = XposedHelpers.getObjectField(delegate, "parentDelegate");
                if (parent != null && parent != delegate) {
                    sanitizeDelegate(parent, isDark);
                }
            } catch (Throwable ignored) {}
        }

        // 2. ThemedIconDelegate: neutralize plate and synchronize foreground color
        if (cName.contains("ThemedIconDelegate")) {
            try {
                Paint p = (Paint) XposedHelpers.getObjectField(delegate, "paint");
                if (p != null && p.getAlpha() != 0) p.setAlpha(0);
            } catch (Throwable ignored) {}
            try {
                int currFg = XposedHelpers.getIntField(delegate, "colorFg");
                if (currFg != targetFg) {
                    XposedHelpers.setIntField(delegate, "colorFg", targetFg);
                    Paint mp = (Paint) XposedHelpers.getObjectField(delegate, "monoPaint");
                    if (mp != null) {
                        mp.setColorFilter(isDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER);
                        mp.setColor(targetFg);
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Restores stock Nothing OS circular plate alpha on ThemedIconDelegate / AutomatedIconDelegate
     * when Built-in Icon Generator is turned OFF or an app is set to "System".
     */
    private static void restoreDelegate(Object delegate) {
        if (delegate == null) return;
        String cName = delegate.getClass().getName();
        if (cName.contains("AutomatedIconDelegate")) {
            try {
                Paint pp = (Paint) XposedHelpers.getObjectField(delegate, "platePaint");
                if (pp != null && pp.getAlpha() == 0) pp.setAlpha(255);
            } catch (Throwable ignored) {}
            try {
                Paint gp = (Paint) XposedHelpers.getObjectField(delegate, "glowPaint");
                if (gp != null && gp.getAlpha() == 0) gp.setAlpha(255);
            } catch (Throwable ignored) {}
            try {
                Object parent = XposedHelpers.getObjectField(delegate, "parentDelegate");
                if (parent != null && parent != delegate) {
                    restoreDelegate(parent);
                }
            } catch (Throwable ignored) {}
        }
        if (cName.contains("ThemedIconDelegate")) {
            try {
                Paint p = (Paint) XposedHelpers.getObjectField(delegate, "paint");
                if (p != null && p.getAlpha() == 0) p.setAlpha(255);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Lightweight 120 FPS invalidation path for active folder scroll/animation frames.
     * Skips reflection and bitmap sanitization (handled on layout/animation end).
     */
    private static void invalidateIconsDrawOnly(ViewGroup vg) {
        if (vg == null) return;
        try {
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                if (child instanceof TextView && child.getClass().getName().contains("BubbleTextView")) {
                    Drawable[] cds = ((TextView) child).getCompoundDrawables();
                    if (cds != null && cds.length > 1 && cds[1] != null) {
                        cds[1].invalidateSelf();
                    }
                    child.invalidate();
                } else if (child instanceof ViewGroup) {
                    invalidateIconsDrawOnly((ViewGroup) child);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void invalidateIconsInLayout(ViewGroup vg) {
        if (vg == null) return;
        try {
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child != null) {
                    if (child.getClass().getName().contains("BubbleTextView")) {
                        try {
                            Object iconObj = null;
                            try {
                                iconObj = XposedHelpers.callMethod(child, "getIcon");
                            } catch (Throwable ignored) {}
                            if (iconObj instanceof Drawable) {
                                cleanDrawableIcon(iconObj);
                                ((Drawable) iconObj).invalidateSelf();
                            }
                            if (child instanceof TextView) {
                                Drawable[] cds = ((TextView) child).getCompoundDrawables();
                                if (cds != null && cds.length > 1 && cds[1] != null && cds[1] != iconObj) {
                                    cleanDrawableIcon(cds[1]);
                                    cds[1].invalidateSelf();
                                }
                            }
                        } catch (Throwable ignored) {}
                        child.invalidate();
                    } else if (child instanceof ViewGroup) {
                        invalidateIconsInLayout((ViewGroup) child);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Called before/during/after Folder open and state transitions.
     * Clears cached bounds and backdrop offsets of every BubbleTextView inside the folder
     * so that all draws use the real on-screen position (never stale desktop positions).
     */
    private static void resetFolderIconBackdrops(ViewGroup vg) {
        if (vg == null) return;
        try {
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                String name = child.getClass().getName();
                if (name.contains("BubbleTextView")) {
                    cachedRestOffsets.remove(child);
                    iconBoundsCache.remove(child);
                    BackdropState state = backdropStates.get(child);
                    if (state != null) {
                        state.lastTargetX = Float.NaN;
                        state.lastTargetY = Float.NaN;
                        state.lastRadius = Float.NaN;
                        state.forceUpdateOnNextDraw = true;
                    }
                    child.invalidate();
                } else if (child instanceof ViewGroup) {
                    resetFolderIconBackdrops((ViewGroup) child);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void invalidateAllWorkspaceAndHotseatIcons(ViewGroup workspace) {
        if (workspace == null) return;
        try {
            int count = workspace.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = workspace.getChildAt(i);
                if (child instanceof ViewGroup) {
                    invalidateIconsInLayout((ViewGroup) child);
                }
            }

            Context ctx = workspace.getContext();
            if (ctx != null) {
                try {
                    ViewGroup hotseat = (ViewGroup) XposedHelpers.callMethod(ctx, "getHotseat");
                    if (hotseat != null) {
                        invalidateIconsInLayout(hotseat);
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isAppIconDrag(View dragView) {
        if (dragView == null) return false;

        // If scaledMaskPath is present, it is 100% an app icon drag!
        try {
            Object mask = XposedHelpers.getObjectField(dragView, "mScaledMaskPath");
            if (mask != null) return true;
        } catch (Throwable ignored) {}

        try {
            Boolean c = (Boolean) XposedHelpers.callMethod(dragView, "isLiveCardDragging");
            if (c != null && c) return false;
        } catch (Throwable ignored) {}
        try {
            Boolean wCheck = (Boolean) XposedHelpers.callMethod(dragView, "containsAppWidgetHostView");
            if (wCheck != null && wCheck) return false;
        } catch (Throwable ignored) {}

        int itemType = -999;
        try {
            itemType = XposedHelpers.getIntField(dragView, "mItemType");
            // itemType 2 = folder, 4 = appwidget, 5 = custom appwidget, 100 = Nothing Card/Widget
            if (itemType == 2 || itemType == 4 || itemType == 5 || itemType == 100) {
                return false;
            }
        } catch (Throwable ignored) {}

        int w = dragView.getWidth();
        int h = dragView.getHeight();
        if (w <= 0) {
            try { w = XposedHelpers.getIntField(dragView, "mWidth"); } catch (Throwable ignored) {}
        }
        if (h <= 0) {
            try { h = XposedHelpers.getIntField(dragView, "mHeight"); } catch (Throwable ignored) {}
        }
        // Normal 1x1 app icons on Nothing OS are ~192px-240px (+ blur outline up to ~280px).
        // Widgets (2x2, 4x2) are 500px+ and must never be treated as 1x1 circular icons.
        if (w > 380 || h > 380) {
            return false;
        }

        try {
            Object activity = XposedHelpers.getObjectField(dragView, "mActivity");
            if (activity != null) {
                Object dc = XposedHelpers.callMethod(activity, "getDragController");
                if (dc != null) {
                    Object dragObj = XposedHelpers.callMethod(dc, "getDragObject");
                    if (dragObj != null) {
                        Object source = XposedHelpers.getObjectField(dragObj, "dragSource");
                        if (source != null) {
                            String sName = source.getClass().getName();
                            // Do NOT use generic contains("widget") because android.widget.* contains "widget"!
                            if (sName.contains("WidgetPicker") || sName.contains("NtWidget") || sName.contains("de.e")) {
                                return false;
                            }
                        }

                        Object dragInfo = XposedHelpers.getObjectField(dragObj, "dragInfo");
                        if (dragInfo != null) {
                            String infoName = dragInfo.getClass().getName();
                            if (infoName.contains("AppWidget") || infoName.contains("Folder") ||
                                infoName.contains("PendingAddWidget") || infoName.contains("LauncherCard")) {
                                return false;
                            }

                            try {
                                int spanX = XposedHelpers.getIntField(dragInfo, "spanX");
                                int spanY = XposedHelpers.getIntField(dragInfo, "spanY");
                                if (spanX > 1 || spanY > 1) {
                                    return false;
                                }
                            } catch (Throwable ignored) {}

                            int dType = XposedHelpers.getIntField(dragInfo, "itemType");
                            if (dType == 2 || dType == 4 || dType == 5 || dType == 100) {
                                return false;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            Object content = XposedHelpers.getObjectField(dragView, "mContent");
            if (content != null) {
                String cName = content.getClass().getName();
                // Notice: do NOT check contains("widget") because android.widget.ImageView contains "widget"!
                if (cName.contains("AppWidget") || cName.contains("LauncherCard") || cName.contains("Folder")) {
                    return false;
                }

                if (content instanceof View) {
                    Object tag = ((View) content).getTag();
                    if (tag != null) {
                        String tagClass = tag.getClass().getName();
                        if (tagClass.contains("AppWidget") || tagClass.contains("Folder") ||
                            tagClass.contains("PendingAddWidget") || tagClass.contains("LauncherCard")) {
                            return false;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        return true;
    }

    private static Rect getDragViewIconBounds(View dragView) {
        int w = dragView.getWidth();
        int h = dragView.getHeight();
        if (w <= 0) w = XposedHelpers.getIntField(dragView, "mWidth");
        if (h <= 0) h = XposedHelpers.getIntField(dragView, "mHeight");

        try {
            Object maskPath = XposedHelpers.getObjectField(dragView, "mScaledMaskPath");
            if (maskPath instanceof Path) {
                RectF pathBounds = new RectF();
                ((Path) maskPath).computeBounds(pathBounds, true);
                if (pathBounds.width() > 10 && pathBounds.height() > 10) {
                    return new Rect(
                        Math.round(pathBounds.left),
                        Math.round(pathBounds.top),
                        Math.round(pathBounds.right),
                        Math.round(pathBounds.bottom)
                    );
                }
            }
        } catch (Throwable ignored) {}

        try {
            Object bg = XposedHelpers.getObjectField(dragView, "mBgSpringDrawable");
            if (bg instanceof Drawable && !(bg instanceof ColorDrawable)) {
                Rect bounds = ((Drawable) bg).getBounds();
                if (bounds != null && !bounds.isEmpty()) {
                    Rect r = new Rect(bounds);
                    // mBgSpringDrawable is sized for the 108dp adaptive layer (1.5x visible icon);
                    // inset by 1/6 on each side to match the 72dp visible circle!
                    int ins = Math.round(Math.min(r.width(), r.height()) / 6.0f);
                    if (r.width() > ins * 2 && r.height() > ins * 2) {
                        r.inset(ins, ins);
                    }
                    return r;
                }
            }
        } catch (Throwable ignored) {}

        int outline = 0;
        try {
            outline = XposedHelpers.getIntField(dragView, "mBlurSizeOutline");
        } catch (Throwable ignored) {}
        if (outline <= 0) {
            try {
                Context ctx = dragView.getContext();
                int resId = ctx.getResources().getIdentifier("blur_size_medium_outline", "dimen", ctx.getPackageName());
                if (resId != 0) {
                    outline = ctx.getResources().getDimensionPixelSize(resId);
                }
            } catch (Throwable ignored) {}
        }
        if (outline <= 0) outline = 28;

        int half = outline / 2;
        int iconW = Math.max(1, w - outline);
        int iconH = Math.max(1, h - outline);
        return new Rect(half, half, half + iconW, half + iconH);
    }

    private static void setupDragViewFrostedLayer(View dragView, DragState ds) {
        if (dragView == null || ds == null || !ds.isAppIcon) return;
        try {
            if (sPrefIconGenEnabled) {
                Object dragInfo = ds.itemInfo;
                if (dragInfo == null) {
                    try { dragInfo = XposedHelpers.callMethod(dragView, "getItemInfo"); } catch (Throwable ignored) {}
                }
                if (dragInfo == null) {
                    try { dragInfo = XposedHelpers.getObjectField(dragView, "mItemInfo"); } catch (Throwable ignored) {}
                }
                if (dragInfo == null) {
                    try { dragInfo = XposedHelpers.getObjectField(dragView, "mDragInfo"); } catch (Throwable ignored) {}
                }
                if (dragInfo == null) {
                    try { dragInfo = dragView.getTag(); } catch (Throwable ignored) {}
                }
                if (dragInfo != null) {
                    Context ctx = dragView.getContext();
                    int uiMode = (lastSeenUiMode != -1)
                            ? lastSeenUiMode
                            : (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK);
                    boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
                    int targetSize = 259;
                    if (ds.blurBounds != null && !ds.blurBounds.isEmpty()) {
                        int bMax = Math.round(Math.max(ds.blurBounds.width(), ds.blurBounds.height()) / 0.912f);
                        if (bMax >= 48 && bMax <= 384) targetSize = bMax;
                    }
                    boolean[] isColor = new boolean[1];
                    Bitmap g = resolveGlyphForItemInfo(ctx, dragInfo, targetSize, isDark, isColor);
                    if (g != null && !g.isRecycled()) {
                        ds.glyph = g;
                        ds.isColorGlass = isColor[0];
                        ds.isDark = isDark;
                    } else {
                        ds.glyph = null;
                    }
                }
            } else {
                ds.glyph = null;
            }
            int curW = dragView.getWidth();
            int curH = dragView.getHeight();
            if (ds.blurBounds == null || ds.lastWidth != curW || ds.lastHeight != curH) {
                Rect iconBounds = getDragViewIconBounds(dragView);
                int inset = Math.round(iconBounds.width() * 0.044f);
                Rect blurBounds = new Rect(iconBounds);
                blurBounds.inset(inset, inset);
                ds.blurBounds = blurBounds;
                ds.radius = blurBounds.width() / 2.0f;
                ds.lastWidth = curW;
                ds.lastHeight = curH;
            }

            if (ds.frostedDrawable != null) {
                if (setClipRadiusMethod != null) {
                    setClipRadiusMethod.invoke(ds.frostedDrawable, ds.radius);
                }
                setDragBgTransparent(dragView);
                return;
            }

            Object existing = (dragViewFrostedDrawableField != null)
                    ? dragViewFrostedDrawableField.get(dragView)
                    : XposedHelpers.getObjectField(dragView, "mFolderFrostedDrawable");
            if (existing instanceof Drawable) {
                ds.frostedDrawable = (Drawable) existing;
                if (setClipRadiusMethod != null) {
                    setClipRadiusMethod.invoke(ds.frostedDrawable, ds.radius);
                }
                setDragBgTransparent(dragView);
                return;
            }

            GlassStyleConfig.disableForceDark(dragView);
            Context ctx = dragView.getContext();
            Object provider = getFrostedProvider(ctx, dragView.getClass().getClassLoader());
            if (provider == null || drawableClass == null) return;

            Drawable frostedDrawable = (Drawable) XposedHelpers.newInstance(drawableClass, ctx, provider);
            if (frostedDrawable == null) return;

            frostedDrawable.setCallback(null);
            if (setAnimateEntranceMethod != null) {
                setAnimateEntranceMethod.invoke(frostedDrawable, false);
            }
            if (completeTransitionNowMethod != null) {
                completeTransitionNowMethod.invoke(frostedDrawable);
            }
            if (onThemeChangedMethod != null) {
                try { onThemeChangedMethod.invoke(frostedDrawable); } catch (Throwable ignored) {}
            }
            if (setClipRadiusMethod != null) {
                setClipRadiusMethod.invoke(frostedDrawable, ds.radius);
            }

            ds.frostedDrawable = frostedDrawable;
            if (dragViewFrostedDrawableField != null) {
                dragViewFrostedDrawableField.set(dragView, frostedDrawable);
            } else {
                XposedHelpers.setObjectField(dragView, "mFolderFrostedDrawable", frostedDrawable);
            }

            setDragBgTransparent(dragView);

            // Sanitize mContent and mFgSpringDrawable once on drag start
            try {
                Object content = (dragViewContentField != null)
                        ? dragViewContentField.get(dragView)
                        : XposedHelpers.getObjectField(dragView, "mContent");
                if (content instanceof View) {
                    ((View) content).setVisibility(View.VISIBLE);
                    if (content instanceof ImageView) {
                        Drawable cd = ((ImageView) content).getDrawable();
                        if (cd != null) sanitizeDragIconDrawable(cd);
                    }
                }
            } catch (Throwable ignored) {}
            try {
                Object fg = (dragViewFgSpringField != null)
                        ? dragViewFgSpringField.get(dragView)
                        : XposedHelpers.getObjectField(dragView, "mFgSpringDrawable");
                if (fg instanceof Drawable) sanitizeDragIconDrawable((Drawable) fg);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.e(TAG, "setupDragViewFrostedLayer failed: " + t.getMessage());
        }
    }

    private static void setDragBgTransparent(View dragView) {
        try {
            if (dragViewBgSpringField != null) {
                if (!isTransparentPlaceholder(dragViewBgSpringField.get(dragView))) {
                    dragViewBgSpringField.set(dragView, new ColorDrawable(0));
                }
            } else {
                Object cur = XposedHelpers.getObjectField(dragView, "mBgSpringDrawable");
                if (!isTransparentPlaceholder(cur)) {
                    XposedHelpers.setObjectField(dragView, "mBgSpringDrawable", new ColorDrawable(0));
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void sanitizeDragIconDrawable(Drawable drawable) {
        if (drawable == null) return;

        if (drawable instanceof android.graphics.drawable.InsetDrawable) {
            Drawable inner = ((android.graphics.drawable.InsetDrawable) drawable).getDrawable();
            if (inner != null) sanitizeDragIconDrawable(inner);
            return;
        }

        boolean isDark = (lastSeenUiMode == Configuration.UI_MODE_NIGHT_YES);

        // Sanitize inner delegate only (neutralize artificial plates if any)
        try {
            Object delegate = (fbdDelegateField != null && fbdDelegateField.getDeclaringClass().isInstance(drawable))
                    ? fbdDelegateField.get(drawable)
                    : XposedHelpers.getObjectField(drawable, "delegate");
            if (delegate != null) {
                sanitizeDelegate(delegate, isDark);
            }
        } catch (Throwable ignored) {}
    }

    private static void drawAppIconFrostedLayer(View dragView, DragState ds, Canvas canvas) {
        try {
            if (ds.frostedDrawable == null || ds.blurBounds == null ||
                ds.lastWidth != dragView.getWidth() || ds.lastHeight != dragView.getHeight()) {
                setupDragViewFrostedLayer(dragView, ds);
            }
            Drawable frostedDrawable = ds.frostedDrawable;
            Rect blurBounds = ds.blurBounds;
            if (frostedDrawable == null || blurBounds == null || updateOffsetMethod == null) return;

            int[] tempLoc = null;
            try {
                tempLoc = (int[]) ((dragViewTempLocField != null)
                        ? dragViewTempLocField.get(dragView)
                        : XposedHelpers.getObjectField(dragView, "mTempLoc"));
            } catch (Throwable ignored) {}
            if (tempLoc == null) {
                tempLoc = screenLocation;
            }
            dragView.getLocationOnScreen(tempLoc);

            float scaleX = dragView.getScaleX();
            float scaleY = dragView.getScaleY();
            float screenX = tempLoc[0] + blurBounds.left * scaleX;
            float screenY = tempLoc[1] + blurBounds.top * scaleY;

            updateOffsetMethod.invoke(frostedDrawable, screenX, screenY);
            if (completeTransitionNowMethod != null) {
                completeTransitionNowMethod.invoke(frostedDrawable);
            }

            canvas.save();
            canvas.translate(blurBounds.left, blurBounds.top);
            frostedDrawable.setBounds(0, 0, blurBounds.width(), blurBounds.height());
            frostedDrawable.draw(canvas);
            canvas.restore();

            setDragBgTransparent(dragView);
        } catch (Throwable t) {
            Log.e(TAG, "drawAppIconFrostedLayer failed: " + t.getMessage());
        }
    }

    private static void scheduleLauncherRefresh(final Object launcherObj) {
        Object target = (launcherObj != null) ? launcherObj : activeLauncherInstance;
        if (target == null) return;
        try {
            ViewGroup workspace = null;
            ViewGroup hotseat = null;
            if (target instanceof Activity) {
                try {
                    workspace = (ViewGroup) XposedHelpers.callMethod(target, "getWorkspace");
                } catch (Throwable ignored) {}
                try {
                    hotseat = (ViewGroup) XposedHelpers.callMethod(target, "getHotseat");
                } catch (Throwable ignored) {}
            } else if (target instanceof View) {
                View v = (View) target;
                View root = v.getRootView();
                if (root instanceof ViewGroup) {
                    invalidateIconsInLayout((ViewGroup) root);
                }
            }

            if (workspace == null && activeLauncherInstance != null && activeLauncherInstance != target) {
                try {
                    workspace = (ViewGroup) XposedHelpers.callMethod(activeLauncherInstance, "getWorkspace");
                } catch (Throwable ignored) {}
            }
            if (hotseat == null && activeLauncherInstance != null && activeLauncherInstance != target) {
                try {
                    hotseat = (ViewGroup) XposedHelpers.callMethod(activeLauncherInstance, "getHotseat");
                } catch (Throwable ignored) {}
            }

            if (workspace != null) {
                try {
                    XposedHelpers.callMethod(workspace, "syncFrostedBackdropOffsets");
                } catch (Throwable ignored) {}
                invalidateIconsDrawOnly(workspace);
            }
            if (hotseat != null) {
                invalidateIconsDrawOnly(hotseat);
            }

            // Also check if a folder is currently open and refresh it
            try {
                ClassLoader cl = (target instanceof Context) ? ((Context) target).getClassLoader() : launcherClassLoader;
                if (cl != null) {
                    Class<?> folderClass = XposedHelpers.findClass("com.android.launcher3.folder.Folder", cl);
                    Object targetActivity = (target instanceof Activity) ? target : activeLauncherInstance;
                    if (targetActivity != null) {
                        View openFolder = (View) XposedHelpers.callStaticMethod(folderClass, "getOpen", targetActivity);
                        if (openFolder instanceof ViewGroup) {
                            resetFolderIconBackdrops((ViewGroup) openFolder);
                            invalidateIconsDrawOnly((ViewGroup) openFolder);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.e(TAG, "scheduleLauncherRefresh failed: " + t.getMessage());
        }
    }

    private static synchronized void handleThemeTransition(Object contextOrLauncher, int newUiMode) {
        if (newUiMode != Configuration.UI_MODE_NIGHT_YES && newUiMode != Configuration.UI_MODE_NIGHT_NO) {
            return;
        }
        if (lastSeenUiMode == newUiMode) {
            return;
        }
        lastSeenUiMode = newUiMode;
        boolean isDark = (newUiMode == Configuration.UI_MODE_NIGHT_YES);
        Log.i(TAG, "Theme transition detected! Switching to " + (isDark ? "DARK" : "LIGHT") + " mode");

        if (contextOrLauncher instanceof Activity) {
            activeLauncherInstance = contextOrLauncher;
        }

        // 1. Purge internal caches
        LiveIconGenerator.clearCache();
        synchronized (cleanedBitmapsDark) {
            cleanedBitmapsDark.clear();
        }
        synchronized (cleanedBitmapsLight) {
            cleanedBitmapsLight.clear();
        }
        synchronized (processedDrawables) {
            processedDrawables.clear();
        }
        synchronized (cleanedDrawableUiMode) {
            cleanedDrawableUiMode.clear();
        }
        generatedColorGlassInfos.clear();
        dragStates.clear();
        floatingAnimStates.clear();
        floatingFrostedDrawables.clear();
        synchronized (themedViewTags) {
            themedViewTags.clear();
        }
        appIconsByComponent.clear();
        appIconsByPackage.clear();
        appIconsByTitle.clear();
        synchronized (compositePlateCacheLight) {
            compositePlateCacheLight.clear();
        }
        synchronized (compositePlateCacheDark) {
            compositePlateCacheDark.clear();
        }

        // 2. Invalidate all frosted backdrop states
        synchronized (backdropStates) {
            for (BackdropState state : backdropStates.values()) {
                if (state != null) {
                    state.forceUpdateOnNextDraw = true;
                    state.lastUiMode = -1;
                    state.lastBitmap = null;
                }
            }
        }

        // 3. Clear Launcher's in-memory IconCache and reload LauncherModel
        try {
            Context ctx = null;
            if (contextOrLauncher instanceof Context) {
                ctx = (Context) contextOrLauncher;
            } else if (activeLauncherInstance instanceof Context) {
                ctx = (Context) activeLauncherInstance;
            } else {
                ctx = getApplicationContext();
            }

            ClassLoader cl = (ctx != null) ? ctx.getClassLoader() : launcherClassLoader;
            if (cl != null) {
                Class<?> launcherAppStateClass = XposedHelpers.findClass("com.android.launcher3.LauncherAppState", cl);
                Object appState = XposedHelpers.callStaticMethod(launcherAppStateClass, "getInstance", ctx);
                if (appState != null) {
                    Object iconCache = XposedHelpers.callMethod(appState, "getIconCache");
                    if (iconCache != null) {
                        try {
                            XposedHelpers.callMethod(iconCache, "clearMemoryCache");
                        } catch (Throwable ignored) {}
                        try {
                            XposedHelpers.callMethod(iconCache, "updateIconParams", 0, 0);
                        } catch (Throwable ignored) {}
                    }
                    try {
                        Class<?> iconPoolClass = XposedHelpers.findClass("com.android.launcher3.icons.LauncherIcons$IconPool", cl);
                        XposedHelpers.callStaticMethod(iconPoolClass, "clear");
                    } catch (Throwable ignored) {}

                    Object model = XposedHelpers.callMethod(appState, "getModel");
                    if (model != null) {
                        XposedHelpers.callMethod(model, "reloadIfActive");
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to reload LauncherModel on theme transition: " + t.getMessage());
        }

        // 4. Immediately sanitize and invalidate on-screen icons in workspace, hotseat, and open folders
        scheduleLauncherRefresh(contextOrLauncher);
    }

    private static Bitmap getCleanedBitmap(Bitmap icon) {
        if (icon == null || icon.isRecycled()) return null;

        synchronized (cleanedBitmapsDark) {
            java.lang.ref.WeakReference<Bitmap> cachedRef = cleanedBitmapsDark.get(icon);
            Bitmap cached = (cachedRef != null) ? cachedRef.get() : null;
            if (cached != null && !cached.isRecycled()) {
                return cached;
            }
        }

        try {
            int w = icon.getWidth();
            int h = icon.getHeight();
            if (w < 10 || h < 10) return icon;

            // Zero-allocation O(1) fast path for clean IconGen glyphs (already transparent & scaled at generation time)
            if (icon.getConfig() != Bitmap.Config.HARDWARE) {
                int a1 = (icon.getPixel(w / 2, h / 6) >>> 24);
                int a2 = (icon.getPixel(w / 6, h / 2) >>> 24);
                if (a1 == 0 && a2 == 0) {
                    synchronized (cleanedBitmapsDark) {
                        cleanedBitmapsDark.put(icon, new java.lang.ref.WeakReference<>(icon));
                    }
                    return icon;
                }
            }

            Bitmap swBitmap;
            if (icon.getConfig() == Bitmap.Config.HARDWARE || !icon.isMutable()) {
                swBitmap = icon.copy(Bitmap.Config.ARGB_8888, true);
            } else {
                swBitmap = icon;
            }

            int[] pixels = new int[w * h];
            swBitmap.getPixels(pixels, 0, w, 0, 0, w, h);

            boolean hasDisk = false;
            int sampleIdx1 = (h / 6) * w + (w / 2);
            int sampleA1 = (pixels[sampleIdx1] >>> 24);
            int sampleIdx2 = (h / 2) * w + (w / 6);
            int sampleA2 = (pixels[sampleIdx2] >>> 24);
            int pr = 0, pg = 0, pb = 0, pa = 0;

            if (sampleA1 > 0 && sampleA1 <= 160) {
                hasDisk = true;
                pa = sampleA1;
            } else if (sampleA2 > 0 && sampleA2 <= 160) {
                hasDisk = true;
                pa = sampleA2;
            } else if (sampleA1 == 255 && sampleA2 == 255) {
                int p1 = pixels[sampleIdx1];
                int p2 = pixels[sampleIdx2];
                int r1 = (p1 >> 16) & 0xFF, g1 = (p1 >> 8) & 0xFF, b1 = p1 & 0xFF;
                int r2 = (p2 >> 16) & 0xFF, g2 = (p2 >> 8) & 0xFF, b2 = p2 & 0xFF;
                if (Math.abs(r1 - r2) <= 15 && Math.abs(g1 - g2) <= 15 && Math.abs(b1 - b2) <= 15) {
                    hasDisk = true;
                    pa = 255;
                    pr = r1;
                    pg = g1;
                    pb = b1;
                }
            }

            if (hasDisk) {
                if (swBitmap == icon) {
                    swBitmap = icon.copy(Bitmap.Config.ARGB_8888, true);
                    swBitmap.getPixels(pixels, 0, w, 0, 0, w, h);
                }

                if (pa <= 160) {
                    int maxDiskAlpha = Math.max(pa, 130);
                    for (int i = 0; i < pixels.length; i++) {
                        int a = (pixels[i] >>> 24);
                        if (a > 0 && a <= maxDiskAlpha + 5) {
                            pixels[i] = 0;
                        }
                    }
                } else {
                    for (int i = 0; i < pixels.length; i++) {
                        int px = pixels[i];
                        int a = (px >>> 24);
                        if (a == 0) continue;
                        int r = (px >> 16) & 0xFF;
                        int g = (px >> 8) & 0xFF;
                        int b = px & 0xFF;
                        if (Math.abs(r - pr) <= 25 && Math.abs(g - pg) <= 25 && Math.abs(b - pb) <= 25) {
                            pixels[i] = 0;
                        }
                    }
                }
                swBitmap.setPixels(pixels, 0, w, 0, 0, w, h);

                synchronized (cleanedBitmapsDark) {
                    cleanedBitmapsDark.put(icon, new java.lang.ref.WeakReference<>(swBitmap));
                    cleanedBitmapsDark.put(swBitmap, new java.lang.ref.WeakReference<>(swBitmap));
                }
                return swBitmap;
            } else if (swBitmap != null && swBitmap != icon) {
                swBitmap.recycle();
            }
        } catch (Throwable ignored) {}

        synchronized (cleanedBitmapsDark) {
            cleanedBitmapsDark.put(icon, new java.lang.ref.WeakReference<>(icon));
        }
        return icon;
    }

    /**
     * Enlarges the inner glyph slightly (+20%, capped at 60% of canvas width)
     * during IconGen pack generation so themed icons look balanced with zero runtime RAM/CPU overhead.
     */
    private static Bitmap scaleGlyphBitmap(Bitmap src) {
        if (src == null || src.isRecycled()) return src;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        try {
            int[] pixels = new int[w * h];
            src.getPixels(pixels, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    int a = (pixels[row + x] >>> 24);
                    if (a > 16) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < minX || maxY < minY) return src;

            int maxDim = Math.max(maxX - minX + 1, maxY - minY + 1);
            float maxAllowed = w * 0.60f;
            if (maxDim >= maxAllowed) return src;

            float scale = Math.min(1.20f, maxAllowed / (float) maxDim);
            if (scale <= 1.02f) return src;

            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Matrix m = new Matrix();
            m.postScale(scale, scale, w / 2.0f, h / 2.0f);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            c.drawBitmap(src, m, p);
            return out;
        } catch (Throwable ignored) {
            return src;
        }
    }

    private static void cleanDrawableIcon(Object drawable) {
        if (drawable == null) return;
        if (!(drawable instanceof Drawable)) return;

        // O(1) fast path: if already sanitized for the current UI theme mode, skip completely!
        int uiMode = lastSeenUiMode;
        Integer lastMode = cleanedDrawableUiMode.get(drawable);
        if (lastMode != null && lastMode == uiMode) {
            return;
        }

        Drawable.Callback cb = ((Drawable) drawable).getCallback();
        if (!(cb instanceof View)) {
            // NEVER alter drawables that do not belong to an attached View
            return;
        }

        View cbView = (View) cb;
        if (uiMode == -1) {
            try {
                uiMode = cbView.getContext().getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                if (uiMode == Configuration.UI_MODE_NIGHT_YES || uiMode == Configuration.UI_MODE_NIGHT_NO) {
                    lastSeenUiMode = uiMode;
                }
            } catch (Throwable ignored) {}
        }
        if (lastMode != null && lastMode == uiMode) {
            return;
        }
        int viewType = getViewType(cbView);
        String viewClassName = cbView.getClass().getName();

        boolean isDrag = viewClassName.contains("DragView");
        if (!isDrag) {
            ViewParent parentView = cbView.getParent();
            while (parentView != null) {
                if (parentView.getClass().getName().contains("DragView")) {
                    isDrag = true;
                    break;
                }
                parentView = parentView.getParent();
            }
        }

        if (isDrag) {
            // DragView handles its own rendering cleanly.
            cleanedDrawableUiMode.put(drawable, uiMode);
            return;
        }

        boolean isHighlight = false;
        if (viewType != VIEW_TYPE_WORKSPACE && viewType != VIEW_TYPE_FOLDER) {
            try {
                if (cbView.getId() != View.NO_ID && cbView.getResources() != null) {
                    String entry = cbView.getResources().getResourceEntryName(cbView.getId());
                    if ("pop_up_highlight_icon".equals(entry)) {
                        isHighlight = true;
                    }
                }
            } catch (Throwable ignored) {}
        }

        // Desktop, folder, All Apps / Search, and popup highlight icons need plate removal & live icon generation!
        if (viewType != VIEW_TYPE_WORKSPACE && viewType != VIEW_TYPE_FOLDER && viewType != VIEW_TYPE_ALL_APPS && !isHighlight) {
            cleanedDrawableUiMode.put(drawable, uiMode);
            return;
        }

        if (!viewClassName.contains("BubbleTextView") && !viewClassName.contains("FolderIcon") && !isHighlight) {
            cleanedDrawableUiMode.put(drawable, uiMode);
            return;
        }

        boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
        PorterDuffColorFilter targetFilter = isDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER;

        // Check if blur/theming is enabled for this view type
        boolean blurAllowed = (viewType == VIEW_TYPE_WORKSPACE && sPrefWorkspaceBlur)
                || (viewType == VIEW_TYPE_FOLDER && sPrefFolderBlur)
                || (viewType == VIEW_TYPE_ALL_APPS && sPrefAllAppsMono)
                || isHighlight;

        // Resolve per-app icon generator style
        ComponentName comp = extractComponentFromView(cbView);
        String pkg = (comp != null) ? comp.getPackageName() : extractPackageFromView(cbView);
        String effectiveStyle = sPrefIconGenEnabled
                ? LiveIconGenerator.resolveEffectiveStyle(pkg, styleFor(viewType), sIconOverrides)
                : null;

        boolean useSystemUntouched = !blurAllowed
                || !sPrefIconGenEnabled
                || BlurPrefs.ICON_STYLE_SYSTEM.equals(effectiveStyle);
        boolean useColorGlass = !useSystemUntouched
                && sPrefIconGenEnabled
                && BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(effectiveStyle);

        // Configure FastBitmapDrawable paint
        try {
            Paint p = (Paint) ((fbdPaintField != null)
                    ? fbdPaintField.get(drawable)
                    : XposedHelpers.getObjectField(drawable, "paint"));
            if (p != null) {
                if (p.getAlpha() == 0) {
                    p.setAlpha(255);
                }
                if (useSystemUntouched || useColorGlass) {
                    if (p.getColorFilter() != null) {
                        p.setColorFilter(null);
                    }
                } else if (p.getColorFilter() != targetFilter) {
                    p.setColorFilter(targetFilter);
                }
            }
        } catch (Throwable ignored) {}

        // Sanitize or restore inner delegate for desktop / folder / drawer icons
        try {
            Object delegate = (fbdDelegateField != null)
                    ? fbdDelegateField.get(drawable)
                    : XposedHelpers.getObjectField(drawable, "delegate");
            if (delegate != null) {
                if (useSystemUntouched) {
                    restoreDelegate(delegate);
                } else {
                    sanitizeDelegate(delegate, isDark);
                }
            }
        } catch (Throwable ignored) {}

        cleanedDrawableUiMode.put(drawable, uiMode);

        if (processedDrawables.contains(drawable)) return;
        processedDrawables.add(drawable);

        try {
            Object info = (fbdBitmapInfoField != null)
                    ? fbdBitmapInfoField.get(drawable)
                    : XposedHelpers.getObjectField(drawable, "bitmapInfo");
            if (info != null) {
                Bitmap currentIcon = (Bitmap) ((bitmapInfoIconField != null)
                        ? bitmapInfoIconField.get(info)
                        : XposedHelpers.getObjectField(info, "icon"));
                if (currentIcon != null && !currentIcon.isRecycled()) {
                    // Remove before mutating info.icon (BitmapInfo is a Kotlin data class whose hashCode depends on icon!)
                    Bitmap original = originalInfoBitmaps.remove(info);
                    generatedColorGlassInfos.remove(info);
                    if (original == null || original.isRecycled()) {
                        original = currentIcon;
                    }

                    Bitmap replacement = null;
                    boolean markGenerated = false;
                    if (useSystemUntouched) {
                        replacement = original;
                    } else if (sPrefIconGenEnabled && (comp != null || pkg != null)) {
                        Context ctx = cbView.getContext();
                        if (ctx == null) ctx = getApplicationContext();
                        int targetSize = Math.max(original.getWidth(), original.getHeight());
                        Rect db = ((Drawable) drawable).getBounds();
                        if (db != null) {
                            int bMax = Math.max(db.width(), db.height());
                            if (bMax > targetSize && bMax <= 384) {
                                targetSize = bMax;
                            }
                        }
                        if (targetSize <= 192 && btvGetIconSizeMethod != null && cbView.getClass().getName().contains("BubbleTextView")) {
                            try {
                                int iconSz = ((Integer) btvGetIconSizeMethod.invoke(cbView)).intValue();
                                if (iconSz > targetSize && iconSz <= 384) {
                                    targetSize = iconSz;
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (!useColorGlass) {
                            // Priority 1 in Monochrome Glass: official Nothing Icon Pack system glyph (monoLight / mono)
                            boolean[] fromLight = new boolean[1];
                            Bitmap sysMono = extractSystemMonoBitmap(info, isDark, fromLight);
                            if (sysMono != null) {
                                replacement = LiveIconGenerator.normalizeSystemMonoGlyph(
                                        sysMono, scaleFor(viewType), targetSize, isDark, fromLight[0]);
                            }
                        }
                        if (replacement == null) {
                            replacement = LiveIconGenerator.generateIcon(
                                    ctx, comp, pkg, effectiveStyle, scaleFor(viewType), contrastFor(viewType), targetSize);
                        }
                        if (replacement != null) {
                            markGenerated = true;
                        } else {
                            replacement = getCleanedBitmap(original);
                        }
                    } else {
                        replacement = getCleanedBitmap(original);
                    }

                    if (replacement != null && !replacement.isRecycled() && replacement != currentIcon) {
                        try {
                            if (replacement.getDensity() != original.getDensity()) {
                                replacement.setDensity(original.getDensity());
                            }
                        } catch (Throwable ignored) {}
                        if (bitmapInfoIconField != null) {
                            bitmapInfoIconField.set(info, replacement);
                        } else {
                            XposedHelpers.setObjectField(info, "icon", replacement);
                        }
                    }

                    // Re-insert AFTER info.icon mutation so WeakHashMap uses the updated BitmapInfo.hashCode()!
                    originalInfoBitmaps.put(info, original);
                    if (markGenerated) {
                        generatedColorGlassInfos.put(info, useColorGlass);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static Bitmap resolveGlyphForItemInfo(
            Context ctx, Object itemInfo, int targetSize, boolean isDark, boolean[] outColorGlass) {
        if (outColorGlass != null && outColorGlass.length > 0) outColorGlass[0] = false;
        if (ctx == null || itemInfo == null || !sPrefIconGenEnabled) return null;
        final int vt = surfaceOf(itemInfo);
        try {
            ComponentName comp = null;
            String pkg = null;
            try {
                Object c = XposedHelpers.callMethod(itemInfo, "getTargetComponent");
                if (c instanceof ComponentName) comp = (ComponentName) c;
            } catch (Throwable ignored) {}
            if (comp == null) {
                try {
                    Object intentObj = XposedHelpers.callMethod(itemInfo, "getIntent");
                    if (intentObj instanceof Intent) {
                        comp = ((Intent) intentObj).getComponent();
                        pkg = ((Intent) intentObj).getPackage();
                    }
                } catch (Throwable ignored) {}
            }
            if (comp != null) pkg = comp.getPackageName();
            if (pkg == null) {
                try {
                    Object p = XposedHelpers.callMethod(itemInfo, "getTargetPackage");
                    if (p instanceof String) pkg = (String) p;
                } catch (Throwable ignored) {}
            }
            if (comp == null && (pkg == null || pkg.isEmpty())) return null;

            String effStyle = LiveIconGenerator.resolveEffectiveStyle(pkg, styleFor(vt), sIconOverrides);
            if (BlurPrefs.ICON_STYLE_SYSTEM.equals(effStyle)) return null;

            boolean isColor = BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(effStyle);
            if (outColorGlass != null && outColorGlass.length > 0) outColorGlass[0] = isColor;

            if (!isColor) {
                Object bitmapInfo = null;
                try { bitmapInfo = XposedHelpers.getObjectField(itemInfo, "bitmap"); } catch (Throwable ignored) {}
                if (bitmapInfo == null) {
                    try { bitmapInfo = XposedHelpers.getObjectField(itemInfo, "bitmapInfo"); } catch (Throwable ignored) {}
                }
                boolean[] fromLight = new boolean[1];
                Bitmap sysMono = extractSystemMonoBitmap(bitmapInfo, isDark, fromLight);
                if (sysMono != null) {
                    Bitmap norm = LiveIconGenerator.normalizeSystemMonoGlyph(
                            sysMono, scaleFor(vt), targetSize, isDark, fromLight[0]);
                    if (norm != null) return norm;
                }
            }
            return LiveIconGenerator.generateIcon(
                    ctx, comp, pkg, effStyle, scaleFor(vt), contrastFor(vt), targetSize);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap extractSystemMonoBitmap(Object bitmapInfo, boolean isDark, boolean[] outFromLight) {
        if (outFromLight != null && outFromLight.length > 0) outFromLight[0] = false;
        if (bitmapInfo == null) return null;
        try {
            Object themedBitmap = XposedHelpers.getObjectField(bitmapInfo, "themedBitmap");
            if (themedBitmap != null) {
                if (!isDark) {
                    try {
                        Object monoLight = XposedHelpers.getObjectField(themedBitmap, "monoLight");
                        if (monoLight instanceof Bitmap && !((Bitmap) monoLight).isRecycled()) {
                            if (outFromLight != null && outFromLight.length > 0) outFromLight[0] = true;
                            return (Bitmap) monoLight;
                        }
                    } catch (Throwable ignored) {}
                }
                Object mono = XposedHelpers.getObjectField(themedBitmap, "mono");
                if (mono instanceof Bitmap && !((Bitmap) mono).isRecycled()) {
                    return (Bitmap) mono;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static ComponentName extractComponentFromView(View view) {
        if (view == null) return null;
        try {
            Object tag = view.getTag();
            if (tag == null) return null;
            try {
                Object c = XposedHelpers.callMethod(tag, "getTargetComponent");
                if (c instanceof ComponentName) return (ComponentName) c;
            } catch (Throwable ignored) {}
            try {
                Object intentObj = XposedHelpers.callMethod(tag, "getIntent");
                if (intentObj instanceof Intent) {
                    ComponentName c = ((Intent) intentObj).getComponent();
                    if (c != null) return c;
                }
            } catch (Throwable ignored) {}
            try {
                Object intentField = XposedHelpers.getObjectField(tag, "intent");
                if (intentField instanceof Intent) {
                    ComponentName c = ((Intent) intentField).getComponent();
                    if (c != null) return c;
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return null;
    }

    private static String extractPackageFromView(View view) {
        if (view == null) return null;
        try {
            Object tag = view.getTag();
            if (tag == null) return null;
            try {
                Object pkg = XposedHelpers.callMethod(tag, "getTargetPackage");
                if (pkg instanceof String && !((String) pkg).isEmpty()) return (String) pkg;
            } catch (Throwable ignored) {}
            try {
                Object intentObj = XposedHelpers.callMethod(tag, "getIntent");
                if (intentObj instanceof Intent) {
                    String pkg = ((Intent) intentObj).getPackage();
                    if (pkg != null && !pkg.isEmpty()) return pkg;
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return null;
    }

    private static void initProviderMethods(Class<?> clazz) {
        if (clazz == null) return;
        try {
            if (getWallpaperOffsetXPxMethod == null) {
                getWallpaperOffsetXPxMethod = clazz.getMethod("getWallpaperOffsetXPx");
                getWallpaperOffsetXPxMethod.setAccessible(true);
            }
        } catch (Throwable ignored) {}
        try {
            if (getBlurredWallpaperMethod == null) {
                getBlurredWallpaperMethod = clazz.getMethod("getBlurredWallpaper");
                getBlurredWallpaperMethod.setAccessible(true);
            }
        } catch (Throwable ignored) {}
    }

    private static void updateWallpaperCache(Object provider) {
        if (provider == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastWallpaperCheckUptime < 8) {
            return;
        }
        lastWallpaperCheckUptime = now;
        if (getWallpaperOffsetXPxMethod == null || getBlurredWallpaperMethod == null) {
            initProviderMethods(provider.getClass());
        }
        try {
            if (getWallpaperOffsetXPxMethod != null) {
                Object off = getWallpaperOffsetXPxMethod.invoke(provider);
                if (off instanceof Number) {
                    cachedWallpaperOffsetX = ((Number) off).floatValue();
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (getBlurredWallpaperMethod != null) {
                cachedBlurredWallpaper = (Bitmap) getBlurredWallpaperMethod.invoke(provider);
            }
        } catch (Throwable ignored) {}
    }

    private static Object getFrostedProvider(Context context, ClassLoader cl) {
        if (providerInstance != null) {
            return providerInstance;
        }

        try {
            if (providerClass == null && cl != null) {
                providerClass = XposedHelpers.findClass("com.nothing.cardhost.frosted.FrostedBackdropProvider", cl);
            }
            if (providerClass == null) {
                return null;
            }

            try {
                Field fField = providerClass.getDeclaredField("F");
                fField.setAccessible(true);
                Object obj = fField.get(null);
                if (obj != null) {
                    providerInstance = obj;
                    return providerInstance;
                }
            } catch (Throwable ignored) {}

            for (Field f : providerClass.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && providerClass.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object obj = f.get(null);
                    if (obj != null) {
                        providerInstance = obj;
                        return providerInstance;
                    }
                }
            }

            for (Method m : providerClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) && providerClass.isAssignableFrom(m.getReturnType()) && m.getParameterTypes().length == 0) {
                    m.setAccessible(true);
                    Object obj = m.invoke(null);
                    if (obj != null) {
                        providerInstance = obj;
                        return providerInstance;
                    }
                }
            }
        } catch (Throwable ignored) {}

        return null;
    }

    private static void cacheThemedAppIcon(Object app) {
        if (app == null) return;
        try {
            ComponentName cn = null;
            try {
                cn = (ComponentName) XposedHelpers.getObjectField(app, "componentName");
            } catch (Throwable ignored) {}
            CharSequence titleSeq = null;
            try {
                titleSeq = (CharSequence) XposedHelpers.getObjectField(app, "title");
            } catch (Throwable ignored) {}

            Object bitmapInfo = null;
            try {
                bitmapInfo = XposedHelpers.getObjectField(app, "bitmap");
            } catch (Throwable ignored) {}
            if (bitmapInfo == null) {
                try {
                    bitmapInfo = XposedHelpers.getObjectField(app, "bitmapInfo");
                } catch (Throwable ignored) {}
            }

            if (bitmapInfo != null) {
                Bitmap bmp = null;
                try {
                    bmp = (Bitmap) XposedHelpers.getObjectField(bitmapInfo, "icon");
                } catch (Throwable ignored) {}

                if (bmp != null && !bmp.isRecycled()) {
                    Bitmap cleanBmp = getCleanedBitmap(bmp);
                    if (cleanBmp == null) cleanBmp = bmp;

                    if (cn != null) {
                        String flat = cn.flattenToString();
                        String pkg = cn.getPackageName();
                        String cls = cn.getClassName();
                        appIconsByComponent.put(flat, cleanBmp);
                        if (cls != null) appIconsByComponent.put(cls, cleanBmp);
                        if (pkg != null) appIconsByPackage.put(pkg, cleanBmp);
                    }
                    if (titleSeq != null) {
                        String t = titleSeq.toString().trim().toLowerCase();
                        if (!t.isEmpty()) {
                            appIconsByTitle.put(t, cleanBmp);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in cacheThemedAppIcon: " + t.getMessage());
        }
    }

    private static Context getApplicationContext() {
        try {
            Class<?> atClass = XposedHelpers.findClass("android.app.ActivityThread", null);
            return (Context) XposedHelpers.callStaticMethod(atClass, "currentApplication");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap resolveSearchIconWithPlate(Object sar, Context context) {
        if (sar == null || !sPrefAllAppsMono || !sPrefIconGenEnabled) return null;
        Context ctx = (context != null) ? context : getApplicationContext();
        int uiMode = (lastSeenUiMode != -1)
                ? lastSeenUiMode
                : ((ctx != null) ? (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) : Configuration.UI_MODE_NIGHT_NO);
        boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);

        String pkg = extractSearchResultPackage(sar);
        String effStyle = LiveIconGenerator.resolveEffectiveStyle(pkg, styleFor(VIEW_TYPE_ALL_APPS), sIconOverrides);
        if (BlurPrefs.ICON_STYLE_SYSTEM.equals(effStyle)) {
            return null;
        }

        boolean isColor = BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(effStyle);
        Bitmap glyph = resolveThemedIconForSearchResult(sar, isDark);
        if (glyph == null) return null;
        return getThemedIconWithPlate(glyph, ctx, !isColor);
    }

    private static String extractSearchResultPackage(Object sar) {
        if (sar == null) return null;
        try {
            Object appInfo = null;
            try { appInfo = XposedHelpers.getObjectField(sar, "d"); } catch (Throwable ignored) {}
            if (appInfo != null) {
                try {
                    Object pkg = XposedHelpers.callMethod(appInfo, "getTargetPackage");
                    if (pkg instanceof String && !((String) pkg).isEmpty()) return (String) pkg;
                } catch (Throwable ignored) {}
                try {
                    ComponentName cn = (ComponentName) XposedHelpers.getObjectField(appInfo, "componentName");
                    if (cn != null && cn.getPackageName() != null) return cn.getPackageName();
                } catch (Throwable ignored) {}
            }
            Intent intent = null;
            try { intent = (Intent) XposedHelpers.getObjectField(sar, "detailIntent"); } catch (Throwable ignored) {}
            if (intent == null) {
                try { intent = (Intent) XposedHelpers.getObjectField(sar, "intent"); } catch (Throwable ignored) {}
            }
            if (intent != null) {
                if (intent.getComponent() != null && intent.getComponent().getPackageName() != null) {
                    return intent.getComponent().getPackageName();
                }
                if (intent.getPackage() != null && !intent.getPackage().isEmpty()) {
                    return intent.getPackage();
                }
            }
            String id = null;
            try { id = (String) XposedHelpers.getObjectField(sar, "id"); } catch (Throwable ignored) {}
            if (id != null) {
                int slash = id.indexOf('/');
                if (slash > 0) return id.substring(0, slash);
                int hash = id.indexOf('#');
                if (hash > 0) return id.substring(0, hash);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Bitmap getThemedIconWithPlate(Bitmap glyph, Context context, boolean applyMonoFilter) {
        if (glyph == null || glyph.isRecycled()) return glyph;

        Context ctx = (context != null) ? context : getApplicationContext();
        int uiMode = (lastSeenUiMode != -1)
                ? lastSeenUiMode
                : ((ctx != null) ? (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) : Configuration.UI_MODE_NIGHT_NO);
        boolean isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);

        Map<Bitmap, Bitmap> cache = isDark ? compositePlateCacheDark : compositePlateCacheLight;
        synchronized (cache) {
            Bitmap cached = cache.get(glyph);
            if (cached != null && !cached.isRecycled()) {
                return cached;
            }
        }

        try {
            int w = glyph.getWidth();
            int h = glyph.getHeight();
            Bitmap composite = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(composite);

            int plateColor;
            if (ctx != null) {
                try {
                    plateColor = ctx.getColor(isDark ? android.R.color.system_neutral1_900 : android.R.color.system_neutral1_50);
                } catch (Throwable t) {
                    plateColor = isDark ? 0xFF1B1B1B : 0xFFF1F1F1;
                }
            } else {
                plateColor = isDark ? 0xFF1B1B1B : 0xFFF1F1F1;
            }

            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(plateColor);

            float cx = w / 2.0f;
            float cy = h / 2.0f;
            float radius = (Math.min(w, h) / 2.0f) * 0.912f;
            c.drawCircle(cx, cy, radius, p);

            Paint glyphPaint = null;
            if (applyMonoFilter) {
                glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                glyphPaint.setColorFilter(isDark ? DARK_GLYPH_FILTER : LIGHT_GLYPH_FILTER);
            }
            c.drawBitmap(glyph, 0, 0, glyphPaint);

            synchronized (cache) {
                cache.put(glyph, composite);
            }
            return composite;
        } catch (Throwable t) {
            return glyph;
        }
    }

    private static Bitmap resolveThemedIconFromItemInfo(Object itemInfo) {
        final int vt = surfaceOf(itemInfo);
        if (itemInfo == null) return null;
        if (appIconsByPackage.isEmpty()) {
            populateAppIconCacheOnDemand();
        }
        try {
            ComponentName cn = null;
            try {
                cn = (ComponentName) XposedHelpers.getObjectField(itemInfo, "componentName");
            } catch (Throwable ignored) {}
            if (cn == null) {
                try {
                    Intent intent = (Intent) XposedHelpers.getObjectField(itemInfo, "intent");
                    if (intent != null) {
                        cn = intent.getComponent();
                    }
                } catch (Throwable ignored) {}
            }

            CharSequence titleSeq = null;
            try {
                titleSeq = (CharSequence) XposedHelpers.getObjectField(itemInfo, "title");
            } catch (Throwable ignored) {}

            if (cn != null) {
                if (sPrefIconGenEnabled) {
                    String pkg = cn.getPackageName();
                    String eff = LiveIconGenerator.resolveEffectiveStyle(pkg, styleFor(vt), sIconOverrides);
                    if (BlurPrefs.ICON_STYLE_SYSTEM.equals(eff)) {
                        return null;
                    }
                    Context ctx = getApplicationContext();
                    boolean isDark = (lastSeenUiMode == Configuration.UI_MODE_NIGHT_YES);
                    if (!BlurPrefs.ICON_STYLE_COLOR_GLASS.equals(eff)) {
                        Object bitmapInfo = null;
                        try { bitmapInfo = XposedHelpers.getObjectField(itemInfo, "bitmap"); } catch (Throwable ignored) {}
                        if (bitmapInfo == null) {
                            try { bitmapInfo = XposedHelpers.getObjectField(itemInfo, "bitmapInfo"); } catch (Throwable ignored) {}
                        }
                        boolean[] fromLight = new boolean[1];
                        Bitmap sysMono = extractSystemMonoBitmap(bitmapInfo, isDark, fromLight);
                        if (sysMono != null) {
                            Bitmap norm = LiveIconGenerator.normalizeSystemMonoGlyph(
                                    sysMono, scaleFor(vt), 192, isDark, fromLight[0]);
                            if (norm != null) return norm;
                        }
                    }
                    Bitmap gen = LiveIconGenerator.generateIcon(
                            ctx, cn, pkg, eff, scaleFor(vt), contrastFor(vt), 192);
                    if (gen != null) return gen;
                }
                Bitmap bmp = appIconsByComponent.get(cn.flattenToString());
                if (bmp != null) return bmp;
                if (cn.getClassName() != null) {
                    bmp = appIconsByComponent.get(cn.getClassName());
                    if (bmp != null) return bmp;
                }
                if (cn.getPackageName() != null) {
                    bmp = appIconsByPackage.get(cn.getPackageName());
                    if (bmp != null) return bmp;
                }
            }
            if (titleSeq != null) {
                String t = titleSeq.toString().trim().toLowerCase();
                if (!t.isEmpty()) {
                    Bitmap bmp = appIconsByTitle.get(t);
                    if (bmp != null) return bmp;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void ensureItemInfoHasThemedIcon(Object itemInfo) {
        if (itemInfo == null) return;
        try {
            Bitmap themed = resolveThemedIconFromItemInfo(itemInfo);
            if (themed != null) {
                Object bitmapInfo = null;
                try {
                    bitmapInfo = XposedHelpers.getObjectField(itemInfo, "bitmap");
                } catch (Throwable ignored) {}
                if (bitmapInfo == null) {
                    try {
                        bitmapInfo = XposedHelpers.getObjectField(itemInfo, "bitmapInfo");
                    } catch (Throwable ignored) {}
                }
                if (bitmapInfo != null) {
                    Bitmap current = (Bitmap) XposedHelpers.getObjectField(bitmapInfo, "icon");
                    if (current != themed) {
                        XposedHelpers.setObjectField(bitmapInfo, "icon", themed);
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in ensureItemInfoHasThemedIcon: " + t.getMessage());
        }
    }

    private static void ensureViewHasThemedIcon(TextView view) {
        if (view == null) return;
        try {
            Object tag = view.getTag();
            if (tag != null && themedViewTags.get(view) == tag) {
                return;
            }
            Bitmap themed = null;
            if (tag != null) {
                ensureItemInfoHasThemedIcon(tag);
                themed = resolveThemedIconFromItemInfo(tag);
            }
            if (themed == null && view.getText() != null) {
                String t = view.getText().toString().trim().toLowerCase();
                if (!t.isEmpty()) {
                    themed = appIconsByTitle.get(t);
                }
            }
            if (themed != null) {
                Drawable[] cds = view.getCompoundDrawables();
                if (cds != null && cds.length > 1 && cds[1] != null) {
                    Drawable d = cds[1];
                    try {
                        Object info = XposedHelpers.getObjectField(d, "bitmapInfo");
                        if (info != null) {
                            Bitmap curr = (Bitmap) XposedHelpers.getObjectField(info, "icon");
                            if (curr != themed) {
                                XposedHelpers.setObjectField(info, "icon", themed);
                            }
                        }
                    } catch (Throwable ignored) {}
                    try {
                        Bitmap curr = (Bitmap) XposedHelpers.getObjectField(d, "mBitmap");
                        if (curr != themed) {
                            XposedHelpers.setObjectField(d, "mBitmap", themed);
                        }
                    } catch (Throwable ignored) {}
                    try {
                        Object delegate = XposedHelpers.getObjectField(d, "delegate");
                        if (delegate != null) {
                            try {
                                Object delInfo = XposedHelpers.getObjectField(delegate, "bitmapInfo");
                                if (delInfo != null) {
                                    XposedHelpers.setObjectField(delInfo, "icon", themed);
                                }
                            } catch (Throwable ignored) {}
                            try {
                                XposedHelpers.setObjectField(delegate, "monoIcon", themed);
                            } catch (Throwable ignored) {}
                            try {
                                Paint pp = (Paint) XposedHelpers.getObjectField(delegate, "platePaint");
                                if (pp != null && pp.getAlpha() != 0) pp.setAlpha(0);
                            } catch (Throwable ignored) {}
                            try {
                                Paint gp = (Paint) XposedHelpers.getObjectField(delegate, "glowPaint");
                                if (gp != null && gp.getAlpha() != 0) gp.setAlpha(0);
                            } catch (Throwable ignored) {}
                        }
                    } catch (Throwable ignored) {}
                }
                if (tag != null) {
                    themedViewTags.put(view, tag);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static Bitmap resolveThemedIconForSearchResult(Object sar, boolean isDark) {
        if (sar == null) return null;
        try {
            if (appIconsByPackage.isEmpty()) {
                populateAppIconCacheOnDemand();
            }

            try {
                Object appInfo = XposedHelpers.getObjectField(sar, "d");
                if (appInfo != null) {
                    Bitmap bmp = resolveThemedIconFromItemInfo(appInfo);
                    if (bmp != null) return bmp;
                }
            } catch (Throwable ignored) {}

            Intent intent = null;
            try {
                intent = (Intent) XposedHelpers.getObjectField(sar, "detailIntent");
            } catch (Throwable ignored) {}
            if (intent == null) {
                try {
                    intent = (Intent) XposedHelpers.getObjectField(sar, "intent");
                } catch (Throwable ignored) {}
            }
            if (intent != null) {
                ComponentName cn = intent.getComponent();
                String pkg = (cn != null && cn.getPackageName() != null) ? cn.getPackageName() : intent.getPackage();
                if (sPrefIconGenEnabled && (cn != null || pkg != null)) {
                    String eff = LiveIconGenerator.resolveEffectiveStyle(pkg, styleFor(VIEW_TYPE_ALL_APPS), sIconOverrides);
                    if (BlurPrefs.ICON_STYLE_SYSTEM.equals(eff)) return null;
                    Bitmap gen = LiveIconGenerator.generateIcon(
                            getApplicationContext(), cn, pkg, eff, scaleFor(VIEW_TYPE_ALL_APPS), contrastFor(VIEW_TYPE_ALL_APPS), 192);
                    if (gen != null) return gen;
                }
                if (cn != null) {
                    Bitmap bmp = appIconsByComponent.get(cn.flattenToString());
                    if (bmp != null) return bmp;
                    bmp = appIconsByComponent.get(cn.getClassName());
                    if (bmp != null) return bmp;
                    bmp = appIconsByPackage.get(cn.getPackageName());
                    if (bmp != null) return bmp;
                }
                if (pkg != null) {
                    Bitmap bmp = appIconsByPackage.get(pkg);
                    if (bmp != null) return bmp;
                }
            }

            String id = null;
            try {
                id = (String) XposedHelpers.getObjectField(sar, "id");
            } catch (Throwable ignored) {}
            if (id != null) {
                Bitmap bmp = appIconsByComponent.get(id);
                if (bmp != null) return bmp;
                bmp = appIconsByPackage.get(id);
                if (bmp != null) return bmp;

                if (id.contains("#")) {
                    String baseId = id.substring(0, id.indexOf('#'));
                    bmp = appIconsByComponent.get(baseId);
                    if (bmp != null) return bmp;
                    bmp = appIconsByPackage.get(baseId);
                    if (bmp != null) return bmp;
                }
                if (id.contains("/")) {
                    String pkgPart = id.substring(0, id.indexOf('/'));
                    bmp = appIconsByPackage.get(pkgPart);
                    if (bmp != null) return bmp;
                }
            }

            String title = null;
            try {
                title = (String) XposedHelpers.getObjectField(sar, "title");
            } catch (Throwable ignored) {}
            if (title != null) {
                String t = title.trim().toLowerCase();
                Bitmap bmp = appIconsByTitle.get(t);
                if (bmp != null) return bmp;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in resolveThemedIconForSearchResult: " + t.getMessage());
        }
        return null;
    }

    private static void populateFromAllAppsStore(Object store) {
        if (store == null) return;
        try {
            Object[] apps = (Object[]) XposedHelpers.getObjectField(store, "mApps");
            if (apps != null && apps.length > 0) {
                for (Object app : apps) {
                    cacheThemedAppIcon(app);
                }
                Log.i(TAG, "Cached " + appIconsByPackage.size() + " themed app icons from AllAppsStore (" + apps.length + " apps)");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to read mApps from AllAppsStore: " + t.getMessage());
        }
    }

    private static final java.util.Set<String> sHookedSearchIconClasses = new java.util.HashSet<>();

    /**
     * Hooks getIcon() on obfuscated Essential Search SearchResult classes discovered by DexScanner
     * so themed/glass search icons survive R8 renames across Nothing OS OTA updates.
     */
    public static synchronized void hookDynamicSearchIconClasses(ClassLoader cl, String csvClasses) {
        if (cl == null || csvClasses == null || csvClasses.isEmpty()) return;
        String[] parts = csvClasses.split(",");
        for (String raw : parts) {
            String clsName = raw.trim();
            if (clsName.isEmpty() || !sHookedSearchIconClasses.add(clsName)) continue;
            try {
                Class<?> cls = XposedHelpers.findClass(clsName, cl);
                XposedBridge.hookAllMethods(cls, "getIcon", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!sPrefAllAppsMono || !sPrefIconGenEnabled) return;
                        Bitmap themed = resolveSearchIconWithPlate(param.thisObject, getApplicationContext());
                        if (themed != null) {
                            param.setResult(themed);
                        }
                    }
                });
                Log.i(TAG, "Dynamic DexKit search icon class hooked: " + clsName);
            } catch (Throwable ignored) {}
        }
    }

    private static void populateAppIconCacheOnDemand() {
        if (allAppsStoreInstance != null) {
            populateFromAllAppsStore(allAppsStoreInstance);
            if (!appIconsByPackage.isEmpty()) return;
        }

        if (launcherClassLoader == null) return;
        try {
            Class<?> atClass = XposedHelpers.findClass("android.app.ActivityThread", null);
            Context ctx = (Context) XposedHelpers.callStaticMethod(atClass, "currentApplication");
            if (ctx != null) {
                try {
                    Class<?> lasClass = XposedHelpers.findClass("com.android.launcher3.LauncherAppState", launcherClassLoader);
                    Object appState = XposedHelpers.callStaticMethod(lasClass, "getInstance", ctx);
                    if (appState != null) {
                        Object model = XposedHelpers.callMethod(appState, "getModel");
                        if (model != null) {
                            for (Field f : model.getClass().getDeclaredFields()) {
                                if (f.getName().toLowerCase().contains("app") || f.getName().toLowerCase().contains("bg")) {
                                    f.setAccessible(true);
                                    Object val = f.get(model);
                                    if (val instanceof Object[]) {
                                        for (Object app : (Object[]) val) cacheThemedAppIcon(app);
                                    } else if (val instanceof List) {
                                        for (Object app : (List<?>) val) cacheThemedAppIcon(app);
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "LauncherAppState lookup failed: " + t.getMessage());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "populateAppIconCacheOnDemand failed: " + t.getMessage());
        }
    }

    public static void hookIconGen(XC_LoadPackage.LoadPackageParam lpparam) {
        Log.i(TAG, "Initializing NothingBlurIcons hook in space.linuxct.nothing.icongen");

        // 1. Hook IconArtwork.buildPlate (transparent background) & buildIcon (+20% glyph scaling at generation time)
        try {
            Class<?> iconArtworkClass = XposedHelpers.findClass("space.linuxct.nothing.icongen.IconArtwork", lpparam.classLoader);
            XposedBridge.hookAllMethods(iconArtworkClass, "buildPlate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    // Return pure transparent ARGB_8888 bitmap without any circular plate
                    param.setResult(Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888));
                }
            });
            XposedBridge.hookAllMethods(iconArtworkClass, "buildIcon", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object res = param.getResult();
                    if (res instanceof Bitmap) {
                        Bitmap scaled = scaleGlyphBitmap((Bitmap) res);
                        if (scaled != null && scaled != res) {
                            param.setResult(scaled);
                        }
                    }
                }
            });
            Log.i(TAG, "Successfully hooked IconArtwork.buildPlate & buildIcon in IconGen!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook IconArtwork: " + t.getMessage(), t);
        }

        // 2. Hook ThemeColors$Palette to force background color = Color.TRANSPARENT (0)
        try {
            Class<?> paletteClass = XposedHelpers.findClass("space.linuxct.nothing.icongen.ThemeColors$Palette", lpparam.classLoader);
            XposedBridge.hookAllConstructors(paletteClass, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.args != null && param.args.length >= 2) {
                        param.args[1] = 0; // force background = Color.TRANSPARENT
                    }
                }
            });
            XposedBridge.hookAllMethods(paletteClass, "getBackground", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    param.setResult(0);
                }
            });
            Log.i(TAG, "Successfully hooked ThemeColors$Palette in IconGen!");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook ThemeColors$Palette: " + t.getMessage(), t);
        }
    }
}
