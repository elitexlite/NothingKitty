package io.github.kev1nweng.nothingkit.legacy;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Reflection compatibility helpers used by the bundled icon hooks; failures throw as in Xposed. */
public final class XposedHelpers {
    public static Class<?> findClass(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException e) {
            throw new NoClassDefFoundError(name);
        }
    }

    public static void findAndHookMethod(Class<?> type, String name, Object... typesAndCallback) {
        Class<?>[] types = new Class<?>[typesAndCallback.length - 1];
        for (int i = 0; i < types.length; i++) types[i] = (Class<?>) typesAndCallback[i];
        try {
            XposedBridge.hook(type.getDeclaredMethod(name, types), (XC_MethodHook) typesAndCallback[types.length]);
        } catch (NoSuchMethodException e) {
            throw new NoSuchMethodError(type.getName() + "." + name);
        }
    }

    private static Field field(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // Look in the superclass.
            }
        }
        throw new NoSuchFieldError(type.getName() + "." + name);
    }

    private static Object read(Field f, Object target) {
        try {
            return f.get(target);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    private static void write(Field f, Object target, Object value) {
        try {
            f.set(target, value);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static Object getObjectField(Object target, String name) {
        return read(field(target.getClass(), name), target);
    }

    public static Object getStaticObjectField(Class<?> type, String name) {
        return read(field(type, name), null);
    }

    public static int getIntField(Object target, String name) {
        return (Integer) read(field(target.getClass(), name), target);
    }

    public static void setObjectField(Object target, String name, Object value) {
        write(field(target.getClass(), name), target, value);
    }

    public static void setIntField(Object target, String name, int value) {
        write(field(target.getClass(), name), target, value);
    }

    private static boolean accepts(Executable method, Object[] args) {
        Class<?>[] types = method.getParameterTypes();
        if (types.length != args.length) return false;
        for (int i = 0; i < types.length; i++) {
            if (args[i] == null) {
                if (types[i].isPrimitive()) return false;
            } else if (!box(types[i]).isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> box(Class<?> type) {
        return type.isPrimitive() ? java.lang.invoke.MethodType.methodType(type).wrap().returnType() : type;
    }

    public static Object callMethod(Object target, String name, Object... args) {
        return invoke(target.getClass(), target, name, args);
    }

    public static Object callStaticMethod(Class<?> type, String name, Object... args) {
        return invoke(type, null, name, args);
    }

    private static Object invoke(Class<?> type, Object target, String name, Object[] args) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || !accepts(m, args)) continue;
                if (target == null && !Modifier.isStatic(m.getModifiers())) continue;
                try {
                    m.setAccessible(true);
                    return m.invoke(target, args);
                } catch (ReflectiveOperationException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        // Interface default methods.
        for (Method m : type.getMethods()) {
            if (!m.getName().equals(name) || !accepts(m, args)) continue;
            try {
                return m.invoke(target, args);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
        throw new NoSuchMethodError(type.getName() + "." + name);
    }

    public static Object newInstance(Class<?> type, Object... args) {
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            if (!accepts(c, args)) continue;
            try {
                c.setAccessible(true);
                return c.newInstance(args);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
        throw new NoSuchMethodError(type.getName() + ".<init>");
    }
}
