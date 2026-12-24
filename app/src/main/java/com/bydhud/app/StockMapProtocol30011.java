package com.bydhud.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

// Sends the stock map's raw dashboard-layout command without adding a generated AIDL dependency.
final class StockMapProtocol30011 {
    private static final ComponentName SERVICE = new ComponentName(
            "com.byd.launchermap",
            "com.autosdk.protocol.service.ProtocolService");
    private static final String SERVICE_ACTION = "action.com.autosdk.protocol.ProtocolService";
    private static final String DESCRIPTOR = "com.autosdk.protocol.IProtocolAidlInterface";
    private static final int TRANSACTION_SET_PROTOCOL_MODEL = 1;
    private static final int PROTOCOL_INSTRUMENT_NAVIGATION_TYPE = 30011;
    private static final int ACTION_SET = 1;
    // A cold LauncherMap needed 11.2 s on the vehicle. The command itself stays short.
    private static final long CONNECT_TIMEOUT_MS = 15_000L;
    private static final long COMMAND_TIMEOUT_MS = 3_000L;
    private static final long POLL_MS = 100L;
    private static final AtomicBoolean TRANSACTION_IN_FLIGHT = new AtomicBoolean(false);

    private StockMapProtocol30011() {
    }

    /** One binding for a whole command series. Worker threads only. */
    static final class Connection implements AutoCloseable {
        private final Context context;
        private final Object lock = new Object();
        private boolean bound;
        private IBinder service;
        private String failure = "";
        private final ServiceConnection callbacks = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                update(binder, "");
            }
            // The system reconnects by itself while the binding is kept.
            @Override public void onServiceDisconnected(ComponentName name) { update(null, ""); }
            @Override public void onBindingDied(ComponentName name) { update(null, "binding died"); }
            @Override public void onNullBinding(ComponentName name) { update(null, "null binding"); }
        };

        Connection(Context context) {
            this.context = context;
        }

        /** Empty once the service is ready, otherwise the failure. */
        String connect(BooleanSupplier stillCurrent) {
            try {
                return awaitService(stillCurrent) == null ? failureText() : "";
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return "interrupted";
            } catch (RuntimeException error) {
                return error.getClass().getSimpleName() + ": " + safe(error.getMessage());
            }
        }

        String send(int operation, BooleanSupplier stillCurrent) {
            if (!isSupportedOperation(operation)) return "unsupported operation=" + operation;
            try {
                IBinder binder = awaitService(stillCurrent);
                return binder == null ? failureText()
                        : dispatch(context, binder, operation, stillCurrent);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return "interrupted";
            } catch (RuntimeException error) {
                return error.getClass().getSimpleName() + ": " + safe(error.getMessage());
            }
        }

        @Override public void close() {
            if (!bound) return;
            bound = false;
            try {
                context.unbindService(callbacks);
            } catch (RuntimeException ignored) {
            }
        }

        private IBinder awaitService(BooleanSupplier stillCurrent) throws InterruptedException {
            if (!bound) {
                Intent intent = new Intent(SERVICE_ACTION).setComponent(SERVICE);
                bound = context.bindService(intent, callbacks, Context.BIND_AUTO_CREATE);
                if (!bound) {
                    update(null, "bind rejected");
                    return null;
                }
            }
            long deadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS;
            synchronized (lock) {
                while (service == null && failure.isEmpty()) {
                    if (!isCurrent(stillCurrent)) {
                        failure = "cancelled stale operation";
                    } else if (SystemClock.elapsedRealtime() >= deadline) {
                        failure = "bind timeout after " + CONNECT_TIMEOUT_MS + "ms";
                    } else {
                        lock.wait(POLL_MS);
                    }
                }
                return service;
            }
        }

        private void update(IBinder binder, String detail) {
            synchronized (lock) {
                service = binder;
                failure = detail;
                lock.notifyAll();
            }
        }

        /** A failed binding never recovers; a new one is needed. */
        boolean hasFailed() {
            return !failureText().isEmpty();
        }

        private String failureText() {
            synchronized (lock) {
                return failure;
            }
        }
    }

    private static String dispatch(Context context, IBinder service, int operation,
            BooleanSupplier stillCurrent) throws InterruptedException {
        if (!TRANSACTION_IN_FLIGHT.compareAndSet(false, true)) {
            return "previous transaction still in flight";
        }
        CountDownLatch transacted = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>("transaction failed");
        try {
            new Thread(() -> {
                try {
                    if (!isCurrent(stillCurrent)) {
                        result.set("cancelled stale operation");
                    } else if (!ShanghaiOutputGate.enterWrite()) {
                        result.set("stock Shanghai test owns navigation output");
                    } else {
                        try {
                            result.set(transact(service, context.getPackageName(), operation));
                        } finally {
                            ShanghaiOutputGate.leaveWrite();
                        }
                    }
                } finally {
                    TRANSACTION_IN_FLIGHT.set(false);
                    transacted.countDown();
                }
            }, "BydHudProtocol30011").start();
        } catch (RuntimeException e) {
            TRANSACTION_IN_FLIGHT.set(false);
            throw e;
        }
        return transacted.await(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS) ? result.get()
                : "transaction outcome indeterminate after " + COMMAND_TIMEOUT_MS + "ms";
    }

    static boolean isSupportedOperation(int operation) {
        return operation >= 1 && operation <= 4;
    }

    private static boolean isCurrent(BooleanSupplier stillCurrent) {
        try {
            return stillCurrent != null && stillCurrent.getAsBoolean();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static String transact(IBinder binder, String packageName, int operation) {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(DESCRIPTOR);
            request.writeInt(1);
            writeProtocolModel(request, packageName, operation);
            if (!binder.transact(TRANSACTION_SET_PROTOCOL_MODEL, request, reply, 0)) {
                return "transaction rejected";
            }
            reply.readException();
            return "";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + safe(e.getMessage());
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    // Field order and values intentionally match navigation-type2-probe's ProtocolModel parcel.
    private static void writeProtocolModel(Parcel parcel, String packageName, int operation) {
        parcel.writeInt(PROTOCOL_INSTRUMENT_NAVIGATION_TYPE);
        parcel.writeLong(System.currentTimeMillis());
        parcel.writeInt(0);
        parcel.writeString("0");
        parcel.writeString(packageName);
        parcel.writeString("");
        parcel.writeInt(ACTION_SET);
        parcel.writeInt(operation);
        parcel.writeString("");
        parcel.writeString("");
        parcel.writeInt(0);
        parcel.writeString(null);
        parcel.writeString(null);
        parcel.writeString("");
        parcel.writeString(null);
        parcel.writeString(null);
        parcel.writeInt(1);
        parcel.writeInt(0);
        parcel.writeInt(0);
        parcel.writeInt(1);
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
