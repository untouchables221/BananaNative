package dev.nxnative.android;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The two halves of a Nintendo Joy-Con pair (Settings › Controls: Merge Joy-Con L/R). Android reports each half as a gamepad of its own, with the left half's
 * stick on X / Y and the right half's on Z / RZ; the merge itself is GameActivity's (updateJoyConPair), and what a device reports is this class, so
 * JoyConPairJvmTest checks it on the JVM.
 */
final class JoyConPair {
    /** Nintendo's USB vendor ID: Pro Controllers and Joy-Con (the kernel's hid-nintendo driver) */
    static final int NINTENDO = 0x057E;

    private JoyConPair() {}

    /** A Joy-Con half: Nintendo's vendor and "Joy-Con" in the name (Pro Controllers and other Nintendo pads are no halves) */
    static boolean isJoyCon(int vendor, String name) {
        return vendor == NINTENDO && name != null && name.toLowerCase(Locale.ROOT).contains("joy-con");
    }

    /** -1 for a left Joy-Con, 1 for a right one, 0 when its name does not say */
    static int side(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.contains("(l") || n.contains(" left") || n.endsWith(" l")) return -1;
        if (n.contains("(r") || n.contains(" right") || n.endsWith(" r")) return 1;
        return 0;
    }

    /**
     * The buttons held on each physical pad, under the device that plays them: the right half's buttons are the left device's, and when both halves
     * hold the same button one release must not release it. GameActivity sends Native.key for what press / release / remove return.
     */
    static final class Keys {
        private final Map<Integer, Map<Integer, HashSet<Integer>>> sources = new HashMap<>();   // logical device -> key -> physical pads
        private final Map<Integer, HashSet<Integer>> held = new HashMap<>();                     // physical pad -> keys

        /** A press on physical for logical: true when logical did not hold the key before */
        boolean press(int logical, int physical, int key) {
            Map<Integer, HashSet<Integer>> byKey = sources.computeIfAbsent(logical, x -> new HashMap<>());
            HashSet<Integer> pads = byKey.computeIfAbsent(key, x -> new HashSet<>());
            boolean first = pads.isEmpty();
            pads.add(physical);
            held.computeIfAbsent(physical, x -> new HashSet<>()).add(key);
            return first;
        }

        /** A release on physical for logical: true when no pad holds the key any more */
        boolean release(int logical, int physical, int key) {
            Map<Integer, HashSet<Integer>> byKey = sources.get(logical);
            if (byKey == null) return false;
            HashSet<Integer> pads = byKey.get(key);
            if (pads == null || !pads.remove(physical)) return false;
            HashSet<Integer> keys = held.get(physical);
            if (keys != null) keys.remove(key);
            if (!pads.isEmpty()) return false;
            byKey.remove(key);
            if (byKey.isEmpty()) sources.remove(logical);
            return true;
        }

        /** The physical pad is gone: the logical keys it was the last pad of */
        List<int[]> remove(int physical) {
            List<int[]> out = new ArrayList<>();
            Iterator<Map.Entry<Integer, Map<Integer, HashSet<Integer>>>> li = sources.entrySet().iterator();
            while (li.hasNext()) {
                Map.Entry<Integer, Map<Integer, HashSet<Integer>>> le = li.next();
                Iterator<Map.Entry<Integer, HashSet<Integer>>> ki = le.getValue().entrySet().iterator();
                while (ki.hasNext()) {
                    Map.Entry<Integer, HashSet<Integer>> ke = ki.next();
                    if (!ke.getValue().remove(physical)) continue;
                    if (ke.getValue().isEmpty()) {
                        out.add(new int[]{le.getKey(), ke.getKey()});
                        ki.remove();
                    }
                }
                if (le.getValue().isEmpty()) li.remove();
            }
            held.remove(physical);
            return out;
        }

        /** The logical device changed (a half left or joined): its keys now play as newLogical; returns the keys that became down there */
        List<int[]> move(int oldLogical, int newLogical) {
            List<int[]> out = new ArrayList<>();
            if (oldLogical == newLogical) return out;
            Map<Integer, HashSet<Integer>> from = sources.remove(oldLogical);
            if (from == null) return out;
            Map<Integer, HashSet<Integer>> to = sources.computeIfAbsent(newLogical, x -> new HashMap<>());
            for (Map.Entry<Integer, HashSet<Integer>> e : from.entrySet()) {
                HashSet<Integer> pads = to.computeIfAbsent(e.getKey(), x -> new HashSet<>());
                boolean first = pads.isEmpty();
                pads.addAll(e.getValue());
                if (first) out.add(new int[]{newLogical, e.getKey()});
            }
            return out;
        }

        /** Every key the host holds, as {logical, key} */
        List<int[]> active() {
            List<int[]> out = new ArrayList<>();
            for (Map.Entry<Integer, Map<Integer, HashSet<Integer>>> e : sources.entrySet())
                for (int key : e.getValue().keySet()) out.add(new int[]{e.getKey(), key});
            return out;
        }

        void clear() { sources.clear(); held.clear(); }

        /** For the JVM test */
        Set<Integer> held(int physical) { return new HashSet<>(held.getOrDefault(physical, new HashSet<>())); }
    }

    /**
     * The axes each physical pad last sent under the device that plays them. A half that leaves gets its own axes sent again as another half's value
     * or 0, so a stick it left deflected returns to centre while the other half's stick stays where it is.
     */
    static final class Axes {
        private final Map<Integer, Map<Integer, Map<Integer, Float>>> byLogical = new HashMap<>();   // logical device -> axis -> physical pad -> value
        private final Map<Integer, Map<Integer, Float>> sent = new HashMap<>();                       // physical pad -> axis -> value

        void set(int logical, int physical, int axis, float value) {
            byLogical.computeIfAbsent(logical, x -> new HashMap<>())
                    .computeIfAbsent(axis, x -> new HashMap<>()).put(physical, value);
            sent.computeIfAbsent(physical, x -> new HashMap<>()).put(axis, value);
        }

        /** The axes physical has sent, for neutralising them when it leaves */
        int[] sent(int physical) {
            Map<Integer, Float> m = sent.get(physical);
            if (m == null) return new int[0];
            int[] out = new int[m.size()];
            int n = 0;
            for (int axis : m.keySet()) out[n++] = axis;
            return out;
        }

        /** Values for the axes of physical: another pad's value on the same axis, else 0 */
        float[] neutralize(int logical, int physical, int[] axes) {
            float[] out = new float[axes.length];
            Map<Integer, Map<Integer, Float>> byAxis = byLogical.get(logical);
            if (byAxis == null) return out;
            for (int i = 0; i < axes.length; i++) {
                Map<Integer, Float> values = byAxis.get(axes[i]);
                if (values == null) continue;
                for (Map.Entry<Integer, Float> e : values.entrySet())
                    if (e.getKey() != physical) { out[i] = e.getValue(); break; }
            }
            return out;
        }

        /** The logical device's axes, for sending its state again after a move */
        int[] axesOf(int logical) {
            Map<Integer, Map<Integer, Float>> byAxis = byLogical.get(logical);
            if (byAxis == null) return new int[0];
            int[] out = new int[byAxis.size()];
            int n = 0;
            for (int axis : byAxis.keySet()) out[n++] = axis;
            return out;
        }

        float[] values(int logical, int[] axes) {
            float[] out = new float[axes.length];
            Map<Integer, Map<Integer, Float>> byAxis = byLogical.get(logical);
            if (byAxis == null) return out;
            for (int i = 0; i < axes.length; i++) {
                Map<Integer, Float> values = byAxis.get(axes[i]);
                if (values != null && !values.isEmpty()) out[i] = values.values().iterator().next();
            }
            return out;
        }

        void move(int oldLogical, int newLogical) {
            if (oldLogical == newLogical) return;
            Map<Integer, Map<Integer, Float>> from = byLogical.remove(oldLogical);
            if (from == null) return;
            Map<Integer, Map<Integer, Float>> to = byLogical.computeIfAbsent(newLogical, x -> new HashMap<>());
            for (Map.Entry<Integer, Map<Integer, Float>> e : from.entrySet())
                to.computeIfAbsent(e.getKey(), x -> new HashMap<>()).putAll(e.getValue());
        }

        void remove(int physical) {
            sent.remove(physical);
            Iterator<Map.Entry<Integer, Map<Integer, Map<Integer, Float>>>> li = byLogical.entrySet().iterator();
            while (li.hasNext()) {
                Map<Integer, Map<Integer, Float>> byAxis = li.next().getValue();
                Iterator<Map.Entry<Integer, Map<Integer, Float>>> ai = byAxis.entrySet().iterator();
                while (ai.hasNext()) {
                    Map<Integer, Float> values = ai.next().getValue();
                    values.remove(physical);
                    if (values.isEmpty()) ai.remove();
                }
                if (byAxis.isEmpty()) li.remove();
            }
        }

        void clear() { byLogical.clear(); sent.clear(); }
    }
}
