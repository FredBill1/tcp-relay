package dev.tcprelay.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import dev.tcprelay.core.RelayServer;

public final class RelayService extends Service {
    static final String START = "dev.tcprelay.app.START";
    static final String STOP = "dev.tcprelay.app.STOP";
    private static final String CHANNEL = "relay";
    private static final int NOTIFICATION_ID = 1;

    enum Phase { STOPPED, STARTING, LISTENING, STOPPING }

    static final class Status {
        final Phase phase;
        final String address;
        final int active;
        final long failures;
        final String error;

        Status(Phase phase, String address, int active, long failures, String error) {
            this.phase = phase;
            this.address = address;
            this.active = active;
            this.failures = failures;
            this.error = error;
        }

        static Status stopped(String error) {
            return new Status(Phase.STOPPED, null, 0, 0, error);
        }

        static Status transition(Phase phase) {
            return new Status(phase, null, 0, 0, null);
        }
    }

    // The activity and service dispatch status on the same main thread.
    private static final List<Consumer<Status>> observers = new ArrayList<>();
    private static Status status = Status.stopped(null);

    private final Handler main = new Handler(Looper.getMainLooper());
    private NotificationManager notifications;
    private Run active;

    static void observe(Consumer<Status> observer) {
        observers.add(observer);
        observer.accept(status);
    }

    static void stopObserving(Consumer<Status> observer) {
        observers.remove(observer);
    }

    private static void publish(Status update) {
        status = update;
        for (Consumer<Status> observer : new ArrayList<>(observers)) {
            observer.accept(update);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (START.equals(action)) {
            startRelay();
        } else if (active == null) {
            stopSelf();
        } else if (STOP.equals(action) && !active.cancelled) {
            publish(Status.transition(Phase.STOPPING));
            active.cancel();
        }
        return START_NOT_STICKY;
    }

    private void startRelay() {
        if (active != null) {
            return;
        }
        try {
            Notification starting = notification(getString(R.string.starting));
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, starting,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, starting);
            }
        } catch (IllegalStateException | SecurityException error) {
            publish(Status.stopped(message(error)));
            stopSelf();
            return;
        }
        active = new Run(RelaySettings.load(this));
        publish(Status.transition(Phase.STARTING));
        new Thread(active::serve, "tcp-relay-listener").start();
    }

    private Notification notification(String description) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        Intent launch = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, launch, flags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, RelayService.class).setAction(STOP), flags);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_forward)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(description)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_forward),
                        getString(R.string.stop), stop).build())
                .build();
    }

    private void complete(Run run, String error) {
        if (active != run) {
            return;
        }
        active = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        publish(Status.stopped(run.cancelled ? null : error));
    }

    @Override
    public void onDestroy() {
        if (active != null) {
            active.cancel();
            active = null;
            publish(Status.stopped(null));
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private String message(Throwable error) {
        String detail = error.getLocalizedMessage();
        return detail == null || detail.isEmpty() ? getString(R.string.unknown_error) : detail;
    }

    private static String displayEndpoint(InetSocketAddress endpoint) {
        String host = endpoint.getAddress().getHostAddress();
        return endpoint.getAddress() instanceof Inet6Address
                ? "[" + host + "]:" + endpoint.getPort() : host + ":" + endpoint.getPort();
    }

    private final class Run {
        private final RelaySettings settings;
        private final AtomicBoolean updatePending = new AtomicBoolean();
        private volatile boolean cancelled;
        private volatile RelayServer server;

        Run(RelaySettings settings) {
            this.settings = settings;
        }

        void serve() {
            String error = null;
            try {
                RelayServer relay = new RelayServer(settings.compile(), this::changed);
                server = relay;
                if (cancelled) {
                    relay.close();
                }
                relay.serve();
            } catch (IOException | IllegalArgumentException | SecurityException failure) {
                error = message(failure);
            } finally {
                String result = error;
                main.post(() -> complete(this, result));
            }
        }

        void cancel() {
            cancelled = true;
            RelayServer relay = server;
            if (relay != null) {
                new Thread(relay::close, "tcp-relay-stop").start();
            }
        }

        private void changed() {
            if (updatePending.compareAndSet(false, true)) {
                main.postDelayed(() -> {
                    updatePending.set(false);
                    InetSocketAddress endpoint = server.listeningAddress();
                    if (cancelled || active != this || endpoint == null) {
                        return;
                    }
                    String address = displayEndpoint(endpoint);
                    if (status.phase == Phase.STARTING) {
                        notifications.notify(NOTIFICATION_ID,
                                notification(getString(R.string.listening, address)));
                    }
                    publish(new Status(Phase.LISTENING, address, server.activeConnections(),
                            server.failedConnections(), null));
                }, 75);
            }
        }
    }
}
