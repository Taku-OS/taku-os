package org.agentos.lab;

import android.os.Bundle;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** The installer's answers as LocalAppUpload reports them: the user's choice as a result, anything else as a coded failure. */
public final class LocalAppUploadTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    /** An installer that takes the upload and then answers `status` with [state], [code] and [error]. */
    private static LocalAppUpload.Installer installer(String state, String code, String error) {
        return (method, arg, extras) -> {
            Bundle reply = new Bundle();
            switch (method) {
                case "begin" -> reply.putString("id", "job");
                case "status" -> {
                    reply.putString("state", state);
                    reply.putString("package", "org.agentos.localapp.test");
                    reply.putString("error", error);
                    if (code != null) reply.putString("code", code);
                }
                default -> { }
            }
            return reply;
        };
    }

    private static String failure(LocalAppUpload.Installer installer, Path apk) throws Exception {
        try (FileChannel channel = FileChannel.open(apk, StandardOpenOption.READ)) {
            LocalAppUpload.submit(installer, channel, "thread-1", "org.agentos.localapp.test", name -> { });
        } catch (LocalAppUpload.Failure failed) {
            return failed.code();
        }
        throw new AssertionError("The upload did not fail");
    }

    private static LocalAppUpload.Result result(LocalAppUpload.Installer installer, Path apk) throws Exception {
        try (FileChannel channel = FileChannel.open(apk, StandardOpenOption.READ)) {
            return LocalAppUpload.submit(installer, channel, "thread-1", "org.agentos.localapp.test", name -> { });
        }
    }

    public static void main(String[] args) throws Exception {
        Path apk = Files.writeString(Path.of(args[0], "upload.apk"), "apk");
        check(result(installer("installed", "", ""), apk).installed(), "Installed");
        check(!result(installer("cancelled", "", ""), apk).installed(), "The user declined: a result, not a failure");

        check("APPROVAL_TIMEOUT".equals(failure(installer("failed", "APPROVAL_TIMEOUT", "Approval card expired"), apk)),
                "An approval nobody answered keeps its code");
        check("APPROVAL_FAILED".equals(failure(installer("failed", "APPROVAL_FAILED", "Display unavailable"), apk)),
                "A card that could not show keeps its code");
        check("INSTALL_FAILED".equals(failure(installer("failed", "INSTALL_FAILED", "Android install status 1"), apk)),
                "A failed install keeps its code");
        check("INSTALL_FAILED".equals(failure(installer("failed", null, "SecurityException: x"), apk)),
                "An installer without codes fails as a failed install");
        check("INSTALL_FAILED".equals(failure(installer("failed", "SOMETHING_NEW", "x"), apk)),
                "An unknown code fails as a failed install");

        check("INSTALLER_BUSY".equals(failure((method, arg, extras) -> { throw new IllegalStateException("INSTALLER_BUSY"); }, apk)),
                "A busy installer is told apart from a refused request");
        check("INSTALL_FAILED".equals(failure((method, arg, extras) -> { throw new SecurityException("Invalid install owner"); }, apk)),
                "A refused request failed the install");
        check("INSTALL_FAILED".equals(failure((method, arg, extras) -> { throw new IOException("Local app installer unavailable"); }, apk)),
                "An unreachable installer failed the install");
        System.out.println("LocalAppUploadTest: " + checks + " checks passed");
    }
}
