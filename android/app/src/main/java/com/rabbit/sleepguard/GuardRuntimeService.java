package com.rabbit.sleepguard;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

/** Bound, app-private and in-process. Never starts or re-enables accessibility. */
public final class GuardRuntimeService extends Service {
    private final LocalBinder binder = new LocalBinder();
    private GuardSession session;

    final class LocalBinder extends Binder {
        GuardSession open(GuardAccessibilityService source, long extrasDelay) {
            release();
            session = new GuardSession(source);
            try {
                session.start(extrasDelay);
                return session;
            } catch (RuntimeException error) {
                release();
                throw error;
            }
        }

        void close(GuardSession expected) {
            if (expected == session) release();
        }
    }

    private void release() {
        GuardSession old = session;
        session = null;
        if (old != null) old.close();
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onDestroy() {
        release();
        super.onDestroy();
    }
}
