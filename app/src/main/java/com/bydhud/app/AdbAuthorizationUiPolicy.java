package com.bydhud.app;

final class AdbAuthorizationUiPolicy {
    enum AutoState {
        IDLE,
        PENDING_UI,
        RUNNING,
        AUTHORIZED,
        FAILED
    }

    private AdbAuthorizationUiPolicy() {
    }

    // MainActivity is singleTask. Focus changes and returning from Android's RSA
    // window belong to the same opening, even if Android stopped the Activity.
    static final class Reminder {
        private boolean handled;

        boolean due(boolean rejected) {
            return rejected && !handled;
        }

        boolean canShow(boolean rejected, boolean ready, boolean resumed,
                boolean focused, String blockingFlow) {
            return due(rejected) && ready && resumed && focused && blockingFlow.isEmpty();
        }

        void acknowledge() {
            handled = true;
        }

        void onStop(boolean changingConfigurations, boolean systemRequest) {
            if (!changingConfigurations && !systemRequest) handled = false;
        }
    }

    static boolean canStart(
            AutoState state,
            boolean mainUiReady,
            boolean activityResumed,
            boolean windowFocused,
            String blockingFlow,
            boolean grantInProgress) {
        return state == AutoState.PENDING_UI
                && mainUiReady
                && activityResumed
                && windowFocused
                && (blockingFlow == null || blockingFlow.isEmpty())
                && !grantInProgress;
    }

    static boolean isHardSystemFlow(String flow) {
        return "setup".equals(flow) || "runtime-permissions".equals(flow);
    }

    static boolean canRequestOverlay(AutoState state, boolean mainUiReady,
            boolean resumed, boolean focused, String blockingFlow, boolean grantInProgress) {
        return (state == AutoState.AUTHORIZED || state == AutoState.FAILED)
                && mainUiReady && resumed && focused && !grantInProgress
                && (blockingFlow == null || blockingFlow.isEmpty());
    }

    static boolean shouldCancelAuthorizationForFlow(
            AutoState state,
            boolean grantInProgress,
            String flow) {
        return isHardSystemFlow(flow)
                && (state == AutoState.RUNNING || grantInProgress);
    }
}
