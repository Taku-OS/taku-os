package org.agentos.memory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local classifier shared by chat intake, search and notification matching.
 * The fitted coefficients live in res/raw/memory_intents.tsv. See tools/intents/train.py.
 * The model never grants access, identifies the speaker or bypasses a privacy check.
 */
final class MemoryIntents {
    enum Task { REPLY, REQUEST, SHORT }

    @FunctionalInterface
    interface Encoder {
        float[] encode(String text) throws Exception;
    }

    private final Encoder encoder;
    private final AtomicBoolean warned = new AtomicBoolean();
    private static final Pattern TOKEN = Pattern.compile("[a-z]+(?:'[a-z]+)*|[\\u3400-\\u9fff]|\\?");
    private final Map<String, float[]> words = new HashMap<>();
    private final float[][] semantic = new float[Task.values().length][384];
    private final float[] bias;

    MemoryIntents(InputStream input, Encoder encoder) {
        this.encoder = encoder;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            StringBuilder header = new StringBuilder(Embedder.MODEL_ID);
            for (Task task : Task.values()) header.append('\t').append(task);
            if (!header.toString().equals(in.readLine())) {
                throw new IllegalStateException("Retrain memory intents for the current encoder and tasks");
            }
            String line;
            while ((line = in.readLine()) != null) {
                String[] row = line.split("\t");
                float[] coefficients = new float[semantic.length];
                for (int i = 0; i < coefficients.length; i++) {
                    coefficients[i] = Float.parseFloat(row[i + 1]);
                }
                if (row[0].startsWith("@")) {
                    int dimension = Integer.parseInt(row[0].substring(1));
                    for (int i = 0; i < semantic.length; i++) semantic[i][dimension] = coefficients[i];
                } else {
                    words.put(row[0], coefficients);
                }
            }
            bias = words.remove("bias");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // A signed ridge margin, not a probability. Train on both normal and keyword-only inputs.
    float score(Task task, String text, float[] vector) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('’', '\'');
        Matcher matcher = TOKEN.matcher(normalized);
        Set<String> features = new HashSet<>();
        String previous = null;
        while (matcher.find()) {
            String token = matcher.group();
            features.add(token);
            if (previous != null) features.add(previous + "_" + token);
            previous = token;
        }

        int column = task.ordinal();
        float sum = 0;
        int count = 0;
        for (String key : features) {
            float[] weights = words.get(key);
            if (weights == null) continue;
            sum += weights[column];
            count++;
        }
        float margin = bias[column];
        if (count > 0) margin += sum / Math.sqrt(count);
        if (vector != null) margin += Embedder.dot(semantic[column], vector);
        return margin;
    }

    boolean matches(Task task, String text, float[] vector) {
        return score(task, text, vector) > 0;
    }

    // The caller has already applied policy checks. Never cache unrecorded messages.
    boolean classify(Task task, String text) {
        float[] vector = null;
        try {
            vector = encoder.encode(text);
        } catch (Exception failure) {
            // Only this observation lost its semantic features. Do not disable
            // the encoder or log input text from the exception.
            if (warned.compareAndSet(false, true)) {
                Logger.getLogger("TakuMemory").warning("Intent encoding failed ("
                        + failure.getClass().getSimpleName() + "), using lexical features");
            }
        }
        return matches(task, text, vector);
    }
}
