package org.agentos.assistant

import android.hardware.Sensor
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic public examples only. Never infer a contract from a user's observations. */
internal class SourceDescription(
    val id: String, val title: String, val provider: String, private val samples: String,
    val period: Long = 60000, val sensor: Int? = null, val defaultHz: Int = 0,
    val label: String = provider, val args: JSONObject = JSONObject(),
    private val valueSchema: String? = null,
    val staleAfterMs: Long? = null,
    val receiptProvider: ((JSONObject) -> String)? = null,
    val disclosure: String = "仅在手机上使用，数据不会发送给模型。",
    val requiredArgs: Set<String> = args.keys().asSequence().toSet(),
    val scoped: Boolean = false,
    val sensorPermission: String? = null,
    /** Arguments of an earlier contract. Cards stored with them are still read, new ones are refused by the published schema. */
    private val former: JSONObject? = null,
) {
    // Only publish constraints the flat argument reader enforces.
    private fun checkContract() {
        require(requiredArgs.all(args::has))
        args.keys().forEach { key ->
            val field = args.getJSONObject(key)
            val allowed = when (field.optString("type")) {
                "string" -> setOf("type","minLength","maxLength","pattern","description")
                "integer" -> setOf("type","minimum","description")
                else -> setOf("const")
            }
            require(field.length() > 0 && field.keys().asSequence().all { it in allowed })
            // A caller cannot guess a format. Whatever is not one constant says what it accepts, a text also as a pattern.
            if (!field.has("const")) require(field.optString("description").isNotBlank())
            if (field.optString("type") == "string") require(field.has("pattern"))
        }
    }

    fun validateArgs(input: JSONObject) {
        checkContract()
        if (former != null && input.keys().asSequence().toSet() == former.keys().asSequence().toSet()) return check(input,former)
        require(requiredArgs.all(input::has))
        check(input,args)
    }

    private fun check(input: JSONObject, args: JSONObject) {
        input.keys().forEach { key ->
            require(args.has(key))
            val field = args.getJSONObject(key)
            val value = input.get(key)
            when {
                field.has("const") -> require(value == field.get("const"))
                field.getString("type") == "integer" -> require(value is Int && value >= field.optInt("minimum",0))
                else -> {
                    require(value is String && value.length in field.getInt("minLength")..field.getInt("maxLength"))
                    require(Regex(field.getString("pattern")).matches(value))
                }
            }
        }
    }

    private fun schema(value: Any): JSONObject = when (value) {
        is JSONObject -> {
            val fields = JSONObject()
            val required = JSONArray()
            value.keys().forEach {
                fields.put(it,schema(value.get(it)))
                required.put(it)
            }
            JSONObject().put("type","object").put("properties",fields).put("required",required)
        }
        is JSONArray -> JSONObject().put("type","array").put("items",schema(value.get(0)))
        else -> JSONObject().put("type",when (value) {
            is Boolean -> "boolean"
            is Number -> "number"
            else -> "string"
        })
    }

    fun json(): JSONObject {
        val examples = JSONArray(samples)
        checkContract()
        val value = valueSchema?.let(::JSONObject) ?: schema(examples.getJSONObject(0))
        SourceDisplay.annotate(id,value)
        if (sensor != null) {
            value.getJSONObject("properties").getJSONObject("accuracy")
                .put("type","integer")
                .put("description","Android sensor status code, unitless: -1 no contact, 0 unreliable, 1 low, 2 medium, 3 high")
        }
        return JSONObject().put("id",id).put("title",title).put("provider",provider).put("label",label)
            .put("disclosure",disclosure).put("scoped",scoped).put("valueSchema",value).put("examples",examples).put("ttlMs",period)
            .put("argsSchema",JSONObject().put("type","object").put("properties",args).put("required",JSONArray(requiredArgs.toList())).put("additionalProperties",false))
            .put("modes",JSONArray(listOf(if (sensor == null) "watch" else "stream","read")))
            .putOpt("display",SourceDisplay.of(id))
            .put("defaultHz",defaultHz).put("maxHz",if (sensor == null) 0 else 60)
    }

    companion object {
        private fun text(pattern: String, description: String, maxLength: Int = 256) = JSONObject().put("type","string")
            .put("minLength",1).put("maxLength",maxLength).put("pattern",pattern).put("description",description)
        /** Letters of any script. Without digits there are no coordinates in it. The words are the ones authors wrote for the phone's own position. */
        private const val PLACE = "^(?!(current|default|device|auto|here)$)[^0-9{}<>]+$"
        private const val UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"
        private const val VECTOR = """[{"x":1,"y":2,"z":3,"timestampNs":1200000000,"accuracy":2},{"x":4,"y":5,"z":6,"timestampNs":2300000000,"accuracy":3}]"""
        private const val MEDIA = """[{"items":[{"id":1,"name":"A","addedAt":1700000000000}]},{"items":[{"id":2,"name":"B","addedAt":1710000000000}]}]"""
        private const val SENSOR = "Android SensorManager"
        val all = listOf(
            SourceDescription("sensor.heading","磁北方向",SENSOR,
                """[{"degrees":37,"reference":"magnetic","accuracy":2,"timestampNs":1200000000},{"degrees":215,"reference":"magnetic","accuracy":3,"timestampNs":2300000000}]""",
                1000,Sensor.TYPE_ROTATION_VECTOR,10,"系统磁北传感器"),
            SourceDescription("sensor.acceleration","加速度 (m/s²)",SENSOR,VECTOR,1000,Sensor.TYPE_ACCELEROMETER,30),
            SourceDescription("sensor.gyro","角速度 (rad/s)",SENSOR,VECTOR,1000,Sensor.TYPE_GYROSCOPE,30),
            SourceDescription("sensor.pressure","气压 (hPa)",SENSOR,
                """[{"reading":987,"timestampNs":1200000000,"accuracy":2},{"reading":1024,"timestampNs":2300000000,"accuracy":3}]""",1000,Sensor.TYPE_PRESSURE,30),
            SourceDescription("sensor.light","环境光 (lx)",SENSOR,
                """[{"reading":54,"timestampNs":1200000000,"accuracy":2},{"reading":723,"timestampNs":2300000000,"accuracy":3}]""",1000,Sensor.TYPE_LIGHT,30),
            SourceDescription("sensor.steps","开机以来的累计步数",SENSOR,
                """[{"reading":312,"timestampNs":1200000000,"accuracy":2},{"reading":1749,"timestampNs":2300000000,"accuracy":3}]""",1000,Sensor.TYPE_STEP_COUNTER,30,sensorPermission=android.Manifest.permission.ACTIVITY_RECOGNITION),
            SourceDescription("device.time","本地时间","Android Clock",
                """[{"time":"22:13:20","hourMinute":"22:13","date":"2023-11-14","zone":"UTC","unixMs":1700000000000},{"time":"08:00:00","hourMinute":"08:00","date":"2024-03-09","zone":"Asia/Shanghai","unixMs":1709942400000}]""",1000),
            SourceDescription("device.display","屏幕设置","Android Settings",
                """[{"brightness":45,"auto":false,"fontScale":1},{"brightness":191,"auto":true,"fontScale":1.3}]"""),
            SourceDescription("device.theme","深色模式","Android Configuration","""[{"dark":true},{"dark":false}]""",10000),
            SourceDescription("device.audio","音量和勿扰模式","Android AudioManager",
                """[{"media":{"current":4,"min":0,"max":25},"ring":{"current":2,"min":0,"max":7},"alarm":{"current":3,"min":1,"max":7},"notification":{"current":2,"min":0,"max":7},"ringerMode":2,"interruptionFilter":1},{"media":{"current":17,"min":1,"max":30},"ring":{"current":1,"min":1,"max":10},"alarm":{"current":6,"min":0,"max":10},"notification":{"current":1,"min":1,"max":10},"ringerMode":0,"interruptionFilter":2}]""",3000),
            SourceDescription("device.battery","电池","Android BatteryManager",
                """[{"percent":19,"charging":false,"celsius":29},{"percent":78,"charging":true,"celsius":33}]""",
                valueSchema="""{"type":"object","properties":{"percent":{"type":"number"},"charging":{"type":"boolean"},"celsius":{"type":"number"}},"required":["percent","charging"]}"""),
            SourceDescription("device.power","电源和温度状态","Android PowerManager",
                """[{"powerSave":true,"interactive":false,"thermalStatus":1},{"powerSave":false,"interactive":true,"thermalStatus":0}]""",10000),
            SourceDescription("device.network","网络连接","Android ConnectivityManager",
                """[{"connected":true,"validated":true,"wifi":true,"vpn":true,"cellular":true,"metered":false},{"connected":false,"validated":false,"wifi":false,"vpn":false,"cellular":false,"metered":true}]""",10000),
            SourceDescription("device.storage","存储空间","Android StatFs",
                """[{"totalBytes":128000000000,"availableBytes":21000000000},{"totalBytes":256000000000,"availableBytes":97000000000}]"""),
            SourceDescription("device.system","设备信息","Android System",
                """[{"android":"15","model":"A","zone":"UTC","locale":"en","widthPx":720,"heightPx":1600,"densityDpi":320,"memoryBytes":8000000000,"availableMemoryBytes":3000000000,"uptimeMs":600000},{"android":"16","model":"B","zone":"Asia/Shanghai","locale":"zh","widthPx":1080,"heightPx":2400,"densityDpi":420,"memoryBytes":12000000000,"availableMemoryBytes":4000000000,"uptimeMs":12000000}]""",10000),
            SourceDescription("location.current","位置和精度","Android LocationManager",
                """[{"latitude":21,"longitude":16,"accuracyMeters":15,"observedAt":1700000000000,"provider":"gps"},{"latitude":34,"longitude":19,"accuracyMeters":50,"observedAt":1710000000000,"provider":"network"}]""",staleAfterMs=300_000),
            SourceDescription("calendar.events","未来24小时的日程","Taku Calendar",
                """[{"instances":[{"title":"A","start":1700000000000,"end":1700003600000}],"total":1,"nextOffset":1},{"instances":[{"title":"B","start":1710000000000,"end":1710003600000},{"title":"C","start":1710007200000,"end":1710010800000}],"total":2,"nextOffset":2}]""",
                valueSchema="""{"type":"object","properties":{"instances":{"type":"array","items":{"type":"object","properties":{"title":{"type":"string"},"start":{"type":"number"},"end":{"type":"number"}},"required":["start","end"]}},"total":{"type":"number"},"nextOffset":{"type":"number"}},"required":["instances","total"]}"""),
            SourceDescription("weather.current","指定地点的天气","Open-Meteo",
                """[{"place":"A · B","temperature":21,"unit":"°C","condition":"Clear","zone":"UTC","observedAt":1700000000000,"forecast":{"time":[1700000000],"temperature_2m_max":[25],"temperature_2m_min":[15]}},{"place":"C · D","temperature":48,"unit":"°F","condition":"Rain","zone":"Asia/Shanghai","observedAt":1710000000000,"forecast":{"time":[1710000000],"temperature_2m_max":[54],"temperature_2m_min":[45]}}]""",600000,disclosure="查询时会把地点名称发送给 Open-Meteo。",
                valueSchema="""{"type":"object","properties":{"place":{"type":"string","description":"The place this weather is for, as found. Show this name and not the one that was asked for"},"temperature":{"type":"number"},"unit":{"type":"string"},"condition":{"type":"string"},"zone":{"type":"string"},"observedAt":{"type":"number"},"forecast":{"type":"object","properties":{"time":{"type":"array","items":{"type":"number"}},"temperature_2m_max":{"type":"array","items":{"type":"number"}},"temperature_2m_min":{"type":"array","items":{"type":"number"}}},"required":["time","temperature_2m_max","temperature_2m_min"]}},"required":["temperature","unit","condition","zone","observedAt","forecast"]}""",
                args=JSONObject().put("name",text(PLACE,"The place exactly as the request spells it. Not a word for the phone's own position, which this source cannot use. If the request names no place, leave this source out and say so in unmet.",80))
                    .put("place",text(PLACE,"The same place in English with its region and country, as in Suzhou, Jiangsu, China. It is what is searched for. Never coordinates.",80)),
                former=JSONObject().put("resourceId",text("^-?(90(\\.0+)?|[0-8]?[0-9](\\.[0-9]+)?), ?-?(180(\\.0+)?|(1[0-7][0-9]|[0-9]{1,2})(\\.[0-9]+)?)$",
                    "latitude,longitude in decimal degrees"))),
            SourceDescription("media.nowPlaying","正在播放的媒体","Android MediaSession",
                """[{"sessions":[{"package":"example.a","state":3,"title":"A","artist":"X"}]},{"sessions":[{"package":"example.b","state":2,"title":"B","artist":"Y"}]}]""",3000,
                valueSchema="""{"type":"object","properties":{"sessions":{"type":"array","items":{"type":"object","properties":{"package":{"type":"string"},"state":{"type":"number"},"title":{"type":"string"},"artist":{"type":"string"}},"required":["package"]}}},"required":["sessions"]}"""),
            SourceDescription("music.library","最近音乐","Android MediaStore.Audio",MEDIA),
            SourceDescription("photos.recent","最近照片的文件名和时间","Android MediaStore.Images",MEDIA),
            SourceDescription("apps.installed","已安装应用","Android PackageManager",
                """[{"apps":[{"label":"A","package":"example.a","launchable":true}]},{"apps":[{"label":"B","package":"example.b","launchable":false}]}]"""),
            SourceDescription("notebook.entries","笔记内容","Taku Notebook",
                """[{"items":[{"id":"a","title":"A"}]},{"items":[{"id":"b","title":"B"}]}]"""),
            SourceDescription("journal.segments","随记录音的时间和摘要信息","随记",
                """[{"segments":[{"segmentId":"a","startedAt":1700000000000,"endedAt":1700000060000,"durationMs":60000,"sizeBytes":200000}]},{"segments":[{"segmentId":"b","startedAt":1710000000000,"endedAt":1710000120000,"durationMs":120000,"sizeBytes":400000}]}]"""),
            SourceDescription("memory.query","指定记忆","Taku Memory",
                """[{"title":"A","text":"X","updatedAt":1700000000000},{"title":"B","text":"Y","updatedAt":1710000000000}]""",
                args=JSONObject().put("resourceId",text("^((m-)?$UUID|n[0-9]{1,7}|e[0-9]{1,9})$",
                    "ID of one stored memory, copied from the request. An ID cannot be made up, and nothing can be stored here. Without one in the request leave this source out."))),
            SourceDescription("usage.apps","今天各应用的使用时长","Android UsageStatsManager",
                """[{"apps":[{"package":"example.a","label":"A","foregroundMs":43000,"coverage":"lower_bound"}],"from":1700000000000,"to":1700001000000,"coverage":"lower_bound"},{"apps":[{"package":"example.b","label":"B","foregroundMs":7300000,"coverage":"lower_bound"},{"package":"example.c","label":"C","foregroundMs":20000,"coverage":"lower_bound"}],"from":1710000000000,"to":1710010000000,"coverage":"lower_bound"}]""",
                valueSchema="""{"type":"object","properties":{"apps":{"type":"array","items":{"type":"object","properties":{"package":{"type":"string"},"label":{"type":"string"},"foregroundMs":{"type":"number"},"coverage":{"type":"string"}},"required":["package","label","foregroundMs","coverage"]}},"from":{"type":"number"},"to":{"type":"number"},"coverage":{"type":"string"},"foregroundMs":{"type":"number"},"foregroundMinutes":{"type":"number"}},"required":["apps","from","to","coverage"]}""",
                label="系统使用记录 · 仅含观测时段",requiredArgs=emptySet(),
                args=JSONObject().put("package",text("^[a-zA-Z0-9_.]{1,255}$","Package name of the one app to report. Leave it out for all apps."))
                    .put("window",JSONObject().put("const","today"))),
            SourceDescription("shortcut.result","快捷指令的结果","Taku Shortcuts",
                """[{"appId":"example.a","result":"A","receipt":"x","revision":1,"observedAt":1700000000000},{"appId":"example.b","result":"B","receipt":"y","revision":2,"observedAt":1710000000000}]""",
                valueSchema="""{"type":"object","properties":{"appId":{"type":"string"},"result":{"type":["string","number","boolean"]},"receipt":{"type":"string"},"revision":{"type":"number"},"observedAt":{"type":"number"}},"required":["appId","result","receipt","revision","observedAt"]}""",
                receiptProvider={ it.getString("appId") },scoped=true,disclosure="仅读取以下范围内已有的快捷指令结果。不会启动自动操作或发给模型。",
                args=JSONObject().put("shortcutId",text("^$UUID$","ID of an existing shortcut, copied from the request. Without one leave this source out."))
                    .put("appId",text("^[A-Za-z0-9_.\$]+/[A-Za-z0-9_.\$]+$","The shortcut's app as PACKAGE/ACTIVITY, copied from the request.",400))
                    .put("output",text("^[a-z][a-z0-9_]{0,31}$","Name of one output the shortcut declares."))
                    .put("revision",JSONObject().put("type","integer").put("minimum",1).put("description","The shortcut's revision number.")))
        ).associateBy { it.id }
    }
}
