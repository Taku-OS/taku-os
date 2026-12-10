package org.agentos.lab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Missing image components must reach Feed callers as actionable, secret-free errors. */
public final class MagpieGatewayAuthTest {
    private static void rejects(Path root, String code) throws Exception {
        try {
            MagpieGatewayAuth.bearerHeader(root.toFile());
            throw new AssertionError("Expected " + code);
        } catch (IOException expected) {
            if (!code.equals(expected.getMessage())) throw new AssertionError(expected);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("magpie-gateway-auth-test");
        Path key = root.resolve(MagpieGatewayAuth.KEY_NAME);
        try {
            rejects(root, "MODEL_GATEWAY_NOT_READY");
            for (String value : new String[]{"", "not-a-token", "a".repeat(63), "A".repeat(64)}) {
                Files.writeString(key, value);
                rejects(root, "MODEL_GATEWAY_INVALID");
            }
            String sample = "a1".repeat(32);
            Files.writeString(key, sample + "\n");
            if (!("Bearer " + sample).equals(MagpieGatewayAuth.bearerHeader(root.toFile()))) {
                throw new AssertionError("Valid gateway credential was not preserved");
            }
            Files.delete(key);
            Files.createDirectory(key);
            rejects(root, "MODEL_GATEWAY_NOT_READY");
            System.out.println("PASS MagpieGatewayAuthTest: 7 checks");
        } finally {
            Files.deleteIfExists(key);
            Files.deleteIfExists(root);
        }
    }
}
