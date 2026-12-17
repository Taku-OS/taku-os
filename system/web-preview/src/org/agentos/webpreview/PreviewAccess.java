package org.agentos.webpreview;

import java.io.IOException;
import java.util.concurrent.Executor;
import org.json.JSONObject;

/** One immutable Activity target. Only a fresh, foreground receipt unlocks its native actions. */
final class PreviewAccess {
    interface Host {
        // Blocking platform requests on the worker.
        String receipt(String project, String revision) throws IOException;
        String shareWeb(String key);
        // Results on the UI thread.
        void show(ProjectStore.Snapshot files);
        void deny(String reason);
        void reviewed(String result);
    }

    private final String project, revision;
    private final ProjectStore store;
    private final Host host;
    private final Executor worker, ui;
    private ProjectStore.Snapshot opened;
    private volatile long generation;
    private boolean shareEnabled;

    PreviewAccess(String project, String revision, ProjectStore store, Host host, Executor worker, Executor ui) {
        this.project = project;
        this.revision = revision;
        this.store = store;
        this.host = host;
        this.worker = worker;
        this.ui = ui;
    }

    void pause() {
        ++generation;
        shareEnabled = false;
    }

    void resume() {
        verify(false);
    }

    boolean share() {
        if (!shareEnabled) return false;
        verify(true);
        return true;
    }

    // The provider verifies the catalog, asset hashes, gesture-gated delivery and account on each
    // receipt. Do not use page events, current(project), or an earlier foreground check as authority.
    private void verify(boolean share) {
        shareEnabled = false;
        long current = ++generation;
        ProjectStore.Snapshot cached = opened;
        worker.execute(() -> {
            if (generation != current) return;
            ProjectStore.Snapshot files;
            try {
                files = cached == null ? store.open(project, revision) : cached;
                JSONObject receipt = new JSONObject(host.receipt(project, revision));
                if (!project.equals(receipt.get("project")) || !revision.equals(receipt.get("revision"))
                        || !Boolean.valueOf(!files.blobs().isEmpty()).equals(receipt.get("claw"))
                        || (share && files.blobs().isEmpty())) throw new IOException("WRONG_RECEIPT");
            } catch (Exception e) {
                ui.execute(() -> {
                    if (generation == current) host.deny("ACCOUNT_CHANGED".equals(e.getMessage())
                            ? "ACCOUNT_CHANGED" : "WRONG_RECEIPT");
                });
                return;
            }
            if (generation != current) return;
            if (!share) {
                ui.execute(() -> {
                    if (generation != current) return;
                    opened = files;
                    shareEnabled = !files.blobs().isEmpty();
                    host.show(files);
                });
                return;
            }
            String reply;
            try {
                reply = host.shareWeb(project + "@" + revision);
            } catch (RuntimeException failure) {
                reply = null;
            }
            String result = reply == null ? "UNAVAILABLE" : reply;
            ui.execute(() -> {
                if (generation != current) return;
                if ("ACCOUNT_CHANGED".equals(result)) {
                    host.deny(result);
                    return;
                }
                // Success opens another Activity. Re-arm only on the next verified resume.
                shareEnabled = !"OK".equals(result);
                host.reviewed(result);
            });
        });
    }
}
