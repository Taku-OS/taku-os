package org.agentos.assistant

import org.json.JSONObject

/**
 * What a person calls the values of a source and how they are written, so that whoever shows one does not have to guess
 * it from the name of a property.
 *
 * [notes] uses JSON Schema alone and is merged into the source's `valueSchema`: title is the name for people, description
 * what it is, in English, for a model, and oneOf with const and title the word for every code.
 *
 * [of] is what JSON Schema has no word for, published as `display` in `sources/list`. A [path] is a JSON Pointer into the
 * value. fields are the values worth showing: path, unit, per (divide by it first), as (duration, clock, moment or
 * direction), of (path of the maximum) and unitAt (path of the unit). main lists the paths that a wish for the source in
 * general means, about the path of what the values are about. A list has rows instead: path, the name and detail of a row,
 * and the paths rows can be ordered by in time (order) or by amount (size). A source that needs an argument only the person
 * can give has asks: that arg, and what to say when nobody gave it (missing).
 */
internal object SourceDisplay {
    fun of(source: String): JSONObject? = all[source]?.let { JSONObject(it.second) }

    /** Adds the notes on [source] to its [schema]. */
    fun annotate(source: String, schema: JSONObject) = all[source]?.let { merge(schema,JSONObject(it.first)) }

    private fun merge(into: JSONObject, more: JSONObject) {
        for (key in more.keys()) {
            val value = more.get(key)
            val old = into.opt(key)
            if (old is JSONObject && value is JSONObject) merge(old,value) else into.put(key,value)
        }
    }

    private val all = mapOf(
        "sensor.heading" to ("""{"title":"指南针方向","properties":{"degrees":{"title":"方向","description":"compass heading in degrees and as a direction word"}}}""" to
            """{"fields":[{"path":"/degrees","unit":"°","as":"direction"}]}"""),
        "sensor.acceleration" to ("""{"title":"加速度","properties":{"x":{"title":"X 轴","description":"acceleration on x"},"y":{"title":"Y 轴","description":"acceleration on y"},"z":{"title":"Z 轴","description":"acceleration on z"}}}""" to
            """{"fields":[{"path":"/x","unit":"m/s²"},{"path":"/y","unit":"m/s²"},{"path":"/z","unit":"m/s²"}]}"""),
        "sensor.gyro" to ("""{"title":"角速度","properties":{"x":{"title":"X 轴","description":"rotation speed on x"},"y":{"title":"Y 轴","description":"rotation speed on y"},"z":{"title":"Z 轴","description":"rotation speed on z"}}}""" to
            """{"fields":[{"path":"/x","unit":"rad/s"},{"path":"/y","unit":"rad/s"},{"path":"/z","unit":"rad/s"}]}"""),
        "sensor.pressure" to ("""{"title":"气压","properties":{"reading":{"title":"气压","description":"air pressure"}}}""" to
            """{"fields":[{"path":"/reading","unit":"hPa"}]}"""),
        "sensor.light" to ("""{"title":"环境光","properties":{"reading":{"title":"亮度","description":"light level around the phone"}}}""" to
            """{"fields":[{"path":"/reading","unit":"lx"}]}"""),
        "sensor.steps" to ("""{"title":"开机以来步数","properties":{"reading":{"title":"开机以来步数","description":"steps counted since the phone was started"}}}""" to
            """{"fields":[{"path":"/reading","unit":"步"}]}"""),
        "device.time" to ("""{"title":"本地时间","properties":{"hourMinute":{"title":"现在","description":"clock time"},"date":{"title":"日期","description":"today's date"},"zone":{"title":"时区","description":"time zone"}}}""" to
            """{"fields":[{"path":"/hourMinute"},{"path":"/date"},{"path":"/zone"}]}"""),
        "device.display" to ("""{"title":"屏幕","properties":{"brightness":{"title":"屏幕亮度","description":"screen brightness setting"},"auto":{"title":"自动亮度","description":"whether automatic brightness is on","oneOf":[{"const":true,"title":"已开启"},{"const":false,"title":"未开启"}]},"fontScale":{"title":"字体大小","description":"font scale"}}}""" to
            """{"fields":[{"path":"/brightness","unit":"%","per":2.55},{"path":"/auto"},{"path":"/fontScale","unit":"倍"}]}"""),
        "device.theme" to ("""{"title":"深色模式","properties":{"dark":{"title":"深色模式","description":"whether dark mode is on","oneOf":[{"const":true,"title":"已开启"},{"const":false,"title":"未开启"}]}}}""" to
            """{"fields":[{"path":"/dark"}]}"""),
        "device.audio" to ("""{"title":"声音","properties":{"media":{"properties":{"current":{"title":"媒体音量","description":"media volume"}}},"ring":{"properties":{"current":{"title":"铃声音量","description":"ringtone volume"}}},"alarm":{"properties":{"current":{"title":"闹钟音量","description":"alarm volume"}}},"notification":{"properties":{"current":{"title":"通知音量","description":"notification volume"}}},"ringerMode":{"title":"铃声模式","description":"silent, vibrate or ring","oneOf":[{"const":0,"title":"静音"},{"const":1,"title":"震动"},{"const":2,"title":"响铃"}]},"interruptionFilter":{"title":"勿扰模式","description":"do not disturb","oneOf":[{"const":0,"title":"未知"},{"const":1,"title":"未开启"},{"const":2,"title":"仅限优先"},{"const":3,"title":"完全静音"},{"const":4,"title":"仅限闹钟"}]}}}""" to
            """{"fields":[{"path":"/media/current","of":"/media/max"},{"path":"/ring/current","of":"/ring/max"},{"path":"/alarm/current","of":"/alarm/max"},{"path":"/notification/current","of":"/notification/max"},{"path":"/ringerMode"},{"path":"/interruptionFilter"}]}"""),
        "device.battery" to ("""{"title":"电池","properties":{"percent":{"title":"电量","description":"battery level"},"charging":{"title":"充电","description":"whether it is charging","oneOf":[{"const":true,"title":"充电中"},{"const":false,"title":"未充电"}]},"celsius":{"title":"电池温度","description":"battery temperature"}}}""" to
            """{"fields":[{"path":"/percent","unit":"%"},{"path":"/charging"},{"path":"/celsius","unit":"°C"}]}"""),
        "device.power" to ("""{"title":"电源","properties":{"powerSave":{"title":"省电模式","description":"whether power saving is on","oneOf":[{"const":true,"title":"已开启"},{"const":false,"title":"未开启"}]},"interactive":{"title":"屏幕状态","description":"whether the screen is on","oneOf":[{"const":true,"title":"亮屏"},{"const":false,"title":"息屏"}]},"thermalStatus":{"title":"发热状态","description":"heat warning level of the phone, not a temperature","oneOf":[{"const":0,"title":"正常"},{"const":1,"title":"轻微发热"},{"const":2,"title":"中度发热"},{"const":3,"title":"严重发热"},{"const":4,"title":"危险"},{"const":5,"title":"紧急"},{"const":6,"title":"即将关机"}]}}}""" to
            """{"fields":[{"path":"/powerSave"},{"path":"/interactive"},{"path":"/thermalStatus"}]}"""),
        "device.network" to ("""{"title":"网络","properties":{"connected":{"title":"网络","description":"whether the phone is connected","oneOf":[{"const":true,"title":"已连接"},{"const":false,"title":"未连接"}]},"wifi":{"title":"Wi-Fi","description":"whether it is on Wi-Fi","oneOf":[{"const":true,"title":"已开启"},{"const":false,"title":"未开启"}]},"cellular":{"title":"移动数据","description":"whether it is on mobile data","oneOf":[{"const":true,"title":"已开启"},{"const":false,"title":"未开启"}]},"vpn":{"title":"VPN","description":"whether a VPN is on","oneOf":[{"const":true,"title":"已开启"},{"const":false,"title":"未开启"}]},"metered":{"title":"按流量计费","description":"whether the connection is metered","oneOf":[{"const":true,"title":"是"},{"const":false,"title":"否"}]},"validated":{"title":"可以上网","description":"whether the internet is reachable","oneOf":[{"const":true,"title":"是"},{"const":false,"title":"否"}]}}}""" to
            """{"fields":[{"path":"/connected"},{"path":"/wifi"},{"path":"/cellular"},{"path":"/vpn"},{"path":"/metered"},{"path":"/validated"}]}"""),
        "device.storage" to ("""{"title":"存储空间","properties":{"availableBytes":{"title":"剩余存储","description":"free storage"},"totalBytes":{"title":"总存储","description":"total storage"}}}""" to
            """{"fields":[{"path":"/availableBytes","unit":"GB","per":1000000000.0},{"path":"/totalBytes","unit":"GB","per":1000000000.0}]}"""),
        "device.system" to ("""{"title":"设备信息","properties":{"model":{"title":"型号","description":"phone model"},"android":{"title":"安卓版本","description":"Android version"},"availableMemoryBytes":{"title":"可用内存","description":"free memory (RAM)"},"memoryBytes":{"title":"总内存","description":"total memory (RAM)"},"uptimeMs":{"title":"已开机","description":"time since the phone was started"},"locale":{"title":"语言","description":"system language"},"widthPx":{"title":"屏幕宽","description":"screen width in pixels"},"heightPx":{"title":"屏幕高","description":"screen height in pixels"}}}""" to
            """{"fields":[{"path":"/model"},{"path":"/android"},{"path":"/availableMemoryBytes","unit":"GB","per":1000000000.0},{"path":"/memoryBytes","unit":"GB","per":1000000000.0},{"path":"/uptimeMs","as":"duration"},{"path":"/locale"},{"path":"/widthPx","unit":"px"},{"path":"/heightPx","unit":"px"}]}"""),
        "location.current" to ("""{"title":"位置","properties":{"latitude":{"title":"纬度","description":"latitude"},"longitude":{"title":"经度","description":"longitude"},"accuracyMeters":{"title":"误差","description":"accuracy in metres"}}}""" to
            """{"fields":[{"path":"/latitude","unit":"°"},{"path":"/longitude","unit":"°"},{"path":"/accuracyMeters","unit":"米"}]}"""),
        "weather.current" to ("""{"title":"天气","properties":{"temperature":{"title":"现在气温","description":"temperature now"},"condition":{"title":"天气状况","description":"weather condition now, such as rain or sun, in particular","oneOf":[{"const":"Clear","title":"晴"},{"const":"Partly cloudy","title":"多云"},{"const":"Cloudy","title":"阴"},{"const":"Fog","title":"雾"},{"const":"Drizzle","title":"毛毛雨"},{"const":"Rain","title":"雨"},{"const":"Snow","title":"雪"},{"const":"Rain showers","title":"阵雨"},{"const":"Snow showers","title":"阵雪"},{"const":"Thunderstorm","title":"雷雨"},{"type":"string","pattern":"^Weather code "}]},"forecast":{"properties":{"temperature_2m_max":{"prefixItems":[{"title":"今天最高","description":"today's high"}]},"temperature_2m_min":{"prefixItems":[{"title":"今天最低","description":"today's low"}]}}}}}""" to
            """{"fields":[{"path":"/temperature","unitAt":"/unit"},{"path":"/condition"},{"path":"/forecast/temperature_2m_max/0","unitAt":"/unit"},{"path":"/forecast/temperature_2m_min/0","unitAt":"/unit"}],"main":["/temperature","/condition"],"asks":{"arg":"name","missing":"还不知道是哪里的天气。说出地点就能补上。"},"about":"/place"}"""),
        "memory.query" to ("""{"title":"记忆","properties":{"title":{"title":"标题","description":"title of one saved memory of the assistant, not a note"},"text":{"title":"内容","description":"text of one saved memory of the assistant"}}}""" to
            """{"fields":[{"path":"/title"},{"path":"/text"}]}"""),
        "calendar.events" to ("""{"title":"未来 24 小时日程","description":"calendar events of the next 24 hours"}""" to
            """{"rows":{"path":"/instances","name":{"path":"/title"},"detail":[{"path":"/start","as":"clock"},{"path":"/end","as":"clock"}],"join":" – ","order":"/start"}}"""),
        "media.nowPlaying" to ("""{"title":"正在播放","description":"song or media playing now","properties":{"sessions":{"items":{"properties":{"state":{"oneOf":[{"const":0,"title":"无"},{"const":1,"title":"已停止"},{"const":2,"title":"已暂停"},{"const":3,"title":"播放中"},{"const":4,"title":"快进中"},{"const":5,"title":"快退中"},{"const":6,"title":"缓冲中"},{"const":7,"title":"出错"},{"const":8,"title":"连接中"},{"const":9,"title":"切到上一首"},{"const":10,"title":"切到下一首"},{"const":11,"title":"切换中"}]}}}}}}""" to
            """{"rows":{"path":"/sessions","name":{"path":"/title"},"detail":[{"path":"/artist"},{"path":"/state"}],"join":" · "}}"""),
        "music.library" to ("""{"title":"最近音乐","description":"music files recently added"}""" to
            """{"rows":{"path":"/items","name":{"path":"/name"},"detail":[{"path":"/addedAt","as":"moment"}],"join":" · ","order":"/addedAt"}}"""),
        "photos.recent" to ("""{"title":"最近照片","description":"file names and times of recent photos, not the pictures"}""" to
            """{"rows":{"path":"/items","name":{"path":"/name"},"detail":[{"path":"/addedAt","as":"moment"}],"join":" · ","order":"/addedAt"}}"""),
        "apps.installed" to ("""{"title":"已安装应用","description":"names of all apps installed on the phone, not how long they were used"}""" to
            """{"rows":{"path":"/apps","name":{"path":"/label"},"detail":[{"path":"/package"}],"join":" · "}}"""),
        "notebook.entries" to ("""{"title":"笔记","description":"titles of the user's notes"}""" to
            """{"rows":{"path":"/items","name":{"path":"/title"},"detail":[],"join":" · "}}"""),
        "journal.segments" to ("""{"title":"随身录音","description":"recorded audio segments: start time, length, size"}""" to
            """{"rows":{"path":"/segments","name":{"path":"/startedAt","as":"moment"},"detail":[{"path":"/durationMs","as":"duration"},{"path":"/sizeBytes","unit":"MB","per":1000000.0}],"join":" · ","order":"/startedAt","size":"/durationMs"}}"""),
        "usage.apps" to ("""{"title":"今天使用时长","description":"today's screen time per app"}""" to
            """{"rows":{"path":"/apps","name":{"path":"/label"},"detail":[{"path":"/foregroundMs","as":"duration"}],"join":" · ","order":"/foregroundMs","size":"/foregroundMs"}}""")
    )
}
