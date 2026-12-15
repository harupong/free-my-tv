package io.freemytv;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.ActivityManager;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.util.List;

/**
 * Sees the remote's keys before any app does, so the app buttons work from inside Netflix, Disney and the rest. The
 * system waits for it on every key (up to half a second), so it runs in a process of its own and does next to nothing.
 * On Fire TV it also keeps Free My TV on screen: Amazon's launcher starts itself on every Home press (an explicit
 * intent, so the default home screen is never asked), and the app comes back over it.
 */
public class RemoteKeyService extends AccessibilityService {
    /** Right after a power-on this service may start after Amazon's launcher is already up: no window change to see. */
    private static final long BOOT_SETTLE = 180_000;
    /** Fire TV: the last key from the remote (uptime), and how long a focus change counts as that key's doing. */
    private volatile long lastKey;
    private static final long KEY_QUIET = 800;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        if (!HomeMode.AMAZON) return;
        // No remote button is ours on Fire TV, but the filter stays there to note when a key was last pressed (never
        // taking one): see onAccessibilityEvent.
        if (!RemoteKeys.supported() && !HomeMode.AMAZON) {
            try {
                AccessibilityServiceInfo info = getServiceInfo();
                if (info != null && (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0) {
                    info.flags &= ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
                    setServiceInfo(info);
                }
            } catch (RuntimeException e) {
                AppLog.w("key filter: " + e);
            }
        }
        // Android keeps the event types the service had before an update until it's turned off and on again: ask for the
        // launcher's focus changes here too (see onAccessibilityEvent), or an updated TV would never see them.
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            int types = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_VIEW_FOCUSED;
            if (info != null && (info.eventTypes & types) != types) {
                info.eventTypes |= types;
                setServiceInfo(info);
            }
        } catch (RuntimeException e) {
            AppLog.w("event types: " + e);
        }
        // At a power-on the launcher can be up before this service, so its window change is never seen: bring the home
        // screen up once, after the TV has settled. Only then: connected later (turned on in the TV's settings, or
        // started again by the system), it waits for the next Home press and never comes up over what's playing.
        handler.postDelayed(() -> {
            if (SystemClock.elapsedRealtime() < BOOT_SETTLE && HomeMode.fireHome(this)) showHome();
        }, 3000);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        if (HomeMode.AMAZON) {
            int code = event.getKeyCode();
            if (code != KeyEvent.KEYCODE_POWER && code != KeyEvent.KEYCODE_WAKEUP && code != KeyEvent.KEYCODE_SLEEP)
                lastKey = SystemClock.uptimeMillis();
            return false;
        }
        return RemoteKeys.onKey(this, event);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!HomeMode.AMAZON || event == null) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_VIEW_FOCUSED) return;
        CharSequence pkg = event.getPackageName();
        if (pkg == null || !"com.amazon.tv.launcher".contentEquals(pkg)) return;
        // Home pressed where Amazon's launcher is already in front (its home, or TV Settings, the same window) starts it
        // again with no window change, and on Fire OS 7.7 neither the Home key nor its broadcasts reach an app (#616).
        // The launcher moves its focus then. So a window or focus change with no key from the remote just before is
        // taken as Home; one right after a key is the person moving around (Back out of a settings page, the arrows).
        // Keys over CEC (the TV's own remote) never reach this service, so they look like none.
        if (SystemClock.uptimeMillis() - lastKey < KEY_QUIET) return;
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) burstWindow = true;
        // One Home reports its window (and focus) more than once, and a second Home can come before the first is done:
        // the home screen comes up once, after the last of them.
        handler.removeCallbacks(homeEvent);
        handler.postDelayed(homeEvent, BURST);
    }

    /** Fire TV: a burst of launcher events settles this long before the home screen comes up. */
    private static final long BURST = 150;
    private boolean burstWindow;

    private final Runnable homeEvent = () -> {
        boolean window = burstWindow;
        burstWindow = false;
        // Only now the two small files (the mode, and the hold below): every other app's windows cost nothing.
        if (!HomeMode.fireHome(this)) return;
        // TV Settings is part of Amazon's launcher (the same home window, with navigate_node=l_settings): the app holds
        // the Home button for a moment when it opens it, so the settings are not covered by our home screen at once.
        if (HomeMode.homeHeld(this)) return;
        if (!window) AppLog.w("Home: Amazon's home took the focus with no key");
        showHome();
    };

    /**
     * Brings Free My TV's own task back to the front. Fire OS stops a background app's activity starts for a few
     * seconds after Home, but moving a task the app owns is not an activity start, so this is immediate. Nothing may
     * escape: this process has no watchdog, and a service that keeps crashing is one the system stops binding.
     */
    private void showHome() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            List<ActivityManager.AppTask> tasks = am == null ? null : am.getAppTasks();
            if (tasks != null) {
                for (ActivityManager.AppTask task : tasks) {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    if (info.id < 0) continue;   // one still being created
                    android.content.ComponentName top = info.topActivity != null ? info.topActivity : info.baseActivity;
                    String cls = top == null ? "" : top.getClassName();
                    // The settings task is ours too: Home must come back to the home screen, never to the settings. If
                    // no home task is there yet (the settings were opened first), start one instead of moving another.
                    if (!cls.endsWith("HomeActivity")) continue;
                    task.moveToFront();
                    AppLog.w("Home: task " + info.id + " back to the front");
                    return;
                }
            }
        } catch (RuntimeException e) {   // a task that went away meanwhile: start the home screen instead
            AppLog.w("Home: couldn't bring the home screen's task back: " + e);
        }
        AppLog.w("Home: no home task of ours, starting the home screen");
        try {
            startActivity(new Intent(this, FireHomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (RuntimeException e) {
            AppLog.w("Home: couldn't start the home screen: " + e);
        }
    }

    @Override public void onInterrupt() {}
}
