package dev.flycat.loader;

import android.app.Activity;
import android.app.AppComponentFactory;
import android.app.Application;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.Intent;
import android.content.pm.ApplicationInfo;

import java.lang.reflect.InvocationTargetException;

public final class LoaderComponentFactory extends AppComponentFactory {
    private volatile AppComponentFactory delegate;
    private volatile ClassLoader payloadLoader;

    @Override
    public ClassLoader instantiateClassLoader(ClassLoader classLoader, ApplicationInfo appInfo) {
        // libsu 根进程（app_process + systemMain）没有 bound application，
        // createPackageContextAsUser 只建 LoadedApk、不走 instantiateApplication，
        // 默认类加载器只有 base.apk（loader dex），载荷类全部找不到。
        // 根进程以 uid 0 运行、能读应用数据目录，在此直接安装载荷并返回其类加载器；
        // shell 身份的 Shizuku 进程读不了数据目录，保持默认行为。
        if (!RuntimeBootstrap.hasBoundApplication() && android.os.Process.myUid() == 0) {
            PayloadInstaller.Installation installation = PayloadInstaller.install(
                    appInfo,
                    classLoader,
                    null
            );
            payloadLoader = installation.classLoader;
            return installation.classLoader;
        }
        return super.instantiateClassLoader(classLoader, appInfo);
    }

    @Override
    public Application instantiateApplication(ClassLoader classLoader, String className)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        PayloadInstaller.Installation installation = prepare(classLoader);
        if (installation == null) {
            return super.instantiateApplication(classLoader, className);
        }
        return delegate(installation.metadata).instantiateApplication(
                installation.classLoader,
                installation.metadata.originalApplication
        );
    }

    @Override
    public Activity instantiateActivity(ClassLoader classLoader, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        PayloadInstaller.Installation installation = prepare(classLoader);
        if (installation == null) {
            return super.instantiateActivity(classLoader, className, intent);
        }
        return delegate(installation.metadata).instantiateActivity(installation.classLoader, className, intent);
    }

    @Override
    public Service instantiateService(ClassLoader classLoader, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        PayloadInstaller.Installation installation = prepare(classLoader);
        if (installation == null) {
            return super.instantiateService(classLoader, className, intent);
        }
        return delegate(installation.metadata).instantiateService(installation.classLoader, className, intent);
    }

    @Override
    public BroadcastReceiver instantiateReceiver(ClassLoader classLoader, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        PayloadInstaller.Installation installation = prepare(classLoader);
        if (installation == null) {
            return super.instantiateReceiver(classLoader, className, intent);
        }
        return delegate(installation.metadata).instantiateReceiver(installation.classLoader, className, intent);
    }

    @Override
    public ContentProvider instantiateProvider(ClassLoader classLoader, String className)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        PayloadInstaller.Installation installation = prepare(classLoader);
        if (installation == null) {
            return super.instantiateProvider(classLoader, className);
        }
        return delegate(installation.metadata).instantiateProvider(installation.classLoader, className);
    }

    /** 安装打包的载荷，否则在应用程序进程之外时返回 {@code null}。 */
    private PayloadInstaller.Installation prepare(ClassLoader classLoader) {
        if (!RuntimeBootstrap.hasBoundApplication()) {
            return null;
        }
        ApplicationInfo appInfo = RuntimeBootstrap.currentApplicationInfo();
        PayloadInstaller.Installation installation = PayloadInstaller.install(
                appInfo,
                classLoader,
                RuntimeBootstrap.currentLoadedApk()
        );
        payloadLoader = installation.classLoader;
        return installation;
    }

    private AppComponentFactory delegate(PayloadMetadata metadata) throws ClassNotFoundException,
            IllegalAccessException, InstantiationException {
        AppComponentFactory current = delegate;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (delegate == null) {
                if (metadata.originalComponentFactory.isEmpty()) {
                    delegate = new AppComponentFactory();
                } else {
                    Class<?> type = Class.forName(metadata.originalComponentFactory, true, payloadLoader);
                    delegate = instantiateComponentFactory(type);
                }
            }
            return delegate;
        }
    }

    private static AppComponentFactory instantiateComponentFactory(Class<?> type)
            throws IllegalAccessException, InstantiationException {
        try {
            return type.asSubclass(AppComponentFactory.class).getDeclaredConstructor().newInstance();
        } catch (NoSuchMethodException | InvocationTargetException e) {
            InstantiationException failure = new InstantiationException(type.getName());
            failure.initCause(e);
            throw failure;
        }
    }
}
