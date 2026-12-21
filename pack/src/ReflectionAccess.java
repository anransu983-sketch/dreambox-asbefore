package dev.flycat.loader;

import android.os.Build;
import org.lsposed.hiddenapibypass.HiddenApiBypass;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

// Intentional use of setAccessible() for Android hidden API bypass — required by design.
@SuppressWarnings({"PMD.AvoidAccessibilityAlteration", "java:S3011"})
final class ReflectionAccess {
    private static volatile boolean exempted;

    private ReflectionAccess() {}

    /**
     * C-26：只豁免实际用到的隐藏 API 类，不再用 {@code "L"} 全开（豁免是
     * 进程级的，全开会扩大同进程功能包 dex 的可达面）。清单来自 grep：
     * loader 自身（ActivityThread/LoadedApk/ContextImpl/Application.attach/
     * ContextWrapper.mBase/ServiceManager/IConnectivityManager）+ 载荷内
     * 反射点（SystemProperties、IActivityManager、ActivityManager.getService、
     * IUsageStatsManager、IContentProvider/ContentProviderProxy、UserHandle.of）。
     * 带 {@code ;} 的是精确类，不带的是前缀（覆盖 Stub/Proxy/内部类）。
     * 第三方库若另有隐藏 API 反射不在此清单内，需真机回归 Shizuku/Root/
     * 超级岛/应用隔离后按日志补齐，不要退回全开。
     */
    private static final String[] HIDDEN_API_EXEMPTIONS = {
            "Landroid/app/ActivityThread",
            "Landroid/app/LoadedApk;",
            "Landroid/app/ContextImpl;",
            "Landroid/app/Application;",
            "Landroid/content/ContextWrapper;",
            "Landroid/app/ActivityManager;",
            "Landroid/app/IActivityManager",
            "Landroid/app/usage/IUsageStatsManager",
            "Landroid/content/IContentProvider",
            "Landroid/app/ContentProviderProxy",
            "Landroid/net/IConnectivityManager",
            "Landroid/os/ServiceManager;",
            "Landroid/os/SystemProperties;",
            "Landroid/os/UserHandle;",
    };

    static void exemptHiddenApis() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || exempted) {
            return;
        }
        synchronized (ReflectionAccess.class) {
            if (!exempted) {
                if (!HiddenApiBypass.addHiddenApiExemptions(HIDDEN_API_EXEMPTIONS)) {
                    throw new IllegalStateException("Unable to disable hidden API enforcement");
                }
                exempted = true;
            }
        }
    }

    static Object get(Object target, String name) throws ReflectiveOperationException {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    static void setIfPresent(Object target, String name, Object value) throws IllegalAccessException {
        try {
            Field field = findField(target.getClass(), name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (NoSuchFieldException ignored) {
            // Field is not present on every supported Android version.
        }
    }

    static Object invokeStatic(Class<?> type, String name, Class<?>[] parameters, Object... args)
            throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method.invoke(null, args);
    }

    static Method findMethod(Class<?> type, String name, Class<?>... parameters)
            throws NoSuchMethodException {
        Class<?> current = type;
        while (current != null) {
            try {
                Method method = current.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }
}
