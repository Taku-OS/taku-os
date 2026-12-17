package org.agentos.assistant;

import java.util.Locale;
import org.agentos.surfaces.SurfaceSpec;
import org.json.JSONObject;

/** The bottom-surface card of a pending phone question, for tests outside this package. */
public final class PendingCardProjection {
    private final BackgroundQuestion question;

    private PendingCardProjection(BackgroundQuestion question) { this.question = question; }

    public static PendingCardProjection of(String method, JSONObject params, Locale locale) throws Exception {
        return new PendingCardProjection(BackgroundQuestion.fromPending(method, params, locale));
    }

    public SurfaceSpec surface(String id, long revision) { return question.surface(id, revision); }

    public JSONObject response(String actionId, long eventRevision, long shownRevision) throws Exception {
        return question.response(actionId, eventRevision, shownRevision);
    }
}
