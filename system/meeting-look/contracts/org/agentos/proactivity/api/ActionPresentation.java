// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.agentos.proactivity.api;

import java.util.HashSet;
import java.util.List;

/** Bounded text-only task status; the host chooses its surface, never an execution capability. */
public record ActionPresentation(long revision,String title,String summary,List<Action> actions,String status) {
    public static final String WORKING="working",NEEDS_ACTION="needs_action";
    /** Existing clients keep the system confirmation-card route. */
    public ActionPresentation(long revision,String title,String summary,List<Action> actions) {
        this(revision,title,summary,actions,NEEDS_ACTION);
    }
    public record Action(String id,String label,boolean primary) {
        public Action {
            if(id==null || !id.matches("[a-z][a-z0-9_-]{0,39}"))throw new IllegalArgumentException("Invalid presentation action");
            text(label,80,false);
        }
    }
    public ActionPresentation {
        if(revision<1 || revision>9007199254740991L)throw new IllegalArgumentException("Invalid presentation revision");
        if(!WORKING.equals(status)&&!NEEDS_ACTION.equals(status))throw new IllegalArgumentException("Invalid presentation status");
        text(title,160,false);text(summary,500,true);actions=List.copyOf(actions);
        if(actions.isEmpty() || actions.size()>3)throw new IllegalArgumentException("Presentation requires 1–3 actions");
        HashSet<String> ids=new HashSet<>();int primary=0;
        for(Action action:actions) {
            if(!ids.add(action.id()))throw new IllegalArgumentException("Duplicate presentation action");
            if(action.primary())primary++;
        }
        if(primary>1)throw new IllegalArgumentException("Only one primary action allowed");
    }
    private static void text(String value,int max,boolean empty) {
        if(value==null || value.length()>max || !empty && value.isBlank())throw new IllegalArgumentException("Invalid presentation text");
    }
}
