package dev.flycat.loader;

import android.content.pm.ApplicationInfo;

final class RuntimeBootstrap {
    /** 只缓存「确认是应用进程」这一结论，见 {@link #hasBoundApplication()}。 */
    private static volatile boolean boundApplicationConfirmed;

    private RuntimeBootstrap() {}

    /**
     * 此进程是否为应用进程，即 {@code ActivityThread} 的
     * {@code mBoundApplication} 是否已设置。仅为其他应用托管类的进程
     * （Shizuku 使用 {@code ActivityThread.systemMain()} 启动其 UserService）
     * 没有该设置，且不能在此处安装载荷。
     *
     * <p>C-26 fail-closed：反射失败或状态读不到时不假设为应用进程，直接
     * 返回 {@code false} 不装载荷（root 进程另有 uid==0 的显式入口）。
     * 只缓存确认结果：absent/未知不缓存，避免在 bind 完成前的一次早期
     * 调用把应用进程永久误判为非应用进程；后续调用会重新判定。
     */
    static boolean hasBoundApplication() {
        if (boundApplicationConfirmed) {
            return true;
        }
        if (classifyBoundApplication()) {
            boundApplicationConfirmed = true;
            return true;
        }
        return false;
    }

    /** @return 仅当明确读到 {@code mBoundApplication} 非空时为 {@code true}。 */
    private static boolean classifyBoundApplication() {
        try {
            ReflectionAccess.exemptHiddenApis();
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = ReflectionAccess.invokeStatic(activityThread, "currentActivityThread", new Class<?>[0]);
            if (thread == null) {
                return false;
            }
            return ReflectionAccess.get(thread, "mBoundApplication") != null;
        } catch (Throwable error) {
            return false;
        }
    }

    static ApplicationInfo currentApplicationInfo() {
        return (ApplicationInfo) boundField("appInfo");
    }

    static Object currentLoadedApk() {
        return boundField("info");
    }

    static void installClassLoader(Object loadedApk, ClassLoader classLoader)
            throws ReflectiveOperationException {
        ReflectionAccess.set(loadedApk, "mClassLoader", classLoader);
        ReflectionAccess.setIfPresent(loadedApk, "mDefaultClassLoader", classLoader);
    }

    private static Object boundField(String fieldName) {
        ReflectionAccess.exemptHiddenApis();
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = ReflectionAccess.invokeStatic(
                    activityThread,
                    "currentActivityThread",
                    new Class<?>[0]
            );
            Object boundApplication = ReflectionAccess.get(thread, "mBoundApplication");
            return ReflectionAccess.get(boundApplication, fieldName);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Unable to read ActivityThread.AppBindData." + fieldName, error);
        }
    }
}
