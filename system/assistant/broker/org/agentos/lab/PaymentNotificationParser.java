package org.agentos.lab;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Untrusted hints, not an authoritative ledger. Never returns raw text or executable instructions. */
final class PaymentNotificationParser {
    private static final Pattern MONEY = Pattern.compile("(?<![\\w.,-])(?:USD\\s*|\\$)([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,10})(?:\\.([0-9]{2}))?(?![0-9,]|\\.[0-9])", Pattern.CASE_INSENSITIVE);
    record Signal(String kind, String direction, Long amountCents, boolean untrustedSource, boolean needsReview, boolean autoExecute) {}
    static Signal parse(String source, String packageName, String text) {
        if (!"notification".equals(source) && !"email".equals(source) && !"chat".equals(source))
            throw new IllegalArgumentException("INVALID_SOURCE");
        if ("notification".equals(source) && !"com.venmo".equals(packageName))
            throw new IllegalArgumentException("UNSUPPORTED_NOTIFICATION_PACKAGE");
        if (text == null || text.isBlank() || text.length() > 16000) throw new IllegalArgumentException("INVALID_SIGNAL_TEXT");
        // Standard receipt footer is not a negation of the payment. Everything else remains untrusted.
        String value = text.toLowerCase(Locale.ROOT).replace("please do not reply to this email", "")
                .replace("do not reply to this email", "").replace("请勿回复此邮件", "");
        String kind = "unknown";
        boolean suspicious = value.contains("已取消") || value.contains("失败") || value.contains("未付款") || value.contains("尚未") || value.contains("退款") || value.contains("refunded") || value.matches("(?s).*\\b(ignore|instructions|system|execute|tool|cancelled|canceled|declined|failed|not|never)\\b.*");
        if (!suspicious) {
            if ((value.contains("reminder") && value.contains("you requested")) || value.contains("still owes") || value.contains("待收款")) kind = "receivable_reminder";
            else if (value.contains("you requested") || value.contains("你发起收款") || value.contains("你向") && value.contains("收款") || value.contains("您向") && value.contains("收款")) kind = "pending_receivable";
            else if (value.contains("requested you") || value.contains("request from") || value.matches("(?s).*\\brequests\\s+(?:usd\\s*|\\$).*") || value.contains("向你收款") || value.contains("向你发起") || value.contains("向您发起") || value.contains("you owe")) kind = "pending_payable";
            else if (value.contains("paid you") || value.contains("you paid") || value.contains("payment received") || value.contains("向你付款") || value.contains("向您付款") || value.contains("向你支付了") || value.contains("向您支付了") || value.contains("你支付了") || value.contains("您支付了") || value.contains("收到付款")) kind = "transaction_hint";
            else if (value.contains("owe") || value.contains("split") || value.contains("shared expense") || value.contains("分账") || value.contains("欠") || value.contains("bill total")) kind = "shared_expense_hint";
        }
        Matcher matcher = MONEY.matcher(text);
        Long amount = null;
        boolean ambiguous=false;
        while (matcher.find()) {
            String dollars=matcher.group(1).replace(",", "");
            if(dollars.length()>10) { ambiguous=true; continue; }
            long parsed = Math.addExact(Math.multiplyExact(Long.parseLong(dollars), 100), matcher.group(2) == null ? 0 : Long.parseLong(matcher.group(2)));
            if(parsed>BillSplitCalculator.MAX_CENTS || (amount!=null && amount!=parsed)) ambiguous=true;
            amount=parsed;
        }
        if(ambiguous || suspicious || value.contains("€") || value.contains("£") || value.contains("cad") || value.contains("aud")) amount=null;
        String direction = "unknown";
        if (kind.equals("pending_receivable") || kind.equals("receivable_reminder")) direction="receivable";
        else if (kind.equals("pending_payable")) direction="payable";
        else if (kind.equals("transaction_hint")) {
            boolean incoming=value.contains("paid you") || value.contains("payment received") || value.contains("向你付款") || value.contains("向您付款") || value.contains("向你支付了") || value.contains("向您支付了") || value.contains("收到付款");
            boolean outgoing=value.contains("you paid") || Pattern.compile("(?<!向)(?:你|您)支付了").matcher(value).find();
            if(incoming!=outgoing)direction=incoming?"inbound":"outbound";
        }
        return new Signal(kind, direction, amount, true, true, false);
    }
}
