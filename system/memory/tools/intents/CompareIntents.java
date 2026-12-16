package org.agentos.memory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;

/** Offline comparison on generated examples. Run in system/memory with the desktop ONNX runtime. */
public final class CompareIntents {
    private static final class Counts {
        int before, lexical, after, missed, falsePositive, total;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of("downloads/assets/embed");
        var counts = new EnumMap<MemoryIntents.Task, Counts>(MemoryIntents.Task.class);
        try (Embedder encoder = new Embedder(Bpe.open(dir.resolve("tokenizer.bin").toFile()),
                                            dir.resolve("model.onnx").toString())) {
            MemoryIntents heads = new MemoryIntents(
                    Files.newInputStream(Path.of("res/raw/memory_intents.tsv")), encoder::encode);
            for (String line : Files.readAllLines(Path.of(args[0]))) {
                String[] row = line.split("\t");
                var task = MemoryIntents.Task.valueOf(row[0]);
                boolean expected = row[1].equals("1");
                boolean old = row[2].equals("1");
                String text = row[3];
                boolean lexical = heads.matches(task, text, null);
                boolean current = heads.classify(task, text);
                Counts c = counts.computeIfAbsent(task, ignored -> new Counts());
                c.total++;
                if (old == expected) c.before++;
                if (lexical == expected) c.lexical++;
                if (current == expected) c.after++;
                else {
                    if (current) c.falsePositive++;
                    else c.missed++;
                    System.out.printf("%s %s %s%n", task, current ? "FP" : "FN", text);
                }
            }
        }
        counts.forEach((task, c) -> System.out.printf(
                "%s n=%d old=%d lexical=%d hybrid=%d falsePositive=%d missed=%d%n",
                task, c.total, c.before, c.lexical, c.after, c.falsePositive, c.missed));
    }
}
