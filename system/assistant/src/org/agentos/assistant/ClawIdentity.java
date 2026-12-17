package org.agentos.assistant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Read the current account digest without requesting a token or a browser authorization. */
final class ClawIdentity {
    static String current() throws Exception {
        Process proc=new ProcessBuilder("/system/bin/content","query","--user","0","--uri",
                "content://org.agentos.assistant.claw.owner/owner").redirectErrorStream(true).start();
        try {
            String row=new String(proc.getInputStream().readNBytes(4096),StandardCharsets.UTF_8).trim();
            if (proc.waitFor()!=0 || !row.matches("Row: 0 owner=[0-9a-f]{64}")) throw new IOException("ACCOUNT_REQUIRED");
            return row.substring(row.indexOf('=')+1);
        } finally {proc.destroy();}
    }
}
