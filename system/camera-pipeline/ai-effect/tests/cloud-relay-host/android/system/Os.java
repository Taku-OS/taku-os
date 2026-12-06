package android.system;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Host fixture for Android's SELinux label and fixed Pixel service owners. */
public final class Os {
    public static Path pixelRoot;
    public static Path foreignOwner;
    public static Path wrongContext;

    public static final class Stat {
        public final int st_mode, st_uid, st_gid;
        Stat(int mode, int uid, int gid) { st_mode = mode; st_uid = uid; st_gid = gid; }
    }

    private static String role(Path path) {
        if (path.equals(pixelRoot)) return "dir";
        return pixelRoot.relativize(path).getName(0).toString();
    }

    public static Stat lstat(String name) throws Exception {
        Path path = Path.of(name);
        int mode = (Integer) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        String role = role(path);
        int uid = path.equals(foreignOwner) ? 10001 : role.equals("dir") || role.equals("source") ? 0 : 1000;
        return new Stat(mode, uid, 1000);
    }

    public static byte[] getxattr(String name, String attribute) {
        Path path = Path.of(name);
        if (!attribute.equals("security.selinux")) throw new AssertionError(attribute);
        String role = path.equals(wrongContext) ? "invalid" : role(path);
        return ("u:object_r:taku_meeting_relay_" + role + ":s0\u0000").getBytes(StandardCharsets.UTF_8);
    }
}
