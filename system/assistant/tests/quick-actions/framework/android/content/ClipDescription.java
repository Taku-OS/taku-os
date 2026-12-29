package android.content;
import android.os.PersistableBundle;
public final class ClipDescription {
    private final CharSequence label;private PersistableBundle extras;
    public ClipDescription(CharSequence label){this.label=label;}
    public CharSequence getLabel(){return label;}
    public PersistableBundle getExtras(){return extras;}
    public void setExtras(PersistableBundle extras){this.extras=extras;}
    public int getMimeTypeCount(){return 1;}
    public String getMimeType(int i){return "text/plain";}
    public long getTimestamp(){return 123;}
}
