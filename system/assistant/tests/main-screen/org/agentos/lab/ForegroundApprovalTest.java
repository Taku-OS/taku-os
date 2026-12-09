package org.agentos.lab;

import java.io.IOException;
import java.util.List;

public final class ForegroundApprovalTest {
    private static int checks;
    static ForegroundApproval.Binding bound(){return new ForegroundApproval.Binding("owner","send exact text","pixels+tree","app","activity","window",3);}
    static void denied(String code,ForegroundApproval proof,String receipt,ForegroundApproval.Binding current,long now)throws Exception {
        try{proof.consume(receipt,current,now);throw new AssertionError("expected refusal");}
        catch(IOException failure){if(!code.equals(failure.getMessage()))throw failure;checks++;}
    }
    public static void main(String[] args)throws Exception {
        var proof=new ForegroundApproval(bound(),100);
        denied("CONFIRMATION_UNKNOWN",proof,"invented",bound(),1);
        proof.answer("actual-user-response",true);
        denied("CONFIRMATION_UNKNOWN",proof,"invented",bound(),2);
        proof.consume("actual-user-response",bound(),3);checks++;
        denied("CONFIRMATION_UNKNOWN",proof,"actual-user-response",bound(),4);
        proof.answer("another-response",true);
        denied("CONFIRMATION_UNKNOWN",proof,"another-response",bound(),5);
        for(boolean accepted:List.of(false,true)) {
            var expired=new ForegroundApproval(bound(),100);expired.answer("user",accepted);
            denied(accepted?"CONFIRMATION_CHANGED":"CONFIRMATION_UNKNOWN",expired,"user",bound(),100);
            denied("CONFIRMATION_UNKNOWN",expired,"user",bound(),50);
        }
        var changes=List.of(
            new ForegroundApproval.Binding("other","send exact text","pixels+tree","app","activity","window",3),
            new ForegroundApproval.Binding("owner","send DIFFERENT text","pixels+tree","app","activity","window",3),
            new ForegroundApproval.Binding("owner","send exact text","changed pixels","app","activity","window",3),
            new ForegroundApproval.Binding("owner","send exact text","pixels+tree","other","activity","window",3),
            new ForegroundApproval.Binding("owner","send exact text","pixels+tree","app","other","window",3),
            new ForegroundApproval.Binding("owner","send exact text","pixels+tree","app","activity","other",3),
            new ForegroundApproval.Binding("owner","send exact text","pixels+tree","app","activity","window",4));
        for(var changed:changes) {
            var grant=new ForegroundApproval(bound(),100);grant.answer("user",true);
            denied("CONFIRMATION_CHANGED",grant,"user",changed,1);
            denied("CONFIRMATION_UNKNOWN",grant,"user",bound(),2);
        }
        System.out.println("Foreground exact confirmation/one-use checks: "+checks);
    }
}
