package org.taku.weather;

import android.content.*;
import android.app.job.*;
import org.json.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** The app, widget and Agent all read this same durable cache. Never synthesizes weather. */
public final class WeatherData {
    private static final ScheduledThreadPoolExecutor IO = new ScheduledThreadPoolExecutor(1);
    static { IO.setRemoveOnCancelPolicy(true); }
    private static final RequestInterval REFRESH_INTERVAL=new RequestInterval(30_000);
    private static final RequestInterval SEARCH_INTERVAL=new RequestInterval(2_000);
    private static final RefreshQueue refreshes = new RefreshQueue(WeatherData.class, REFRESH_INTERVAL,
            android.os.SystemClock::elapsedRealtime, (task, delay) -> IO.schedule(task, delay, TimeUnit.MILLISECONDS));
    private static SharedPreferences prefs(Context c){return c.getSharedPreferences("weather",Context.MODE_PRIVATE);}
    public static synchronized JSONObject read(Context c) throws JSONException {
        SharedPreferences p=prefs(c);
        JSONObject o=new JSONObject().put("city",p.getString("city","Guangzhou")).put("latitude",Double.parseDouble(p.getString("latitude","23.1291")))
          .put("longitude",Double.parseDouble(p.getString("longitude","113.2644"))).put("locationVersion",p.getLong("locationVersion",0L))
          .put("source","Open-Meteo").put("attribution","Weather data by Open-Meteo.com")
          .put("fetching",refreshes.fetching()).put("refreshScheduled",refreshes.scheduled())
          .put("refreshRetryAfterMs",REFRESH_INTERVAL.remaining(android.os.SystemClock.elapsedRealtime()))
          .put("searchRetryAfterMs",SEARCH_INTERVAL.remaining(android.os.SystemClock.elapsedRealtime()))
          .put("fetchedAt",p.getLong("fetchedAt",0)).put("error",p.getString("error",""));
        String raw=p.getString("current",null);
        if(raw==null)o.put("available",false);
        else o.put("available",true).put("current",new JSONObject(raw));
        return o.put("stale",p.getLong("fetchedAt",0)==0||System.currentTimeMillis()-p.getLong("fetchedAt",0)>3600000);
    }
    public static synchronized JSONObject location(Context c,JSONObject data) throws JSONException {
        String city=data.getString("city").trim();double lat=data.getDouble("latitude"),lon=data.getDouble("longitude");
        if(city.isEmpty()||city.length()>100||!Double.isFinite(lat)||!Double.isFinite(lon)||lat < -90||lat>90||lon < -180||lon>180)throw new IllegalArgumentException("INVALID_ARGUMENT: city and valid latitude/longitude are required");
        long nextVersion=prefs(c).getLong("locationVersion",0L)+1L;
        if(!prefs(c).edit().putString("city",city).putString("latitude",Double.toString(lat)).putString("longitude",Double.toString(lon)).putLong("locationVersion",nextVersion).remove("current").remove("fetchedAt").remove("error").commit())throw new IllegalStateException("STATE_WRITE_FAILED");
        WeatherWidget.update(c);refresh(c);return read(c);
    }
    public static JSONArray search(String name) throws Exception {
        if(name==null||name.trim().length()<2||name.length()>100)throw new IllegalArgumentException("INVALID_ARGUMENT: city query needs 2–100 characters");
        if(!SEARCH_INTERVAL.acquire(android.os.SystemClock.elapsedRealtime()))throw new IllegalStateException("RATE_LIMITED: wait before searching again; see get.searchRetryAfterMs");
        JSONObject r=WeatherHttp.fetch("https://geocoding-api.open-meteo.com/v1/search?name="+URLEncoder.encode(name,"UTF-8")+"&count=8&language=en&format=json");
        return r.optJSONArray("results")==null?new JSONArray():r.getJSONArray("results");
    }
    public static synchronized void refresh(Context c) { refresh(c, null); }
    private static RefreshQueue.Location snapshot(Context c) {
        SharedPreferences p = prefs(c);
        return new RefreshQueue.Location(p.getLong("locationVersion", 0L), p.getString("city","Guangzhou"),
                Double.parseDouble(p.getString("latitude","23.1291")), Double.parseDouble(p.getString("longitude","113.2644")));
    }
    public static synchronized void refresh(Context c, JSONObject expected) {
        RefreshQueue.Location selected = snapshot(c);
        if(expected!=null&&(expected.has("expectedLocationVersion")||expected.has("expectedCity")
                ||expected.has("expectedLatitude")||expected.has("expectedLongitude"))){
            if(expected.has("expectedLocationVersion")){
                Object v=expected.opt("expectedLocationVersion");
                if(!(v instanceof Integer||v instanceof Long)||((Number)v).longValue()!=selected.version())
                    throw new IllegalStateException("WEATHER_LOCATION_CHANGED: saved weather location changed after approval");
            }
            if(expected.has("expectedCity")){
                Object v=expected.opt("expectedCity");
                if(!(v instanceof String)||!selected.city().equals(v))
                    throw new IllegalStateException("WEATHER_LOCATION_CHANGED: saved weather location changed after approval");
            }
            if(expected.has("expectedLatitude")){
                Object v=expected.opt("expectedLatitude");
                if(!(v instanceof Number)||Double.compare(((Number)v).doubleValue(),selected.latitude())!=0)
                    throw new IllegalStateException("WEATHER_LOCATION_CHANGED: saved weather location changed after approval");
            }
            if(expected.has("expectedLongitude")){
                Object v=expected.opt("expectedLongitude");
                if(!(v instanceof Number)||Double.compare(((Number)v).doubleValue(),selected.longitude())!=0)
                    throw new IllegalStateException("WEATHER_LOCATION_CHANGED: saved weather location changed after approval");
            }
        }
        Context app = c.getApplicationContext();
        refreshes.request(selected, () -> snapshot(app), location -> {
            JSONObject result = WeatherHttp.fetch("https://api.open-meteo.com/v1/forecast?latitude=" + location.latitude()
                    + "&longitude=" + location.longitude()
                    + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,precipitation,weather_code,wind_speed_10m&timezone=auto");
            return result.getJSONObject("current").put("timezone",result.getString("timezone")).toString();
        }, (current, error) -> {
            SharedPreferences.Editor update = prefs(app).edit();
            if (current != null) update.putString("current", current).putLong("fetchedAt",System.currentTimeMillis());
            update.putString("error", error).commit();
        }, () -> WeatherWidget.update(app));
    }
    public static void schedule(Context c){c.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(4103,new ComponentName(c,RefreshJob.class)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(1800000).setPersisted(true).build());}
    public static String condition(int code){if(code==0)return "Clear";if(code==1)return "Mainly clear";if(code==2)return "Partly cloudy";if(code==3)return "Overcast";if(code<=48)return "Fog";if(code<=67)return "Rain";if(code<=77)return "Snow";if(code<=82)return "Showers";if(code<=86)return "Snow";return "Thunderstorm";}
}
