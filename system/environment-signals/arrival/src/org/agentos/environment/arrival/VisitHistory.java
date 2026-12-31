// SPDX-License-Identifier: Apache-2.0
package org.agentos.environment.arrival;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.os.SystemClock;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import static org.agentos.environment.arrival.VisitDetector.*;

/** Credential-encrypted per-profile DB. Persist a single candidate, never a stream of fixes. */
final class VisitHistory extends SQLiteOpenHelper {
    static final long DAY = 86_400_000L;
    interface Geocode {
        void request(double latitude, double longitude, Geocoder.GeocodeListener listener);
    }

    private final Geocode geocode;
    private long nextLookup;
    private volatile long lookupGeneration;

    VisitHistory(Context context, Geocode geocode) {
        super(context, "visits.db", null, 4);
        this.geocode = geocode;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE policy(enabled INTEGER, since INTEGER, days INTEGER, lookup INTEGER)");
        db.execSQL("INSERT INTO policy VALUES(0,0,30,0)");
        createRevision(db);
        db.execSQL("CREATE TABLE places(id TEXT PRIMARY KEY, lat REAL, lon REAL, label TEXT, area TEXT, retry INTEGER DEFAULT 0, streetChecked INTEGER DEFAULT 0, street TEXT)");
        db.execSQL("CREATE TABLE visits(id TEXT PRIMARY KEY, place TEXT, start INTEGER, last INTEGER, state TEXT, trimmed INTEGER DEFAULT 0, approximate INTEGER DEFAULT 0)");
        db.execSQL("CREATE INDEX visit_order ON visits(start DESC)");
        db.execSQL("CREATE INDEX visit_place ON visits(place)");
        db.execSQL("CREATE INDEX visit_last ON visits(last)");
        db.execSQL("CREATE TABLE track(start INTEGER, lat REAL, lon REAL, seen INTEGER, inside INTEGER, " +
                "departure INTEGER, outlat REAL, outlon REAL, samples INTEGER, outsideSamples INTEGER, provider TEXT, anchorAccuracy REAL)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) createRevision(db);
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE visits ADD COLUMN trimmed INTEGER DEFAULT 0");
            db.execSQL("CREATE INDEX IF NOT EXISTS visit_place ON visits(place)");
            db.execSQL("CREATE INDEX IF NOT EXISTS visit_last ON visits(last)");
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE track ADD COLUMN outsideSamples INTEGER DEFAULT 0");
            db.execSQL("ALTER TABLE track ADD COLUMN provider TEXT DEFAULT 'gps'");
            db.execSQL("ALTER TABLE places ADD COLUMN streetChecked INTEGER DEFAULT 0");
            db.execSQL("ALTER TABLE places ADD COLUMN street TEXT");
            db.execSQL("ALTER TABLE visits ADD COLUMN approximate INTEGER DEFAULT 0");
            db.execSQL("ALTER TABLE track ADD COLUMN anchorAccuracy REAL DEFAULT 1");
        }
    }

    private static void createRevision(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE revision(token TEXT)");
        db.execSQL("INSERT INTO revision VALUES(lower(hex(randomblob(16))))");
    }

    private static void invalidate(SQLiteDatabase db) {
        db.execSQL("UPDATE revision SET token=lower(hex(randomblob(16)))");
    }

    private record Policy(boolean enabled, long since, int days, boolean lookup) {}
    private Policy policy(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT * FROM policy", null)) {
            if (!c.moveToFirst()) throw new IllegalStateException();
            return new Policy(c.getInt(0) == 1, c.getLong(1), c.getInt(2), c.getInt(3) == 1);
        }
    }

    private Track read(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT * FROM track", null)) {
            if (!c.moveToFirst()) return null;
            return new Track(new Fix(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getFloat(11)),
                    c.getLong(3), c.getLong(4), c.getLong(5) == 0 ? null :
                    new Fix(c.getLong(5), c.getDouble(6), c.getDouble(7), 1), c.getInt(8), c.getInt(9), c.getString(10));
        }
    }

    private static void finish(SQLiteDatabase db, long end, boolean gap) {
        db.delete("track", null, null);
        if (gap) db.execSQL("UPDATE visits SET state='incomplete' WHERE state='active'");
        else db.execSQL("UPDATE visits SET state='complete',last=? WHERE state='active'", new Object[]{end});
    }

    private static void write(SQLiteDatabase db, Track t) {
        db.delete("track", null, null);
        Fix p = t.anchor(), q = t.outside();
        db.execSQL("INSERT INTO track VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", new Object[]{p.time(), p.lat(), p.lon(),
                t.seen(), t.inside(), q == null ? 0 : q.time(), q == null ? null : q.lat(),
                q == null ? null : q.lon(), t.samples(), t.outsideSamples(), t.provider(), p.accuracy()});
        if (!t.confirmed()) return;
        if (db.update("visits", last(t.inside()), "state='active'", null) > 0) return;
        String place = null;
        double closest = RADIUS;
        try (Cursor c = db.rawQuery("SELECT id,lat,lon FROM places ORDER BY id", null)) {
            while (c.moveToNext()) {
                double distance = p.distance(new Fix(1,c.getDouble(1),c.getDouble(2),1));
                if (distance <= closest) { place = c.getString(0); closest = distance; }
            }
        }
        if (place == null) {
            place = UUID.randomUUID().toString();
            // Keep a coarse representative point for revisits, not exact historical fixes.
            db.execSQL("INSERT INTO places(id,lat,lon) VALUES(?,?,?)", new Object[]{place,
                    Math.rint(p.lat()*2000)/2000, Math.rint(p.lon()*2000)/2000});
        }
        db.execSQL("INSERT INTO visits(id,place,start,last,state,approximate) VALUES(?,?,?,?,'active',?)",
                new Object[]{UUID.randomUUID().toString(),place,p.time(),t.inside(),p.approximate() ? 1 : 0});
    }

    private static android.content.ContentValues last(long time) {
        var values = new android.content.ContentValues();
        values.put("last", time);
        return values;
    }

    private static void prune(SQLiteDatabase db, long cutoff) {
        int expired = db.delete("visits", "last<=?", new String[]{Long.toString(cutoff)});
        db.execSQL("UPDATE visits SET start=?,trimmed=1 WHERE start<?", new Object[]{cutoff,cutoff});
        if (expired > 0) {
            removeUnusedPlaces(db);
            invalidate(db);
        }
    }

    private static void removeUnusedPlaces(SQLiteDatabase db) {
        db.execSQL("DELETE FROM places WHERE NOT EXISTS (SELECT 1 FROM visits WHERE place=places.id)");
    }

    synchronized long nextExpiry(long now) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT min(start) FROM visits",null)) {
            if (!c.moveToFirst() || c.isNull(0)) return Long.MAX_VALUE;
            // Long-running visits are trimmed on every read and fix. Avoid a tight alarm loop.
            return Math.max(now + 3_600_000, c.getLong(0) + policy(db).days * DAY);
        }
    }

    /** Local maintenance is safe for reads, including the timeline's revision check. */
    private Track maintain(SQLiteDatabase db, Policy p, long now, boolean available, boolean reset) {
        Track t = read(db);
        if (t != null && (reset || !available || !p.enabled || t.stale(now))) {
            finish(db, 0, true);
            t = null;
        }
        prune(db, now - p.days * DAY);
        return t;
    }

    /** Return the desired sample interval, zero if paused. All transitions are atomic. */
    synchronized long reconcile(long now, boolean available, boolean reset, Location fix) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Policy p = policy(db);
            Track t = maintain(db, p, now, available, reset);
            if (available && p.enabled && fix != null && fix.hasAccuracy()) {
                long age = SystemClock.elapsedRealtime() - fix.getElapsedRealtimeNanos() / 1_000_000L;
                long time = now - age;
                if (fix.getElapsedRealtimeNanos() > 0 && age >= 0 && age <= 120_000 && time >= p.since) {
                    Step step = sample(t, new Fix(time,fix.getLatitude(),fix.getLongitude(),fix.getAccuracy()), fix.getProvider());
                    if (step.closedAt() > 0) finish(db, step.closedAt(), step.interrupted());
                    if (step.track() != t && step.track() != null) write(db, step.track());
                    t = step.track();
                }
            }
            db.setTransactionSuccessful();
            if (!available || !p.enabled) return 0;
            return t != null && t.confirmed() && t.outside() == null ? 120_000 : 60_000;
        } finally { db.endTransaction(); }
    }

    static boolean isRead(String method) {
        return method.equals("visits/list") || method.equals("visits/events") || method.equals("visits/status");
    }

    synchronized JSONObject call(String method, JSONObject input, long now, boolean available) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Policy p = policy(db);
            // Writes reconcile afterwards. Deletion must see the original track even during a provider outage.
            if (isRead(method)) maintain(db, p, now, available, false);
            else prune(db, now - p.days * DAY);
            JSONObject result = new JSONObject();
            switch (method) {
                case "visits/status" -> {}
                case "visits/configure" -> {
                    boolean enabled = flag(input, "enabled", p.enabled);
                    boolean lookup = flag(input, "lookup", p.lookup);
                    int days = integer(input, "days", p.days, 1, 30);
                    if (enabled && !p.enabled && !available)
                        throw new ArrivalRuntime.Failure("LOCATION_PERMISSION_REQUIRED", "Enable precise background location first");
                    if (enabled != p.enabled) finish(db,0,true);
                    if (!enabled || !lookup) lookupGeneration++;
                    db.execSQL("UPDATE policy SET enabled=?,since=?,days=?,lookup=?", new Object[]{
                            enabled ? 1 : 0, enabled != p.enabled ? now : p.since, days, lookup ? 1 : 0});
                    prune(db, now - days * DAY);
                }
                case "visits/list", "visits/events" -> {
                    if (!p.enabled) throw new ArrivalRuntime.Failure("HISTORY_DISABLED", "Visit history is off");
                    if (!available) throw new ArrivalRuntime.Failure("LOCATION_PERMISSION_REQUIRED", "Location is unavailable");
                    result = method.equals("visits/events") ? events(db,input,now,p.days) : list(db,input,now,p.days);
                }
                case "visits/rename" -> {
                    if (!(input.get("label") instanceof String name) || name.length() > 80
                            || name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Invalid label");
                    var values = new android.content.ContentValues();
                    values.put("label", name.isBlank() ? null : name.strip());
                    if (db.update("places", values, "id=?", new String[]{input.getString("placeId")}) != 1)
                        throw new IllegalArgumentException("Unknown place");
                }
                case "visits/delete" -> {
                    String clause;
                    String[] args;
                    if (!Boolean.TRUE.equals(input.opt("confirm"))) throw new IllegalArgumentException("Confirm deletion");
                    boolean wasActive = hasActive(db);
                    boolean discardCandidate = false;
                    if (input.has("id") && input.length() == 2) {
                        clause = "id=?";
                        args = new String[]{input.getString("id")};
                    } else if (input.has("from") && input.has("to") && input.length() == 3) {
                        long from = timestamp(input,"from"), to = timestamp(input,"to");
                        if (from >= to || to - from > 31 * DAY) throw new IllegalArgumentException("Invalid time window");
                        clause = "start<? AND last>?";
                        args = new String[]{Long.toString(to), Long.toString(from)};
                        Track current = read(db);
                        discardCandidate = current != null && current.pendingIn(from, to);
                    } else if (Boolean.TRUE.equals(input.opt("all")) && input.length() == 2) {
                        clause = "1"; args = null;
                    } else throw new IllegalArgumentException("Specify a visit, range or all");
                    int deleted = db.delete("visits",clause,args);
                    if (args == null || discardCandidate || (wasActive && !hasActive(db))) {
                        db.delete("track",null,null);
                        db.execSQL("UPDATE policy SET since=?",new Object[]{now});
                    }
                    removeUnusedPlaces(db);
                    result.put("deleted",deleted);
                }
                default -> throw new IllegalArgumentException("Unknown history method");
            }
            if (method.equals("visits/delete") || method.equals("visits/rename")) lookupGeneration++;
            if (method.equals("visits/configure") || method.equals("visits/rename") || method.equals("visits/delete"))
                invalidate(db);
            try (Cursor c = db.rawQuery("SELECT token FROM revision",null)) {
                if (!c.moveToFirst()) throw new IllegalStateException();
                result.put("revision",c.getString(0));
            }
            p = policy(db);
            Track track = read(db);
            boolean waiting = track == null || track.seen() > now || now - track.seen() > 180_000;
            String signal = !p.enabled ? "off" : !available ? "unavailable" : waiting ? "waiting" : track.provider();
            result.put("enabled",p.enabled).put("available",available).put("lookup",p.lookup).put("days",p.days)
                    .put("signal",signal);
            boolean approximate = !waiting && track.anchor().approximate();
            result.put("approximateSignal", approximate);
            if (result.has("to")) result.put("partial",(waiting || approximate) && result.getLong("to") >= now - 180_000);
            db.setTransactionSuccessful();
            return result;
        } finally { db.endTransaction(); }
    }

    private static boolean hasActive(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM visits WHERE state='active'",null)) { return c.moveToFirst(); }
    }

    private static boolean flag(JSONObject input, String key, boolean fallback) throws JSONException {
        if (!input.has(key)) return fallback;
        if (input.get(key) instanceof Boolean value) return value;
        throw new IllegalArgumentException("Expected a boolean");
    }

    private static int integer(JSONObject input, String key, int fallback, int min, int max) throws JSONException {
        if (!input.has(key)) return fallback;
        if (input.get(key) instanceof Integer i && i >= min && i <= max) return i;
        throw new IllegalArgumentException("Invalid " + key);
    }

    private static long timestamp(JSONObject input, String key) throws JSONException {
        Object value = input.get(key);
        if ((value instanceof Long || value instanceof Integer) && input.getLong(key) > 0)
            return input.getLong(key);
        throw new IllegalArgumentException("Invalid timestamp");
    }

    // Pull-only event projection for trusted local consumers. A gap never implies a departure.
    private JSONObject events(SQLiteDatabase db, JSONObject input, long now, int days) throws JSONException {
        long from = input.has("from") ? timestamp(input,"from") : now - days * DAY;
        long to = input.has("to") ? timestamp(input,"to") : now;
        if (from >= to || to > now || to - from > 31 * DAY) throw new IllegalArgumentException("Invalid time window");
        int limit = integer(input,"limit",20,1,50), offset = integer(input,"offset",0,0,100000);
        JSONArray items = new JSONArray();
        boolean more;
        try (Cursor c = db.rawQuery("SELECT * FROM (SELECT id,place,start AS time,'arrived' AS kind FROM visits WHERE trimmed=0 " +
                "UNION ALL SELECT id,place,last,'left' FROM visits WHERE state='complete') " +
                "WHERE time>=CAST(? AS INTEGER) AND time<CAST(? AS INTEGER) " +
                "ORDER BY time DESC,kind,id LIMIT ? OFFSET ?", new String[]{Long.toString(from),Long.toString(to),
                Integer.toString(limit+1),Integer.toString(offset)})) {
            while (items.length() < limit && c.moveToNext()) {
                String id = c.getString(0), kind = c.getString(3);
                items.put(new JSONObject().put("eventId",id+":"+kind).put("visitId",id)
                        .put("placeId",c.getString(1)).put("timeMs",c.getLong(2)).put("kind",kind));
            }
            more = c.moveToNext();
        }
        return new JSONObject().put("items",items).put("from",from).put("to",to)
                .put("nextOffset",more ? offset + limit : JSONObject.NULL);
    }

    private JSONObject list(SQLiteDatabase db, JSONObject input, long now, int days) throws JSONException {
        long from = input.has("from") ? timestamp(input,"from") : now - days * DAY;
        long to = input.has("to") ? timestamp(input,"to") : now;
        if (from < 1 || from >= to || to > now || to - from > 31 * DAY)
            throw new IllegalArgumentException("Invalid time window");
        int limit = integer(input,"limit",20,1,50), offset = integer(input,"offset",0,0,100000);
        String query = input.optString("query","").strip().toLowerCase(Locale.ROOT);
        String placeId = input.optString("placeId","");
        JSONArray rows = new JSONArray();
        int count = 0;
        long duration = 0;
        try (Cursor c = db.rawQuery("SELECT v.id,v.start,v.last,v.state,p.id,p.label,p.area,p.street,v.approximate " +
                "FROM visits v JOIN places p ON p.id=v.place WHERE v.start<? AND v.last>? " +
                "ORDER BY v.start DESC,v.id", new String[]{Long.toString(to),Long.toString(from)})) {
            while (c.moveToNext()) {
                String place = c.getString(4);
                boolean approximate = c.getInt(8) != 0;
                String label = c.isNull(5)
                        ? VisitLabel.area(approximate ? null : c.getString(7), null, c.getString(6), null)
                        : c.getString(5);
                if (!placeId.isEmpty() && !place.equals(placeId)) continue;
                if (!query.isEmpty() && (label == null || !label.toLowerCase(Locale.ROOT).contains(query))) continue;
                long start = c.getLong(1), end = c.getLong(2);
                long span = Math.max(0,Math.min(to,end) - Math.max(from,start));
                duration += span;
                if (count++ < offset || rows.length() >= limit) continue;
                String state = c.getString(3);
                rows.put(new JSONObject().put("id",c.getString(0)).put("placeId",place)
                        .put("label",label == null ? JSONObject.NULL : label)
                        .put("labelSource",!c.isNull(5) ? "user" : label == null ? "unknown" : "area")
                        .put("startMs",start).put("lastMs",end).put("state",state)
                        .put("endMs",state.equals("complete") ? end : JSONObject.NULL)
                        .put("durationMs",span).put("approximate",approximate));
            }
        }
        return new JSONObject().put("items",rows).put("from",from).put("to",to).put("total",count)
                .put("durationMs",duration).put("nextOffset",count > offset + rows.length() ? offset + rows.length() : JSONObject.NULL);
    }

    private record Lookup(String id, double lat, double lon, long generation, long since) {}

    private synchronized Lookup reserveLookup(long now) {
        if (nextLookup > now) return null;
        SQLiteDatabase db = getWritableDatabase();
        Policy p = policy(db);
        if (!p.lookup || !p.enabled) return null;
        try (Cursor c = db.rawQuery("SELECT id,lat,lon FROM places WHERE label IS NULL AND streetChecked=0 " +
                "AND retry<=? ORDER BY retry LIMIT 1", new String[]{Long.toString(now)})) {
            if (!c.moveToFirst()) return null;
            String id = c.getString(0);
            nextLookup = now + 60_000;
            db.execSQL("UPDATE places SET retry=? WHERE id=?", new Object[]{now + 900_000, id});
            return new Lookup(id, c.getDouble(1), c.getDouble(2), ++lookupGeneration, p.since);
        }
    }

    /** Never hold the runtime or database lock across the platform geocoder call. */
    void resolve(long now) {
        Lookup lookup = reserveLookup(now);
        if (lookup == null || lookup.generation != lookupGeneration) return;
        try {
            geocode.request(lookup.lat, lookup.lon, new Geocoder.GeocodeListener() {
                @Override public void onError(String ignored) {}
                @Override public void onGeocode(List<Address> addresses) {
                    if (!addresses.isEmpty()) saveLookup(lookup, addresses.get(0));
                }
            });
        } catch (RuntimeException unavailable) { /* Cooldown also covers synchronous failures. */ }
    }

    private synchronized void saveLookup(Lookup lookup, Address a) {
        if (lookupGeneration != lookup.generation) return;
        String street = VisitLabel.clean(a.getThoroughfare());
        String area = VisitLabel.area(null, a.getSubLocality(), a.getLocality(), a.getAdminArea());
        if (area == null && street == null) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            Policy latest = policy(db);
            if (latest.lookup && latest.enabled && latest.since == lookup.since)
                db.execSQL("UPDATE places SET area=coalesce(?,area),street=?,streetChecked=1 WHERE id=? AND label IS NULL",
                        new Object[]{area, street, lookup.id});
        } catch (android.database.SQLException ignored) { /* Retry after the cooldown. */ }
    }
}
