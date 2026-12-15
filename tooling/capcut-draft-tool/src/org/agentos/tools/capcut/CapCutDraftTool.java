// SPDX-License-Identifier: Apache-2.0
package org.agentos.tools.capcut;

import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

public final class CapCutDraftTool {
    private static final Object NULL = JSONObject.NULL;
    private static final String ASSETS = "capcut_draft_tool";
    private static final Pattern DRAFT_ROOT =
            Pattern.compile("/data/(?:data|user/[0-9]+)/com\\.lemon\\.lvoverseas/files/newdrafts");
    private static final Set<String> PRESETS = Set.of("caption", "blue_bubble", "gray_bubble");
    private static final Set<String> ENDING_TYPES = Set.of("ending", "ending_video", "video_ending", "outro", "tail_leader");

    public static void main(String[] args) {
        try {
            if (args.length == 2 && "inspect".equals(args[0])) {
                Path draft = draftDirectory(args[1]);
                System.out.println(inspect(read(mainFile(draft))).toString(2));
            } else if (args.length == 3 && "apply".equals(args[0])) {
                Path draft = draftDirectory(args[1]);
                System.out.println(apply(draft, read(Paths.get(args[2]))).toString(2));
            } else {
                throw new IllegalArgumentException("Usage: inspect <draft_dir> | apply <draft_dir> <edit_plan.json>");
            }
        } catch (Exception error) {
            System.err.println("capcut-draft-tool: " + error.getMessage());
            System.exit(1);
        }
    }

    private static Path draftDirectory(String value) throws IOException {
        Path requested = Paths.get(value);
        if (!requested.isAbsolute() || !Files.isDirectory(requested, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected an absolute CapCut draft directory");
        }
        Path draft = requested.toRealPath();
        if (draft.getParent() == null || !DRAFT_ROOT.matcher(draft.getParent().toString()).matches()) {
            throw new IOException("The draft must be inside CapCut's newdrafts directory");
        }
        return draft;
    }

    private static Path mainFile(Path draft) {
        return draft.resolve(draft.getFileName() + ".json");
    }

    private static JSONObject apply(Path draft, JSONObject plan) throws Exception {
        validateKeys(plan, Set.of("clips", "texts", "audios", "remove_ending"));
        if (!plan.has("clips") && !plan.has("texts") && !plan.has("audios") && !plan.has("remove_ending")) {
            throw new IllegalArgumentException("Edit plan is empty");
        }
        boolean removeEnding = plan.has("remove_ending") && strictBoolean(plan, "remove_ending");
        Path assets = draft.resolve("materials").resolve(ASSETS);
        // A stable lock inode serializes tool writers even when the main JSON inode changes.
        // Keep it outside the project so a rejected plan never creates files in the draft.
        String lockName = ".capcut-draft-" + digestText(draft.toString()) + ".lock";
        Path lock = Paths.get("/data/local/tmp").resolve(lockName);
        try (Directory lockDir = Directory.open(lock.getParent());
             EditLock ignored = new EditLock(lockDir.child(lock.getFileName()));
             Directory draftDir = Directory.open(draft)) {
            Path main = draftDir.child(mainFile(draft).getFileName());
            byte[] previous;
            FileAttributes appFile;
            try (FileInputStream input = openInputAt(main)) {
                previous = input.readAllBytes();
                appFile = FileAttributes.read(input.getFD());
            }
            JSONObject draftJson = new JSONObject(new String(previous, StandardCharsets.UTF_8));
            if (!draft.getFileName().toString().equalsIgnoreCase(draftJson.getString("id"))) {
                throw new IOException("Draft ID differs from the directory name");
            }
            JSONObject materials = draftJson.getJSONObject("materials");
            List<JSONObject> tracks = objects(draftJson.getJSONArray("tracks"));
            JSONObject templates;
            try (InputStream stream = CapCutDraftTool.class.getResourceAsStream("/capcut-20.5.0-templates.json")) {
                if (stream == null) throw new IOException("Missing CapCut templates in the JAR");
                templates = new JSONObject(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }

            Map<Path, Path> imports = new LinkedHashMap<>();
            List<JSONObject> before = allSegments(tracks);
            Set<String> obsoleteCandidates = new HashSet<>();
            long duration = draftJson.getLong("duration");
            String user = "user".equals(draft.getName(1).toString()) ? draft.getName(2).toString() : "0";
            if (plan.has("clips") || removeEnding) {
                duration = editClips(tracks, materials, templates, plan, removeEnding, duration, user, assets, imports);
                draftJson.put("duration", duration);
            }
            if (plan.has("texts")) {
                editTexts(tracks, materials, templates, plan.getJSONArray("texts"), duration, obsoleteCandidates);
            }
            if (plan.has("audios")) {
                editAudios(tracks, materials, templates, plan.getJSONArray("audios"), duration, user, assets, imports);
            }
            List<JSONObject> after = allSegments(tracks);
            for (JSONObject segment : before) {
                obsoleteCandidates.add(segment.getString("material_id"));
                addStrings(obsoleteCandidates, segment.optJSONArray("extra_material_refs"));
            }
            for (JSONObject segment : after) {
                obsoleteCandidates.remove(segment.getString("material_id"));
                removeStrings(obsoleteCandidates, segment.optJSONArray("extra_material_refs"));
                if (plan.has("clips") || removeEnding) {
                    JSONObject range = segment.getJSONObject("target_timerange");
                    if (Math.addExact(range.getLong("start"), range.getLong("duration")) > duration) {
                        throw new IllegalArgumentException("Track extends past the edited main video: " + segment.getString("id"));
                    }
                }
            }
            draftJson.put("tracks", new JSONArray(tracks));
            for (Iterator<String> it = draftJson.keys(); it.hasNext();) {
                String key = it.next();
                if (!"materials".equals(key)) {
                    Set<String> referenced = new HashSet<>();
                    collectReferences(draftJson.get(key), obsoleteCandidates, referenced, false);
                    obsoleteCandidates.removeAll(referenced);
                }
            }
            pruneMaterials(materials, obsoleteCandidates);
            JSONObject summary = inspect(draftJson);

            List<Path> created = new ArrayList<>();
            try (Directory materialsDir = imports.isEmpty() ? null
                         : new Directory(draftDir.child(assets.getParent().getFileName()));
                 Directory staging = Directory.createPrivate(draftDir)) {
                Path managedPath = materialsDir == null ? null : materialsDir.child(assets.getFileName());
                boolean createManaged = managedPath != null && !Files.exists(managedPath, LinkOption.NOFOLLOW_LINKS);
                if (createManaged) Os.mkdir(managedPath.toString(), 0700);
                try (Directory managed = managedPath == null ? null : new Directory(managedPath)) {
                    try {
                        if (managed != null) {
                            if (createManaged) {
                                requirePrivateDirectory(managed.fd);
                                created.add(managedPath);
                                FileAttributes.read(materialsDir.fd).applyTo(managed.fd);
                            }
                            for (Map.Entry<Path, Path> entry : imports.entrySet()) {
                                stageMedia(managed.child(entry.getKey().getFileName()), entry.getValue(),
                                        staging, appFile, created);
                            }
                            Os.fsync(managed.fd);
                            Os.fsync(materialsDir.fd);
                        }
                        Path temp = staging.child(Paths.get("draft.json"));
                        try (FileOutputStream output = createOutputAt(temp)) {
                            output.write(draftJson.toString().getBytes(StandardCharsets.UTF_8));
                            appFile.applyTo(output.getFD());
                            output.getFD().sync();
                        }
                        try (FileInputStream input = openInputAt(main)) {
                            if (!Arrays.equals(previous, input.readAllBytes())
                                    || !appFile.sameAs(FileAttributes.read(input.getFD()))) {
                                throw new IOException("The draft changed during apply. Stop CapCut before applying a plan.");
                            }
                        }
                        Os.rename(temp.toString(), main.toString());
                    } catch (Exception error) {
                        for (int index = created.size() - 1; index >= 0; index--) {
                            try {
                                Files.deleteIfExists(created.get(index));
                            } catch (IOException cleanupError) {
                                error.addSuppressed(cleanupError);
                            }
                        }
                        throw error;
                    }
                }
            }
            try {
                Os.fsync(draftDir.fd);
            } catch (Exception error) {
                summary.put("warning", "The draft was replaced, but directory sync failed: " + error.getMessage());
            }
            return summary;
        }
    }

    private static long editClips(List<JSONObject> tracks, JSONObject materials, JSONObject templates,
                                  JSONObject plan, boolean removeEnding, long oldDuration, String user,
                                  Path assets, Map<Path, Path> imports)
            throws Exception {
        JSONObject template = templates.getJSONObject("video");
        int mainTrackIndex = findTrack(tracks, "video");
        JSONObject track = mainTrackIndex >= 0 ? tracks.get(mainTrackIndex) : newTrack(template);
        List<JSONObject> old = objects(track.getJSONArray("segments"));
        Map<String, JSONObject> videos = byId(materials.getJSONArray("videos"));
        Map<String, JSONObject> endings = byId(materials.optJSONArray("tail_leaders"));
        Set<String> reusedSegments = new HashSet<>();
        List<JSONObject> segments = new ArrayList<>();
        long cursor = 0;
        if (plan.has("clips")) {
            JSONArray clips = plan.getJSONArray("clips");
            for (JSONObject clip : objects(clips)) {
                validateKeys(clip, Set.of("material_id", "path", "source_start_us", "source_end_us", "volume", "opacity_keyframes"));
                if (clip.has("material_id") == clip.has("path")) {
                    throw new IllegalArgumentException("A clip requires exactly one of material_id and path");
                }

                JSONObject material;
                if (clip.has("material_id")) {
                    material = videos.get(clip.getString("material_id"));
                    if (material == null) throw new IllegalArgumentException("Unknown video material: " + clip.getString("material_id"));
                } else {
                    Path source = mediaPath(clip.getString("path"), user, assets);
                    material = findVideoPath(videos, source);
                    if (material == null) {
                        MediaInfo media = MediaInfo.read(source, true);
                        Path local = stagePath(source, assets, imports);
                        material = copy(template.getJSONObject("material"))
                                .put("id", newId()).put("path", local.toString()).put("material_name", source.getFileName().toString())
                                .put("width", media.width).put("height", media.height)
                                .put("duration", media.duration).put("has_audio", media.hasAudio);
                        videos.put(material.getString("id"), material);
                        materials.getJSONArray("videos").put(material);
                    }
                }

                JSONObject original = findSegment(old, material.getString("id"));
                if (removeEnding && isEnding(original, material)) continue;
                long start = integer(clip, "source_start_us");
                long end = integer(clip, "source_end_us");
                checkRange(start, end, material.getLong("duration"), "clip " + material.getString("id"));
                long length = end - start;
                JSONObject segment;
                if (original == null) {
                    segment = newSegment(template, materials);
                } else {
                    segment = copy(original);
                    if (!isPlainSpeed(segment, materials)) {
                        throw new IllegalArgumentException("Video uses non-unit speed, reverse or curve speed: " + material.getString("id"));
                    }
                    if (!reusedSegments.add(segment.getString("id"))) segment.put("id", newId());
                }
                segment.put("material_id", material.getString("id"))
                        .put("source_timerange", range(start, length)).put("target_timerange", range(cursor, length))
                        .put("render_timerange", range(0, 0));
                if (clip.has("volume")) setVolume(segment, number(clip, "volume", 0, 1));
                setKeyframes(segment, clip, "opacity_keyframes", "opacity", length, start, 0, 1, "KFTypeAlpha");
                segments.add(segment);
                cursor = Math.addExact(cursor, length);
            }
            if (!removeEnding) {
                for (JSONObject segment : old) {
                    JSONObject material = clipMaterial(videos, endings, segment);
                    if (isEnding(segment, material) && findSegment(segments, segment.getString("material_id")) == null) {
                        JSONObject ending = copy(segment);
                        long length = ending.getJSONObject("target_timerange").getLong("duration");
                        segments.add(ending.put("target_timerange", range(cursor, length)));
                        cursor = Math.addExact(cursor, length);
                    }
                }
            }
        } else {
            boolean removed = false;
            for (JSONObject segment : old) {
                if (isEnding(segment, clipMaterial(videos, endings, segment))) {
                    removed = true;
                    continue;
                }
                if (removed) throw new IllegalArgumentException("The CapCut Ending must follow all regular clips");
                JSONObject target = segment.getJSONObject("target_timerange");
                cursor = Math.max(cursor, Math.addExact(target.getLong("start"), target.getLong("duration")));
                segments.add(segment);
            }
            if (!removed) return oldDuration;
        }
        if (segments.isEmpty()) throw new IllegalArgumentException("The main video track must contain at least one clip");
        track.put("segments", new JSONArray(segments));
        if (mainTrackIndex < 0) tracks.add(0, track);
        return cursor;
    }

    private static boolean isPlainSpeed(JSONObject segment, JSONObject materials) throws Exception {
        if (segment.optBoolean("reverse") || segment.optDouble("speed", 1) != 1) return false;
        JSONArray refs = segment.optJSONArray("extra_material_refs");
        if (refs == null) return true;
        Set<String> ids = new HashSet<>();
        addStrings(ids, refs);
        JSONArray speeds = materials.optJSONArray("speeds");
        if (speeds == null) return true;
        for (JSONObject speed : objects(speeds)) {
            if (ids.contains(speed.getString("id")) && (speed.optInt("mode") != 0 || !speed.isNull("curve_speed")
                    || speed.optDouble("speed", 1) != 1)) return false;
        }
        return true;
    }

    private static void editTexts(List<JSONObject> tracks, JSONObject materials, JSONObject templates,
                                  JSONArray items, long duration, Set<String> obsoleteCandidates) throws Exception {
        JSONArray textMaterials = materials.getJSONArray("texts");
        Set<String> oldIds = byId(textMaterials).keySet();
        removeTrackSegments(tracks, oldIds, null);
        obsoleteCandidates.addAll(oldIds);
        JSONObject template = templates.getJSONObject("sticker");
        List<TimedSegment> added = new ArrayList<>();
        int renderIndex = 14000;
        for (JSONObject s : allSegments(tracks)) {
            int index = s.optInt("render_index");
            if (index >= 14000 && index < 15000) renderIndex = Math.max(renderIndex, index);
        }
        for (JSONObject entry : objects(items)) {
            validateKeys(entry, Set.of("text", "style", "start_ms", "end_ms", "x", "y", "font_size", "align",
                    "scale_keyframes"));
            String style = entry.getString("style");
            if (!PRESETS.contains(style)) throw new IllegalArgumentException("Unknown text style: " + style);
            boolean caption = "caption".equals(style);
            boolean gray = "gray_bubble".equals(style);
            String content = entry.getString("text");
            if (content.isBlank()) throw new IllegalArgumentException("Text is empty");
            long start = microsFromMillis(entry, "start_ms");
            long end = microsFromMillis(entry, "end_ms");
            checkRange(start, end, duration, "text " + content);
            double x = optionalNumber(entry, "x", caption ? .5 : gray ? .33 : .67, 0, 1);
            double y = optionalNumber(entry, "y", caption ? .81 : .38, 0, 1);
            double size = optionalNumber(entry, "font_size", caption ? 10 : 11, 1, 100);
            String align = entry.optString("align", "center");
            int alignment;
            switch (align) {
                case "left": alignment = 0; break;
                case "center": alignment = 1; break;
                case "right": alignment = 2; break;
                default: throw new IllegalArgumentException("Unknown text align: " + align);
            }
            JSONObject material = copy(templates.getJSONObject(style));
            JSONObject body = new JSONObject(material.getString("content"));
            JSONObject styleBody = body.getJSONArray("styles").getJSONObject(0);
            styleBody.put("size", size).put("range", new JSONArray().put(0).put(content.length()));
            if (caption) {
                styleBody.put("bold", true);
                material.put("bold_width", .05).put("force_apply_line_max_width", true);
            }
            body.put("text", content);
            material.put("id", newId()).put("content", body.toString()).put("alignment", alignment)
                    .put("font_size", size).put("text_size", size * 2);
            textMaterials.put(material);
            JSONObject segment = newSegment(template, materials)
                    .put("material_id", material.getString("id")).put("render_index", ++renderIndex)
                    .put("target_timerange", range(start, end - start));
            segment.getJSONObject("clip").put("transform", new JSONObject().put("x", x * 2 - 1).put("y", 1 - y * 2));
            setKeyframes(segment, entry, "scale_keyframes", "scale", end - start, 0, .01, 10, "KFTypeScaleX", "KFTypeScaleY");
            added.add(new TimedSegment(start, end, segment));
        }
        addTracks(tracks, added, template);
    }

    private static void editAudios(List<JSONObject> tracks, JSONObject materials, JSONObject templates,
                                   JSONArray items, long duration, String user, Path assets, Map<Path, Path> imports) throws Exception {
        JSONArray audioMaterials = materials.getJSONArray("audios");
        Set<String> removedAudioSegments = new HashSet<>();
        for (JSONObject track : tracks) {
            if ("audio".equals(track.getString("type"))) {
                for (JSONObject segment : objects(track.getJSONArray("segments"))) {
                    removedAudioSegments.add(segment.getString("id"));
                }
            }
        }
        removeTrackSegments(tracks, Set.of(), "audio");
        for (JSONObject text : objects(materials.getJSONArray("texts"))) {
            JSONArray linked = text.optJSONArray("text_to_audio_ids");
            if (linked == null) continue;
            JSONArray kept = new JSONArray();
            for (int index = 0; index < linked.length(); index++) {
                String id = linked.getString(index);
                if (!removedAudioSegments.contains(id)) kept.put(id);
            }
            if (kept.length() != linked.length()) text.put("text_to_audio_ids", kept).put("tts_auto_update", false);
        }
        JSONObject template = templates.getJSONObject("audio");
        List<TimedSegment> added = new ArrayList<>();
        Map<Path, JSONObject> byPath = new LinkedHashMap<>();
        for (JSONObject entry : objects(items)) {
            validateKeys(entry, Set.of("path", "name", "source_start_us", "source_end_us", "target_start_us", "volume"));
            Path source = mediaPath(entry.getString("path"), user, assets);
            JSONObject material = byPath.get(source);
            if (material == null) {
                MediaInfo media = MediaInfo.read(source, false);
                Path local = stagePath(source, assets, imports);
                material = copy(template.getJSONObject("material")).put("id", newId())
                        .put("name", entry.optString("name", source.getFileName().toString()))
                        .put("path", local.toString()).put("duration", media.duration);
                byPath.put(source, material);
                audioMaterials.put(material);
            }
            long sourceStart = optionalInteger(entry, "source_start_us", 0);
            long sourceEnd = optionalInteger(entry, "source_end_us", material.getLong("duration"));
            long start = optionalInteger(entry, "target_start_us", 0);
            checkRange(sourceStart, sourceEnd, material.getLong("duration"), "audio source " + source);
            long end = Math.addExact(start, sourceEnd - sourceStart);
            checkRange(start, end, duration, "audio target " + source);
            JSONObject segment = newSegment(template, materials).put("material_id", material.getString("id"))
                    .put("source_timerange", range(sourceStart, sourceEnd - sourceStart))
                    .put("target_timerange", range(start, end - start));
            setVolume(segment, optionalNumber(entry, "volume", 1, 0, 1));
            added.add(new TimedSegment(start, end, segment));
        }
        addTracks(tracks, added, template);
    }

    private static void addTracks(List<JSONObject> tracks, List<TimedSegment> segments, JSONObject template)
            throws Exception {
        segments.sort(Comparator.comparingLong(segment -> segment.start));
        List<JSONArray> lanes = new ArrayList<>();
        List<Long> ends = new ArrayList<>();
        for (TimedSegment segment : segments) {
            int lane = 0;
            while (lane < ends.size() && ends.get(lane) > segment.start) lane++;
            if (lane == ends.size()) {
                JSONArray list = new JSONArray();
                tracks.add(newTrack(template).put("segments", list));
                lanes.add(list);
                ends.add(segment.end);
            } else {
                ends.set(lane, segment.end);
            }
            lanes.get(lane).put(segment.json);
        }
    }

    private static void removeTrackSegments(List<JSONObject> tracks, Set<String> materialIds, String trackType)
            throws Exception {
        Iterator<JSONObject> iterator = tracks.iterator();
        while (iterator.hasNext()) {
            JSONObject track = iterator.next();
            if (track.getString("type").equals(trackType)) {
                iterator.remove();
                continue;
            }
            List<JSONObject> segments = objects(track.getJSONArray("segments"));
            if (segments.removeIf(segment -> materialIds.contains(segment.optString("material_id")))) {
                if (segments.isEmpty()) iterator.remove();
                else track.put("segments", new JSONArray(segments));
            }
        }
    }

    private static void pruneMaterials(JSONObject materials, Set<String> dead) throws Exception {
        // Retain candidates still referenced by any of the other material records.
        boolean changed;
        do {
            Set<String> retained = new HashSet<>();
            for (Iterator<String> it = materials.keys(); it.hasNext();) {
                for (JSONObject material : objects(materials.getJSONArray(it.next()))) {
                    if (!dead.contains(material.optString("id"))) collectReferences(material, dead, retained, true);
                }
            }
            changed = dead.removeAll(retained);
        } while (changed);
        for (Iterator<String> it = materials.keys(); it.hasNext();) {
            String name = it.next();
            List<JSONObject> list = objects(materials.getJSONArray(name));
            if (list.removeIf(m -> dead.contains(m.optString("id")))) materials.put(name, new JSONArray(list));
        }
    }

    private static void collectReferences(Object node, Set<String> candidates, Set<String> found, boolean root)
            throws Exception {
        if (node instanceof JSONObject) {
            JSONObject json = (JSONObject) node;
            for (Iterator<String> it = json.keys(); it.hasNext();) {
                String key = it.next();
                if (!root || !"id".equals(key)) collectReferences(json.get(key), candidates, found, false);
            }
        } else if (node instanceof JSONArray) {
            JSONArray json = (JSONArray) node;
            for (int index = 0; index < json.length(); index++) collectReferences(json.get(index), candidates, found, false);
        } else if (node instanceof String && candidates.contains(node)) {
            found.add((String) node);
        }
    }

    private static JSONObject inspect(JSONObject json) throws Exception {
        JSONObject materials = json.getJSONObject("materials");
        Map<String, JSONObject> videos = byId(materials.getJSONArray("videos"));
        Map<String, JSONObject> endings = byId(materials.optJSONArray("tail_leaders"));
        Map<String, JSONObject> audios = byId(materials.getJSONArray("audios"));
        Map<String, JSONObject> texts = byId(materials.getJSONArray("texts"));
        JSONArray list = new JSONArray();
        for (JSONObject material : videos.values()) list.put(materialSummary(material));
        JSONArray tracks = new JSONArray();
        for (JSONObject track : objects(json.getJSONArray("tracks"))) {
            JSONArray segments = new JSONArray();
            for (JSONObject seg : objects(track.getJSONArray("segments"))) {
                String id = seg.getString("material_id");
                JSONObject line = new JSONObject().put("id", seg.getString("id")).put("material_id", id)
                        .put("source_timerange", seg.optJSONObject("source_timerange") == null ? NULL : seg.getJSONObject("source_timerange"))
                        .put("target_timerange", seg.getJSONObject("target_timerange")).put("volume", seg.opt("volume"));
                JSONObject text = texts.get(id);
                JSONObject media = videos.get(id);
                if (media == null) media = endings.get(id);
                if (media == null) media = audios.get(id);
                if (text != null) {
                    JSONObject body = new JSONObject(text.getString("content"));
                    line.put("text", body.optString("text")).put("background_color", text.optString("background_color"))
                            .put("text_color", text.optString("text_color")).put("transform", seg.getJSONObject("clip").optJSONObject("transform"));
                } else if (media != null) {
                    line.put("media", materialSummary(media));
                    if (videos.containsKey(id) || endings.containsKey(id)) line.put("ending", isEnding(seg, media));
                }
                segments.put(line);
            }
            tracks.put(new JSONObject().put("id", track.getString("id")).put("type", track.getString("type")).put("segments", segments));
        }
        return new JSONObject().put("draft_id", json.getString("id")).put("duration_us", json.getLong("duration"))
                .put("videos", list).put("tracks", tracks);
    }

    private static JSONObject materialSummary(JSONObject material) throws Exception {
        return new JSONObject().put("id", material.getString("id")).put("type", material.getString("type"))
                .put("path", material.optString("path")).put("duration_us", material.opt("duration"));
    }

    private static JSONObject clipMaterial(Map<String, JSONObject> videos, Map<String, JSONObject> endings,
                                           JSONObject segment) {
        String id = segment.optString("material_id");
        return videos.containsKey(id) ? videos.get(id) : endings.get(id);
    }

    private static boolean isEnding(JSONObject segment, JSONObject material) {
        return hasEndingMarker(segment) || hasEndingMarker(material);
    }

    private static boolean hasEndingMarker(JSONObject json) {
        return json != null && (json.optBoolean("is_ending")
                || ENDING_TYPES.contains(json.optString("type").toLowerCase(Locale.ROOT))
                || ENDING_TYPES.contains(json.optString("source").toLowerCase(Locale.ROOT))
                || ENDING_TYPES.contains(json.optString("category_name").toLowerCase(Locale.ROOT)));
    }

    private static int findTrack(List<JSONObject> tracks, String type) {
        for (int index = 0; index < tracks.size(); index++) {
            if (type.equals(tracks.get(index).optString("type"))) return index;
        }
        return -1;
    }

    private static JSONObject findSegment(List<JSONObject> segments, String materialId) {
        for (JSONObject segment : segments) {
            if (materialId.equals(segment.optString("material_id"))) return segment;
        }
        return null;
    }

    private static JSONObject findVideoPath(Map<String, JSONObject> videos, Path path) throws IOException {
        for (JSONObject material : videos.values()) {
            String name = material.optString("path");
            if (name.isEmpty()) continue;
            Path existing = Paths.get(name);
            if (existing.isAbsolute() && Files.isRegularFile(existing) && Files.isSameFile(existing, path)) {
                return material;
            }
        }
        return null;
    }

    private static JSONObject newTrack(JSONObject template) throws Exception {
        return copy(template.getJSONObject("track")).put("id", newId());
    }

    private static JSONObject newSegment(JSONObject template, JSONObject materials) throws Exception {
        JSONObject segment = copy(template.getJSONObject("segment")).put("id", newId());
        JSONArray refs = new JSONArray();
        JSONObject extras = template.getJSONObject("extra");
        for (Iterator<String> it = extras.keys(); it.hasNext();) {
            String name = it.next();
            JSONObject helper = copy(extras.getJSONObject(name)).put("id", newId());
            JSONArray pool = materials.optJSONArray(name);
            if (pool == null) {
                pool = new JSONArray();
                materials.put(name, pool);
            }
            pool.put(helper);
            refs.put(helper.getString("id"));
        }
        return segment.put("extra_material_refs", refs);
    }

    private static void setKeyframes(JSONObject segment, JSONObject entry, String field, String valueField,
                                     long length, long sourceOrigin, double min, double max, String... properties)
            throws Exception {
        if (!entry.has(field)) return;
        List<JSONObject> points = objects(entry.getJSONArray(field));
        if (points.size() < 2 || integer(points.get(0), "offset_us") != 0) {
            throw new IllegalArgumentException(field + " requires at least two points and must start at offset 0");
        }
        Set<String> affected = Set.of(properties);
        List<JSONObject> groups = objects(segment.getJSONArray("common_keyframes"));
        groups.removeIf(group -> affected.contains(group.optString("property_type"))
                && group.optString("material_id").isEmpty());
        for (String property : properties) {
            long previous = -1;
            JSONArray keys = new JSONArray();
            for (JSONObject point : points) {
                validateKeys(point, Set.of("offset_us", valueField));
                long offset = integer(point, "offset_us");
                if (offset <= previous || offset > length) {
                    throw new IllegalArgumentException(field + " offsets must increase within the segment");
                }
                previous = offset;
                keys.put(new JSONObject().put("curveType", "Line").put("graphID", "").put("id", newId())
                        .put("left_control", new JSONObject().put("x", 0).put("y", 0))
                        .put("right_control", new JSONObject().put("x", 0).put("y", 0)).put("string_value", "")
                        .put("time_offset", Math.addExact(sourceOrigin, offset))
                        .put("values", new JSONArray().put(number(point, valueField, min, max))));
            }
            groups.add(new JSONObject().put("id", newId()).put("keyframe_list", keys)
                    .put("material_id", "").put("property_type", property));
        }
        segment.put("common_keyframes", new JSONArray(groups));
    }

    private static void setVolume(JSONObject segment, double volume) throws Exception {
        segment.put("volume", volume).put("last_nonzero_volume", volume == 0 ? 1 : volume);
    }

    private static Path mediaPath(String value, String user, Path assets) throws IOException {
        Path requested = Paths.get(value);
        if (!requested.isAbsolute() || !Files.isRegularFile(requested, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected an existing absolute media path: " + value);
        }
        Path path = requested.toRealPath();
        if (assets.equals(path.getParent())) return path;
        Path shared = Paths.get("/storage/emulated").resolve(user).toRealPath();
        if (!path.startsWith(shared) || path.startsWith(shared.resolve("Android"))) {
            throw new IOException("External media must be in the draft user's shared media storage: " + value);
        }
        return path;
    }

    private static Path stagePath(Path source, Path assets, Map<Path, Path> imports) throws Exception {
        if (source.getParent().equals(assets)) return source;
        String name = source.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String extension = dot >= 0 && name.substring(dot + 1).matches("[A-Za-z0-9]{1,8}")
                ? name.substring(dot).toLowerCase(Locale.ROOT) : "";
        Path target = assets.resolve(fileDigest(source) + extension);
        imports.put(target, source);
        return target;
    }

    private static void stageMedia(Path destination, Path source, Directory staging,
                                   FileAttributes attrs, List<Path> created) throws Exception {
        String expected = destination.getFileName().toString().split("[.]", 2)[0];
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            try (FileInputStream input = openInputAt(destination)) {
                if (!expected.equals(fileDigest(input)) || !attrs.sameAs(FileAttributes.read(input.getFD()))) {
                    throw new IOException("Managed media does not match its expected hash or permissions: " + destination);
                }
            }
            return;
        }
        Path temp = staging.child(Paths.get("media.tmp"));
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream input = new DigestInputStream(openInput(source), hash);
             FileOutputStream output = createOutputAt(temp)) {
            input.transferTo(output);
            if (!expected.equals(hex(hash.digest()))) {
                throw new IOException("Media changed during import: " + source);
            }
            attrs.applyTo(output.getFD());
            output.getFD().sync();
        }
        // link publishes the staged inode atomically and refuses an existing destination.
        Os.link(temp.toString(), destination.toString());
        created.add(destination);
        Files.delete(temp);
    }

    private static String fileDigest(Path path) throws Exception {
        try (InputStream input = openInput(path)) {
            return fileDigest(input);
        }
    }

    private static String fileDigest(InputStream input) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        int count;
        while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
        return hex(hash.digest());
    }

    private static String digestText(String value) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] hash) {
        StringBuilder result = new StringBuilder(hash.length * 2);
        for (byte item : hash) {
            result.append(Character.forDigit((item & 255) >>> 4, 16));
            result.append(Character.forDigit(item & 15, 16));
        }
        return result.toString();
    }

    // A procfs descriptor path keeps each lookup anchored to the open parent inode.
    private static Path descriptorPath(ParcelFileDescriptor descriptor) {
        return Paths.get("/proc/self/fd", Integer.toString(descriptor.getFd()));
    }

    private static final class Directory implements AutoCloseable {
        final FileDescriptor fd;
        private final ParcelFileDescriptor alias;
        private Path stagingPath;

        Directory(Path path) throws Exception {
            fd = Os.open(path.toString(), OsConstants.O_RDONLY | OsConstants.O_NONBLOCK
                    | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) {
                    throw new IOException("Expected a directory: " + path);
                }
                alias = ParcelFileDescriptor.dup(fd);
            } catch (Exception error) {
                Os.close(fd);
                throw error;
            }
        }

        static Directory open(Path path) throws Exception {
            if (!path.isAbsolute() || !path.equals(path.normalize())) {
                throw new IOException("Expected a normalized absolute directory: " + path);
            }
            if (path.getParent() == null) return new Directory(path);
            try (Directory parent = open(path.getParent())) {
                return new Directory(parent.child(path.getFileName()));
            }
        }

        static Directory createPrivate(Directory parent) throws Exception {
            Path path = parent.child(Paths.get(".capcut-stage-" + UUID.randomUUID()));
            Os.mkdir(path.toString(), 0700);
            Directory result = new Directory(path);
            try {
                requirePrivateDirectory(result.fd);
            } catch (Exception error) {
                result.close();
                throw error;
            }
            result.stagingPath = path;
            return result;
        }

        Path child(Path name) {
            return descriptorPath(alias).resolve(name);
        }

        @Override
        public void close() throws Exception {
            try {
                if (stagingPath != null) {
                    Files.deleteIfExists(child(Paths.get("draft.json")));
                    Files.deleteIfExists(child(Paths.get("media.tmp")));
                    // Only remove the directory entry if it still names our inode.
                    StructStat opened = Os.fstat(fd);
                    StructStat named = Os.lstat(stagingPath.toString());
                    if (opened.st_dev == named.st_dev && opened.st_ino == named.st_ino) {
                        Files.delete(stagingPath);
                    }
                }
            } finally {
                try {
                    alias.close();
                } finally {
                    Os.close(fd);
                }
            }
        }
    }

    private static void requirePrivateDirectory(FileDescriptor fd) throws Exception {
        StructStat stat = Os.fstat(fd);
        if (stat.st_uid != Os.getuid() || (stat.st_mode & 07777) != 0700) {
            throw new IOException("Invalid private directory");
        }
    }

    private static FileDescriptor openRegularAt(Path path, int flags) throws Exception {
        FileDescriptor fd = Os.open(path.toString(), flags | OsConstants.O_NOFOLLOW
                | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0600);
        try {
            if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) {
                throw new IOException("Expected a regular file: " + path);
            }
            return fd;
        } catch (Exception error) {
            Os.close(fd);
            throw error;
        }
    }

    private static FileInputStream openInputAt(Path path) throws Exception {
        FileDescriptor fd = openRegularAt(path, OsConstants.O_RDONLY);
        return new FileInputStream(fd) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    closeDescriptor(fd);
                }
            }
        };
    }

    private static FileInputStream openInput(Path path) throws Exception {
        Path absolute = path.toAbsolutePath();
        try (Directory parent = Directory.open(absolute.getParent())) {
            return openInputAt(parent.child(absolute.getFileName()));
        }
    }

    private static FileOutputStream createOutputAt(Path path) throws Exception {
        FileDescriptor fd = openRegularAt(path, OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_WRONLY);
        return new FileOutputStream(fd) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    closeDescriptor(fd);
                }
            }
        };
    }

    private static void closeDescriptor(FileDescriptor fd) throws IOException {
        if (!fd.valid()) return;
        try {
            Os.close(fd);
        } catch (ErrnoException error) {
            throw new IOException(error);
        }
    }

    private static JSONObject read(Path path) throws Exception {
        try (FileInputStream input = openInput(path)) {
            return new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static JSONObject copy(JSONObject value) throws Exception {
        return new JSONObject(value.toString());
    }

    private static List<JSONObject> objects(JSONArray array) throws Exception {
        List<JSONObject> result = new ArrayList<>(array.length());
        for (int index = 0; index < array.length(); index++) result.add(array.getJSONObject(index));
        return result;
    }

    private static List<JSONObject> allSegments(List<JSONObject> tracks) throws Exception {
        List<JSONObject> result = new ArrayList<>();
        for (JSONObject track : tracks) result.addAll(objects(track.getJSONArray("segments")));
        return result;
    }

    private static Map<String, JSONObject> byId(JSONArray array) throws Exception {
        Map<String, JSONObject> result = new LinkedHashMap<>();
        if (array != null) for (JSONObject obj : objects(array)) result.put(obj.getString("id"), obj);
        return result;
    }

    private static void addStrings(Set<String> ids, JSONArray items) throws Exception {
        if (items != null) for (int i = 0; i < items.length(); i++) ids.add(items.getString(i));
    }

    private static void removeStrings(Set<String> ids, JSONArray items) throws Exception {
        if (items != null) for (int i = 0; i < items.length(); i++) ids.remove(items.getString(i));
    }

    private static JSONObject range(long start, long duration) throws Exception {
        return new JSONObject().put("start", start).put("duration", duration);
    }

    private static String newId() {
        return UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    }

    private static void validateKeys(JSONObject json, Set<String> allowed) throws Exception {
        for (Iterator<String> it = json.keys(); it.hasNext();) {
            String key = it.next();
            if (!allowed.contains(key)) throw new IllegalArgumentException("Unknown edit-plan field: " + key);
        }
    }

    private static long integer(JSONObject json, String key) throws Exception {
        return decimal(json, key).longValueExact();
    }

    private static long optionalInteger(JSONObject json, String key, long fallback) throws Exception {
        return json.has(key) ? integer(json, key) : fallback;
    }

    private static long microsFromMillis(JSONObject json, String key) throws Exception {
        return decimal(json, key).movePointRight(3).longValueExact();
    }

    private static BigDecimal decimal(JSONObject json, String key) throws Exception {
        Object value = json.get(key);
        if (!(value instanceof Number)) throw new IllegalArgumentException(key + " must be a JSON number");
        return new BigDecimal(value.toString());
    }

    private static double optionalNumber(JSONObject json, String key, double fallback, double min, double max)
            throws Exception {
        return json.has(key) ? number(json, key, min, max) : fallback;
    }

    private static double number(JSONObject json, String key, double min, double max) throws Exception {
        double value = decimal(json, key).doubleValue();
        if (value < min || value > max) throw new IllegalArgumentException(key + " is out of range " + min + "–" + max);
        return value;
    }

    private static boolean strictBoolean(JSONObject json, String key) throws Exception {
        Object value = json.get(key);
        if (!(value instanceof Boolean)) throw new IllegalArgumentException(key + " must be a JSON boolean");
        return (Boolean) value;
    }

    private static void checkRange(long start, long end, long limit, String label) {
        if (start < 0 || end <= start || end > limit) {
            throw new IllegalArgumentException(label + " range [" + start + "," + end + ") is outside [0," + limit + ")");
        }
    }

    private static final class EditLock implements AutoCloseable {
        private final FileDescriptor descriptor;
        private final FileOutputStream stream;
        private final FileLock lock;

        EditLock(Path path) throws Exception {
            descriptor = Os.open(path.toString(), OsConstants.O_CREAT | OsConstants.O_RDWR
                    | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0600);
            stream = new FileOutputStream(descriptor);
            try {
                StructStat stat = Os.fstat(descriptor);
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_uid != Os.getuid() || stat.st_nlink != 1
                        || (stat.st_mode & 0777) != 0600) {
                    throw new IOException("Invalid CapCut edit lock: " + path);
                }
                lock = stream.getChannel().lock();
            } catch (Exception error) {
                Os.close(descriptor);
                throw error;
            }
        }

        @Override
        public void close() throws Exception {
            try {
                lock.release();
            } finally {
                try {
                    stream.close();
                } finally {
                    Os.close(descriptor);
                }
            }
        }
    }

    private static final class TimedSegment {
        final long start;
        final long end;
        final JSONObject json;

        TimedSegment(long start, long end, JSONObject json) {
            this.start = start;
            this.end = end;
            this.json = json;
        }
    }

    private static final class FileAttributes {
        final int uid;
        final int gid;
        final int mode;
        final byte[] context;

        FileAttributes(int uid, int gid, int mode, byte[] context) {
            this.uid = uid;
            this.gid = gid;
            this.mode = mode;
            this.context = context;
        }

        static FileAttributes read(FileDescriptor fd) throws Exception {
            StructStat stat = Os.fstat(fd);
            try (ParcelFileDescriptor alias = ParcelFileDescriptor.dup(fd)) {
                byte[] context = Os.getxattr(descriptorPath(alias).toString(), "security.selinux");
                return new FileAttributes(stat.st_uid, stat.st_gid, stat.st_mode & 07777, context);
            }
        }

        boolean sameAs(FileAttributes other) {
            return uid == other.uid && gid == other.gid && mode == other.mode
                    && Arrays.equals(context, other.context);
        }

        void applyTo(FileDescriptor fd) throws Exception {
            Os.fchown(fd, uid, gid);
            Os.fchmod(fd, mode);
            try (ParcelFileDescriptor alias = ParcelFileDescriptor.dup(fd)) {
                Os.setxattr(descriptorPath(alias).toString(), "security.selinux", context, 0);
            }
            if (!sameAs(read(fd))) throw new IOException("Could not preserve owner, mode and SELinux context");
        }
    }

    private static final class FileMediaSource extends MediaDataSource {
        private final FileInputStream input;

        FileMediaSource(Path path) throws Exception {
            input = openInput(path);
        }

        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (size == 0) return 0;
            try {
                int count = Os.pread(input.getFD(), buffer, offset, size, position);
                return count == 0 ? -1 : count;
            } catch (ErrnoException error) {
                throw new IOException(error);
            }
        }

        @Override
        public long getSize() throws IOException {
            return input.getChannel().size();
        }

        @Override
        public void close() throws IOException {
            input.close();
        }
    }

    private static final class MediaInfo {
        final long duration;
        final int width;
        final int height;
        final boolean hasAudio;

        MediaInfo(long duration, int width, int height, boolean hasAudio) {
            this.duration = duration;
            this.width = width;
            this.height = height;
            this.hasAudio = hasAudio;
        }

        static MediaInfo read(Path path, boolean video) throws Exception {
            try (FileMediaSource source = new FileMediaSource(path);
                 MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
                retriever.setDataSource(source);
                String key = retriever.extractMetadata(video ? MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO
                        : MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
                String millis = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (!"yes".equals(key) || millis == null || Long.parseLong(millis) <= 0) {
                    throw new IOException("Could not read " + (video ? "video" : "audio") + " metadata: " + path);
                }
                boolean hasAudio = "yes".equals(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
                int width = video ? Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)) : 0;
                int height = video ? Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)) : 0;
                return new MediaInfo(Math.multiplyExact(Long.parseLong(millis), 1000), width, height, hasAudio);
            }
        }
    }
}
