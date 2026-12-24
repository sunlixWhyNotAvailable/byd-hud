package com.bydhud.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Looper;

import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Cached OEM service discovery and one connection per dashboard command series. */
final class StockNavigationLayout {
    private static final String LAUNCHER = "com.byd.launchermap";
    private static final String NAVIAUTO = "com.byd.naviauto";
    private static final String SERVICE = "com.autosdk.protocol.service.ProtocolService";
    private static volatile FutureTask<Selection> pending;

    private StockNavigationLayout() { }

    static synchronized void initialize(Context context) {
        if (pending != null) return;
        Context app = context.getApplicationContext();
        FutureTask<Selection> task = new FutureTask<>(() -> discover(app));
        pending = task;
        new Thread(task, "BydHudStockNavigation").start();
    }

    static synchronized void onPackageChanged(Context context, String packageName) {
        if (!LAUNCHER.equals(packageName) && !NAVIAUTO.equals(packageName)) return;
        pending = null;
        initialize(context);
    }

    /** One provider for a whole command series. Worker threads only. */
    static Session open(Context context) {
        return new Session(context);
    }

    static final class Session implements AutoCloseable {
        private final Context context;
        private FutureTask<Selection> task;
        private Selection selection;
        private StockMapProtocol30011.Connection launcher;

        private Session(Context context) {
            this.context = context;
        }

        /** Starts a cold LauncherMap and waits until it accepts commands. */
        String connect(BooleanSupplier current) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return "stock layout requires background dispatch";
            }
            String failure = select();
            if (!failure.isEmpty()) return failure;
            if (!isValid(current)) return "stock layout cancelled: stale selection or request";
            if (!LAUNCHER.equals(selection.packageName)) return "";
            if (launcher == null) launcher = new StockMapProtocol30011.Connection(context);
            return launcher.connect(() -> isValid(current));
        }

        String send(int operation, BooleanSupplier current) {
            if (!StockMapProtocol30011.isSupportedOperation(operation)) {
                return "unsupported operation=" + operation;
            }
            if (selection == null || !selection.error.isEmpty()) return "stock layout not connected";
            if (!isValid(current)) return "stock layout cancelled: stale selection or request";
            if (launcher != null) return launcher.send(operation, () -> isValid(current));
            try {
                InstrumentProxyManager.Result result = InstrumentProxyManager.get(context)
                        .setNaviautoLayout(operation, () -> isValid(current));
                AppEventLogger.event(context, "stock_layout provider=" + selection.packageName
                        + " operation=" + operation + " " + result.navigationDetail
                        + " error=" + result.error);
                if ((!result.available || result.intentionallySkipped) && result.error.isEmpty()) {
                    return "naviauto layout unavailable: " + result.skipReason;
                }
                return result.error;
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                return FailureDiagnostics.format(failure, "stock-layout", "wait");
            } catch (RuntimeException failure) {
                return FailureDiagnostics.format(failure, "stock-layout", "dispatch");
            }
        }

        /** The stock navigator was replaced, updated or lost since this session chose it. */
        boolean isStale() {
            return pending != task || launcher != null && launcher.hasFailed();
        }

        @Override public void close() {
            if (launcher != null) launcher.close();
        }

        private boolean isValid(BooleanSupplier current) {
            return pending == task && current != null && current.getAsBoolean();
        }

        private String select() {
            if (selection != null) return selection.error;
            synchronized (StockNavigationLayout.class) {
                initialize(context);
                task = pending;
            }
            try {
                selection = task.get(NaviautoLayout.TIMEOUT_MS, TimeUnit.MILLISECONDS);
                return selection.error;
            } catch (ExecutionException failure) {
                synchronized (StockNavigationLayout.class) {
                    if (pending == task) pending = null;
                }
                return FailureDiagnostics.format(failure, "stock-layout", "discovery");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                return FailureDiagnostics.format(failure, "stock-layout", "wait");
            } catch (Exception failure) {
                return FailureDiagnostics.format(failure, "stock-layout", "discovery-wait");
            }
        }
    }

    private static Selection discover(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            Candidate launcher = candidate(pm, LAUNCHER);
            Candidate naviauto = candidate(pm, NAVIAUTO);
            String selected = "";
            String error = "";
            if (launcher.available && naviauto.available) {
                error = "stock layout provider ambiguous: LauncherMap and naviauto services enabled";
            } else if (launcher.available) selected = LAUNCHER;
            else if (naviauto.available) selected = NAVIAUTO;
            else error = "stock layout service unavailable: " + launcher.detail + "; " + naviauto.detail;
            AppEventLogger.event(context, "stock_layout discovery " + launcher.detail
                    + "; " + naviauto.detail + " selected=" + selected + " error=" + error);
            return new Selection(selected, error);
        } catch (Exception failure) {
            String error = FailureDiagnostics.format(failure, "stock-layout", "discovery");
            AppEventLogger.event(context, "stock_layout " + error);
            throw new IllegalStateException(error, failure);
        }
    }

    private static Candidate candidate(PackageManager pm, String packageName) throws Exception {
        try {
            ComponentName component = new ComponentName(packageName, SERVICE);
            ServiceInfo service = pm.getServiceInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS);
            PackageInfo info = pm.getPackageInfo(packageName, 0);
            boolean appEnabled = enabled(pm.getApplicationEnabledSetting(packageName),
                    service.applicationInfo.enabled);
            boolean serviceEnabled = enabled(pm.getComponentEnabledSetting(component), service.enabled);
            boolean installed = (service.applicationInfo.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
            boolean available = installed && appEnabled && serviceEnabled && service.exported;
            return new Candidate(available, packageName + " version=" + info.getLongVersionCode()
                    + " appEnabled=" + appEnabled + " serviceEnabled=" + serviceEnabled
                    + " installed=" + installed + " exported=" + service.exported);
        } catch (PackageManager.NameNotFoundException absent) {
            return new Candidate(false, packageName + " service absent");
        }
    }

    private static boolean enabled(int setting, boolean manifestEnabled) {
        return setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                || (setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && manifestEnabled);
    }

    private static final class Candidate {
        final boolean available;
        final String detail;
        Candidate(boolean available, String detail) { this.available = available; this.detail = detail; }
    }

    private static final class Selection {
        final String packageName, error;
        Selection(String packageName, String error) { this.packageName = packageName; this.error = error; }
    }
}
