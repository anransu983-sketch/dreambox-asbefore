package dev.flycat.loader;

import android.app.Application;
import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * 用于超级岛更新期间短暂的 XMSF 防火墙绕过的 Shizuku 用户服务。
 *
 * <p>Shizuku 从客户端自身的 DEX 文件加载此类，因此它位于加载器 DEX（APK 的 {@code classes.dex}）中，shell 用户可以读取；位于 {@code /data/user/0/<pkg>} 下的打包负载则无法被其遍历。</p>
 *
 * <p>Binder 契约必须与 {@code com.suanran.dreambox.runtime.service.shizuku.IPrivilegedService} 保持同步，防火墙调用则与 {@code ...shizuku.OemDenyFirewall} 保持同步。</p>
 */
public final class ShizukuUserService extends Binder {
    private static final String TAG = "DreamBoxShizukuService";
    private static final String DESCRIPTOR = "com.suanran.dreambox.runtime.service.shizuku.IPrivilegedService";
    private static final int TRANSACTION_SET_PACKAGE_NETWORKING_ENABLED = FIRST_CALL_TRANSACTION;
    private static final int FIREWALL_CHAIN_OEM_DENY = 9;
    private static final int FIREWALL_RULE_DEFAULT = 0;
    private static final int FIREWALL_RULE_DENY = 2;
    private static final int UID_ROOT = 0;
    private static final int UID_SYSTEM = 1000;
    private static final int FIRST_APPLICATION_UID = 10000;
    private static final int PER_USER_RANGE = 100000;
    /** 宿主应用的 appId，-1 表示尚未解析，-2 表示解析失败（fail-closed）。 */
    private static volatile int ownerAppId = -1;

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            if (reply != null) {
                reply.writeString(DESCRIPTOR);
            }
            return true;
        }
        if (code != TRANSACTION_SET_PACKAGE_NETWORKING_ENABLED) {
            return super.onTransact(code, data, reply, flags);
        }
        data.enforceInterface(DESCRIPTOR);
        int uid = data.readInt();
        boolean enabled = data.readInt() != 0;
        // C-19：本服务以 shell/root 特权改防火墙，只接受宿主应用自身（或
        // root/system）的调用。Binder 若被同进程功能包或其它应用拿到，
        // 调用方 uid 对不上即拒绝；返回 false 让宿主走 binder 直连兜底。
        // 注意不能放行 Process.myUid()：其它应用的 Shizuku UserService 同样
        // 以 shell uid 运行，放行等于放行所有 Shizuku 客户端。
        int callingUid = Binder.getCallingUid();
        boolean result = isAuthorizedCaller(callingUid) && isValidTargetUid(uid)
                && setPackageNetworkingEnabled(uid, enabled);
        if (!result) {
            Log.w(TAG, "Rejected/failed firewall update: callingUid=" + callingUid
                    + " targetUid=" + uid + " enabled=" + enabled);
        }
        if (reply != null) {
            reply.writeNoException();
            reply.writeInt(result ? 1 : 0);
        }
        return true;
    }

    private static boolean isAuthorizedCaller(int callingUid) {
        if (callingUid == UID_ROOT || callingUid == UID_SYSTEM) {
            return true;
        }
        int owner = resolveOwnerAppId();
        // 按 appId 比对，宿主在多用户/工作资料下 uid 的 user 部分不同也放行。
        return owner >= FIRST_APPLICATION_UID && callingUid % PER_USER_RANGE == owner;
    }

    private static boolean isValidTargetUid(int uid) {
        // 只允许改普通应用的联网状态：拒绝 system/shell/root 等系统 uid，
        // 也拒绝把宿主自身断网（无合法调用方需要这样做）。
        int appId = uid % PER_USER_RANGE;
        return uid >= 0 && appId >= FIRST_APPLICATION_UID && appId != resolveOwnerAppId();
    }

    /**
     * 解析宿主应用 appId：UserService 进程名是 {@code <package>:privileged}，
     * 取包名后经系统 Context 的 PackageManager 查 uid。解析失败返回 -2，
     * 调用方校验随之 fail-closed（宿主会回落 binder 直连路径）。
     */
    private static int resolveOwnerAppId() {
        int resolved = ownerAppId;
        if (resolved != -1) {
            return resolved;
        }
        synchronized (ShizukuUserService.class) {
            if (ownerAppId != -1) {
                return ownerAppId;
            }
            int appId = -2;
            try {
                ReflectionAccess.exemptHiddenApis();
                String packageName = ownerPackageName();
                if (packageName != null) {
                    Class<?> activityThread = Class.forName("android.app.ActivityThread");
                    Object thread = ReflectionAccess.invokeStatic(
                            activityThread, "systemMain", new Class<?>[0]);
                    Context systemContext = (Context) activityThread
                            .getMethod("getSystemContext").invoke(thread);
                    int uid = systemContext.getPackageManager()
                            .getPackageUid(packageName, 0);
                    appId = uid % PER_USER_RANGE;
                }
            } catch (Throwable error) {
                Log.w(TAG, "Unable to resolve owner app uid", error);
            }
            ownerAppId = appId;
            return appId;
        }
    }

    private static String ownerPackageName() {
        // Application.getProcessName() 是 API 28+，minSdk 26 需守卫。
        String processName = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? Application.getProcessName() : null;
        if (processName == null || processName.isEmpty()) {
            processName = readCmdlineProcessName();
        }
        if (processName == null) {
            return null;
        }
        int suffix = processName.indexOf(':');
        String packageName = suffix >= 0 ? processName.substring(0, suffix) : processName;
        return packageName.isEmpty() ? null : packageName;
    }

    private static String readCmdlineProcessName() {
        try (FileInputStream input = new FileInputStream("/proc/self/cmdline")) {
            byte[] buffer = new byte[512];
            int read = input.read(buffer);
            if (read <= 0) {
                return null;
            }
            int end = 0;
            while (end < read && buffer[end] != 0) {
                end++;
            }
            return new String(buffer, 0, end, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 通过隐藏的连接 API 添加或移除 {@code uid} 的 OEM 拒绝防火墙规则。
     * 两次调用都以用户服务身份运行，即拥有 Shizuku 服务器的权限。
     */
    private static boolean setPackageNetworkingEnabled(int uid, boolean enabled) {
        try {
            ReflectionAccess.exemptHiddenApis();
        } catch (Throwable error) {
            Log.w(TAG, "Unable to exempt hidden APIs", error);
        }
        try {
            Method getService = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
            IBinder connectivityBinder = (IBinder) getService.invoke(null, "connectivity");
            if (connectivityBinder == null) {
                Log.e(TAG, "Connectivity service is not available");
                return false;
            }
            Object connectivityManager = Class.forName("android.net.IConnectivityManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, connectivityBinder);
            // C-19：只在下发 deny 规则时才启用防火墙链，不再每次调用无条件
            // 常开；恢复联网（规则写回 DEFAULT）时不触碰链状态。链 9 与
            // OEM 自有拒绝列表共用，主动关闭可能放行 OEM 本要拒绝的流量，
            // 因此不用时也不关闭，只做到「不无条件开启」。
            if (!enabled) {
                connectivityManager.getClass().getMethod("setFirewallChainEnabled", int.class, boolean.class).invoke(connectivityManager, FIREWALL_CHAIN_OEM_DENY, true);
            }
            connectivityManager.getClass().getMethod("setUidFirewallRule", int.class, int.class, int.class).invoke(connectivityManager, FIREWALL_CHAIN_OEM_DENY, uid, enabled ? FIREWALL_RULE_DEFAULT : FIREWALL_RULE_DENY);
            Log.d(TAG, "Networking of uid " + uid + " enabled: " + enabled
                    + " (service uid " + Process.myUid() + ")");
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "Failed to update networking of uid " + uid, error);
            return false;
        }
    }
}
