package org.agentos.memory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Linear heads over the existing on-device encoder. See tools/recall/train.py. */
final class RecallModel {
    private final float[][] weights;

    RecallModel(InputStream stream) {
        try (var in = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            if (!Embedder.MODEL_ID.equals(in.readLine())) throw new IllegalStateException("Retrain recall heads");
            weights = in.lines().map(line -> {
                String[] row = line.split("\t");
                float[] values = new float[row.length];
                for (int i = 0; i < row.length; i++) values[i] = Float.parseFloat(row[i]);
                return values;
            }).toArray(float[][]::new);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private float margin(int head, float[] v) {
        float[] w = weights[head];
        float result = w[0];
        for (int i = 0; i < v.length; i++) result += v[i] * w[i + 1];
        return result;
    }

    final class Query {
        private final float[] vector;
        private final float[] topics = new float[weights.length];
        final boolean personalize;

        Query(float[] vector) {
            this.vector = vector;
            personalize = margin(0, vector) >= .15f;
            for (int i = 2; i < topics.length; i++) topics[i] = Math.max(0, margin(i, vector));
        }

        // A direct match also works outside the learned topics. Only boost a
        // shared positive topic, never a pair of negative predictions.
        float relevance(float[] v) {
            float common = 0;
            for (int i = 2; i < topics.length; i++) {
                if (topics[i] > 0) common = Math.max(common, topics[i] * margin(i, v));
            }
            return Embedder.dot(vector, v) + 1.5f * common;
        }
    }

    boolean reusable(float[] v) { return margin(1, v) >= .35f; }
}
