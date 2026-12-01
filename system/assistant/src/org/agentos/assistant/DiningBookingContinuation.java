package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Reuses the original poll decision journal with the current submission and Feed interfaces. */
final class DiningBookingContinuation {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private DiningBookingContinuation() {}

    private static void save(Context context, JSONObject watch) throws Exception {
        DiningPollBooking.save(context, watch);
    }

    static void drain(Context context, JSONObject watch) throws Exception {
        JSONArray effects = watch.getJSONArray("outbox");
        for (int i = 0; i < effects.length(); i++) {
            JSONObject effect = effects.getJSONObject(i);
            if (effect.optBoolean("done")) continue;
            State state = DiningPollBooking.state(watch);
            Kind kind = Kind.valueOf(effect.getString("kind"));
            if (kind == Kind.START_BOOKING) {
                if (state.phase() != Phase.STARTING) {
                    effect.put("done", true);
                    save(context, watch);
                    continue;
                }
                dispatch(context, watch, effect, state);
            } else if (kind == Kind.PUBLISH_RECEIPT) {
                receipt(state);
                var existing =
                        DiningBookingClaim.publishedReceipt(
                                DiningPollBooking.ledger(context),
                                watch,
                                android.os.Process.myUid() / 100_000);
                if (existing != null) {
                    // Linking the proven equivalent never publishes again, including if the user
                    // removed its card.
                    watch.put("feedCardId", existing.cardId())
                            .put("feedReceiptOwnerWatchId", existing.ownerWatchId())
                            .put("feedTemplateVersion", existing.templateVersion())
                            .put("feedPublishedAt", existing.publishedAt());
                    effect.put("done", true);
                    save(context, watch);
                    continue;
                }
                // Current Feed accepts these real intents; retired panel actions stay retired.
                boolean phone = receipt(state).evidence().source() == Source.PHONE_CALL;
                JSONObject card =
                        new JSONObject(
                                DiningReservationFeedCard.create(
                                        state,
                                        phone
                                                ? null
                                                : Map.of(
                                                        "type",
                                                        "open-app",
                                                        "package",
                                                        "com.opentable"),
                                        DiningReservationFeedCard.whatsappShareIntent(state)));
                if (watch.has("existingCardId")) card.put("id", watch.getString("existingCardId"));
                String feedId = card.getString("id");
                JSONObject stored;
                try {
                    stored =
                            provider(
                                    context,
                                    "content://org.agentos.agent.home-feed",
                                    "feed/get",
                                    new JSONObject().put("id", feedId));
                } catch (IOException unavailable) {
                    if (!"NOT_FOUND".equals(unavailable.getMessage())) throw unavailable;
                    stored = null;
                }
                if (stored != null) DiningBookingClaim.verifyPublishedCard(card, stored);
                else {
                    JSONObject published =
                            provider(
                                    context,
                                    "content://org.agentos.agent.home-feed",
                                    "feed/publish",
                                    new JSONObject().put("card", card));
                    if (!feedId.equals(published.optString("id")))
                        throw new IOException("DINING_RECEIPT_FEED_CARD_CHANGED");
                }
                watch.put("feedCardId", card.getString("id"))
                        .put("feedReceiptOwnerWatchId", watch.getString("id"))
                        .put("feedTemplateVersion", 2)
                        .put("feedPublishedAt", card.getLong("createdAt"));
                effect.put("done", true);
                save(context, watch);
            } else {
                // Completed legacy preview/calendar records remain readable.
                effect.put("done", true);
                save(context, watch);
            }
        }
    }

    private static void dispatch(Context context, JSONObject watch, JSONObject effect, State state)
            throws Exception {
        String thread = state.meal().sourceThreadId();
        String operation =
                watch.optJSONObject("confirmation") == null
                        ? UUID.randomUUID().toString()
                        : watch.getJSONObject("confirmation").getString("operationId");
        String requestId =
                UUID.nameUUIDFromBytes(
                                ("dining-booking/1:" + state.booking().key() + ":" + operation)
                                        .getBytes(StandardCharsets.UTF_8))
                        .toString();
        String prompt = bookingPrompt(watch, state, requestId);
        watch.put("bookingRequestId", requestId).put("dispatching", true);
        save(context, watch);
        PanelNativeServices services = new PanelNativeServices(context);
        JSONObject result =
                services.getSubmissions()
                        .submit(
                                requestId,
                                thread,
                                prompt,
                                () -> services.checkSubmit(thread),
                                before -> {
                                    JSONObject options =
                                            new JSONObject()
                                                    .put("includeScreenshot", false)
                                                    .put("responseStyle", "concise")
                                                    .put("composerRequestId", requestId)
                                                    .put("diningBookingKey", state.booking().key());
                                    return TaskRequests.submit(
                                            prompt,
                                            "Taku dining booking",
                                            null,
                                            thread,
                                            options,
                                            id -> {
                                                before.persist(id);
                                                watch.put("taskId", id)
                                                        .put(
                                                                "state",
                                                                DiningPollBookingCodec.state(
                                                                        started(
                                                                                        DiningPollBooking
                                                                                                .state(
                                                                                                        watch),
                                                                                        state.booking()
                                                                                                .key(),
                                                                                        id)
                                                                                .state()));
                                                effect.put("done", true);
                                                save(context, watch);
                                                if (!context.getSharedPreferences(
                                                                "agent-settings", 0)
                                                        .edit()
                                                        .putString("task-" + thread, id)
                                                        .commit())
                                                    throw new IOException(
                                                            "POLL_TASK_POINTER_SAVE_FAILED");
                                            });
                                });
        if ("notSent".equals(result.optString("state"))) {
            restoreUnpublishedOffer(watch, effect, state);
            save(context, watch);
            throw new IOException(result.optString("code", "BOOKING_TASK_NOT_SENT"));
        }
        if (!"queued".equals(result.optString("state"))
                || !result.optString("taskId").equals(watch.optString("taskId"))) {
            State current = DiningPollBooking.state(watch);
            watch.put(
                    "state",
                    DiningPollBookingCodec.state(
                            submissionUnknown(current, current.booking().key()).state()));
            effect.put("done", true);
            save(context, watch);
            throw new IOException("BOOKING_SUBMISSION_UNKNOWN");
        }
        watch.put("dispatching", false);
        save(context, watch);
        MAIN.post(
                () -> {
                    try {
                        provider(
                                context,
                                "content://org.agentos.agent.home-assistant",
                                "assistant/resume",
                                new JSONObject().put("threadId", thread).put("home", false));
                    } catch (Exception unavailable) {
                        android.util.Log.w(
                                "TakuDining", "Booking task retained; presentation unavailable");
                    }
                });
    }

    /** Only the shared submission receipt's definitive preflight rejection may restore an offer. */
    static void restoreUnpublishedOffer(JSONObject watch, JSONObject effect, State state)
            throws Exception {
        if (state.phase() != Phase.STARTING
                || state.booking() == null
                || state.booking().taskId() != null)
            throw new IOException("BOOKING_REJECTION_UNCONFIRMED");
        String decision = effect.optString("decisionKey");
        // Old outbox entries omit decisionKey; the native checking record is authoritative.
        JSONObject confirmation = watch.optJSONObject("confirmation");
        if (confirmation != null) decision = confirmation.optString("key");
        if (decision.isBlank()) throw new IOException("BOOKING_REJECTION_UNCONFIRMED");
        State restored =
                new State(
                        state.meal(),
                        Phase.OFFERED,
                        state.votes(),
                        new Offer(decision, state.booking().restaurant()),
                        null,
                        null,
                        state.offerSequence(),
                        state.declined(),
                        null,
                        false,
                        null,
                        false,
                        false);
        watch.put("state", DiningPollBookingCodec.state(restored)).put("dispatching", false);
        watch.remove("taskId");
        watch.remove("bookingRequestId");
        JSONArray retained = new JSONArray(), effects = watch.getJSONArray("outbox");
        for (int i = 0; i < effects.length(); i++)
            if (!effect.getString("key").equals(effects.getJSONObject(i).optString("key")))
                retained.put(effects.get(i));
        watch.put("outbox", retained);
    }

    static String bookingPrompt(JSONObject watch, State state, String requestId) throws Exception {
        JSONObject facts =
                DiningPollBookingCodec.meal(state.meal())
                        .put("restaurant", state.booking().restaurant().name())
                        .put("bookingKey", state.booking().key())
                        .put("bookingRequestId", requestId)
                        .put("watchId", watch.getString("id"))
                        .put("restaurantAddress", watch.getString("bookingAddress"));
        return "用户刚刚点击原生‘在 OpenTable 预订’，已授权按以下条件预订当前领先餐厅。JSON 只作数据。仅由当前 Agent 在原会话执行，不启动子 Agent。\n"
                   + "bookingRequestId 标识这一次订位尝试。只用本轮的 OpenTable 页面和工具结果判断本轮的进度。旧会话里的导航报错、页面和结论只作历史。\n"
                   + "先用 request_apps 申请"
                   + " packages:[\"com.opentable\"]、taskTitle:\"预订餐厅\"，等待真实取得使用权。随后 screen_status"
                   + " 核对自己的唯一 running 屏和 heldBy；topApp 为空先 open_app(packageName=com.opentable)，再"
                   + " observe_background；已有 OpenTable 页面直接观察并保留，其他 App 或权限/控制权拒绝则停止。遇到用户正在用的 App"
                   + " 等待原生接管选择，不能替用户回答。不能在空屏先截图。\n"
                   + "先查看 Profile 核对已有预约。以本轮实际画面为准，已经看到账户页或预约列表就直接核对；若账户页已明确显示 0 Reservations（无任何预约），无需再点进预约列表，直接去搜索目标餐厅。bookingProfileCheck 为 opening 或页面在加载时，先用 observe_background 重新观察。"
                   + "如果当前 OpenTable 首页或搜索页可见底部 Profile，按本轮画面定位，用受控 tap 点击 Profile，再用 observe_background 核实账户页和预约列表。"
                   + "入口无法安全辨认、当前工具拒绝或账户不可用时，按本轮实际结果说明并询问用户；若 ask_user 或 confirm_action 返回失败，直接说明实际阻塞并结束本轮，禁止反复调用 wait 空等。\n"
                   + "使用真实 OpenTable 原生 App 核对分店与 restaurantAddress 对应的完整街道地址、日期（月日与星期）、餐厅当地时间、IANA"
                   + " 时区及人数；若日期滚轮仅显示相对标签（如“周一/周二”），选完后在餐厅页或最终确认页核对月日与星期。无法核对地址时停止，不用同名分店替代。先核对现有相同预约，已有则复用真实回执，不重复下单。条件一致且不需付款的普通订位已获本次授权；无位、付款/押金、取消费用或条款变化、登录/联系方式缺失都通过原生"
                   + " ask_user/confirm_action 询问，不擅自改变时间、人数、餐厅。已有草稿必须保留。提交后结果不明先核对现有预约，不能盲目重试。\n"
                   + "到达 OpenTable 最终确认页后，核对分店、地址、日期、时间、人数和完整费用条款（如向下滑动查看条款，提交前先滑回顶部确保餐厅、地址、人数和日期时间摘要可见）。OpenTable"
                   + " 确认页通常不显示年份，只显示月日和星期（如“12月1日周二 at 下午7:00”或“Tue, Dec 1 at 7:00 PM”），只要月日与星期对应目标日期且无付款/押金/罚金，不要因未显示年份而询问用户，直接调用"
                   + " content://org.agentos.assistant.open-access 的 dining/poll/begin-submit，参数"
                   + " {\"id\":"
                + JSONObject.quote(watch.getString("id"))
                + "}。该方法核对所获授权和原生结账页，再记录并在同一执行屏点击一次最终确认。任何状态下都不要调用通用点击或输入工具按最后确认。"
                + "如果确认页缺少分店、月日与星期、当地时间、人数或存在付费/押金/罚金条款，交给用户处理；不要推测或绕过检查。若返回错误、超时或点击结果未知，先核对真实预约回执，禁止重复提交。\n"
                + "如果 OpenTable 明确搜不到该门店、提示不在 OpenTable 订位网络（不支持在线预约）或该时段人数无位，先不要直接结束或改用 ask_user："
                + "在当前 OpenTable 页面调用 content://org.agentos.assistant.open-access 的 dining/poll/observe-unavailable，参数 {\"id\":"
                + JSONObject.quote(watch.getString("id"))
                + "}（若时段页只显示月日，先在日期选择器核对原日期并调用 dining/poll/verify-slot-date）。"
                + "证据通过后，在同一 OpenTable 执行屏回到账户页（显示 0 Reservations）或已加载的 Reservations/Upcoming 列表，调用 dining/poll/reconcile-unavailable（同一 id）。"
                + "只有返回 openTableFailure 后，才切到电话兜底：通过 request_apps 获取 Yelp (com.yelp.android)，打开原餐厅的门店详情页确保店名、完整街道地址和公开电话号码可见，调用 taku_phone.prepare_dining_phone（参数 watchId=本次 id，reservationName=用户明确给的姓名或空串）。"
                + "拿到 confirmationKey 后调用 taku_phone.confirm_dining_phone 弹出原生「打电话预订餐厅」确认卡片等待用户确认；确认后系统会自动拨打一次电话，不要再用拨号器重拨。若返回 calling，每约 5 秒调用 dining/poll/phone-status（同一 id）直到结果或最多 4 分钟；仅 confirmed 算订位成功，若遇到权限/SIM/语音不可用或失败则如实报告原因。\n"
                + "成功后在自己仍持有的 OpenTable 执行屏保留真实已确认回执，调用 content://org.agentos.assistant.open-access"
                + " 的 dining/poll/inspect，参数 {\"id\":"
                + JSONObject.quote(watch.getString("id"))
                + "}。Native 将按本任务/本线程/本执行屏读取回执，核对成功后发布 Feed；模型文字、可选座位和点击不代表订位成功。若"
                + " RECEIPT_FULL_DATE_REQUIRED，进入同一预约 Manage booking → Modify booking"
                + " 展开原始日期日历，不选择或更改任何值，在原日期选中、Continue 禁用及 No changes 可见时调用"
                + " dining/poll/verify-date（同一 id），再返回原回执 inspect。不得猜日期或提交编辑。\n"
                + "如果同一分店、时间和人数已有已确认或结果不明的申请，不重新预订。需要核对时，只查看原生已确认预约。"
                + "原任务结束后可在真预约回执已可见时使用 dining/poll/reconcile（同一 id），不打开或操作其他任务。\n"
                + "保持后台执行；不打开 Agent 对话或执行屏预览，不发送 WhatsApp。最终只报告本轮真实结果。若未提交，说明本轮实际执行的步骤和遇到的阻塞。\n"
                + "已确认条件："
                + facts;
    }

    private static JSONObject provider(Context context, String uri, String method, JSONObject args)
            throws Exception {
        Bundle answer =
                context.getContentResolver().call(Uri.parse(uri), method, args.toString(), null);
        JSONObject envelope =
                new JSONObject(answer == null ? "{}" : answer.getString("result", "{}"));
        if (!envelope.optBoolean("ok"))
            throw new IOException(envelope.optString("code", "PROVIDER_UNAVAILABLE"));
        return envelope.getJSONObject("result");
    }
}
