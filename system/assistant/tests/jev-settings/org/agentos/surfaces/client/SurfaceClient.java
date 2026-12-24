package org.agentos.surfaces.client;

import android.content.Context;
import org.agentos.surfaces.SurfaceSpec;

/** The surface service, which shows every card at once. */
public final class SurfaceClient {
    public record ActionEvent(String id, long revision, String actionId, SurfaceSpec.ArtifactRef artifact) {}
    public interface Listener {
        void onConnected();
        void onEvent(String type, String id, long revision, String value);
        default void onAction(ActionEvent event) {}
    }
    private final Listener listener;
    public SurfaceClient(Context context, Listener listener) { this.listener = listener; }
    public void connect() { listener.onConnected(); }
    public void publish(SurfaceSpec spec) { listener.onEvent("published", spec.id(), spec.revision(), ""); }
    public void dismiss(String id) {}
}
