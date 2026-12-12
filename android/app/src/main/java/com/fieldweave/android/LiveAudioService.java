package com.fieldweave.android;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.fieldweave.android.dsp.SpatialDsp;
import com.fieldweave.android.playback.PlaybackMonitor;
import com.fieldweave.android.playback.PlayerLink;

import java.io.IOException;

/** Single-use, audio-only projection. No virtual display, microphone source or recording file. */
@TargetApi(29)
public final class LiveAudioService extends Service {
    private static final String CHANNEL = "playback-monitor";
    private static final String STOP = "com.fieldweave.android.STOP_MONITOR";
    private static final String CONSENT = "projection-result";
    private static final String TAG = "FieldWeaveLive";

    // Activity and service share the main looper. Only the session survives activity recreation.
    private static Session active;
    private Session session;
    private MediaProjection projection;
    private boolean registered;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() { finishSession(0); }
    };
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                finishSession(R.string.live_route_lost);
            }
        }
    };

    static PlaybackMonitor current() {
        return active == null ? null : active.monitor;
    }

    static void start(Context context, Intent consent, int deviceId, PlayerLink link, SpatialDsp.Settings settings) {
        if (active != null) return;
        context.startForegroundService(new Intent(context, LiveAudioService.class).putExtra(CONSENT, consent));
        active = new Session(deviceId, link, settings);
    }

    static void tune(SpatialDsp.Settings settings) {
        if (active != null) active.update(settings);
    }

    static void stop(Context context) {
        if (active == null) return;
        active.close();
        active = null;
        context.stopService(new Intent(context, LiveAudioService.class));
    }

    private static final class Session {
        final PlaybackMonitor monitor;
        private final HandlerThread thread = new HandlerThread("FieldWeave Live FIR");
        private final Handler compiler;
        private volatile SpatialDsp.Settings settings;
        private Runnable compile;
        private boolean closed;

        Session(int deviceId, PlayerLink link, SpatialDsp.Settings settings) {
            monitor = new PlaybackMonitor(deviceId, link);
            this.settings = settings;
            thread.start();
            compiler = new Handler(thread.getLooper());
        }

        void update(SpatialDsp.Settings next) {
            settings = next;
            monitor.pending = true;
            if (compile != null) {
                compiler.removeCallbacks(compile);
                compiler.postDelayed(compile, 90);
            }
        }

        void close() {
            closed = true;
            monitor.stop();
            compiler.removeCallbacksAndMessages(null);
            thread.quitSafely();
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction()) || active == null) {
            finishSession(0);
            return START_NOT_STICKY;
        }
        if (session != null) return START_NOT_STICKY;
        session = active;
        try {
            startForeground(42, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            Intent result = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(CONSENT, Intent.class)
                    : intent.getParcelableExtra(CONSENT);
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(Activity.RESULT_OK, result);
            if (projection == null) throw new SecurityException("Missing projection grant");
            projection.registerCallback(callback, main);
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED);
            else registerReceiver(noisy, filter);
            registered = true;
            startCompiler(session);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Cannot start audio projection", failure);
            finishSession(R.string.live_error);
        }
        return START_NOT_STICKY;
    }

    private void startCompiler(Session owner) {
        owner.compile = new Runnable() {
            private SpatialDsp dsp;

            @Override public void run() {
                SpatialDsp.Settings request = owner.settings;
                try {
                    if (dsp == null) dsp = new SpatialDsp(getAssets());
                    SpatialDsp.Kernel kernel = dsp.compile(request, PlaybackMonitor.RATE);
                    main.post(() -> {
                        if (owner.closed || owner.settings != request) return;
                        boolean first = owner.monitor.kernel == null;
                        owner.monitor.kernel = kernel;
                        owner.monitor.pending = false;
                        if (first) {
                            MediaProjection grant = projection;
                            new Thread(() -> monitor(owner, grant), "FieldWeave Live Audio").start();
                        }
                    });
                } catch (IOException | RuntimeException failure) {
                    Log.w(TAG, "Cannot compile FIR", failure);
                    main.post(() -> {
                        if (!owner.closed && owner.settings == request) finishSession(R.string.live_error);
                    });
                }
            }
        };
        owner.compiler.post(owner.compile);
    }

    private void monitor(Session owner, MediaProjection grant) {
        try {
            owner.monitor.run(getApplicationContext(), grant);
        } catch (IOException | RuntimeException failure) {
            main.post(() -> {
                if (owner.closed) return;
                Log.w(TAG, "Playback monitoring stopped", failure);
                finishSession(failure instanceof PlaybackMonitor.RouteLost
                        ? R.string.live_route_lost : owner.monitor.link == null ? R.string.live_error : R.string.link_failed);
            });
        }
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, getString(R.string.live_title), NotificationManager.IMPORTANCE_LOW));
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), flags);
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, LiveAudioService.class).setAction(STOP), flags);
        boolean linked = session.monitor.link != null;
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(linked ? R.string.link_title : R.string.live_title))
                .setContentText(getString(linked ? R.string.link_notification : R.string.live_notification))
                .setSmallIcon(R.drawable.ic_monitor).setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(open).addAction(new Notification.Action.Builder(
                        null, getString(R.string.live_stop), stop).build());
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }

    private void finishSession(int message) {
        if (session != null && !session.closed) {
            session.close();
            if (active == session) active = null;
            if (message != 0) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (registered) unregisterReceiver(noisy);
        if (session != null && !session.closed) session.close();
        if (active == session) active = null;
        if (projection != null) {
            projection.unregisterCallback(callback);
            projection.stop();
        }
        super.onDestroy();
    }
}
