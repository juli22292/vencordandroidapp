package com.juli22292.vencordandroidapp;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Handler;
import android.os.IBinder;
import android.widget.Toast;

/**
 * Handles Android PackageInstaller session callbacks for installing and uninstalling patched Discord APKs.
 */
public class InstallService extends Service {
    private static volatile Intent pendingConfirmation;

    static boolean hasPendingConfirmation() {
        return pendingConfirmation != null;
    }

    static Intent getPendingConfirmation() {
        Intent intent = pendingConfirmation;
        return intent == null ? null : new Intent(intent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        String targetPackage = intent.getStringExtra("target_package");
        if (!VencordPatchManager.isSupportedTarget(targetPackage)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        VencordPatchManager pm = new VencordPatchManager(this);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @SuppressWarnings("deprecation")
            Intent confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            try {
                if (confirmIntent == null) throw new IllegalStateException("Android-Bestätigung fehlt.");
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                pendingConfirmation = new Intent(confirmIntent);
                startActivity(confirmIntent);
            } catch (RuntimeException ex) {
                if (pendingConfirmation == null) pm.finishOperation();
                showResult(pm, targetPackage, "Android-Bestätigung konnte nicht geöffnet werden."
                        + (pendingConfirmation != null ? " Öffne sie im Installer erneut." : ""));
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        pendingConfirmation = null;
        new Thread(() -> {
            boolean waitingForAndroid = false;
            try {
                if (SessionInstaller.ACTION_INSTALL.equals(action)) {
                    String conflictingPackage = intent.getStringExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME);
                    if (status == PackageInstaller.STATUS_SUCCESS) {
                        String core = pm.verifyInstalledPatch(targetPackage);
                        pm.clearPreparedInstall(targetPackage);
                        showResult(pm, targetPackage, "Discord enthält das geprüfte Vencord-Modul v" + core
                                + ". Öffne Discord und prüfe den Vencord-Abschnitt.");
                    } else if (status == PackageInstaller.STATUS_FAILURE_CONFLICT
                            && intent.getBooleanExtra("allow_replace", false)
                            && (conflictingPackage == null || targetPackage.equals(conflictingPackage))
                            && pm.hasSigningConflict(targetPackage)) {
                        showResult(pm, targetPackage, "Die App-Signatur wechselt. Beim Entfernen können lokale Discord-Daten verloren gehen.");
                        SessionInstaller.uninstallPackage(this, targetPackage, true);
                        waitingForAndroid = true;
                    } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                        showResult(pm, targetPackage, "Installation abgebrochen.");
                    } else {
                        showResult(pm, targetPackage, "Installation fehlgeschlagen (" + status + "): " + msg);
                    }
                } else if (SessionInstaller.ACTION_UNINSTALL.equals(action)) {
                    if (status == PackageInstaller.STATUS_SUCCESS && intent.getBooleanExtra("resume_install_after", false)) {
                        pm.resumePendingPatchedInstall(targetPackage);
                        waitingForAndroid = true;
                    } else if (status == PackageInstaller.STATUS_SUCCESS) {
                        pm.clearPreparedInstall(targetPackage);
                        showResult(pm, targetPackage, "Gepatchte Discord-App entfernt.");
                    } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                        showResult(pm, targetPackage, "Deinstallation abgebrochen.");
                    } else {
                        showResult(pm, targetPackage, "Deinstallation fehlgeschlagen (" + status + "): " + msg);
                    }
                }
            } catch (Exception e) {
                showResult(pm, targetPackage, "Der Vorgang konnte nicht abgeschlossen werden: " + e.getMessage());
            } finally {
                if (!waitingForAndroid) pm.finishOperation();
                stopSelf(startId);
            }
        }, "discord-package-result").start();
        return START_NOT_STICKY;
    }

    private void showResult(VencordPatchManager pm, String targetPackage, String message) {
        pm.saveInstallResult(targetPackage, message);
        new Handler(getMainLooper()).post(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
