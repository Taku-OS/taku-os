package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Local receipt hints and exact-cent splits. No launcher, ledger or payment actions. */
final class PaymentSplitTool {
    static boolean observation(String action) {
        return Set.of("calculate_split", "parse_payment_signals").contains(action);
    }
    static JSONObject execute(JSONObject args) throws Exception {
        String action = args.getString("action");
        JSONObject result = new JSONObject().put("autoExecute", false).put("submitted", false);
        switch (action) {
            case "calculate_split": {
                keys(args, "action", "subtotalCents", "taxCents", "tipCents", "participants", "splitMode", "values");
                List<String> people = strings(args.getJSONArray("participants"));
                if (new HashSet<>(people).size() != people.size()) throw new IllegalArgumentException("DUPLICATE_PARTICIPANT");
                for (String person : people) if (person.isBlank() || person.length() > 80) throw new IllegalArgumentException("INVALID_PARTICIPANT");
                long[] values = null;
                if (args.has("values")) {
                    JSONArray array = args.getJSONArray("values"); values = new long[array.length()];
                    for (int i = 0; i < values.length; i++) values[i] = integer(array.get(i));
                }
                BillSplitCalculator.Split split = BillSplitCalculator.calculate(integer(args.get("subtotalCents")),
                        optionalCents(args,"taxCents"), optionalCents(args,"tipCents"), people.size(), args.getString("splitMode"), values);
                JSONArray shares = new JSONArray(), extras = new JSONArray();
                for (int i = 0; i < people.size(); i++) shares.put(new JSONObject().put("participant",people.get(i)).put("cents",split.sharesCents()[i]));
                for (long index : split.remainderRecipients()) extras.put(people.get((int)index));
                return result.put("currency","USD").put("totalCents",split.totalCents()).put("shares",shares)
                        .put("remainderCentRecipients",extras).put("rounding","largest remainder; input-order ties")
                        .put("taxTipAllocation","same proportions as subtotal");
            }
            case "parse_payment_signals": {
                keys(args,"action","source","packageName","text","sender");
                if (args.has("sender") && !"venmo@venmo.com".equalsIgnoreCase(args.getString("sender")))
                    throw new IllegalArgumentException("UNSUPPORTED_PAYMENT_SENDER");
                PaymentNotificationParser.Signal signal = PaymentNotificationParser.parse(args.getString("source"),args.optString("packageName"),args.getString("text"));
                return result.put("kind",signal.kind()).put("direction",signal.direction()).put("source",args.getString("source")).put("status","unverified").put("amountCents",signal.amountCents()==null?JSONObject.NULL:signal.amountCents())
                        .put("untrustedSource",true).put("needsReview",true).put("authoritativeLedger",false)
                        .put("reminderSuggestion",Set.of("receivable_reminder","pending_receivable").contains(signal.kind())
                                ? "Review the original request and its current status before reminding anyone." : "")
                        .put("currency","USD");
            }
            default: throw new IllegalArgumentException("INVALID_PAYMENT_ACTION");
        }
    }
    private static long optionalCents(JSONObject args,String key) throws Exception { return args.has(key)?integer(args.get(key)):0; }
    static long integer(Object value) {
        if (!(value instanceof Integer) && !(value instanceof Long)) throw new IllegalArgumentException("INTEGER_CENTS_REQUIRED");
        return ((Number)value).longValue();
    }
    private static List<String> strings(JSONArray array) throws Exception {
        if (array.length() < 1 || array.length() > 100) throw new IllegalArgumentException("INVALID_LIST_SIZE");
        List<String> result = new ArrayList<>();
        for (int i=0;i<array.length();i++) { Object v=array.get(i); if (!(v instanceof String)) throw new IllegalArgumentException("STRING_REQUIRED"); result.add((String)v); }
        return result;
    }
    private static void keys(JSONObject args,String... allowed) {
        Set<String> keys=Set.of(allowed);
        java.util.Iterator<String> fields=args.keys();
        while(fields.hasNext()) if (!keys.contains(fields.next())) throw new IllegalArgumentException("UNKNOWN_PAYMENT_FIELD");
    }
    static JSONObject schema() throws Exception {
        JSONObject props = new JSONObject()
                .put("action",new JSONObject().put("type","string").put("enum",new JSONArray(List.of("calculate_split","parse_payment_signals"))))
                .put("splitMode",new JSONObject().put("type","string").put("enum",new JSONArray(List.of("equal","weights","items"))));
        for (String key:List.of("subtotalCents","taxCents","tipCents")) props.put(key,new JSONObject().put("type","integer").put("minimum",0).put("maximum",BillSplitCalculator.MAX_CENTS));
        for (String key:List.of("source","packageName","text","sender")) props.put(key,new JSONObject().put("type","string").put("maxLength",key.equals("text")?16000:280));
        for (String key:List.of("participants","values")) props.put(key,new JSONObject().put("type","array").put("minItems",1).put("maxItems",100).put("items",new JSONObject().put("type",key.equals("values")?"integer":"string")));
        return props;
    }
}
