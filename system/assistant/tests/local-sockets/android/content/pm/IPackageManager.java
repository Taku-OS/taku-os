package android.content.pm;
public interface IPackageManager {
    String[] getPackagesForUid(int uid);
    int checkUidSignatures(int uid, int otherUid);
}
