package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;

/** GeneratedFiles links its crop ledger through TaskBroker; the printer tests never write one. */
final class TaskBroker {
    static String read(File file) throws Exception { return Files.readString(file.toPath()); }
    static void write(File file, String text) throws Exception { Files.writeString(file.toPath(), text); }
}
