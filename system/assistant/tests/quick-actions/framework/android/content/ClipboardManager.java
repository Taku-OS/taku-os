package android.content;
public final class ClipboardManager {
    public ClipData clip;public boolean reject;
    public boolean hasPrimaryClip(){return clip!=null;}
    public ClipData getPrimaryClip(){return clip;}
    public ClipDescription getPrimaryClipDescription(){return clip==null?null:clip.getDescription();}
    public void setPrimaryClip(ClipData clip){if(!reject)this.clip=clip;}
    public void clearPrimaryClip(){if(!reject)clip=null;}
}
