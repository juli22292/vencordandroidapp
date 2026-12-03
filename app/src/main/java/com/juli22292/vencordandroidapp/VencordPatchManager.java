package com.juli22292.vencordandroidapp;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import com.android.tools.build.apkzlib.zip.AlignmentRules;
import com.android.tools.build.apkzlib.zip.ZFileOptions;

import org.json.JSONArray;
import org.json.JSONObject;
import org.lsposed.patch.ApkPatcher;
import org.lsposed.patch.LSPatch;
import org.lsposed.patch.util.Logger;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * VencordPatchManager
 * Extracts the user's currently installed official Discord APKs (base.apk + splits),
 * patches them on-device with LSPatch + our embedded VencordForAndroid Xposed module,
 * signs them with our persistent local keystore, and installs them via Android PackageInstaller.
 */
public class VencordPatchManager {

    private static final String MODULE_ENTRY = "assets/lspatch/modules/com.juli22292.vencordforandroid.xposed.apk";
    private static final String ORIGINAL_ENTRY = "assets/lspatch/origin.apk";
    private static final String CORE_ENTRY = "assets/vencordforandroid.js";
    private static final int APK_PAGE_ALIGNMENT = 16 * 1024;
    private static final Pattern CORE_VERSION = Pattern.compile("VencordForAndroid v(\\d+\\.\\d+\\.\\d+) \\(React Native");
    private static final AtomicBoolean operationInProgress = new AtomicBoolean();

    private static final String PREFS_NAME = "VencordPatcherPrefs_v7";
    private static final String STAGED_COUNT = "staged_apk_count:";
    private static final String STAGED_DISCORD_VERSION = "staged_discord_version:";
    private static final String STAGED_CORE_VERSION = "staged_core_version:";
    private static final String LAST_RESULT = "last_result:";

    public interface PatchLogCallback {
        void onLog(String message, String level);
        void onFinished(boolean success);
    }

    private final Context context;
    private final SharedPreferences prefs;

    public VencordPatchManager(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private File getExtractedDir() {
        File dir = new File(context.getFilesDir(), "discord_extracted");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File getPatchedDir(String targetPackage) {
        File dir = new File(new File(context.getFilesDir(), "discord_patched"), targetPackage);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static boolean isSupportedTarget(String targetPackage) {
        return "com.discord".equals(targetPackage) || "com.discord.ptb".equals(targetPackage)
                || "com.discord.canary".equals(targetPackage);
    }

    private boolean beginOperation(String targetPackage, PatchLogCallback callback) {
        if (!isSupportedTarget(targetPackage)) {
            callback.onLog("Unbekanntes Discord-Paket.", "err");
            callback.onFinished(false);
            return false;
        }
        if (!operationInProgress.compareAndSet(false, true)) {
            callback.onLog("Eine Installation oder Deinstallation läuft bereits.", "warn");
            callback.onFinished(false);
            return false;
        }
        return true;
    }

    public void finishOperation() {
        operationInProgress.set(false);
    }

    public void clearPreparedInstall(String targetPackage) {
        prefs.edit().remove(STAGED_COUNT + targetPackage)
                .remove(STAGED_DISCORD_VERSION + targetPackage)
                .remove(STAGED_CORE_VERSION + targetPackage)
                .apply();
        cleanDir(getPatchedDir(targetPackage));
    }

    public void saveInstallResult(String targetPackage, String message) {
        prefs.edit().putString(LAST_RESULT + targetPackage, message).apply();
    }

    private File[] listPatchedApks(String targetPackage) throws IOException {
        File[] files = getPatchedDir(targetPackage).listFiles((dir, name) -> name.endsWith(".apk"));
        if (files == null || files.length == 0) throw new IOException("Die vorbereiteten APKs fehlen.");
        return files;
    }

    public boolean hasSigningConflict(String targetPackage) {
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo installed = pm.getPackageInfo(targetPackage, PackageManager.GET_SIGNING_CERTIFICATES);
            if (installed.getLongVersionCode() != prefs.getLong(STAGED_DISCORD_VERSION + targetPackage, -1)) return false;
            for (File file : listPatchedApks(targetPackage)) {
                if (!containsModule(file)) continue;
                PackageInfo staged = pm.getPackageArchiveInfo(file.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
                if (staged == null || !targetPackage.equals(staged.packageName)) return false;
                SigningInfo currentSigners = installed.signingInfo;
                SigningInfo newSigners = staged.signingInfo;
                if (currentSigners == null || newSigners == null) return false;
                HashSet<Signature> current = new HashSet<>(Arrays.asList(currentSigners.getApkContentsSigners()));
                HashSet<Signature> replacement = new HashSet<>(Arrays.asList(newSigners.getApkContentsSigners()));
                return !current.isEmpty() && !replacement.isEmpty() && !current.equals(replacement);
            }
        } catch (IOException | PackageManager.NameNotFoundException ignored) {
        }
        return false;
    }

    public void resumePendingPatchedInstall(String targetPackage) throws Exception {
        File[] apks = listPatchedApks(targetPackage);
        File keystore = new File(context.getFilesDir(), "ks.keystore");
        verifyPreparedApks(targetPackage, apks, prefs.getInt(STAGED_COUNT + targetPackage, 0),
                prefs.getLong(STAGED_DISCORD_VERSION + targetPackage, -1),
                prefs.getString(STAGED_CORE_VERSION + targetPackage, null),
                SignerHelper.loadApkSigner(keystore));
        SessionInstaller.installApks(context, targetPackage, Arrays.asList(apks), false);
    }

    public String verifyInstalledPatch(String targetPackage) throws Exception {
        String expectedCore = prefs.getString(STAGED_CORE_VERSION + targetPackage, null);
        long expectedDiscordVersion = prefs.getLong(STAGED_DISCORD_VERSION + targetPackage, -1);
        int expectedApkCount = prefs.getInt(STAGED_COUNT + targetPackage, 0);
        PackageInfo installed = context.getPackageManager().getPackageInfo(targetPackage, 0);
        ApplicationInfo appInfo = installed.applicationInfo;
        if (appInfo == null || appInfo.publicSourceDir == null
                || installed.getLongVersionCode() != expectedDiscordVersion) {
            throw new IOException("Die vorbereitete Discord-Version wurde nicht gefunden.");
        }
        int splitCount = appInfo.splitPublicSourceDirs == null ? 0 : appInfo.splitPublicSourceDirs.length;
        if (1 + splitCount != expectedApkCount) throw new IOException("Die installierten Discord-Splits sind unvollständig.");

        File installedBase = new File(appInfo.publicSourceDir);
        if (expectedCore == null || !expectedCore.equals(readPackagedCoreVersion(installedBase))) {
            throw new IOException("Im installierten Discord-Paket wurde die erwartete Core-Version nicht gefunden.");
        }
        for (File staged : listPatchedApks(targetPackage)) {
            if (!containsModule(staged)) continue;
            if (MessageDigest.isEqual(hashPackagedModule(staged), hashPackagedModule(installedBase))) return expectedCore;
            break;
        }
        throw new IOException("Das installierte Vencord-Modul unterscheidet sich vom vorbereiteten Modul.");
    }

    public void retryPendingPatchedInstall(String targetPackage, PatchLogCallback callback) {
        if (!beginOperation(targetPackage, callback)) return;
        new Thread(() -> {
            boolean submitted = false;
            try {
                if (!hasPreparedInstall(targetPackage)) throw new IOException("Es sind keine vorbereiteten APKs vorhanden.");
                if (isInstalled(targetPackage)) throw new IOException("Dieses Discord-Paket ist bereits installiert.");
                resumePendingPatchedInstall(targetPackage);
                submitted = true;
            } catch (Exception e) {
                callback.onLog("Wiederaufnahme fehlgeschlagen: " + e.getMessage(), "err");
            } finally {
                if (!submitted) finishOperation();
                callback.onFinished(submitted);
            }
        }, "discord-retry-install").start();
    }

    private boolean hasPreparedInstall(String targetPackage) {
        int count = prefs.getInt(STAGED_COUNT + targetPackage, 0);
        if (count < 1) return false;
        try {
            return listPatchedApks(targetPackage).length == count;
        } catch (IOException ignored) {
            return false;
        }
    }

    private boolean isInstalled(String targetPackage) {
        try {
            context.getPackageManager().getPackageInfo(targetPackage, 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    public JSONObject getSystemStatus() {
        JSONObject root = new JSONObject();
        try {
            root.put("installerVersion", BuildConfig.VERSION_NAME);
            root.put("embeddedCoreVersion", BuildConfig.CORE_VERSION);
            root.put("operationInProgress", operationInProgress.get());
            root.put("pendingConfirmation", InstallService.hasPendingConfirmation());
            root.put("canRequestPackageInstalls", context.getPackageManager().canRequestPackageInstalls());

            JSONArray targets = new JSONArray();
            targets.put(inspectDiscordPackage("com.discord", "Discord (Offizielle App)"));
            targets.put(inspectDiscordPackage("com.discord.ptb", "Discord PTB"));
            targets.put(inspectDiscordPackage("com.discord.canary", "Discord Canary"));
            root.put("targets", targets);
        } catch (Exception ignored) {
        }
        return root;
    }

    private JSONObject inspectDiscordPackage(String packageName, String label) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("packageName", packageName);
            obj.put("label", label);
            obj.put("lastResult", prefs.getString(LAST_RESULT + packageName, null));
            PackageManager pm = context.getPackageManager();
            try {
                PackageInfo info = pm.getPackageInfo(packageName, 0);
                ApplicationInfo appInfo = info.applicationInfo;
                int splitCount = (appInfo != null && appInfo.splitPublicSourceDirs != null)
                        ? appInfo.splitPublicSourceDirs.length : 0;
                boolean hasModule = false;
                String coreVersion = null;
                if (appInfo != null && appInfo.publicSourceDir != null) {
                    try {
                        File base = new File(appInfo.publicSourceDir);
                        hasModule = containsModule(base);
                        if (hasModule) coreVersion = readPackagedCoreVersion(base);
                    } catch (IOException ignored) {
                    }
                }
                obj.put("detected", true);
                obj.put("actuallyPatched", hasModule);
                if (coreVersion != null) obj.put("patchedVersion", coreVersion);
                obj.put("versionName", info.versionName != null ? info.versionName : "Installiert");
                obj.put("apkCount", 1 + splitCount);
            } catch (PackageManager.NameNotFoundException e) {
                obj.put("detected", false);
                obj.put("pendingInstall", hasPreparedInstall(packageName));
                obj.put("versionName", "Nicht installiert");
                obj.put("apkCount", 0);
            }
        } catch (Exception ignored) {
        }
        return obj;
    }

    /**
     * Runs the full real LSPatch pipeline directly on the user's currently installed official Discord APKs.
     */
    public void patchAndInstallAsync(final String targetPackage, final PatchLogCallback callback) {
        if (!beginOperation(targetPackage, callback)) return;
        new Thread(() -> {
            boolean submitted = false;
            try {
                callback.onLog("[1/5] Suche installierte offizielle Discord-App (" + targetPackage + ")...", "info");

                PackageManager pm = context.getPackageManager();
                PackageInfo installed;
                try {
                    installed = pm.getPackageInfo(targetPackage, 0);
                } catch (PackageManager.NameNotFoundException e) {
                    callback.onLog("Fehler: " + targetPackage + " ist auf diesem Handy nicht installiert! Bitte installiere zuerst die normale Discord-App aus dem Play Store.", "err");
                    return;
                }
                ApplicationInfo appInfo = installed.applicationInfo;
                if (appInfo == null || appInfo.publicSourceDir == null) {
                    throw new IOException("Die Discord-Basis-APK fehlt.");
                }

                // Step 1: Extract base.apk + all split APKs of currently installed Discord
                File extractedDir = getExtractedDir();
                clearPreparedInstall(targetPackage);
                File patchedDir = getPatchedDir(targetPackage);
                cleanDir(extractedDir);

                List<File> splitApks = new ArrayList<>();
                File baseDst = new File(extractedDir, "base.apk");
                copyBaseApk(new File(appInfo.publicSourceDir), baseDst);
                if (appInfo.splitPublicSourceDirs != null) {
                    for (String splitPath : appInfo.splitPublicSourceDirs) {
                        File splitSrc = new File(splitPath);
                        File splitDst = new File(extractedDir, splitSrc.getName());
                        copyFile(splitSrc, splitDst);
                        splitApks.add(splitDst);
                    }
                }
                callback.onLog("[2/5] " + (1 + splitApks.size()) + " APK-Datei(en) deiner installierten Discord-App extrahiert.", "ok");

                // Step 2: Prepare embedded VencordForAndroid Xposed Module APK
                File moduleApk = new File(context.getFilesDir(), "vencord_xposed_module.apk");
                try (InputStream is = context.getAssets().open("vencord_xposed_module.apk");
                     FileOutputStream fos = new FileOutputStream(moduleApk)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        fos.write(buf, 0, n);
                    }
                }

                // Step 3: Prepare local signing keystore
                File keystoreFile = SignerHelper.getOrCreateKeystore(context);
                ApkSigner.SignerConfig signer = SignerHelper.loadApkSigner(keystoreFile);
                callback.onLog("[3/5] Patche " + targetPackage + " mit VencordForAndroid v" + BuildConfig.CORE_VERSION + " …", "info");

                // Step 4: Run real LSPatch binary patcher on-device
                List<String> lspArgs = new ArrayList<>();
                lspArgs.add(baseDst.getAbsolutePath());
                lspArgs.add("-o");
                lspArgs.add(patchedDir.getAbsolutePath());
                lspArgs.add("-l");
                lspArgs.add("0");
                lspArgs.add("-v");
                lspArgs.add("-m");
                lspArgs.add(moduleApk.getAbsolutePath());
                lspArgs.add("-k");
                lspArgs.add(keystoreFile.getAbsolutePath());
                lspArgs.add(SignerHelper.KEYSTORE_PASSWORD);
                lspArgs.add(SignerHelper.KEY_ALIAS);
                lspArgs.add(SignerHelper.KEYSTORE_PASSWORD);

                Logger lspLogger = new Logger() {
                    @Override
                    public void d(String msg) {
                        // Keep debug quiet unless needed
                    }

                    @Override
                    public void i(String msg) {
                        callback.onLog("[LSPatch] " + msg, "info");
                    }

                    @Override
                    public void e(String msg) {
                        callback.onLog("[LSPatch] " + msg, "err");
                    }
                };

                configurePatchedApkAlignment();
                new ApkPatcher(lspLogger, new LSPatch(lspArgs.toArray(new String[0])).toSpec()).patch();

                if (!splitApks.isEmpty()) {
                    for (File split : splitApks) {
                        new ApkSigner.Builder(Collections.singletonList(signer))
                                .setInputApk(split)
                                .setOutputApk(new File(patchedDir, split.getName()))
                                .setMinSdkVersion(28)
                                .setV4SigningEnabled(false)
                                .build()
                                .sign();
                    }
                }
                File[] outApks = listPatchedApks(targetPackage);
                long discordVersion = installed.getLongVersionCode();
                File patchedBase = verifyPreparedApks(targetPackage, outApks, 1 + splitApks.size(),
                        discordVersion, BuildConfig.CORE_VERSION, signer);
                verifyEmbeddedModule(patchedBase, moduleApk);
                if (!prefs.edit().putInt(STAGED_COUNT + targetPackage, outApks.length)
                        .putLong(STAGED_DISCORD_VERSION + targetPackage, discordVersion)
                        .putString(STAGED_CORE_VERSION + targetPackage, BuildConfig.CORE_VERSION)
                        .commit()) {
                    throw new IOException("Die vorbereitete Installation konnte nicht gespeichert werden.");
                }
                callback.onLog("[4/5] Basis, " + splitApks.size() + " Split(s), Signaturen und Modul geprüft.", "ok");

                // Step 5: Install patched official Discord APKs via Android PackageInstaller
                callback.onLog("[5/5] Starte Android-Installation für deine gepatchte Discord-App (" + targetPackage + ")...", "ok");
                SessionInstaller.installApks(context, targetPackage, Arrays.asList(outApks), true);
                submitted = true;
            } catch (Throwable t) {
                callback.onLog("Patch-Fehler: " + t.getClass().getSimpleName() + ": " + t.getMessage(), "err");
            } finally {
                cleanDir(getExtractedDir());
                if (!submitted) {
                    if (!hasPreparedInstall(targetPackage)) clearPreparedInstall(targetPackage);
                    finishOperation();
                }
                callback.onFinished(submitted);
            }
        }).start();
    }

    public void uninstallPatchedDiscord(String targetPackage, PatchLogCallback callback) {
        if (!beginOperation(targetPackage, callback)) return;
        boolean submitted = false;
        try {
            ApplicationInfo app = context.getPackageManager().getApplicationInfo(targetPackage, 0);
            if (app.publicSourceDir == null || !containsModule(new File(app.publicSourceDir))) {
                throw new IOException("Diese Discord-Installation enthält kein VencordForAndroid-Modul.");
            }
            SessionInstaller.uninstallPackage(context, targetPackage, false);
            submitted = true;
        } catch (Exception e) {
            callback.onLog("Deinstallation konnte nicht gestartet werden: " + e.getMessage(), "err");
        } finally {
            if (!submitted) finishOperation();
            callback.onFinished(submitted);
        }
    }

    private boolean containsModule(File apk) throws IOException {
        try (ZipFile archive = new ZipFile(apk)) {
            return archive.getEntry(MODULE_ENTRY) != null;
        }
    }

    private static void configurePatchedApkAlignment() throws ReflectiveOperationException {
        // LSPatch 1.2's pinned APK writer defaults to 4 KB even though its ELF files support 16 KB.
        // Align the nested archive too, since its stored native libraries are linked into the outer APK.
        Field optionsField = ApkPatcher.class.getDeclaredField("Z_FILE_OPTIONS");
        optionsField.setAccessible(true);
        ZFileOptions options = (ZFileOptions) optionsField.get(null);
        options.setAlignmentRule(AlignmentRules.compose(
                AlignmentRules.constantForSuffix(".so", APK_PAGE_ALIGNMENT),
                AlignmentRules.constantForSuffix(ORIGINAL_ENTRY, APK_PAGE_ALIGNMENT)));
    }

    private File verifyPreparedApks(String targetPackage, File[] apks, int expectedCount,
                                   long expectedDiscordVersion, String expectedCore,
                                   ApkSigner.SignerConfig signer) throws Exception {
        if (apks.length != expectedCount || expectedCount < 1 || expectedCore == null) {
            throw new IOException("Der vorbereitete APK-Satz ist unvollständig.");
        }
        File base = null;
        for (File apk : apks) {
            ApkVerifier.Result result = new ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(28).build().verify();
            if (!result.isVerified() || !result.getSignerCertificates().equals(signer.getCertificates())) {
                throw new IOException("Die Signaturprüfung ist fehlgeschlagen: " + apk.getName());
            }
            if (containsModule(apk)) {
                if (base != null) throw new IOException("Der APK-Satz enthält mehrere Basis-APKs.");
                base = apk;
            }
        }
        if (base == null) throw new IOException("Das Modul fehlt in der gepatchten Basis-APK.");
        PackageInfo archive = context.getPackageManager().getPackageArchiveInfo(base.getAbsolutePath(), 0);
        if (archive == null || !targetPackage.equals(archive.packageName)
                || archive.getLongVersionCode() != expectedDiscordVersion) {
            throw new IOException("Paketname oder Discord-Version der vorbereiteten Basis-APK stimmt nicht.");
        }
        if (!expectedCore.equals(readPackagedCoreVersion(base))) {
            throw new IOException("Die Core-Version im vorbereiteten Discord-Paket stimmt nicht.");
        }
        return base;
    }

    private void verifyEmbeddedModule(File patchedBase, File embeddedModule) throws Exception {
        try (InputStream bundled = new FileInputStream(embeddedModule)) {
            if (!MessageDigest.isEqual(hashStream(bundled), hashPackagedModule(patchedBase))) {
                throw new IOException("Das gepatchte Modul unterscheidet sich vom Modul im Installer.");
            }
        }
    }

    private byte[] hashPackagedModule(File base) throws Exception {
        try (ZipFile archive = new ZipFile(base)) {
            ZipEntry entry = archive.getEntry(MODULE_ENTRY);
            if (entry == null) throw new IOException("Das Vencord-Modul fehlt in der Discord-Basis-APK.");
            try (InputStream module = archive.getInputStream(entry)) {
                return hashStream(module);
            }
        }
    }

    private byte[] hashStream(InputStream stream) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream hashing = new DigestInputStream(stream, digest)) {
            byte[] buffer = new byte[16384];
            while (hashing.read(buffer) != -1) {
                // DigestInputStream hashes bytes as they are read.
            }
        }
        return digest.digest();
    }

    private String readPackagedCoreVersion(File base) throws IOException {
        try (ZipFile archive = new ZipFile(base)) {
            ZipEntry embedded = archive.getEntry(MODULE_ENTRY);
            if (embedded == null) return null;
            try (ZipInputStream module = new ZipInputStream(archive.getInputStream(embedded))) {
                for (ZipEntry file; (file = module.getNextEntry()) != null; ) {
                    if (!CORE_ENTRY.equals(file.getName())) continue;
                    byte[] prefix = new byte[8192];
                    int offset = 0;
                    while (offset < prefix.length) {
                        int count = module.read(prefix, offset, prefix.length - offset);
                        if (count == -1) break;
                        offset += count;
                    }
                    Matcher match = CORE_VERSION.matcher(new String(prefix, 0, offset, StandardCharsets.UTF_8));
                    return match.find() ? match.group(1) : null;
                }
            }
        }
        return null;
    }

    private void copyBaseApk(File source, File destination) throws Exception {
        try (ZipFile archive = new ZipFile(source)) {
            ZipEntry original = archive.getEntry(ORIGINAL_ENTRY);
            if (archive.getEntry(MODULE_ENTRY) != null && original != null) {
                try (InputStream in = archive.getInputStream(original);
                     FileOutputStream out = new FileOutputStream(destination)) {
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                }
                return;
            }
            if (archive.getEntry("assets/lspatch/config.json") != null) {
                throw new IOException("Die Basis-APK wurde bereits gepatcht. Für die Reparatur wird die originale APK benötigt.");
            }
        }
        copyFile(source, destination);
    }

    private void cleanDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) cleanDir(f);
                f.delete();
            }
        }
    }

    private void copyFile(File src, File dst) throws Exception {
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
        }
    }
}
