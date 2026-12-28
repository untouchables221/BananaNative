package dev.nxnative.android;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Set;

public final class GlslcCapturesJvmTest {
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        String id = "010055D009F78000", build = "ABCDEF0123456789".repeat(4);
        File folder = GlslcCaptures.folder(root, id, build);
        assert folder.equals(new File(root, "glslc-captures/" + id + "/abcdef0123456789abcdef0123456789"));
        assert GlslcCaptures.folder(root, id, "short") == null;
        assert GlslcCaptures.folder(root, "0000000000000000", build) == null;
        String name = "0123456789abcdef.glslc";
        File file = new File(folder, name);
        Files.createDirectories(folder.toPath());
        ByteBuffer output = ByteBuffer.allocate(0x100).order(ByteOrder.LITTLE_ENDIAN);
        output.putInt(0, 0x19866891).putInt(0x44, output.capacity());
        File tmp = new File(folder, name + ".tmp.abcdef");
        Files.write(tmp.toPath(), output.array());
        assert !GlslcCaptures.available(folder);
        Files.move(tmp.toPath(), file.toPath());
        assert GlslcCaptures.complete(folder, Set.of(name)) : "host output rejected";
        assert GlslcCaptures.available(folder);
        assert !GlslcCaptures.complete(folder, Set.of(name, "fedcba9876543210.glslc"));
        Files.write(file.toPath(), output.putInt(0x44, 0x101).array());
        assert !GlslcCaptures.complete(folder, Set.of(name));
        Files.write(file.toPath(), output.putInt(0x44, 0x100).putInt(0, 0).array());
        assert !GlslcCaptures.complete(folder, Set.of(name));
        Files.write(file.toPath(), new byte[0x47]);
        assert !GlslcCaptures.complete(folder, Set.of(name));
        assert !GlslcCaptures.available(folder);
    }
}
