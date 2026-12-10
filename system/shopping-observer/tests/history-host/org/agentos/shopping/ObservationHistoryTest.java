// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** Runs the actual durable history adapter against in-memory Android storage. */
public final class ObservationHistoryTest {
    private static int assertions;
    private static void check(boolean condition, String message) {
        assertions++; if (!condition) throw new AssertionError(message);
    }
    private static LivePage page(String host, String title) {
        return LivePage.of("com.zhiliaoapp.musically",100,host,title);
    }
    private static final class Store implements SharedPreferences {
        final Map<String,Object> values=new HashMap<>();
        boolean failNextCommit;
        @Override public long getLong(String key,long fallback) {
            return values.get(key) instanceof Long value ? value : fallback;
        }
        @Override public String getString(String key,String fallback) {
            if(key.equals("items")||key.equals("vision-rooms")) throw new AssertionError("obsolete room history was read");
            return values.get(key) instanceof String value ? value : fallback;
        }
        @Override public Editor edit() {
            return new Editor() {
                final Map<String,Object> writes=new HashMap<>();
                public Editor putLong(String key,long value) { writes.put(key,value);return this; }
                public Editor putString(String key,String value) { writes.put(key,value);return this; }
                public void apply() { values.putAll(writes); }
                public boolean commit() {
                    if(failNextCommit) { failNextCommit=false;return false; }
                    values.putAll(writes);return true;
                }
            };
        }
    }
    private static Context context(Store store) {
        return new Context() {
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                check(name.equals("observation-history")&&mode==Context.MODE_PRIVATE,"private history store retained");
                return store;
            }
        };
    }
    public static void main(String[] args) {
        long now=System.currentTimeMillis();
        LivePage card=page("Same presenter","Blue hoodie"), noCard=page("Same presenter","");
        Store history=new Store();
        String oldItems=new JSONObject().put(card.contentKey(),now).put(noCard.hostKey(),now).toString();
        history.values.put("items",oldItems);
        Context first=context(history);
        check(!ObservationHistory.suppressed(first),"old per-item history cannot block reminders after upgrade");
        check(!ObservationHistory.suppressed(context(history)),"a recreated context must not restore obsolete item suppression");

        history.values.put("published",now-59000);
        check(ObservationHistory.suppressed(first),"a recent legacy global reminder still starts its cooldown");
        check(ObservationHistory.suppressed(context(history)),"global cooldown survives reconnection");
        history.values.put("published",now-60001);
        check(!ObservationHistory.suppressed(context(history)),"expired global cooldown ignores a recent legacy item entry");
        history.values.put("published",now+60000);
        check(!ObservationHistory.suppressed(first),"legacy wall timestamps in the future cannot freeze reminders");

        long before=System.currentTimeMillis();
        ObservationHistory.published(first);
        long written=(Long)history.values.get("published");
        check(written>=before&&written<=System.currentTimeMillis(),"real publication records the global time");
        check(oldItems.equals(history.values.get("items")),"publication neither refreshes nor deletes old item history");
        check(ObservationHistory.suppressed(context(history)),"publication globally suppresses immediate duplicate reminders");
        history.values.put("published", now + 86_400_000);
        SystemClock.now += 59_999;
        check(ObservationHistory.suppressed(first),"a wall rollback cannot bypass the same-boot cooldown");
        SystemClock.now++;
        check(!ObservationHistory.suppressed(first),"the original cooldown expires during a wall rollback");
        Settings.Global.bootCount++;
        SystemClock.now = 100;
        check(!ObservationHistory.suppressed(first),"a reboot ignores old monotonic readings and future wall times");

        Store visual=new Store();Context visualContext=context(visual);
        check(ObservationHistory.claimVision(visualContext),"first opted-in no-card visual attempt can be claimed");
        check(ObservationHistory.visionCoolingDown(context(visual))
            && !ObservationHistory.claimVision(context(visual)),"visual global sixty-second cost interval survives reconnection");
        visual.values.put("vision-rooms",new JSONObject().put(noCard.hostKey(),now).toString());
        visual.values.put("vision",System.currentTimeMillis()+86_400_000);
        SystemClock.now += 60_000;
        check(!ObservationHistory.visionCoolingDown(context(visual))
            && ObservationHistory.claimVision(context(visual)),"paid recognition becomes available after the monotonic interval during a rollback");

        Store failed=new Store();failed.failNextCommit=true;
        check(!ObservationHistory.claimVision(context(failed)),"failed durable cost claim cannot authorize a model request");
        check(!failed.values.containsKey("vision")&&!failed.values.containsKey("vision-rooms"),"failed commit leaves no successful paid claim");
        check(ObservationHistory.claimVision(context(failed)),"a later successful commit remains usable");
        System.out.println(assertions+" durable observation history assertions passed");
    }
}
