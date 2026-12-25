package android.system;
public final class StructStat {
    public final int st_mode; public final long st_size;
    StructStat(int mode, long size) { st_mode=mode; st_size=size; }
}
