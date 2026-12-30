package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.agentos.lab.SmsConfirmation;
import org.json.JSONObject;

/** Independent wire reader checks byte boundaries, WSP lengths, charset and mandatory OMA headers. */
public final class SmsMmsPduTest {
    private static int checks;
    private static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    interface Work { void run() throws Exception; }
    private static void fails(String code,Work work)throws Exception{
        try{work.run();throw new AssertionError(code);}catch(IllegalArgumentException expected){check(code.equals(expected.getMessage()),expected.toString());}
    }
    private static final class Wire {
        final byte[] data; int p;
        Wire(byte[] data){this.data=data;}
        int octet(){check(p<data.length,"No read beyond PDU");return data[p++]&255;}
        void expect(int n){check(octet()==n,"Expected wire octet "+Integer.toHexString(n));}
        int uintvar(){int n=0,b;do{b=octet();n=(n<<7)|(b&127);}while((b&128)!=0);return n;}
        int length(){int n=octet();return n==31?uintvar():n;}
        String text(){if((data[p]&255)==127)p++;int start=p;while(octet()!=0){}return new String(data,start,p-start-1,StandardCharsets.UTF_8);}
    }
    static void decode(String caption,byte[] image,String mime,String filename)throws Exception{
        byte[] pdu=SmsMmsPdu.encode("+12025550123",caption,image,mime,filename,"test-transaction");Wire w=new Wire(pdu);
        w.expect(0x8c);w.expect(0x80);w.expect(0x98);check(w.text().equals("test-transaction"),"Transaction ID");
        w.expect(0x8d);w.expect(0x92);w.expect(0x89);w.expect(1);w.expect(0x81);
        w.expect(0x97);int addressLength=w.length(),addressStart=w.p;w.expect(0xea);
        check(w.text().equals("+12025550123/TYPE=PLMN") && w.p-addressStart==addressLength,"Encoded UTF-8 PLMN To");
        w.expect(0x8a);w.expect(0x80);w.expect(0x86);w.expect(0x81);w.expect(0x90);w.expect(0x81);w.expect(0x84);w.expect(0xa3);
        int parts=w.uintvar();check(parts==(caption.isEmpty()?1:2),"Multipart count excludes empty caption");
        for(int i=0;i<parts;i++){
            boolean text=!caption.isEmpty()&&i==0;
            int headerLength=w.uintvar(),bodyLength=w.uintvar(),start=w.p;
            int typeLength=w.length(),typeStart=w.p;
            check(w.text().equals(text?"text/plain":mime),"Per-part MIME");
            if(text){w.expect(0x81);w.expect(0xea);}
            w.expect(0x85);check(w.text().equals(text?"caption.txt":filename),"Named content type");
            check(w.p-typeStart==typeLength,"Exact WSP content-type length");
            w.expect(0x8e);check(w.text().equals(text?"caption.txt":filename),"Content-Location");
            check(w.p-start==headerLength,"Header length independent of byte values");
            byte[] expected=text?caption.getBytes(StandardCharsets.UTF_8):image;
            check(bodyLength==expected.length,"UTF-8/binary byte length");
            check(Arrays.equals(Arrays.copyOfRange(pdu,w.p,w.p+bodyLength),expected),"Exact attachment/caption bytes");w.p+=bodyLength;
        }
        check(w.p==pdu.length,"No hidden trailing data");
    }
    public static void main(String[] ignored)throws Exception{
        for(String mime:SmsMmsPdu.IMAGE_TYPES)for(String caption:new String[]{"","Caption","中文😀".repeat(150)})
            for(int size:new int[]{1,127,128,16384,SmsMmsPdu.MAX_IMAGE_BYTES})decode(caption,new byte[size],mime,"图片".repeat(40)+".jpg");
        for(Object caption:new Object[]{"bad\ntext","bad\u0001text","bad\u202etext","bad\ud800","x".repeat(1001),JSONObject.NULL})
            fails("INVALID_SMS_BODY",()->SmsConfirmation.mmsBody(caption));
        check(SmsConfirmation.mmsBody(null).isEmpty() && SmsConfirmation.mmsBody("").isEmpty(),"Optional empty caption");
        fails("INVALID_MMS_PDU",()->SmsMmsPdu.encode("+12025550123","",new byte[0],"image/png","a.png","t"));
        fails("INVALID_MMS_PDU",()->SmsMmsPdu.encode("+12025550123","",new byte[1_048_577],"image/png","a.png","t"));
        fails("INVALID_MMS_PDU",()->SmsMmsPdu.encode("+12025550123","",new byte[1],"application/octet-stream","a.png","t"));
        for(String name:new String[]{"../a.png","a\u202e.png","a\0.png","a\n.png"})fails("INVALID_MEDIA",()->SmsMmsPdu.safeFilename(name));
        JSONObject request=new JSONObject().put("address","+12025550123").put("body","").put("mediaId",7).put("attachmentSha256","a".repeat(64));
        fails("SMS_CONFIRMATION_REQUIRED",()->SmsStore.call(null,"send_mms",request));
        String decision=UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","taku_phone.sms").put("arguments",new JSONObject(request.toString()).put("action","send_mms")));
        String voucher=UiConfirmationVouchers.issue("mms-card","thread","turn",decision);
        request.put("confirmation",new JSONObject().put("key","mms-card").put("threadId","thread").put("turnId","turn").put("voucher",voucher));
        for(Object[] mutation:new Object[][]{{"address","+12025550999"},{"body","swapped"},{"mediaId",8},{"attachmentSha256","b".repeat(64)},{"contactId",42},{"threadId",42}})
            fails("SMS_CONFIRMATION_REQUIRED",()->SmsStore.consumeMmsConfirmation(new JSONObject(request.toString()).put((String)mutation[0],mutation[1])));
        JSONObject wrongTurn=new JSONObject(request.toString());wrongTurn.getJSONObject("confirmation").put("turnId","other");
        fails("SMS_CONFIRMATION_REQUIRED",()->SmsStore.consumeMmsConfirmation(wrongTurn));
        SmsStore.consumeMmsConfirmation(request);
        fails("SMS_CONFIRMATION_REQUIRED",()->SmsStore.call(null,"send_mms",request)); // Replay fails before any resolver.
        check(SmsMmsAttachment.digest(new byte[]{'a','b','c'}).equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),"Known SHA-256 attachment vector");
        byte[] bytes={1,2,3};String digest=SmsMmsAttachment.digest(bytes);
        SmsMmsAttachment.Image image=new SmsMmsAttachment.Image(7,"image/png",bytes,1,1,digest);
        SmsMmsAttachment.verify(image,digest);bytes[1]=9;
        SmsMmsAttachment.Image changed=new SmsMmsAttachment.Image(7,"image/png",bytes,1,1,SmsMmsAttachment.digest(bytes));
        fails("MEDIA_CHANGED",()->SmsMmsAttachment.verify(changed,digest));
        System.out.println("SmsMmsPduTest: "+checks+" checks passed (no carrier/device)");
    }
}
