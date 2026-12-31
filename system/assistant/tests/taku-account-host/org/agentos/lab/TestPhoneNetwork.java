package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Opens PhoneNetwork's settings file and port to tests of its callers in other packages. */
public final class TestPhoneNetwork {
    private TestPhoneNetwork() {}

    /** The phone as the image sets it up: its automatic proxy setting names {@code port}. */
    public static PhoneNetwork automaticProxy(File directory, int port) throws IOException {
        File setting = new File(directory, "network-proxy");
        Files.writeString(setting.toPath(), "http://127.0.0.1:" + port + "\n");
        Files.createFile(new File(directory, "network-proxy.auto").toPath());
        return new PhoneNetwork(setting, port);
    }
}
