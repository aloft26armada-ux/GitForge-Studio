package com.termux.app.apkbuilder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.termux.R;

/**
 * Persistent Foreground Build Worker Service that keeps resource downloads,
 * global cache provisioning, and Gradle APK/AAB compilations alive when the
 * user switches apps, turns off the screen, or closes/swipes the UI activity.
 */
public final class ApkBuildForegroundService extends Service {

    private static final String CHANNEL_ONGOING_ID = "termux_apk_builder_channel";
    private static final String CHANNEL_DONE_ID = "termux_apk_builder_done_channel";
    private static final int NOTIFICATION_ID = 49182;
    private static final int DONE_NOTIFICATION_ID = 49183;
    private static final long WAKELOCK_TIMEOUT_MS = 2L * 60L * 60L * 1000L; // 2 hours safety cap

    private static final String ACTION_START = "com.termux.apkbuilder.ACTION_START";
    private static final String ACTION_CANCEL_BUILD = "com.termux.apkbuilder.ACTION_CANCEL_BUILD";
    private static final String ACTION_START_PROOT_X11 = "com.termux.apkbuilder.ACTION_START_PROOT_X11";
    private static final String ACTION_STOP_PROOT_X11 = "com.termux.apkbuilder.ACTION_STOP_PROOT_X11";
    private static final String EXTRA_JOB_ID = "job_id";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_DETAIL = "detail";
    private static final String EXTRA_PROGRESS = "progress";

    private static volatile ApkBuildForegroundService sInstance;
    private static volatile boolean sServiceRunning = false;
    private static volatile boolean sWakeLockHeld = false;
    private static volatile boolean sProotX11Active = false;
    private static volatile String sProotX11Label = "";
    private static volatile String sCurrentJobId = "";
    private static volatile String sCurrentTitle = "GitForge Studio";
    private static volatile String sCurrentDetail = "Preparing background build...";
    private static volatile int sCurrentProgress = 0;

    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;
    @SuppressWarnings("FieldCanBeLocal")
    private ApkBuildOrchestrator mHeldOrchestrator;
    @SuppressWarnings("FieldCanBeLocal")
    private ApkBuilderLocalServer mHeldServer;

    public static boolean isRunning() {
        return sServiceRunning;
    }

    public static boolean isWakeLockHeld() {
        return sWakeLockHeld;
    }

    public static boolean isProotX11KeepAliveActive() {
        return sProotX11Active && sServiceRunning;
    }

    /**
     * Promotes the app process & Termux UID into a foreground service with CPU WakeLock
     * while an embedded Termux:X11 / PRoot desktop session is active, mitigating Android 12-15
     * Phantom Process Killer and LMK terminations when switching apps or activities.
     */
    public static void startProotX11KeepAlive(@NonNull Context ctx, @NonNull String label) {
        sProotX11Active = true;
        sProotX11Label = label.trim().isEmpty() ? "PRoot X11 Desktop" : label.trim();
        try {
            Context appCtx = ctx.getApplicationContext();
            ensureNotificationChannels(appCtx);
            ApkBuildForegroundService inst = sInstance;
            if (inst != null && sServiceRunning) {
                inst.acquireBuildLocks();
                if (!ApkBuildOrchestrator.getInstance(appCtx).hasActiveBuilds()) {
                    inst.updateProotX11Notification(sProotX11Label);
                }
                return;
            }
            Intent i = new Intent(appCtx, ApkBuildForegroundService.class);
            i.setAction(ACTION_START_PROOT_X11);
            i.putExtra(EXTRA_TITLE, sProotX11Label);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(i);
            } else {
                appCtx.startService(i);
            }
        } catch (Exception ignored) {
        }
    }

    public static void stopProotX11KeepAlive(@NonNull Context ctx) {
        sProotX11Active = false;
        sProotX11Label = "";
        try {
            Context appCtx = ctx.getApplicationContext();
            boolean activeBuilds = false;
            try {
                activeBuilds = ApkBuildOrchestrator.getInstance(appCtx).hasActiveBuilds();
            } catch (Exception ignored) {
            }
            ApkBuildForegroundService inst = sInstance;
            if (inst != null) {
                if (activeBuilds) {
                    inst.updateOngoingNotification(sCurrentJobId, sCurrentTitle, sCurrentDetail, sCurrentProgress);
                } else {
                    inst.finishAndStopService();
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Called when ApkBuilderActivity pauses/stops: if any build is active, guarantees
     * the foreground service and CPU/Wi-Fi WakeLocks are running so Android does not
     * freeze or pause background compilation.
     */
    public static void ensureRunningIfActiveBuilds(@NonNull Context ctx) {
        try {
            Context appCtx = ctx.getApplicationContext();
            ApkBuildOrchestrator orch = ApkBuildOrchestrator.getInstance(appCtx);
            if (!orch.hasActiveBuilds()) return;
            ApkBuildForegroundService inst = sInstance;
            if (inst != null && sServiceRunning) {
                inst.acquireBuildLocks();
                inst.updateOngoingNotification(sCurrentJobId, sCurrentTitle, sCurrentDetail, sCurrentProgress);
                return;
            }
            java.util.List<org.json.JSONObject> snaps = orch.getActiveBuildSnapshots();
            String jobId = !snaps.isEmpty() ? snaps.get(0).optString("build_job_id", sCurrentJobId) : sCurrentJobId;
            String projName = !snaps.isEmpty() ? snaps.get(0).optString("project_name", "Android Project") : "Android Project";
            notifyBuildStarted(appCtx, jobId, projName);
        } catch (Exception ignored) {
        }
    }

    public static void notifyBuildStarted(@NonNull Context ctx, @NonNull String jobId, @NonNull String projectName) {
        sCurrentJobId = jobId;
        sCurrentTitle = "Building " + projectName;
        sCurrentDetail = "Running in background — analyzing requirements...";
        sCurrentProgress = 5;
        try {
            Context appCtx = ctx.getApplicationContext();
            ensureNotificationChannels(appCtx);
            ApkBuildForegroundService inst = sInstance;
            if (inst != null && sServiceRunning) {
                inst.acquireBuildLocks();
                inst.updateOngoingNotification(sCurrentJobId, sCurrentTitle, sCurrentDetail, sCurrentProgress);
                return;
            }
            Intent i = new Intent(appCtx, ApkBuildForegroundService.class);
            i.setAction(ACTION_START);
            i.putExtra(EXTRA_JOB_ID, jobId);
            i.putExtra(EXTRA_TITLE, sCurrentTitle);
            i.putExtra(EXTRA_DETAIL, sCurrentDetail);
            i.putExtra(EXTRA_PROGRESS, sCurrentProgress);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(i);
            } else {
                appCtx.startService(i);
            }
        } catch (Exception ignored) {
        }
    }

    public static void notifyBuildProgress(@NonNull Context ctx, @NonNull String jobId, @NonNull String detail, int progress) {
        sCurrentJobId = jobId;
        sCurrentDetail = detail;
        sCurrentProgress = Math.max(0, Math.min(100, progress));
        try {
            Context appCtx = ctx.getApplicationContext();
            ApkBuildForegroundService inst = sInstance;
            if (inst != null) {
                inst.refreshWakeLockIfNeeded();
                inst.updateOngoingNotification(jobId, sCurrentTitle, sCurrentDetail, sCurrentProgress);
            } else {
                // Directly update NotificationManager without calling startService() from background
                ensureNotificationChannels(appCtx);
                NotificationManager nm = (NotificationManager) appCtx.getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTIFICATION_ID, buildOngoingNotification(appCtx, jobId, sCurrentTitle, sCurrentDetail, sCurrentProgress));
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static void notifyBuildFinished(@NonNull Context ctx, @NonNull String jobId, @NonNull String finalState) {
        notifyBuildFinished(ctx, jobId, sCurrentTitle, finalState, "");
    }

    public static void notifyBuildFinished(@NonNull Context ctx,
                                           @NonNull String jobId,
                                           @NonNull String projectName,
                                           @NonNull String finalState,
                                           @Nullable String detail) {
        try {
            Context appCtx = ctx.getApplicationContext();
            ensureNotificationChannels(appCtx);
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(NOTIFICATION_SERVICE);

            boolean succeeded = "SUCCESS".equalsIgnoreCase(finalState);
            boolean cancelled = "CANCELLED".equalsIgnoreCase(finalState);
            String title = succeeded
                ? ("APK Ready: " + projectName)
                : (cancelled ? ("Build Cancelled: " + projectName) : ("Build Failed: " + projectName));
            String msg = (detail != null && !detail.trim().isEmpty())
                ? detail.trim()
                : (succeeded ? "Tap to open Build Center & install." : ("Final status: " + finalState));
            String targetView = "build";

            if (nm != null) {
                nm.notify(DONE_NOTIFICATION_ID, buildCompletionNotification(appCtx, title, msg, targetView));
            }

            boolean moreActive = false;
            try {
                moreActive = ApkBuildOrchestrator.getInstance(appCtx).hasActiveBuilds();
            } catch (Exception ignored) {
            }

            ApkBuildForegroundService inst = sInstance;
            if (inst != null) {
                if (moreActive) {
                    inst.updateOngoingNotification(sCurrentJobId, sCurrentTitle, "Continuing next queued build...", 15);
                } else if (sProotX11Active) {
                    inst.updateProotX11Notification(sProotX11Label);
                } else {
                    inst.finishAndStopService();
                }
            } else if (!moreActive && !sProotX11Active && nm != null) {
                nm.cancel(NOTIFICATION_ID);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        ensureNotificationChannels(this);
        try {
            mHeldOrchestrator = ApkBuildOrchestrator.getInstance(this);
            mHeldServer = ApkBuilderLocalServer.getInstance(this);
            mHeldServer.ensureStarted();
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        sInstance = this;
        String action = intent != null ? intent.getAction() : null;

        if (ACTION_START_PROOT_X11.equals(action)) {
            sProotX11Active = true;
            String lbl = intent.getStringExtra(EXTRA_TITLE);
            if (lbl != null && !lbl.trim().isEmpty()) sProotX11Label = lbl.trim();
            acquireBuildLocks();
            sServiceRunning = true;
            boolean activeBuilds = false;
            try {
                activeBuilds = ApkBuildOrchestrator.getInstance(this).hasActiveBuilds();
            } catch (Exception ignored) {
            }
            Notification ongoing = activeBuilds
                ? buildOngoingNotification(this, sCurrentJobId, sCurrentTitle, sCurrentDetail, sCurrentProgress)
                : buildProotX11Notification(this, sProotX11Label);
            startForegroundCompat(ongoing);
            return START_STICKY;
        }

        if (ACTION_STOP_PROOT_X11.equals(action)) {
            sProotX11Active = false;
            sProotX11Label = "";
            try {
                new ProotDistroManager(this).startStopDaemonsAsync();
            } catch (Exception ignored) {
            }
            boolean activeBuilds = false;
            try {
                activeBuilds = ApkBuildOrchestrator.getInstance(this).hasActiveBuilds();
            } catch (Exception ignored) {
            }
            if (!activeBuilds) {
                finishAndStopService();
                return START_NOT_STICKY;
            }
            updateOngoingNotification(sCurrentJobId, sCurrentTitle, sCurrentDetail, sCurrentProgress);
            return START_STICKY;
        }

        if (ACTION_CANCEL_BUILD.equals(action)) {
            String jobId = intent.getStringExtra(EXTRA_JOB_ID);
            if (jobId != null && !jobId.isEmpty()) {
                try {
                    ApkBuildOrchestrator.getInstance(this).cancelBuild(jobId);
                } catch (Exception ignored) {
                }
            }
            if (!ApkBuildOrchestrator.getInstance(this).hasActiveBuilds()) {
                if (sProotX11Active) {
                    updateProotX11Notification(sProotX11Label);
                    return START_STICKY;
                }
                finishAndStopService();
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }

        if (intent != null) {
            String jobId = intent.getStringExtra(EXTRA_JOB_ID);
            String title = intent.getStringExtra(EXTRA_TITLE);
            String detail = intent.getStringExtra(EXTRA_DETAIL);
            int progress = intent.getIntExtra(EXTRA_PROGRESS, sCurrentProgress);
            if (jobId != null && !jobId.isEmpty()) sCurrentJobId = jobId;
            if (title != null && !title.isEmpty()) sCurrentTitle = title;
            if (detail != null && !detail.isEmpty()) sCurrentDetail = detail;
            sCurrentProgress = Math.max(0, Math.min(100, progress));
        }

        acquireBuildLocks();
        sServiceRunning = true;
        Notification ongoing = buildOngoingNotification(this, sCurrentJobId, sCurrentTitle, sCurrentDetail, sCurrentProgress);
        startForegroundCompat(ongoing);
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        // Keep foreground build worker alive even when the user swipes the app from Recents.
        boolean hasActive = false;
        try {
            hasActive = ApkBuildOrchestrator.getInstance(this).hasActiveBuilds();
        } catch (Exception ignored) {
        }
        if (hasActive) {
            acquireBuildLocks();
            String bgDetail = sCurrentDetail.contains("(background)")
                ? sCurrentDetail
                : (sCurrentDetail + " (background)");
            Notification n = buildOngoingNotification(this, sCurrentJobId, sCurrentTitle, bgDetail, sCurrentProgress);
            startForegroundCompat(n);
        } else if (sProotX11Active) {
            acquireBuildLocks();
            startForegroundCompat(buildProotX11Notification(this, sProotX11Label));
        } else {
            finishAndStopService();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        releaseBuildLocks();
        sServiceRunning = false;
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }

    private void startForegroundCompat(@NonNull Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                return;
            } catch (Exception ignored) {
            }
        }
        startForeground(NOTIFICATION_ID, notification);
    }

    private void updateOngoingNotification(@NonNull String jobId, @NonNull String title,
                                           @NonNull String detail, int progress) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildOngoingNotification(this, jobId, title, detail, progress));
        }
    }

    private void updateProotX11Notification(@NonNull String label) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildProotX11Notification(this, label));
        }
    }

    private void finishAndStopService() {
        releaseBuildLocks();
        sServiceRunning = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                //noinspection deprecation
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    private synchronized void acquireBuildLocks() {
        try {
            if (mWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "termux:apkbuilder-wakelock");
                    mWakeLock.setReferenceCounted(false);
                }
            }
            if (mWakeLock != null && !mWakeLock.isHeld()) {
                mWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            }
            sWakeLockHeld = mWakeLock != null && mWakeLock.isHeld();
        } catch (Exception ignored) {
            sWakeLockHeld = false;
        }
        try {
            if (mWifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    mWifiLock = wm.createWifiLock(mode, "termux:apkbuilder-wifilock");
                    mWifiLock.setReferenceCounted(false);
                }
            }
            if (mWifiLock != null && !mWifiLock.isHeld()) {
                mWifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private synchronized void refreshWakeLockIfNeeded() {
        try {
            if (mWakeLock != null && !mWakeLock.isHeld()) {
                mWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            }
            sWakeLockHeld = mWakeLock != null && mWakeLock.isHeld();
        } catch (Exception ignored) {
        }
    }

    private synchronized void releaseBuildLocks() {
        try {
            if (mWakeLock != null && mWakeLock.isHeld()) {
                mWakeLock.release();
            }
        } catch (Exception ignored) {
        } finally {
            mWakeLock = null;
            sWakeLockHeld = false;
        }
        try {
            if (mWifiLock != null && mWifiLock.isHeld()) {
                mWifiLock.release();
            }
        } catch (Exception ignored) {
        } finally {
            mWifiLock = null;
        }
    }

    private static void ensureNotificationChannels(@NonNull Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ongoing = new NotificationChannel(
                CHANNEL_ONGOING_ID, "GitForge Studio (Background Builds)", NotificationManager.IMPORTANCE_LOW);
            ongoing.setDescription("Keeps Android APK/AAB builds and cache downloads running in the background");
            ongoing.setShowBadge(false);
            nm.createNotificationChannel(ongoing);

            NotificationChannel done = new NotificationChannel(
                CHANNEL_DONE_ID, "GitForge Studio (Completed Builds)", NotificationManager.IMPORTANCE_DEFAULT);
            done.setDescription("Alerts when a background APK or AAB build finishes or fails");
            nm.createNotificationChannel(done);
        }
    }

    @NonNull
    private static Notification buildOngoingNotification(@NonNull Context ctx, @NonNull String jobId,
                                                         @NonNull String title, @NonNull String detail, int progress) {
        Intent openIntent = new Intent(ctx, ApkBuilderActivity.class);
        openIntent.putExtra(ApkBuilderActivity.EXTRA_OPEN_VIEW, "build");
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        int piFlags = Build.VERSION.SDK_INT >= 23
            ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
            : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent openPi = PendingIntent.getActivity(ctx, 101, openIntent, piFlags);

        Intent cancelIntent = new Intent(ctx, ApkBuildForegroundService.class);
        cancelIntent.setAction(ACTION_CANCEL_BUILD);
        cancelIntent.putExtra(EXTRA_JOB_ID, jobId);
        PendingIntent cancelPi = PendingIntent.getService(ctx, 102, cancelIntent, piFlags);

        int clamped = Math.max(0, Math.min(100, progress));
        return new NotificationCompat.Builder(ctx, CHANNEL_ONGOING_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(detail + " (" + clamped + "%)")
            .setStyle(new NotificationCompat.BigTextStyle().bigText(detail + " (" + clamped + "%) — continues safely in background."))
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setProgress(100, clamped, false)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel Build", cancelPi)
            .build();
    }

    @NonNull
    private static Notification buildProotX11Notification(@NonNull Context ctx, @NonNull String label) {
        int piFlags = Build.VERSION.SDK_INT >= 23
            ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
            : PendingIntent.FLAG_UPDATE_CURRENT;

        Intent x11Intent = new Intent(ctx, com.termux.x11.MainActivity.class);
        x11Intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent x11Pi = PendingIntent.getActivity(ctx, 104, x11Intent, piFlags);

        Intent stopIntent = new Intent(ctx, ApkBuildForegroundService.class);
        stopIntent.setAction(ACTION_STOP_PROOT_X11);
        PendingIntent stopPi = PendingIntent.getService(ctx, 105, stopIntent, piFlags);

        String displayLabel = label.trim().isEmpty() ? "PRoot Linux X11 Desktop" : label.trim();
        return new NotificationCompat.Builder(ctx, CHANNEL_ONGOING_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle("Linux Desktop Active: " + displayLabel)
            .setContentText("Foreground keep-alive protecting X11 & PRoot from Android LMK/Phantom Killer.")
            .setContentIntent(x11Pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(android.R.drawable.ic_menu_view, "Open X11", x11Pi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop X11", stopPi)
            .build();
    }

    @NonNull
    private static Notification buildCompletionNotification(@NonNull Context ctx, @NonNull String title,
                                                            @NonNull String detail, @NonNull String targetView) {
        Intent openIntent = new Intent(ctx, ApkBuilderActivity.class);
        openIntent.putExtra(ApkBuilderActivity.EXTRA_OPEN_VIEW, targetView);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        int piFlags = Build.VERSION.SDK_INT >= 23
            ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
            : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent openPi = PendingIntent.getActivity(ctx, 103, openIntent, piFlags);

        return new NotificationCompat.Builder(ctx, CHANNEL_DONE_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
