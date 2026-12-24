package com.bydhud.app;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.List;

/**
 * Protocol 1 with the BYD Extend helper about the shared dashboard. It connects only after a signal
 * from Extend, so it never starts an Extend the user has stopped. Everything runs on the given handler.
 */
final class ExtendDashboardLink {
    private static final int PROTOCOL = 1;
    private static final String EXTEND = UpdateHintProtocol.OWNER_EXTEND;
    private static final String READY = "com.byd.apps.dashboard.READY";
    private static final String COORDINATION = "com.byd.apps.dashboard.COORDINATION";
    private static final String VERSION = "com.byd.apps.dashboard.PROTOCOL_VERSION";
    private static final String CONNECT_INTERFACE = "com.byd.apps.dashboard.IConnect";
    private static final String DISPLAY_INTERFACE = "com.byd.apps.dashboard.IDisplay";
    private static final String HUD_INTERFACE = "com.byd.apps.dashboard.IHud";
    private static final int CONNECT = 1;
    private static final int NEED = 1, COMMANDS = 2;
    private static final int DECISION = 1, SHOWN = 2, HIDDEN = 3, RELEASED = 4, STOPPED = 5;
    // The Extend helper runs in the shell process.
    private static final int HELPER_UID = 2000;
    private static final long CONNECT_LIMIT_MS = 5_000L;

    /** Called on the handler in the order Extend sent the messages. */
    interface Listener {
        void onAttached();
        void onDecision(long seq, int decision, int command);
        void onShown(long session, int kind, boolean managed, int command);
        void onHidden(long session);
        void onReleased(long session, int initialMode, int remaining, int result);
        void onLost();
    }

    private final Context context;
    private final Handler handler;
    private final Listener listener;
    private final BroadcastReceiver ready = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) { onReady(); }
    };
    private boolean started;
    private ServiceConnection binding;
    private volatile Peer peer;

    ExtendDashboardLink(Context context, Handler handler, Listener listener) {
        this.context = context;
        this.handler = handler;
        this.listener = listener;
    }

    boolean isAttached() {
        return peer != null;
    }

    /** Handler thread only, like {@link #stop}. */
    void start() {
        if (started) return;
        try {
            IntentFilter filter = new IntentFilter(READY);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(ready, filter, null, handler, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(ready, filter, null, handler);
            }
            started = true;
            context.sendBroadcast(new Intent(READY).setPackage(EXTEND));
        } catch (RuntimeException failure) {
            fail(failure, "start");
        }
    }

    void stop() {
        if (!started) return;
        started = false;
        try {
            context.unregisterReceiver(ready);
        } catch (RuntimeException failure) {
            fail(failure, "stop");
        }
        unbind(binding);
        lose(peer, "hud-stopped");
    }

    boolean sendNeed(long seq, DashboardModeState.Need need, int container, int nativeMode,
            boolean app, boolean isNew) {
        if (peer == null) return false;
        Bundle message = held(seq, container, nativeMode);
        message.putInt("need", need.kind);
        message.putInt("method", need.method);
        message.putBoolean("app", app);
        message.putInt("event", isNew ? 1 : 2);
        return send(NEED, message);
    }

    boolean sendCommands(long seq, int container, int nativeMode, boolean begin) {
        if (peer == null) return false;
        Bundle message = held(seq, container, nativeMode);
        message.putInt("phase", begin ? 1 : 2);
        return send(COMMANDS, message);
    }

    private static Bundle held(long seq, int container, int nativeMode) {
        Bundle message = new Bundle();
        message.putLong("seq", seq);
        message.putInt("container", container);
        message.putInt("nativeMode", nativeMode);
        return message;
    }

    private boolean send(int code, Bundle message) {
        Peer target = peer;
        if (target == null) return false;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(DISPLAY_INTERFACE);
            data.writeBundle(message);
            if (!target.display.transact(code, data, null, IBinder.FLAG_ONEWAY)) {
                throw new RemoteException("IDisplay transaction " + code + " rejected");
            }
            return true;
        } catch (RemoteException | RuntimeException failure) {
            fail(failure, "send:" + code);
            if (failure instanceof DeadObjectException) handler.post(() -> lose(target, "dead-object"));
            return false;
        } finally {
            data.recycle();
        }
    }

    private void onReady() {
        if (!started || binding != null) return;
        // Extend also signals after its own restart, while the same helper keeps running.
        if (peer != null && peer.display.pingBinder()) return;
        lose(peer, "helper-gone");
        try {
            ComponentName service = coordination();
            if (service == null) return;
            ServiceConnection next = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    if (binding != this) return;
                    try {
                        exchange(service);
                    } finally {
                        unbind(this);
                    }
                }
                @Override public void onServiceDisconnected(ComponentName name) { giveUp(this, "disconnected"); }
                @Override public void onBindingDied(ComponentName name) { giveUp(this, "binding died"); }
                @Override public void onNullBinding(ComponentName name) { giveUp(this, "null binding"); }
            };
            binding = next;
            if (!context.bindService(new Intent(COORDINATION).setComponent(service),
                    Context.BIND_AUTO_CREATE, handler::post, next)) {
                giveUp(next, "bind rejected");
                return;
            }
            handler.postDelayed(() -> giveUp(next, "no answer within " + CONNECT_LIMIT_MS + "ms"),
                    CONNECT_LIMIT_MS);
        } catch (RuntimeException failure) {
            fail(failure, "bind");
            unbind(binding);
        }
    }

    /** Null unless Extend has our signature and speaks this version. */
    private ComponentName coordination() {
        PackageManager packages = context.getPackageManager();
        if (packages.checkSignatures(context.getPackageName(), EXTEND) != PackageManager.SIGNATURE_MATCH) {
            log("state=refused reason=signature");
            return null;
        }
        List<ResolveInfo> services = packages.queryIntentServices(
                new Intent(COORDINATION).setPackage(EXTEND), PackageManager.GET_META_DATA);
        for (ResolveInfo found : services) {
            Bundle details = found.serviceInfo.metaData;
            if (details != null && details.getInt(VERSION) == PROTOCOL) {
                return new ComponentName(EXTEND, found.serviceInfo.name);
            }
        }
        log("state=refused reason=version services=" + services.size());
        return null;
    }

    /** Events that arrive before the answer wait on this handler until the link is ready. */
    private void exchange(IBinder service) {
        Peer next = new Peer();
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            Bundle request = new Bundle();
            request.putInt("protocol", PROTOCOL);
            request.putBinder("hud", next);
            data.writeInterfaceToken(CONNECT_INTERFACE);
            data.writeBundle(request);
            if (!service.transact(CONNECT, data, reply, 0)) {
                throw new RemoteException("IConnect transaction rejected");
            }
            reply.readException();
            Bundle answer = reply.readBundle(getClass().getClassLoader());
            IBinder display = answer == null || answer.getInt("protocol") != PROTOCOL
                    ? null : answer.getBinder("display");
            if (display == null) {
                log("state=refused reason=" + (answer == null ? "no answer"
                        : "no display protocol=" + answer.getInt("protocol")));
                return;
            }
            next.display = display;
            display.linkToDeath(next, 0);
        } catch (RemoteException | RuntimeException failure) {
            fail(failure, "connect");
            return;
        } finally {
            data.recycle();
            reply.recycle();
        }
        peer = next;
        log("state=connected");
        listener.onAttached();
    }

    private void giveUp(ServiceConnection attempt, String reason) {
        if (binding != attempt) return;
        log("state=refused reason=" + reason);
        unbind(attempt);
    }

    private void unbind(ServiceConnection attempt) {
        if (attempt == null || binding != attempt) return;
        binding = null;
        try {
            context.unbindService(attempt);
        } catch (RuntimeException failure) {
            fail(failure, "unbind");
        }
    }

    private void lose(Peer old, String reason) {
        if (old == null || peer != old) return;
        peer = null;
        old.display.unlinkToDeath(old, 0);
        log("state=disconnected reason=" + reason);
        listener.onLost();
    }

    private void fail(Throwable failure, String stage) {
        AppEventLogger.event(context, FailureDiagnostics.format(failure, "extend-dashboard", stage));
    }

    private void log(String line) {
        AppEventLogger.event(context, "extend_dashboard " + line);
    }

    /** IHud of one connection. Messages of an earlier connection are dropped. */
    private final class Peer extends Binder implements IBinder.DeathRecipient {
        private IBinder display;

        @Override public void binderDied() {
            handler.post(() -> lose(this, "helper-died"));
        }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code < DECISION || code > STOPPED) return super.onTransact(code, data, reply, flags);
            if (Binder.getCallingUid() != HELPER_UID) {
                throw new SecurityException("Extend helper required, uid=" + Binder.getCallingUid());
            }
            data.enforceInterface(HUD_INTERFACE);
            Bundle message = data.readBundle(getClass().getClassLoader());
            Runnable event = message == null ? null : read(code, message);
            if (event == null) log("state=ignored code=" + code + " message=" + message);
            else handler.post(() -> { if (peer == this) event.run(); });
            return true;
        }

        /** Null when a value is outside the contract. */
        private Runnable read(int code, Bundle message) {
            long session = message.getLong("session", -1L);
            int command = message.getInt("command", -1);
            switch (code) {
                case DECISION: {
                    long seq = message.getLong("seq", -1L);
                    int decision = message.getInt("decision");
                    return seq < 0 || !within(decision, DashboardModeState.ACT, DashboardModeState.TAKEN)
                            || !isCommand(command) ? null
                            : () -> listener.onDecision(seq, decision, command);
                }
                case SHOWN: {
                    int kind = message.getInt("kind");
                    boolean managed = message.getBoolean("managed");
                    return session < 0 || !within(kind, 1, 2) || !isCommand(command) ? null
                            : () -> listener.onShown(session, kind, managed, command);
                }
                case HIDDEN:
                    return session < 0 ? null : () -> listener.onHidden(session);
                case RELEASED: {
                    int initialMode = message.getInt("initialMode", -1);
                    int remaining = message.getInt("remaining", -1);
                    int result = message.getInt("result");
                    return session < 0 || !within(initialMode, 0, 4) || !isCommand(remaining)
                            || remaining == DashboardLayoutPolicy.AUTOCONTAINER_MINI
                            || !within(result, 1, 5) ? null
                            : () -> listener.onReleased(session, initialMode, remaining, result);
                }
                default:
                    return () -> lose(this, "extend-stopped");
            }
        }

        private boolean within(int value, int first, int last) {
            return value >= first && value <= last;
        }

        private boolean isCommand(int value) {
            return value == 0 || value == DashboardModeState.FULL
                    || value == DashboardLayoutPolicy.AUTOCONTAINER_FULL
                    || value == DashboardLayoutPolicy.AUTOCONTAINER_MINI;
        }
    }
}
