package org.agentos.lab;

import java.io.IOException;

/** A real confirm_action response authorizes exactly one immutable business snapshot. */
final class ForegroundApproval {
    record Binding(String owner,String action,String content,String app,String activity,String window,long keys) {}
    private final Binding binding;
    private final long expires;
    private String receipt="";
    private boolean answered,consumed;
    ForegroundApproval(Binding binding,long expires){this.binding=binding;this.expires=expires;}
    synchronized void answer(String id,boolean confirmed) {
        if(answered||consumed)return;
        answered=true;
        if(confirmed&&!id.isBlank())receipt=id;
        else consumed=true;
    }
    synchronized boolean matches(String id){return !consumed&&!receipt.isEmpty()&&receipt.equals(id);}
    synchronized void consume(String id,Binding current,long now)throws IOException {
        if(!matches(id))throw new IOException("CONFIRMATION_UNKNOWN");
        consumed=true;receipt="";
        if(now>=expires||!binding.equals(current))throw new IOException("CONFIRMATION_CHANGED");
    }
}
