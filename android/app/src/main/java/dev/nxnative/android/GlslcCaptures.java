package dev.nxnative.android;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/** Local, build-scoped outputs from the game's runtime NVN shader compiler. */
final class GlslcCaptures {
    private GlslcCaptures() {}

    static File root(File files) { return new File(files, "glslc-captures"); }

    static boolean enabled(String id) {
        return id != null && !id.isEmpty() && Arrays.asList(BuildConfig.NX_GLSLC_PROFILES.split(",")).contains(id);
    }

    private static boolean valid(File source) {
        if (source.length() < 0x48) return false;
        try (RandomAccessFile file = new RandomAccessFile(source, "r")) {
            // hle_glslc.c writes both fields little-endian. RandomAccessFile reads big-endian.
            if (Integer.reverseBytes(file.readInt()) != 0x19866891) return false;
            file.seek(0x44);
            return Integer.toUnsignedLong(Integer.reverseBytes(file.readInt())) == file.length();
        } catch (IOException e) {
            return false;
        }
    }

    static boolean complete(File folder, Set<String> wanted) {
        for (String name : wanted) if (!valid(new File(folder, name))) return false;
        return true;
    }

    static boolean available(File dir) {
        String[] files = dir == null ? null : dir.list();
        if (files != null) for (String name : files) {
            if (name.matches("[0-9a-f]{16}\\.glslc") && valid(new File(dir, name))) return true;
        }
        return false;
    }

    static File folder(File files, String id, String build) {
        if (!enabled(id) || build == null || !build.matches("[0-9a-fA-F]{32,64}")) return null;
        return new File(root(files), id + "/" + build.substring(0, 32).toLowerCase(Locale.ROOT));
    }
}
