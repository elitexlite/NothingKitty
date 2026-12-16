package io.github.kev1nweng.nothingkit.legacy;

import android.util.Log;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedModule;

/** Legacy hooking calls on top of libxposed. */
public final class XposedBridge {
    private static final String TAG = "NothingKit";
    private static volatile XposedModule module;

    public static void attach(XposedModule xposed) {
        module = xposed;
    }

    public static void hookAllMethods(Class<?> type, String name, XC_MethodHook callback) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name) && !Modifier.isAbstract(method.getModifiers())) hook(method, callback);
        }
    }

    public static void hookMethod(Executable target, XC_MethodHook callback) {
        hook(target, callback);
    }

    public static void hookAllConstructors(Class<?> type, XC_MethodHook callback) {
        for (Executable constructor : type.getDeclaredConstructors()) hook(constructor, callback);
    }

    static void hook(Executable target, XC_MethodHook callback) {
        module.hook(target).intercept(chain -> {
            XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
            param.thisObject = chain.getThisObject();
            param.args = chain.getArgs().toArray();
            // A failing callback is logged; a before-hook failure falls through to the host method.
            try {
                callback.beforeHookedMethod(param);
            } catch (Throwable t) {
                Log.e(TAG, "Legacy hook: before " + target.getName(), t);
                param.returnEarly = false;
            }
            if (param.returnEarly) return param.getResult();
            Object result = chain.proceed(param.args);
            param.thisObject = chain.getThisObject();
            param.setResult(result);
            try {
                callback.afterHookedMethod(param);
            } catch (Throwable t) {
                Log.e(TAG, "Legacy hook: after " + target.getName(), t);
                return result;
            }
            return param.getResult();
        });
    }
}
