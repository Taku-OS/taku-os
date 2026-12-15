package android.media.session;
public final class PlaybackState {
 public int state; public long position,updated; public float speed;
 public int getState(){return state;} public long getPosition(){return position;}
 public long getLastPositionUpdateTime(){return updated;} public float getPlaybackSpeed(){return speed;}
}
