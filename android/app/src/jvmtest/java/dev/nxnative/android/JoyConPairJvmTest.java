package dev.nxnative.android;

import java.util.List;

/**
 * JoyConPair on the JVM (dm/tools/tests/test_android_joycon.py): the names Android gives Nintendo's Joy-Con halves, the pads that are no halves, and the
 * physical-pad key / axis bookkeeping that keeps a departing half from leaving a button or stick down.
 * Prints "ok" or throws
 */
public final class JoyConPairJvmTest {
    private static void check(boolean c, String what) { if (!c) throw new AssertionError(what); }

    private static void keys() {
        JoyConPair.Keys k = new JoyConPair.Keys();
        check(k.press(10, 36, 1), "left presses A");
        check(!k.press(10, 35, 1), "the right half's A is the same logical press");
        check(k.held(36).contains(1) && k.held(35).contains(1), "both physical pads hold A");
        check(!k.release(10, 35, 1), "the right half's release keeps the left half's A down");
        check(k.held(36).contains(1), "the left half still holds A");
        check(k.release(10, 36, 1), "the left half's release ends the logical press");

        k.press(10, 36, 2);
        k.press(10, 35, 3);
        List<int[]> out = k.remove(35);
        check(out.size() == 1 && out.get(0)[0] == 10 && out.get(0)[1] == 3, "removing the right half releases only its key");
        check(k.held(36).contains(2), "the left half's key survives the right half's removal");
        check(k.held(35).isEmpty(), "the removed half holds nothing");

        JoyConPair.Keys moved = new JoyConPair.Keys();
        moved.press(10, 36, 4);
        List<int[]> now = moved.move(10, 20);
        check(now.size() == 1 && now.get(0)[0] == 20 && now.get(0)[1] == 4, "a base change moves the held key");
        check(moved.release(20, 36, 4), "the moved key releases under the new base");
    }

    private static void axes() {
        JoyConPair.Axes a = new JoyConPair.Axes();
        a.set(10, 36, 0, 0.75f);    // left stick X, under the left device
        a.set(10, 35, 1, -0.5f);    // right stick Z, forwarded to the left device
        int[] right = a.sent(35);
        check(right.length == 1 && right[0] == 1, "the right half sent Z");
        float[] zero = a.neutralize(10, 35, right);
        check(zero.length == 1 && Math.abs(zero[0]) < 1e-6, "the right half's own axis returns to 0");
        a.set(10, 35, 0, 0.25f);    // the same axis from both halves: the left half's value must survive
        float[] kept = a.neutralize(10, 35, new int[]{0});
        check(Math.abs(kept[0] - 0.75f) < 1e-6, "the other half's value on the same axis survives");
        a.remove(35);
        check(a.sent(35).length == 0, "the removed half has no axes");
        check(Math.abs(a.values(10, new int[]{0})[0] - 0.75f) < 1e-6, "the left half's axis survives");
    }

    public static void main(String[] args) {
        check(JoyConPair.isJoyCon(0x057E, "Nintendo Switch Left Joy-Con"), "left Joy-Con");
        check(JoyConPair.isJoyCon(0x057E, "Nintendo Switch Right Joy-Con"), "right Joy-Con");
        check(JoyConPair.isJoyCon(0x057E, "Joy-Con 2 (L)"), "Joy-Con 2 (L)");
        check(JoyConPair.isJoyCon(0x057E, "Joy-Con 2 (R)"), "Joy-Con 2 (R)");
        check(!JoyConPair.isJoyCon(0x057E, "Pro Controller"), "a Pro Controller is no half");
        check(!JoyConPair.isJoyCon(0x045E, "Xbox Wireless Controller"), "another vendor");
        check(!JoyConPair.isJoyCon(0x057E, null), "no name");

        check(JoyConPair.side("Nintendo Switch Left Joy-Con") == -1, "left");
        check(JoyConPair.side("Nintendo Switch Right Joy-Con") == 1, "right");
        check(JoyConPair.side("Joy-Con 2 (L)") == -1 && JoyConPair.side("Joy-Con 2 (R)") == 1, "Joy-Con 2");
        check(JoyConPair.side("Joy-Con") == 0 && JoyConPair.side(null) == 0, "no side");

        keys();
        axes();
        System.out.println("ok");
    }
}
