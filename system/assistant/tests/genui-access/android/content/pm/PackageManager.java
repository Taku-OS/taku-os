package android.content.pm;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class PackageManager {
    public static final int SIGNATURE_MATCH = 0;
    public final Map<Integer, String[]> installed = new HashMap<>();
    public final Set<String> platformSigned = new HashSet<>();

    public String[] getPackagesForUid(int uid) { return installed.get(uid); }
    public int checkSignatures(String one, String other) { return (one.equals("android") || one.equals("org.agentos.assistant")) && platformSigned.contains(other) ? SIGNATURE_MATCH : -3; }
}
