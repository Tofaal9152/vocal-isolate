package com.vocalisolate.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class SeparationService extends Service {
    static final String ACTION_START = "com.vocalisolate.app.START";
    static final String ACTION_CANCEL = "com.vocalisolate.app.CANCEL";
    static final String EXTRA_NAME = "name";
    static final String PREFS = "vocals";
    static final String RESULT_NAME = "result_name";

    private static final String TAG = "VocalIsolate";
    private static final String CHANNEL = "conversion";
    private static final int NOTIFICATION_ID = 1;

    enum Phase { IDLE, DOWNLOADING, READING, SEPARATING, CANCELLING, READY, CANCELLED, FAILED }

    static final class State {
        final Phase phase;
        final String song;
        final int percent;
        final String error;

        State(Phase phase, String song, int percent, String error) {
            this.phase = phase;
            this.song = song;
            this.percent = percent;
            this.error = error;
        }

        boolean busy() {
            return phase == Phase.DOWNLOADING || phase == Phase.READING
                    || phase == Phase.SEPARATING || phase == Phase.CANCELLING;
        }
    }

    private static volatile State state = new State(Phase.IDLE, "", 0, "");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    private NotificationManager notifications;
    private boolean active;

    static State state() {
        return state;
    }

    static File resultFile(android.content.Context context) {
        return new File(context.getFilesDir(), "vocals.wav");
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Vocal separation",
                NotificationManager.IMPORTANCE_LOW);
        notifications.createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            cancel();
            if (!active) {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (active) {
            return START_NOT_STICKY;
        }
        if (intent == null || !ACTION_START.equals(intent.getAction()) || intent.getData() == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        Uri song = intent.getData();
        String name = intent.getStringExtra(EXTRA_NAME);
        if (name == null || name.isEmpty()) {
            name = "Selected song";
        }

        active = true;
        cancelled.set(false);
        boolean youtube = "https".equals(song.getScheme());
        state = new State(youtube ? Phase.DOWNLOADING : Phase.READING, name, 0, "");
        enterForeground(state);
        String selectedName = name;
        executor.execute(() -> convert(song, selectedName, youtube));
        return START_NOT_STICKY;
    }

    private void convert(Uri song, String selectedName, boolean youtube) {
        File pcm = new File(getCacheDir(), "conversion.pcm");
        File partial = new File(getFilesDir(), "vocals.pending");
        File downloadDirectory = null;
        PowerManager power = getSystemService(PowerManager.class);
        PowerManager.WakeLock wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                getPackageName() + ":conversion");

        State completed;
        String name = selectedName;
        boolean separating = false;
        try {
            wakeLock.acquire(6L * 60 * 60 * 1000);
            int downloadShare = youtube ? 20 : 0;
            if (youtube) {
                downloadDirectory = Files.createTempDirectory(getCacheDir().toPath(), "youtube-").toFile();
                YouTubeAudio.Download download = YouTubeAudio.download(this, song.toString(),
                        downloadDirectory, cancelled::get,
                        fraction -> progress(Phase.DOWNLOADING, selectedName, (int) (fraction * downloadShare)));
                song = Uri.fromFile(download.file);
                if (download.title != null && !download.title.trim().isEmpty()) {
                    name = download.title;
                }
            }
            String track = name;
            progress(Phase.READING, track, downloadShare);
            AudioFiles.decode(getContentResolver(), song, pcm, cancelled::get,
                    fraction -> progress(Phase.READING, track, downloadShare + (int) (fraction * 12)));
            int separationStart = downloadShare + 12;
            separating = true;
            progress(Phase.SEPARATING, track, separationStart);
            VocalSeparator.isolate(getAssets(), pcm, partial, cancelled::get,
                    fraction -> progress(Phase.SEPARATING, track,
                            separationStart + (int) (fraction * (99 - separationStart))));
            if (cancelled.get()) {
                throw new CancellationException();
            }
            Files.move(partial.toPath(), resultFile(this).toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(RESULT_NAME, name).apply();
            completed = new State(Phase.READY, name, 100, "");
        } catch (CancellationException exception) {
            completed = new State(Phase.CANCELLED, name, 0, "");
        } catch (Exception | LinkageError exception) {
            Log.e(TAG, "Vocal separation failed", exception);
            String message = !separating && exception instanceof IOException
                    ? exception.getMessage()
                    : "Vocal separation could not finish. Try a shorter song or free up some space.";
            completed = new State(Phase.FAILED, name, 0,
                    message == null || message.isEmpty() ? "Could not read this audio file." : message);
        } finally {
            clearDownload(downloadDirectory);
            pcm.delete();
            partial.delete();
            if (wakeLock.isHeld()) {
                wakeLock.release();
            }
        }

        State finished = completed;
        main.post(() -> finish(finished));
    }

    private static void clearDownload(File directory) {
        if (directory == null) {
            return;
        }
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        directory.delete();
    }

    private void enterForeground(State current) {
        Notification notification = notification(current);
        if (Build.VERSION.SDK_INT >= 35) {
            int type = current.phase == Phase.DOWNLOADING ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING;
            startForeground(NOTIFICATION_ID, notification, type);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void progress(Phase phase, String song, int percentage) {
        main.post(() -> {
            if (active && !cancelled.get()
                    && (state.phase != phase || percentage > state.percent)) {
                boolean downloadFinished = state.phase == Phase.DOWNLOADING && phase == Phase.READING;
                state = new State(phase, song, percentage, "");
                if (downloadFinished && Build.VERSION.SDK_INT >= 35) {
                    enterForeground(state);
                } else {
                    notifications.notify(NOTIFICATION_ID, notification(state));
                }
            }
        });
    }

    private void cancel() {
        if (active && cancelled.compareAndSet(false, true)) {
            state = new State(Phase.CANCELLING, state.song, state.percent, "");
            notifications.notify(NOTIFICATION_ID, notification(state));
        }
    }

    private void finish(State finished) {
        if (active) {
            active = false;
            state = finished;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        String song = state.song;
        cancelled.set(true);
        finish(new State(Phase.FAILED, song, 0, "Android ended the conversion after its time limit."));
    }

    private Notification notification(State current) {
        PendingIntent openApp = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        String detail;
        switch (current.phase) {
            case DOWNLOADING: detail = "Downloading YouTube audio"; break;
            case READING: detail = "Reading song"; break;
            case CANCELLING: detail = "Cancelling"; break;
            default: detail = "Isolating vocals";
        }
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(detail)
                .setContentText(current.song)
                .setContentIntent(openApp)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, current.percent, current.phase == Phase.DOWNLOADING && current.percent == 0);
        if (current.phase != Phase.CANCELLING) {
            PendingIntent cancel = PendingIntent.getService(this, 1,
                    new Intent(this, SeparationService.class).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(null, "Cancel", cancel).build());
        }
        return builder.build();
    }

    @Override
    public void onDestroy() {
        cancelled.set(true);
        if (active) {
            active = false;
            state = new State(Phase.CANCELLED, state.song, 0, "");
        }
        executor.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
