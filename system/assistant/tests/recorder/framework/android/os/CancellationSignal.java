package android.os;
public final class CancellationSignal {
    private volatile boolean canceled;
    public void cancel() { canceled = true; }
    public void throwIfCanceled() { if (canceled) throw new IllegalStateException("cancelled"); }
    public boolean isCanceled() { return canceled; }
}
