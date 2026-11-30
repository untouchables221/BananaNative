package dev.nxnative.android;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.InputDevice;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A gamepad's own motion sensors (a DualSense's or Switch Pro Controller's gyroscope and accelerometer) as the player's six-axis sensor:
 * InputDevice.getSensorManager() on Android 12+, forwarding paired samples to Native.padMotion under the button controller's device ID.
 * When a wired controller exposes buttons and IMU on sibling InputDevices (#676), {@link #attach(int, int)} reads sensors from {@code sensorId}
 * while reporting them for {@code padId}. A device whose sensors are not ready yet gets two delayed checks and checks on device changes.
 * Nothing of the phone's sensors is touched. Sensors run only while the screen is resumed and unpaused.
 */
final class PadMotion {
    private static final int PERIOD_US = 5000;
    // Nintendo's controllers (USB vendor 0x057e: Pro Controller, Joy-Con) through the kernel's hid-nintendo report the controller's own IMU frame (X toward
    // the triggers, Y to the left, Z up out of the buttons; the driver turns the right Joy-Con to match), which is the six-axis sensor's frame turned half a turn about Z:
    // yaw was right, pitch and roll came inverted (reported in Peanuts Native). X and Y of both sensors are negated, a rotation, so the accelerometer's gravity stays consistent with the gyro
    static final int NINTENDO_VENDOR = 0x057e;
    static boolean halfTurn(int vendorId) { return vendorId == NINTENDO_VENDOR; }
    private final Map<Integer, Connection> pads = new HashMap<>();   // main thread only
    private final Handler retries = new Handler(Looper.getMainLooper());
    private volatile HandlerThread thread;
    private volatile Handler handler;   // read by the sensor thread too
    private boolean on;

    /** One pad's bound sensor pair: button controller {@code id} fed by {@code sensorId}'s SensorManager. */
    private final class Pad implements SensorEventListener {
        final int id, sensorId;
        final String name;
        final SensorManager sm;
        final Sensor acc, gyro;
        final float s;   // -1 turns X and Y half a turn about Z (halfTurn), else 1
        private final float[] a = new float[3];
        private boolean haveA, dead;   // handler thread

        Pad(int id, int sensorId, String name, SensorManager sm, Sensor acc, Sensor gyro, boolean halfTurn) {
            this.id = id;
            this.sensorId = sensorId;
            this.name = name;
            this.sm = sm;
            this.acc = acc;
            this.gyro = gyro;
            this.s = halfTurn ? -1f : 1f;
        }

        @Override public void onSensorChanged(SensorEvent e) {
            if (dead || e == null || e.values == null || e.values.length < 3) return;
            if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                a[0] = s * e.values[0];
                a[1] = s * e.values[1];
                a[2] = e.values[2];
                haveA = true;
            } else if (e.sensor.getType() == Sensor.TYPE_GYROSCOPE && haveA
                    && !Native.padMotion(id, a[0], a[1], a[2], s * e.values[0], s * e.values[1], e.values[2])) {
                dead = true;   // the host takes no controller motion: stop asking
                if (handler != null) handler.post(() -> unregister(this));
            }
        }

        @Override public void onAccuracyChanged(Sensor s, int accuracy) {}
    }

    // Android can reuse a device ID. Each attachment owns its delayed checks, even before a Pad exists.
    private final class Connection {
        final int padId, sensorId;
        Pad pad;

        Connection(int padId, int sensorId) {
            this.padId = padId;
            this.sensorId = sensorId;
        }

        void start() {
            if (pad == null) lookup(this, false);
            else if (!register(pad)) pad = null;
            if (pad != null) return;
            retries.postDelayed(() -> lookup(this, false), this, 100);
            retries.postDelayed(() -> lookup(this, true), this, 500);
        }
    }

    /** True when {@code d} exposes both accelerometer and gyroscope via Android SensorManager. */
    static boolean hasSensors(InputDevice d) {
        if (d == null) return false;
        SensorManager sm = d.getSensorManager();
        return sm != null
                && sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
                && sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
    }

    /** Attaches controller {@code deviceId} using its own InputDevice sensors. */
    void attach(int deviceId) { attach(deviceId, deviceId); }

    /** Attaches controller {@code padId} using sensors from {@code sensorId} (or detaches when {@code sensorId < 0}). */
    void attach(int padId, int sensorId) {
        if (padId < 0) return;
        if (sensorId < 0) {
            detach(padId);
            return;
        }
        Connection prev = pads.get(padId);
        if (prev != null && prev.sensorId == sensorId) return;
        if (prev != null) detach(padId);
        Connection c = new Connection(padId, sensorId);
        pads.put(padId, c);
        if (on) c.start();
    }

    void changed(int padId) {
        Connection c = pads.get(padId);
        if (on && c != null) lookup(c, false);
    }

    private void lookup(Connection c, boolean lastCheck) {
        if (c.pad != null) return;
        InputDevice pd = InputDevice.getDevice(c.padId);
        InputDevice sd = c.padId == c.sensorId ? pd : InputDevice.getDevice(c.sensorId);
        if (sd == null) return;
        SensorManager sm = sd.getSensorManager();
        Sensor acc = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor gyro = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (acc == null || gyro == null) {
            if (!lastCheck) return;
            List<Sensor> all = sm == null ? null : sm.getSensorList(Sensor.TYPE_ALL);
            Native.note("padmotion: " + sd.getName() + " has no " + (gyro == null ? "gyroscope" : "accelerometer")
                    + " through Android (sensors: " + (all == null || all.isEmpty() ? "none" : all.size()) + ")");
            return;
        }
        String label = pd == null || c.padId == c.sensorId ? sd.getName() : pd.getName() + " <- " + sd.getName();
        boolean turn = halfTurn(sd.getVendorId());
        Pad p = new Pad(c.padId, c.sensorId, label, sm, acc, gyro, turn);
        if (!register(p)) return;
        c.pad = p;
        retries.removeCallbacksAndMessages(c);
        Native.note("padmotion: " + p.name + ": gyroscope " + gyro.getName() + ", accelerometer " + acc.getName()
                + (turn ? "; Nintendo controller: X and Y turned half a turn about Z (hid-nintendo's frame)" : ""));
    }

    /** Detaches controller {@code padId} and unregisters its sensor listener if active. */
    void detach(int padId) {
        Connection c = pads.remove(padId);
        if (c == null) return;
        retries.removeCallbacksAndMessages(c);
        if (c.pad != null) unregister(c.pad);
    }

    /** The screen is resumed and the game runs: the sensors on. */
    void resume() {
        if (on) return;
        on = true;
        int seen = 0;
        for (Connection c : pads.values()) {
            if (++seen > MotionSource.MAX_PADS) break;
            c.start();
        }
    }

    /** The screen pauses or the game is paused: the sensors off. */
    void pause() {
        if (!on) return;
        on = false;
        retries.removeCallbacksAndMessages(null);
        int seen = 0;
        for (Connection c : pads.values()) {
            if (++seen > MotionSource.MAX_PADS) break;
            if (c.pad != null) unregister(c.pad);
        }
    }

    /** The screen goes. */
    void release() {
        pause();
        pads.clear();
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
    }

    private boolean register(Pad p) {
        if (thread == null) { thread = new HandlerThread("pad motion"); thread.start(); handler = new Handler(thread.getLooper()); }
        boolean a = p.sm.registerListener(p, p.acc, PERIOD_US, 0, handler);
        boolean g = p.sm.registerListener(p, p.gyro, PERIOD_US, 0, handler);
        if (a && g) return true;
        // A sample needs both sensors. Drop a partial listener before trying again.
        if (a || g) unregister(p);
        Native.note("padmotion: " + p.name + ": the sensors did not register (accelerometer " + a + ", gyroscope " + g + ")");
        return false;
    }

    private void unregister(Pad p) {
        p.sm.unregisterListener(p);
    }
}
