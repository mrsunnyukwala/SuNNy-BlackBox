package top.niunaijun.blackbox.fake.service.context.providers;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.IInterface;
import android.provider.Settings;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

import black.android.content.BRAttributionSource;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.ContextCompat;


public class SystemProviderStub extends ClassInvocationStub implements BContentProvider {
    private static final String TAG = "SystemProviderStub";
    private static final ConcurrentHashMap<String, String> sMemorySettings = new ConcurrentHashMap<>();

    private IInterface mBase;
    private String mAppPkg;
    private boolean mSettingsProvider;

    @Override
    public IInterface wrapper(IInterface contentProviderProxy, String appPkg) {
        return wrapper(contentProviderProxy, appPkg, false);
    }

    public IInterface wrapper(IInterface contentProviderProxy, String appPkg, boolean settingsProvider) {
        mBase = contentProviderProxy;
        mAppPkg = appPkg;
        mSettingsProvider = settingsProvider;
        injectHook();
        return (IInterface) getProxyInvocation();
    }

    @Override
    protected Object getWho() {
        return mBase;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
    }

    @Override
    protected void onBindMethod() {
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if ("asBinder".equals(method.getName())) {
            return invokeUnwrapped(method, args);
        }

        String methodName = method.getName();

        if ("call".equals(methodName)) {
            fixHostAttributionArgs(args);

            if (mSettingsProvider && args != null) {
                int callIdx = findSettingsCallMethodIndex(args);
                if (callIdx >= 0) {
                    String callMethod = (String) args[callIdx];
                    String key = (callIdx + 1 < args.length && args[callIdx + 1] instanceof String)
                            ? (String) args[callIdx + 1] : null;
                    Bundle extras = (callIdx + 2 < args.length && args[callIdx + 2] instanceof Bundle)
                            ? (Bundle) args[callIdx + 2] : null;

                    if (isSettingsPut(callMethod)) {
                        if (key != null) {
                            String table = callMethod.substring(4);
                            String value = extras != null ? extras.getString("value") : null;
                            putVirtualSetting(table, key, value);
                        }
                        return new Bundle();
                    }

                    if ("GET_secure".equals(callMethod) && Settings.Secure.ANDROID_ID.equalsIgnoreCase(key)) {
                        Bundle result;
                        try {
                            Object providerResult = invokeUnwrapped(method, args);
                            result = providerResult instanceof Bundle ? (Bundle) providerResult : new Bundle();
                        } catch (Throwable ignored) {
                            result = new Bundle();
                        }
                        result.putString("value", DeviceSpoofManager.getAndroidIdForCurrentUser());
                        return result;
                    }

                    if (isSettingsGet(callMethod) && key != null) {
                        String table = callMethod.substring(4);
                        String virtualVal = getVirtualSetting(table, key);
                        if (virtualVal != null) {
                            Bundle result = new Bundle();
                            result.putString("value", virtualVal);
                            return result;
                        }
                    }
                }
            }

            try {
                return invokeUnwrapped(method, args);
            } catch (SecurityException se) {
                if (mSettingsProvider && se.getMessage() != null
                        && (se.getMessage().contains("WRITE_SECURE_SETTINGS")
                        || se.getMessage().contains("WRITE_SETTINGS"))) {
                    Slog.w(TAG, "Isolated guest settings write: " + se.getMessage());
                    return new Bundle();
                }
                throw se;
            }
        }

        if (args != null && args.length > 0) {
            Object arg = args[0];
            if (arg instanceof String) {
                String authority = (String) arg;
                if (!isSystemProviderAuthority(authority)) {
                    args[0] = BlackBoxCore.getHostPkg();
                }
            } else {
                fixHostAttributionArgs(args);
            }
        }
        return invokeUnwrapped(method, args);
    }

    private Object invokeUnwrapped(Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(mBase, args);
        } catch (InvocationTargetException e) {
            Throwable target = e.getTargetException();
            throw target != null ? target : e;
        }
    }

    private void fixHostAttributionArgs(Object[] args) {
        if (args == null) return;
        Class<?> attributionSourceClass = BRAttributionSource.getRealClass();
        if (attributionSourceClass == null) return;
        int hostUid = BlackBoxCore.getHostUid();
        String hostPkg = BlackBoxCore.getHostPkg();
        for (Object arg : args) {
            if (arg != null && arg.getClass().getName().equals(attributionSourceClass.getName())) {
                ContextCompat.fixAttributionSourceState(arg, hostPkg, hostUid);
            }
        }
    }

    private static int findSettingsCallMethodIndex(Object[] args) {
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof String) {
                String s = (String) args[i];
                if (isSettingsGet(s) || isSettingsPut(s)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static boolean isSettingsGet(String s) {
        return "GET_secure".equals(s) || "GET_global".equals(s) || "GET_system".equals(s);
    }

    private static boolean isSettingsPut(String s) {
        return "PUT_secure".equals(s) || "PUT_global".equals(s) || "PUT_system".equals(s);
    }

    private static String virtualKey(String table, String key) {
        return BActivityThread.getUserId() + ":" + table + ":" + key;
    }

    private static SharedPreferences getVirtualPrefs() {
        try {
            Context ctx = BlackBoxCore.getContext();
            if (ctx != null) {
                return ctx.getSharedPreferences(
                        "blackbox_virtual_settings_u" + BActivityThread.getUserId(),
                        Context.MODE_PRIVATE);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void putVirtualSetting(String table, String key, String value) {
        String memKey = virtualKey(table, key);
        if (value == null) {
            sMemorySettings.remove(memKey);
        } else {
            sMemorySettings.put(memKey, value);
        }
        SharedPreferences prefs = getVirtualPrefs();
        if (prefs != null) {
            SharedPreferences.Editor editor = prefs.edit();
            if (value == null) {
                editor.remove(table + ":" + key);
            } else {
                editor.putString(table + ":" + key, value);
            }
            editor.apply();
        }
    }

    private static String getVirtualSetting(String table, String key) {
        String memKey = virtualKey(table, key);
        String memVal = sMemorySettings.get(memKey);
        if (memVal != null) {
            return memVal;
        }
        SharedPreferences prefs = getVirtualPrefs();
        if (prefs != null) {
            String saved = prefs.getString(table + ":" + key, null);
            if (saved != null) {
                sMemorySettings.put(memKey, saved);
                return saved;
            }
        }
        return null;
    }

    private boolean isSystemProviderAuthority(String authority) {
        if (authority == null) return false;
        return authority.equals("settings") ||
               authority.equals("media") ||
               authority.equals("downloads") ||
               authority.equals("contacts") ||
               authority.equals("call_log") ||
               authority.equals("telephony") ||
               authority.equals("calendar") ||
               authority.equals("browser") ||
               authority.equals("user_dictionary") ||
               authority.equals("applications") ||
               authority.startsWith("com.android.") ||
               authority.startsWith("android.");
    }
}
