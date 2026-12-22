package org.agentos.assistant

import org.json.JSONObject

/**
 * What a person calls the values of a source and how they are written, so that whoever shows one does not have to guess
 * it from the name of a property. Published as `display` in `sources/list`. A [path] is a JSON Pointer into the value.
 *
 * A field has path, name (for people) and means (what it is, in English, for a model). How it is written: unit; per, to
 * divide by first; words, for a value that is a code; as, one of duration, clock, moment, direction; of, the path of its
 * maximum; unitAt, the path of its unit. main lists the paths that
 * a wish for the source in general means. A list has rows instead: path, the name and detail of a row, and the paths rows
 * can be ordered by in time (order) or by amount (size). A source that needs an argument only the person can give has
 * asks: arg, what it means, and what to say when nobody gave it (missing).
 */
internal object SourceDisplay {
    fun of(source: String): JSONObject? = all[source]?.let(::JSONObject)

    private val all = mapOf(
        "sensor.heading" to """{"title":"指南针方向","fields":[{"path":"/degrees","name":"方向","means":"compass heading in degrees and as a direction word","unit":"°","as":"direction"}]}""",
        "sensor.acceleration" to """{"title":"加速度","fields":[{"path":"/x","name":"X 轴","means":"acceleration on x","unit":"m/s²"},{"path":"/y","name":"Y 轴","means":"acceleration on y","unit":"m/s²"},{"path":"/z","name":"Z 轴","means":"acceleration on z","unit":"m/s²"}]}""",
        "sensor.gyro" to """{"title":"角速度","fields":[{"path":"/x","name":"X 轴","means":"rotation speed on x","unit":"rad/s"},{"path":"/y","name":"Y 轴","means":"rotation speed on y","unit":"rad/s"},{"path":"/z","name":"Z 轴","means":"rotation speed on z","unit":"rad/s"}]}""",
        "sensor.pressure" to """{"title":"气压","fields":[{"path":"/reading","name":"气压","means":"air pressure","unit":"hPa"}]}""",
        "sensor.light" to """{"title":"环境光","fields":[{"path":"/reading","name":"亮度","means":"light level around the phone","unit":"lx"}]}""",
        "sensor.steps" to """{"title":"开机以来步数","fields":[{"path":"/reading","name":"开机以来步数","means":"steps counted since the phone was started","unit":"步"}]}""",
        "device.time" to """{"title":"本地时间","fields":[{"path":"/hourMinute","name":"现在","means":"clock time"},{"path":"/date","name":"日期","means":"today's date"},{"path":"/zone","name":"时区","means":"time zone"}]}""",
        "device.display" to """{"title":"屏幕","fields":[{"path":"/brightness","name":"屏幕亮度","means":"screen brightness setting","unit":"%","per":2.55},{"path":"/auto","name":"自动亮度","means":"whether automatic brightness is on","words":{"true":"已开启","false":"未开启"}},{"path":"/fontScale","name":"字体大小","means":"font scale","unit":"倍"}]}""",
        "device.theme" to """{"title":"深色模式","fields":[{"path":"/dark","name":"深色模式","means":"whether dark mode is on","words":{"true":"已开启","false":"未开启"}}]}""",
        "device.audio" to """{"title":"声音","fields":[{"path":"/media/current","name":"媒体音量","means":"media volume","of":"/media/max"},{"path":"/ring/current","name":"铃声音量","means":"ringtone volume","of":"/ring/max"},{"path":"/alarm/current","name":"闹钟音量","means":"alarm volume","of":"/alarm/max"},{"path":"/notification/current","name":"通知音量","means":"notification volume","of":"/notification/max"},{"path":"/ringerMode","name":"铃声模式","means":"silent, vibrate or ring","words":{"0":"静音","1":"震动","2":"响铃"}},{"path":"/interruptionFilter","name":"勿扰模式","means":"do not disturb","words":{"1":"未开启","2":"仅限优先","3":"完全静音","4":"仅限闹钟"}}]}""",
        "device.battery" to """{"title":"电池","fields":[{"path":"/percent","name":"电量","means":"battery level","unit":"%"},{"path":"/charging","name":"充电","means":"whether it is charging","words":{"true":"充电中","false":"未充电"}},{"path":"/celsius","name":"电池温度","means":"battery temperature","unit":"°C"}]}""",
        "device.power" to """{"title":"电源","fields":[{"path":"/powerSave","name":"省电模式","means":"whether power saving is on","words":{"true":"已开启","false":"未开启"}},{"path":"/interactive","name":"屏幕状态","means":"whether the screen is on","words":{"true":"亮屏","false":"息屏"}},{"path":"/thermalStatus","name":"发热状态","means":"heat warning level of the phone, not a temperature","words":{"0":"正常","1":"轻微发热","2":"中度发热","3":"严重发热","4":"危险","5":"紧急","6":"即将关机"}}]}""",
        "device.network" to """{"title":"网络","fields":[{"path":"/connected","name":"网络","means":"whether the phone is connected","words":{"true":"已连接","false":"未连接"}},{"path":"/wifi","name":"Wi-Fi","means":"whether it is on Wi-Fi","words":{"true":"已开启","false":"未开启"}},{"path":"/cellular","name":"移动数据","means":"whether it is on mobile data","words":{"true":"已开启","false":"未开启"}},{"path":"/vpn","name":"VPN","means":"whether a VPN is on","words":{"true":"已开启","false":"未开启"}},{"path":"/metered","name":"按流量计费","means":"whether the connection is metered","words":{"true":"是","false":"否"}},{"path":"/validated","name":"可以上网","means":"whether the internet is reachable","words":{"true":"是","false":"否"}}]}""",
        "device.storage" to """{"title":"存储空间","fields":[{"path":"/availableBytes","name":"剩余存储","means":"free storage","unit":"GB","per":1000000000.0},{"path":"/totalBytes","name":"总存储","means":"total storage","unit":"GB","per":1000000000.0}]}""",
        "device.system" to """{"title":"设备信息","fields":[{"path":"/model","name":"型号","means":"phone model"},{"path":"/android","name":"安卓版本","means":"Android version"},{"path":"/availableMemoryBytes","name":"可用内存","means":"free memory (RAM)","unit":"GB","per":1000000000.0},{"path":"/memoryBytes","name":"总内存","means":"total memory (RAM)","unit":"GB","per":1000000000.0},{"path":"/uptimeMs","name":"已开机","means":"time since the phone was started","as":"duration"},{"path":"/locale","name":"语言","means":"system language"},{"path":"/widthPx","name":"屏幕宽","means":"screen width in pixels","unit":"px"},{"path":"/heightPx","name":"屏幕高","means":"screen height in pixels","unit":"px"}]}""",
        "location.current" to """{"title":"位置","fields":[{"path":"/latitude","name":"纬度","means":"latitude","unit":"°"},{"path":"/longitude","name":"经度","means":"longitude","unit":"°"},{"path":"/accuracyMeters","name":"误差","means":"accuracy in metres","unit":"米"}]}""",
        "weather.current" to """{"title":"天气","asks":{"arg":"resourceId","means":"the place whose weather is wanted","missing":"还不知道是哪里的天气。说出地点就能补上。"},"main":["/temperature","/condition"],"fields":[{"path":"/temperature","name":"现在气温","means":"temperature now","unitAt":"/unit"},{"path":"/condition","name":"天气状况","means":"weather condition now, such as rain or sun, in particular","words":{"Clear":"晴","Partly cloudy":"多云","Cloudy":"阴","Fog":"雾","Drizzle":"毛毛雨","Rain":"雨","Snow":"雪","Rain showers":"阵雨","Snow showers":"阵雪","Thunderstorm":"雷雨"}},{"path":"/forecast/temperature_2m_max/0","name":"今天最高","means":"today's high","unitAt":"/unit"},{"path":"/forecast/temperature_2m_min/0","name":"今天最低","means":"today's low","unitAt":"/unit"}]}""",
        "memory.query" to """{"title":"记忆","fields":[{"path":"/title","name":"标题","means":"title of one saved memory of the assistant, not a note"},{"path":"/text","name":"内容","means":"text of one saved memory of the assistant"}]}""",
        "calendar.events" to """{"title":"未来 24 小时日程","means":"calendar events of the next 24 hours","rows":{"path":"/instances","name":{"path":"/title"},"detail":[{"path":"/start","as":"clock"},{"path":"/end","as":"clock"}],"join":" – ","order":"/start"}}""",
        "media.nowPlaying" to """{"title":"正在播放","means":"song or media playing now","rows":{"path":"/sessions","name":{"path":"/title"},"detail":[{"path":"/artist"},{"path":"/state","words":{"2":"已暂停","3":"播放中"}}],"join":" · "}}""",
        "music.library" to """{"title":"最近音乐","means":"music files recently added","rows":{"path":"/items","name":{"path":"/name"},"detail":[{"path":"/addedAt","as":"moment"}],"join":" · ","order":"/addedAt"}}""",
        "photos.recent" to """{"title":"最近照片","means":"file names and times of recent photos, not the pictures","rows":{"path":"/items","name":{"path":"/name"},"detail":[{"path":"/addedAt","as":"moment"}],"join":" · ","order":"/addedAt"}}""",
        "apps.installed" to """{"title":"已安装应用","means":"names of all apps installed on the phone, not how long they were used","rows":{"path":"/apps","name":{"path":"/label"},"detail":[{"path":"/package"}],"join":" · "}}""",
        "notebook.entries" to """{"title":"笔记","means":"titles of the user's notes","rows":{"path":"/items","name":{"path":"/title"},"detail":[],"join":" · "}}""",
        "journal.segments" to """{"title":"随身录音","means":"recorded audio segments: start time, length, size","rows":{"path":"/segments","name":{"path":"/startedAt","as":"moment"},"detail":[{"path":"/durationMs","as":"duration"},{"path":"/sizeBytes","unit":"MB","per":1000000.0}],"join":" · ","order":"/startedAt","size":"/durationMs"}}""",
        "usage.apps" to """{"title":"今天使用时长","means":"today's screen time per app","rows":{"path":"/apps","name":{"path":"/label"},"detail":[{"path":"/foregroundMs","as":"duration"}],"join":" · ","order":"/foregroundMs","size":"/foregroundMs"}}"""
    )
}
