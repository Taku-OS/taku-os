package org.agentos.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import org.json.JSONObject;

/** SystemUI accepts only bounded counters and locally defined copy. No links, media or supplied intents. */
final class ClawIsland {
    private static final String CHANNEL = "claw_work";
    private static final int ID = 3193;

    record Frame(String pill, String title, String body, int done, int total, int ttl, boolean share) {
        JSONObject payload() throws Exception {
            JSONObject compact = new JSONObject().put("b", new JSONObject().put("type","text").put("text",pill));
            JSONObject expanded = new JSONObject().put("title",title).put("body",body)
                    .put("template", total == 0 ? "basic" : "progress");
            if (total > 0) {
                double ratio = (double)done / total;
                compact.put("a",new JSONObject().put("type","progress").put("value",ratio));
                expanded.put("progress",new JSONObject().put("value",ratio));
            }
            return new JSONObject().put("version",2).put("compact",compact).put("expanded",expanded)
                    // SystemUI counts this from the very first frame, even on replacement.
                    // Notification.setTimeoutAfter below owns the shorter per-state lifetime.
                    .put("tap",share ? "open" : "expand").put("alert",share).put("timeoutS",3600);
        }
    }

    private static Frame waiting(String pill, String body) {
        return new Frame(pill,"正在发布娃娃机",body,0,0,900,false);
    }

    static Frame generation(String event) {
        if (event == null || !event.matches("[0-8]:[0-8]:[0-8]:[1-8]"))
            throw new IllegalArgumentException("INVALID_MODEL_PROGRESS");
        int figures = event.charAt(0)-'0', jobs = event.charAt(2)-'0';
        int models = event.charAt(4)-'0', n = event.charAt(6)-'0';
        if (figures > n || jobs > figures || models > jobs) throw new IllegalArgumentException("INVALID_MODEL_COUNTS");
        String pill = figures == n ? "3D 模型 " + models + "/" + n
                : jobs == 0 ? "公仔图 " + figures + "/" + n
                : "图 " + figures + "/" + n + " · 3D " + models + "/" + n;
        String body = "公仔图 " + figures + "/" + n + " · 已提交建模 " + jobs + "/" + n
                + " · 模型已就绪 " + models + "/" + n;
        return new Frame(pill, models == n ? "模型已就绪" : "正在制作娃娃机", body,
                figures + models, 2 * n, models == n ? 5 : 1200, false);
    }

    static Frame publication(String event) {
        if (event == null) throw new IllegalArgumentException("INVALID_SITE_PROGRESS");
        if (event.matches("(objects|materials):[0-9]{1,4}:[0-9]{1,4}")) {
            String[] fields = event.split(":");
            int done = Integer.parseInt(fields[1]), n = Integer.parseInt(fields[2]);
            if (n < 1 || n > 2048 || done > n) throw new IllegalArgumentException("INVALID_SITE_COUNTS");
            boolean files = fields[0].equals("objects");
            String count = done + "/" + n;
            return new Frame((files ? "上传 " : "贴纸 ") + count, "正在发布娃娃机",
                    (files ? "网页和模型已上传 " : "贴纸已核对 ") + count,done,n,900,false);
        }
        return switch (event) {
            case "start" -> waiting("准备上传","正在核对文件和发布进度");
            case "finalize" -> waiting("验证文件","已上传，正在验证构建");
            case "deploy" -> waiting("部署中","正在等待网站部署完成");
            case "verify" -> waiting("检查链接","正在确认访客可以打开娃娃机");
            case "ready" -> new Frame("点此分享","娃娃机已发布","点按后在 WhatsApp 选择收件人",0,0,600,true);
            default -> throw new IllegalArgumentException("INVALID_SITE_PROGRESS");
        };
    }

    static void show(Context context, String tag, Frame frame, String owner, String sha) throws Exception {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (frame == null) {
            nm.cancel(tag,ID);
            return;
        }
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"表情娃娃机",NotificationManager.IMPORTANCE_LOW));
        Bundle extras = new Bundle();
        extras.putString("taku.island.v2",frame.payload().toString());
        Notification.Builder builder = new Notification.Builder(context,CHANNEL)
                .setSmallIcon(frame.share ? R.drawable.taku_ic_share : R.drawable.ic_stat_taku)
                .setColor(context.getColor(R.color.taku_brand))
                .setContentTitle(frame.title).setContentText(frame.body)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true)
                .setTimeoutAfter(frame.ttl * 1000L).setShowWhen(false).addExtras(extras);
        if (frame.total > 0) builder.setProgress(frame.total,frame.done,false);
        if (frame.share) {
            Intent action = new Intent().setComponent(new ComponentName(ClawHandoff.APP,ClawHandoff.APP+".IslandShare"))
                    .setIdentifier(tag).putExtra("owner",owner).putExtra("sha",sha).putExtra("islandShare", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            builder.setContentIntent(PendingIntent.getActivity(context,ID,action,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).setAutoCancel(true);
        }
        nm.notify(tag,ID,builder.build());
    }
}
