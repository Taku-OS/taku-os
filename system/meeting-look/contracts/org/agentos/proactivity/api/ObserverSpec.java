package org.agentos.proactivity.api;

/** Public v1 settled-event rule. IDs and event types belong to the producer package. */
public record ObserverSpec(String id, String name, String eventType, long quietMs,
        long cooldownMs, int maxRecords, long lookbackMs, String title, String summary, ActionSpec action,
        String hintPresentation) {
    /** Existing explicit actions keep the bottom task presentation. */
    public ObserverSpec(String id,String name,String eventType,long quietMs,long cooldownMs,
            int maxRecords,long lookbackMs,String title,String summary,ActionSpec action) {
        this(id,name,eventType,quietMs,cooldownMs,maxRecords,lookbackMs,title,summary,action,"task");
    }
    /** Existing producers retain the explicit View action and receive no execution token. */
    public ObserverSpec(String id,String name,String eventType,long quietMs,long cooldownMs,
            int maxRecords,long lookbackMs,String title,String summary) {
        this(id,name,eventType,quietMs,cooldownMs,maxRecords,lookbackMs,title,summary,null);
    }
    /** Displayed action and target for one host-attested user gesture; never an auto-start flag. */
    public record ActionSpec(String id,String label,String targetPackage,String consentCode) {
        public ActionSpec {
            if(id==null || !id.matches("[a-z][a-z0-9_-]{0,39}"))throw new IllegalArgumentException("Invalid action id");
            text(label,80);
            if(targetPackage==null || targetPackage.length()>255
                    || !targetPackage.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))
                throw new IllegalArgumentException("Invalid action target package");
            if(consentCode==null || !consentCode.matches("[a-z][a-z0-9_]{2,79}"))
                throw new IllegalArgumentException("Invalid consent code");
        }
    }
    public ObserverSpec {
        identifier(id); identifier(eventType);
        text(name,80); text(title,80); text(summary,240);
        if (!"task".equals(hintPresentation) && !"island".equals(hintPresentation))
            throw new IllegalArgumentException("Unsupported hint presentation");
        if ("island".equals(hintPresentation) && action==null)
            throw new IllegalArgumentException("Island hint requires an explicit action");
        if(quietMs<100 || quietMs>10000 || cooldownMs<1000 || cooldownMs>3600000
                || maxRecords<1 || maxRecords>16 || lookbackMs<1000 || lookbackMs>600000)
            throw new IllegalArgumentException("Rule limits are outside v1 capabilities");
    }
    public static void identifier(String value) {
        if(value==null || !value.matches("[A-Za-z][A-Za-z0-9_.-]{2,119}"))
            throw new IllegalArgumentException("Invalid identifier");
    }
    private static void text(String value,int max) {
        if(value==null || value.isBlank() || value.length()>max)
            throw new IllegalArgumentException("Invalid display text");
    }
}
