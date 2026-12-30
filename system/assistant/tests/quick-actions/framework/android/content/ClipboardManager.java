package android.content;
public final class ClipboardManager {
    public ClipData clip;public boolean reject;
    public boolean hasPrimaryClip(){return clip!=null;}
    public Runnable onRead = () -> {};
    public ClipData getPrimaryClip(){onRead.run();return clip;}
    public ClipDescription getPrimaryClipDescription(){return clip==null?null:clip.getDescription();}
    public void setPrimaryClip(ClipData clip){if(!reject)this.clip=clip;}
    public void clearPrimaryClip(){if(!reject)clip=null;}
}
