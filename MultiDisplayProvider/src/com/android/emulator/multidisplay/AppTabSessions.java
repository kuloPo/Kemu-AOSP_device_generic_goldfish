package com.android.emulator.multidisplay;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.app.WindowConfiguration;
import android.content.Context;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.media.AudioSystem;
import android.os.Bundle;
import android.os.Handler;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.InputDevice;
import android.view.Surface;
import android.view.WindowManager;
import android.view.WindowManagerGlobal;
import android.widget.Toast;
import android.window.TaskFpsCallback;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class AppTabSessions implements AppTabChannel.Listener, InputManager.InputDeviceListener {
    private static volatile AppTabSessions instance;
    private static final long LAUNCH_TIMEOUT_MS = 10000;
    private static final long INITIAL_INPUT_RETRY_MS = 32;
    private long inputRetryMs = INITIAL_INPUT_RETRY_MS;
    private final Context context;
    private final InputManager input;
    private String touchDescriptor;
    private String touchDisplay;
    private final Handler main;
    private final AppTabChannel channel;
    private final SparseArray<Slot> slots = new SparseArray<>();
    private final Runnable refresh = this::refresh;
    private String generation = "";
    private String previous = "";
    private int sequence;
    private static final String AUDIO_KEY = "kemu_tab_audio";
    private final Runnable pollAudio = this::pollAudio;
    private String audioConfig = "";
    private JSONObject lastTasks;
    private boolean audioReady;
    private boolean fpsEnabled;
    private int fpsTask = ActivityTaskManager.INVALID_TASK_ID;
    private TaskFpsCallback fpsCallback;
    private int frameRate;
    private long lastFpsSample;
    private final Set<String> soundingApps = new HashSet<>();
    private boolean connected;
    private Slot pendingLaunch;
    private final DisplayManager.DisplayListener displayChanges = new DisplayManager.DisplayListener() {
        @Override public void onDisplayChanged(int id) { scheduleRefresh(); }
        @Override public void onDisplayAdded(int id) { }
        @Override public void onDisplayRemoved(int id) { }
    };
    private final TaskStackListener tasks = new TaskStackListener() {
        @Override public void onTaskCreated(int taskId, android.content.ComponentName name) {
            scheduleRefresh();
        }
        @Override public void onTaskStackChanged() { scheduleRefresh(); }
        @Override public void onTaskFocusChanged(int taskId, boolean focused) { scheduleRefresh(); }
        @Override public void onTaskDisplayChanged(int taskId, int displayId) { scheduleRefresh(); }
        @Override public void onTaskRemoved(int taskId) { scheduleRefresh(); }
    };

    private static final class Slot {
        final int number;
        final VirtualDisplay virtual;
        final Display display;
        final Surface surface;
        final int width;
        final int height;
        final String pkg;
        final String audioKey;
        boolean muted;
        final String label;
        final byte[] icon;
        final String token = UUID.randomUUID().toString();
        long launchDeadline;
        boolean closing;
        final List<RunningTaskInfo> tasks = new ArrayList<>();

        Slot(int number, VirtualDisplay virtual, Surface surface, int width, int height,
                String pkg, int uid, String label, byte[] icon) {
            this.number = number;
            this.virtual = virtual;
            this.display = virtual.getDisplay();
            this.surface = surface;
            this.width = width;
            this.height = height;
            this.pkg = pkg;
            this.audioKey = uid + "/" + pkg;
            this.label = label;
            this.icon = icon;
        }
    }

    static void start(Context context, Handler main) {
        if (instance == null) instance = new AppTabSessions(context, main);
    }

    static void stop() {
        AppTabSessions s = instance;
        if (s == null) return;
        instance = null;
        s.input.unregisterInputDeviceListener(s);
        s.context.getSystemService(DisplayManager.class).unregisterDisplayListener(s.displayChanges);
        if (s.touchDescriptor != null && s.touchDisplay != null) {
            s.input.removeUniqueIdAssociationByDescriptor(s.touchDescriptor);
        }
        while (s.slots.size() > 0) s.release(s.slots.valueAt(0));
        s.main.removeCallbacks(s.pollAudio);
        s.disconnected();
        s.channel.stop();
        s.main.removeCallbacks(s.refresh);
        try { ActivityTaskManager.getService().unregisterTaskStackListener(s.tasks); }
        catch (RemoteException e) { Log.w("KemuTabs", "Cannot unregister task observer", e); }
    }

    private AppTabSessions(Context context, Handler main) {
        this.context = context;
        this.main = main;
        input = context.getSystemService(InputManager.class);
        input.registerInputDeviceListener(this, main);
        context.getSystemService(DisplayManager.class).registerDisplayListener(
                displayChanges, main);
        try { ActivityTaskManager.getService().registerTaskStackListener(tasks); }
        catch (RemoteException e) { throw e.rethrowFromSystemServer(); }
        channel = new AppTabChannel(main, this);
        configureAudio();
    }

    @Override public void onInputDeviceAdded(int id) { scheduleRefresh(); }
    @Override public void onInputDeviceChanged(int id) { scheduleRefresh(); }
    @Override public void onInputDeviceRemoved(int id) { scheduleRefresh(); }

    private boolean routeTouch(Display display) {
        for (int id : input.getInputDeviceIds()) {
            InputDevice device = input.getInputDevice(id);
            if (device == null || !"virtio_input_multi_touch_2".equals(device.getName())) continue;
            String uniqueId = display.getUniqueId();
            if (!uniqueId.equals(touchDisplay) || !device.getDescriptor().equals(touchDescriptor)) {
                input.addUniqueIdAssociationByDescriptor(device.getDescriptor(), uniqueId);
                touchDescriptor = device.getDescriptor();
                touchDisplay = uniqueId;
            }
            return device.getAssociatedDisplayId() == display.getDisplayId();
        }
        return false;
    }

    private byte[] loadTabIcon(String pkg) {
        PackageManager pm = context.getPackageManager();
        try {
            List<LauncherActivityInfo> activities = context.getSystemService(LauncherApps.class)
                    .getActivityList(pkg, android.os.Process.myUserHandle());
            Drawable icon = activities.isEmpty() ? pm.getApplicationIcon(pkg)
                    : activities.get(0).getIcon(DisplayMetrics.DENSITY_XHIGH);
            if (icon != null) return renderTabIcon(icon);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w("KemuTabs", "Cannot load launcher icon for " + pkg, e);
        }
        return renderTabIcon(pm.getDefaultActivityIcon());
    }

    private static byte[] renderTabIcon(Drawable icon) {
        final int size = 64;
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        int w = icon.getIntrinsicWidth();
        int h = icon.getIntrinsicHeight();
        float scale = w > 0 && h > 0 ? (float) size / Math.max(w, h) : 0;
        w = scale > 0 ? Math.max(1, Math.round(w * scale)) : size;
        h = scale > 0 ? Math.max(1, Math.round(h * scale)) : size;
        int left = (size - w) / 2;
        int top = (size - h) / 2;
        icon.setBounds(left, top, left + w, top + h);
        icon.draw(new Canvas(bitmap));
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
        return png.toByteArray();
    }

    private Slot createSlot(String pkg) throws RemoteException {
        int number = 1;
        while (slots.indexOfKey(number) >= 0) ++number;
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        Display desktop = manager.getDisplay(Display.DEFAULT_DISPLAY);
        Display.Mode mode = desktop.getMode();
        int width = mode.getPhysicalWidth();
        int height = mode.getPhysicalHeight();
        DisplayMetrics metrics = new DisplayMetrics();
        desktop.getRealMetrics(metrics);
        String label;
        int uid;
        PackageManager pm = context.getPackageManager();
        try {
            android.content.pm.ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            label = pm.getApplicationLabel(info).toString();
            uid = info.uid;
        } catch (PackageManager.NameNotFoundException e) { return null; }
        Surface surface = MultiDisplayService.nativeCreateTabSurface(number, width, height);
        if (surface == null) return null;
        VirtualDisplay virtual = null;
        try {
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_TRUSTED
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL;
            virtual = manager.createVirtualDisplay(null, label, width, height, metrics.densityDpi,
                    surface, flags, null, null, "kemu-tab-" + pkg);
            if (virtual == null) return null;
            Slot slot = new Slot(number, virtual, surface, width, height, pkg, uid, label, loadTabIcon(pkg));
            WindowManagerGlobal.getWindowManagerService().setDisplayImePolicy(
                    slot.display.getDisplayId(), WindowManager.DISPLAY_IME_POLICY_LOCAL);
            slots.put(number, slot);
            configureAudio();
            channel.sendIcon(slot.token, slot.icon);
            return slot;
        } finally {
            if (slots.indexOfKey(number) < 0) {
                if (virtual != null) virtual.release();
                MultiDisplayService.nativeReleaseTabSurface(number);
                surface.release();
            }
        }
    }

    private void release(Slot slot) {
        if (pendingLaunch == slot) pendingLaunch = null;
        slots.remove(slot.number);
        configureAudio();
        if (connected) channel.sendIcon(slot.token, new byte[0]);
        slot.virtual.release();
        MultiDisplayService.nativeReleaseTabSurface(slot.number);
        slot.surface.release();
    }

    static void dump(PrintWriter writer) {
        AppTabSessions s = instance;
        if (s == null) return;
        writer.println("App tab displays: " + s.slots.size());
        writer.println("Touch display: " + s.touchDisplay);
        writer.println("Host snapshot: " + s.previous);
    }

    static void refreshFocus() {
        AppTabSessions s = instance;
        if (s != null) s.scheduleRefresh();
    }

    static Bundle open(Context context, String pkg, boolean deliverIntent, int recentTaskId,
            long clientDeadline) {
        long now = SystemClock.uptimeMillis();
        long deadline = Math.min(clientDeadline, now + LAUNCH_TIMEOUT_MS);
        if (deadline <= now) return null;
        AppTabSessions s = instance;
        if (!MultiDisplayService.appTabsEnabled()) return Bundle.EMPTY;
        if (s == null) {
            context.startService(new android.content.Intent(context, MultiDisplayService.class));
            context.getMainExecutor().execute(() ->
                    Toast.makeText(context, R.string.tabs_starting, Toast.LENGTH_SHORT).show());
            return handled();
        }
        FutureTask<Bundle> request = new FutureTask<>(() -> instance == s
                && SystemClock.uptimeMillis() < deadline
                ? s.reserve(pkg, deliverIntent, recentTaskId, deadline) : null);
        if (!s.main.post(request)) return null;
        try {
            return request.get(Math.max(0, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            Log.w("KemuTabs", "Cannot resolve application display", e);
        } finally {
            s.main.removeCallbacks(request);
            request.cancel(false);
        }
        return null;
    }

    private Bundle reserve(String pkg, boolean deliverIntent, int recentTaskId, long deadline)
            throws RemoteException {
        if (!connected) {
            Toast.makeText(context, R.string.tabs_starting, Toast.LENGTH_SHORT).show();
            return handled();
        }
        pendingLaunch = null;
        refresh();
        if (SystemClock.uptimeMillis() >= deadline) return null;
        if (recentTaskId != ActivityTaskManager.INVALID_TASK_ID) {
            // A task can belong to a tab even when its activity is from another package.
            for (int i = 0; i < slots.size(); i++) {
                Slot slot = slots.valueAt(i);
                for (RunningTaskInfo task : slot.tasks) {
                    if (task.taskId == recentTaskId) {
                        return slot.closing ? handled() : destination(slot);
                    }
                }
            }
        }
        for (int i = 0; i < slots.size(); i++) {
            Slot s = slots.valueAt(i);
            if (s.pkg.equals(pkg)) {
                if (s.closing) return handled();
                if (recentTaskId != ActivityTaskManager.INVALID_TASK_ID) return destination(s);
                if (s.tasks.isEmpty()) return handled();
                if (deliverIntent) return destination(s);
                focus(s.tasks.get(0));
                return handled();
            }
        }
        Slot slot;
        try {
            slot = createSlot(pkg);
        } catch (RemoteException | RuntimeException e) {
            Log.w("KemuTabs", "Cannot create application display", e);
            slot = null;
        }
        if (slot == null) {
            Toast.makeText(context, R.string.tabs_allocation_failed, Toast.LENGTH_LONG).show();
            return handled();
        }
        if (SystemClock.uptimeMillis() >= deadline) {
            release(slot);
            return null;
        }
        pendingLaunch = slot;
        slot.launchDeadline = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MS;
        main.postDelayed(refresh, 32);
        main.postDelayed(this::refresh, LAUNCH_TIMEOUT_MS);
        return destination(slot);
    }

    private Bundle destination(Slot s) {
        Bundle result = new Bundle();
        result.putInt("display", s.display.getDisplayId());
        return result;
    }

    private static Bundle handled() {
        Bundle result = new Bundle();
        result.putBoolean("handled", true);
        return result;
    }

    private void scheduleRefresh() {
        main.removeCallbacks(refresh);
        main.post(refresh);
    }

    @Override public void connected(String epoch) {
        if (instance != this) return;
        generation = epoch;
        sequence = 0;
        previous = "";
        connected = true;
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.valueAt(i);
            channel.sendIcon(slot.token, slot.icon);
        }
        refresh();
    }

    @Override public void disconnected() {
        connected = false;
        fpsEnabled = false;
        trackFrameRate(ActivityTaskManager.INVALID_TASK_ID);
    }

    private void trackFrameRate(int taskId) {
        if (fpsTask == taskId) return;
        WindowManager wm = context.getSystemService(WindowManager.class);
        if (fpsCallback != null) {
            wm.unregisterTaskFpsCallback(fpsCallback);
            fpsCallback = null;
        }
        fpsTask = taskId;
        frameRate = 0;
        if (taskId == ActivityTaskManager.INVALID_TASK_ID) return;
        fpsCallback = new TaskFpsCallback() {
            @Override public void onFpsReported(float fps) {
                if (fpsCallback != this) return;
                frameRate = Math.max(0, Math.round(fps));
                lastFpsSample = SystemClock.elapsedRealtime();
                publish();
            }
        };
        wm.registerTaskFpsCallback(taskId, main::post, fpsCallback);
    }

    private List<RunningTaskInfo> running() {
        return ActivityTaskManager.getInstance().getTasks(Integer.MAX_VALUE);
    }

    private void focus(RunningTaskInfo task) throws RemoteException {
        ActivityTaskManager.getService().setFocusedTask(task.taskId);
        scheduleRefresh();
    }

    @Override public void command(JSONObject command) {
        if (!connected || !generation.equals(command.optString("epoch"))) return;
        int seq = command.optInt("seq");
        if (seq <= sequence) return;
        sequence = seq;
        try {
            applyCommand(command);
        } catch (RemoteException | RuntimeException e) {
            Log.w("KemuTabs", "Task operation failed", e);
        }
        refresh();
    }

    private void applyCommand(JSONObject command) throws RemoteException {
        if ("fps".equals(command.optString("op"))) {
            fpsEnabled = command.optBoolean("enabled");
            return;
        }
        if ("mute".equals(command.optString("op"))) {
            Slot tab = slots.get(command.optInt("slot", -1));
            if (tab != null && !tab.closing && tab.token.equals(command.optString("token"))) {
                tab.muted = command.optBoolean("muted");
                configureAudio();
            }
            return;
        }
        pendingLaunch = null;
        refreshTasks(running());
        int number = command.optInt("slot", -1);
        Slot s = slots.get(number);
        String op = command.optString("op");
        if (number == 0 && "home".equals(op)) {
            android.content.Intent home = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_HOME)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            android.app.ActivityOptions options = android.app.ActivityOptions.makeBasic();
            options.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
            context.startActivity(home, options.toBundle());
        } else if (number == 0 && "select".equals(op)) {
            for (RunningTaskInfo t : running()) {
                if (t.displayId == Display.DEFAULT_DISPLAY && t.isVisible && t.topActivity != null) {
                    focus(t);
                    break;
                }
            }
        } else if (s != null && !s.closing && !s.tasks.isEmpty()
                && s.token.equals(command.optString("token"))) {
            if ("select".equals(op)) {
                focus(s.tasks.get(0));
            } else if ("close".equals(op)) {
                s.closing = true;
                try {
                    for (RunningTaskInfo t : s.tasks) {
                        ActivityTaskManager.getService().removeTask(t.taskId);
                    }
                } catch (RemoteException | RuntimeException e) {
                    s.closing = false;
                    throw e;
                }
            }
        }
    }

    private void configureAudio() {
        StringJoiner spec = new StringJoiner(",");
        for (int i = 0; i < slots.size(); ++i) {
            Slot tab = slots.valueAt(i);
            spec.add(tab.audioKey + (tab.muted ? ":m" : ":p"));
        }
        audioConfig = spec.toString();
        audioReady = AudioSystem.setParameters(AUDIO_KEY + "=" + audioConfig) == AudioSystem.SUCCESS;
        main.removeCallbacks(pollAudio);
        if (slots.size() != 0) main.post(pollAudio);
    }

    private void pollAudio() {
        String response = AudioSystem.getParameters(AUDIO_KEY);
        int separator = response == null ? -1 : response.indexOf('|');
        audioReady = separator >= 0 && audioConfig.equals(response.substring(0, separator));
        soundingApps.clear();
        if (audioReady) {
            String heard = response.substring(separator + 1);
            if (!heard.isEmpty()) java.util.Collections.addAll(soundingApps, heard.split(","));
        } else {
            // Audio server recreation drops its watches and gains.
            AudioSystem.setParameters(AUDIO_KEY + "=" + audioConfig);
        }
        publish();
        main.postDelayed(pollAudio, 250);
    }

    private void publish() {
        if (!connected || lastTasks == null) return;
        try {
            JSONObject audio = new JSONObject();
            for (int i = 0; i < slots.size(); ++i) {
                Slot tab = slots.valueAt(i);
                if (audioReady && soundingApps.contains(tab.audioKey)) {
                    audio.put(tab.token, tab.muted ? "muted" : "playing");
                }
            }
            lastTasks.put("audio", audio);
            if (fpsEnabled) {
                // SurfaceFlinger can stop sampling when the display goes idle.
                lastTasks.put("fps", SystemClock.elapsedRealtime() - lastFpsSample < 1500
                        ? frameRate : 0);
            }
            String encoded = lastTasks.toString();
            if (!encoded.equals(previous)) {
                previous = encoded;
                channel.send(lastTasks);
            }
        } catch (JSONException e) {
            Log.w("KemuTabs", "Cannot publish tab audio", e);
        }
    }

    private void refreshTasks(List<RunningTaskInfo> all) {
        SparseArray<Slot> byDisplay = new SparseArray<>(slots.size());
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.valueAt(i);
            slot.tasks.clear();
            byDisplay.append(slot.display.getDisplayId(), slot);
        }
        for (RunningTaskInfo task : all) {
            Slot slot = byDisplay.get(task.displayId);
            if (slot != null && task.userId == 0 && task.baseActivity != null
                    && (task.getActivityType() == WindowConfiguration.ACTIVITY_TYPE_STANDARD
                        || task.getActivityType() == WindowConfiguration.ACTIVITY_TYPE_UNDEFINED)
                    && task.topActivity != null) slot.tasks.add(task);
        }
        for (int i = slots.size() - 1; i >= 0; i--) {
            Slot s = slots.valueAt(i);
            if (s.tasks.isEmpty()) {
                if (s.launchDeadline <= SystemClock.uptimeMillis()) release(s);
            } else {
                s.launchDeadline = 0;
            }
        }
    }

    private void refresh() {
        if (!connected || instance != this) return;
        try {
            List<RunningTaskInfo> all = running();
            refreshTasks(all);
            if (pendingLaunch != null) {
                if (pendingLaunch.tasks.isEmpty()) {
                    main.removeCallbacks(refresh);
                    main.postDelayed(refresh, 32);
                } else {
                    RunningTaskInfo launched = pendingLaunch.tasks.get(0);
                    pendingLaunch = null;
                    if (!launched.isFocused) focus(launched);
                }
            }
            ActivityTaskManager.RootTaskInfo focused = ActivityTaskManager.getService().getFocusedRootTaskInfo();
            int active = focused != null && focused.displayId == Display.DEFAULT_DISPLAY ? 0 : -1;
            int inputSlot = active;
            JSONArray sessions = new JSONArray();
            DisplayInfo displayInfo = new DisplayInfo();
            for (int i = 0; i < slots.size(); i++) {
                Slot s = slots.valueAt(i);
                if (s.tasks.isEmpty()) continue;
                RunningTaskInfo top = s.tasks.get(0);
                if (!s.closing && focused != null && focused.displayId == s.display.getDisplayId()) {
                    active = s.number;
                    boolean routed = routeTouch(s.display);
                    if (routed && top.isVisible && top.isFocused) inputSlot = active;
                }
                // Display.getRotation() can report the service context's display rotation.
                if (!s.display.getDisplayInfo(displayInfo)) continue;
                sessions.put(new JSONObject().put("slot", s.number).put("display", top.displayId)
                        .put("label", s.label).put("package", s.pkg).put("token", s.token)
                        .put("width", s.width).put("height", s.height)
                        .put("rotation", displayInfo.rotation).put("task", top.taskId));
            }
            // A task-stack notification can arrive before the focused task becomes visible.
            // Recheck readiness even if the transition produces no further notifications.
            if (active > 0 && inputSlot < 0) {
                if (!main.hasCallbacks(refresh)) {
                    main.postDelayed(refresh, inputRetryMs);
                    inputRetryMs = Math.min(inputRetryMs * 2, 1000);
                }
            } else {
                inputRetryMs = INITIAL_INPUT_RETRY_MS;
            }
            JSONObject snapshot = new JSONObject().put("epoch", generation).put("seq", sequence)
                    .put("active", active).put("input", inputSlot).put("tabs", sessions);
            trackFrameRate(fpsEnabled && active >= 0 ? focused.taskId
                    : ActivityTaskManager.INVALID_TASK_ID);
            lastTasks = snapshot;
            publish();
        } catch (RemoteException | RuntimeException | JSONException e) {
            Log.w("KemuTabs", "Cannot reconcile tasks and displays", e);
            if (!main.hasCallbacks(refresh)) main.postDelayed(refresh, 500);
        }
    }
}
