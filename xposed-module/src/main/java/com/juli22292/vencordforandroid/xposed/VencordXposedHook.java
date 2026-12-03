package com.juli22292.vencordforandroid.xposed;

import android.content.res.AssetManager;
import android.content.res.XModuleResources;
import android.os.Build;
import android.os.Process;
import android.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Queues the bundled bootstrap ahead of Discord's primary React Native bundle. */
public class VencordXposedHook implements IXposedHookZygoteInit, IXposedHookLoadPackage {
    private static final String BOOTSTRAP_ASSET = "vencordforandroid.js";
    private static final String HOST_BUNDLE = "index.android.bundle";
    private static volatile String modulePath;

    private final AtomicBoolean hookedPackage = new AtomicBoolean();
    private final Set<Object> scheduledRuntimes = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    @Override
    public void initZygote(StartupParam startupParam) {
        modulePath = startupParam.modulePath;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam params) {
        if (params == null || params.appInfo == null || params.packageName == null) return;
        String pkg = params.packageName;
        if (!"com.discord".equals(pkg) && !"com.discord.ptb".equals(pkg) && !"com.discord.canary".equals(pkg)) return;
        if (params.processName != null && !pkg.equals(params.processName)) return;
        if (!hookedPackage.compareAndSet(false, true)) return;

        log("module v" + BuildConfig.VERSION_NAME + " preparing on " + pkg
                + " (Android API " + Build.VERSION.SDK_INT + ", " + (Process.is64Bit() ? "64-bit" : "32-bit") + ")");
        File bundleFile = new File(params.appInfo.dataDir,
                "cache/vencordforandroid/vencordforandroid-" + BuildConfig.VERSION_NAME + ".js");
        if (!extractBundledAsset(bundleFile)) {
            log("bundled core extraction failed; Discord will load normally");
            return;
        }

        boolean modern = hookLoader(params.classLoader, bundleFile, "ReactInstance",
                "com.facebook.react.runtime.ReactInstance", "loadJSBundleFromFile", "loadJSBundleFromAssets", false);
        boolean legacy = hookLoader(params.classLoader, bundleFile, "CatalystInstance",
                "com.facebook.react.bridge.CatalystInstanceImpl", "jniLoadScriptFromFile", "jniLoadScriptFromAssets", true);
        if (!modern && !legacy) log("no supported React Native bundle loader; Discord will load normally");
    }

    private boolean hookLoader(ClassLoader classLoader, File bootstrap, String runtimeName,
                               String className, String fileMethod, String assetMethod, boolean hasSyncFlag) {
        try {
            Class<?> type = XposedHelpers.findClassIfExists(className, classLoader);
            if (type == null) return false;
            Method loadFile = hasSyncFlag
                    ? findMethod(type, fileMethod, String.class, String.class, boolean.class)
                    : findMethod(type, fileMethod, String.class, String.class);
            Method loadAssets = hasSyncFlag
                    ? findMethod(type, assetMethod, AssetManager.class, String.class, boolean.class)
                    : findMethod(type, assetMethod, AssetManager.class, String.class);
            if (loadFile == null) {
                log(runtimeName + " found without its supported file loader");
                return false;
            }

            XC_MethodHook bootstrapHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isPrimaryBundle(param.args) || param.thisObject == null
                            || !scheduledRuntimes.add(param.thisObject)) return;
                    try {
                        String path = bootstrap.getAbsolutePath();
                        Object[] args = hasSyncFlag
                                ? new Object[]{path, path, Boolean.TRUE.equals(param.args[2])}
                                : new Object[]{path, path};
                        XposedBridge.invokeOriginalMethod(loadFile, param.thisObject, args);
                        log("bootstrap queued via " + runtimeName + "; waiting for JavaScript startup");
                    } catch (Throwable failure) {
                        scheduledRuntimes.remove(param.thisObject);
                        log(runtimeName + " rejected the bootstrap (" + failure.getClass().getSimpleName() + ")");
                    }
                }
            };
            XposedBridge.hookMethod(loadFile, bootstrapHook);
            if (loadAssets != null) XposedBridge.hookMethod(loadAssets, bootstrapHook);
            log(runtimeName + " loaders registered (file" + (loadAssets != null ? ", assets" : "") + ")");
            return true;
        } catch (Throwable failure) {
            log(runtimeName + " loader registration failed (" + failure.getClass().getSimpleName() + ")");
            return false;
        }
    }

    private boolean isPrimaryBundle(Object[] args) {
        for (int i = 0; i < Math.min(args.length, 2); i++) {
            if (!(args[i] instanceof String source)) continue;
            if (HOST_BUNDLE.equals(source) || source.endsWith("/" + HOST_BUNDLE)) return true;
        }
        return false;
    }

    private Method findMethod(Class<?> type, String name, Class<?>... params) {
        try {
            Method method = type.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private boolean extractBundledAsset(File destination) {
        try (InputStream asset = VencordXposedHook.class.getClassLoader().getResourceAsStream("assets/" + BOOTSTRAP_ASSET)) {
            if (asset != null && writeAsset(asset, destination)) return true;
        } catch (Exception ignored) {
            // Some Xposed loaders expose packaged assets only through XModuleResources.
        }

        if (modulePath == null) return false;
        try (InputStream asset = XModuleResources.createInstance(modulePath, null).getAssets().open(BOOTSTRAP_ASSET)) {
            return writeAsset(asset, destination);
        } catch (Throwable failure) {
            log("asset read failed (" + failure.getClass().getSimpleName() + ")");
            return false;
        }
    }

    private boolean writeAsset(InputStream input, File destination) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        for (int read; (read = input.read(chunk)) != -1; ) buffer.write(chunk, 0, read);
        byte[] data = buffer.toByteArray();
        String header = new String(data, 0, Math.min(data.length, 8192), StandardCharsets.UTF_8);
        if (!header.contains("VencordForAndroid v" + BuildConfig.VERSION_NAME + " (React Native")) {
            log("unexpected version in the bundled bootstrap");
            return false;
        }

        AtomicFile file = new AtomicFile(destination);
        FileOutputStream out = file.startWrite();
        try {
            out.write(data);
            file.finishWrite(out);
            return true;
        } catch (Exception failure) {
            file.failWrite(out);
            throw failure;
        }
    }

    private void log(String message) {
        XposedBridge.log("[VencordForAndroid] " + message);
    }
}
