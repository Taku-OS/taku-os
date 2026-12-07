package org.agentos.assistant;
public final class ForegroundAccessTest {
    private static int checks;
    private static void check(boolean expected,int uid,String[] packages,boolean signed) {
        boolean actual=ForegroundAccess.allowedIdentity(uid,packages,name->signed);
        if(actual!=expected)throw new AssertionError("uid="+uid);checks++;
    }
    public static void main(String[] args) {
        for(int uid:new int[]{0,1000,2000})check(true,uid,null,false);
        check(false,10123,new String[]{"third.party"},true);
        check(false,10123,new String[]{"third.party"},false);
        check(false,10123,new String[]{"org.agentos.forged"},false);
        check(true,10123,new String[]{"org.agentos.agent"},true);
        check(false,10123,new String[]{"org.agentos.agent","third.party"},true);
        check(false,110123,new String[]{"org.agentos.agent"},true);
        check(false,-1,new String[]{"org.agentos.agent"},true);
        check(false,10123,null,true);check(false,10123,new String[]{},true);
        System.out.println("Foreground actual-caller allowlist checks: "+checks);
    }
}
